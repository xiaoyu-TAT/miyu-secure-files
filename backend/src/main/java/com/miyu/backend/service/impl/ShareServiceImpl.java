package com.miyu.backend.service.impl;

import com.miyu.backend.security.ShareCredentials;
import com.miyu.backend.service.ShareIssuance;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.repository.ShareRepository.Locator;
import com.miyu.backend.repository.ShareRepository.Listing;
import java.util.function.BooleanSupplier;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.security.ShareAuthority;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.service.ShareService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.SharedPreview;
import com.miyu.backend.storage.UploadPolicy;
import com.miyu.backend.utils.BusinessTime;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 从 ShareController 接收请求，交给 ShareAuthority 检查授权，使用 ShareRepository 读写邀请。
 * 管理指定企业账号的邀请、兑换和内容访问。变更统一先锁文件再锁分享；
 * 业务拒绝保留审计及已经确认的永久终止状态，意外错误回滚整个事务。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class ShareServiceImpl implements ShareService {
    // 单次领取的凭证最多有效 5 分钟，实际期限还受分享截止时刻限制。
    private static final Duration TICKET_TTL = Duration.ofMinutes(5);
    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED", "UNAVAILABLE");

    private final ShareRepository shares;
    private final ShareAuthority authority;
    private final FileRepository files;
    private final IntegrityService integrity;
    private final BusinessTime time;
    private final ShareCredentials credentials;
    private final ShareIssuance issuance;
    private final FileReviewRepository reviews;
    private final UserRepository users;

    ShareServiceImpl(ShareRepository shares, ShareAuthority authority, FileRepository files,
                     IntegrityService integrity, BusinessTime time, ShareCredentials credentials,
                     ShareIssuance issuance, FileReviewRepository reviews, UserRepository users) {
        this.users = users;
        this.credentials = credentials;
        this.issuance = issuance;
        this.reviews = reviews;
        this.shares = shares;
        this.authority = authority;
        this.files = files;
        this.integrity = integrity;
        this.time = time;
    }

    /** 在同一业务事务中先锁文件、再锁分享后取得的两份记录。 */
    private record Locked(
            Share share,      // 受邀范围、期限和额度等分享规则
            ShareTarget file  // 判断当前版本是否仍可分享所需的文件信息
    ) {}

    /**
     * 为一组指定账号创建分享，每位收件人各有一条邀请和对应的创建审计。
     * 先校验请求结构，再核对文件、创建者、受邀账号和期限。仅在创建成功时交付原始链接参数。
     */
    @Override
    public Created create(RequestContext call, Input input) {
        var issued = issuance.direct(call,input);
        return new Created(view(issued.share(),issued.file(),"ACTIVE",null),issued.token());
    }

    /** 保留内部普通分页入口，两种签名经代理调用时都使用同一隔离级别。 */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Page list(RequestContext call, String status, int page, int size) {
        return list(call, status, page, size, null);
    }

    /** 同一快照、同一观察时刻内先判定状态再分页。核对结果仅限当前账号，未提交的操作可能暂时查不到。 */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Page list(RequestContext call, String status, int page, int size, UUID operationId) {
        if (page < 1 || size < 1 || size > 100 || (status != null && !STATUSES.contains(status))) throw error(400, "INVALID_INPUT");
        requireFilePermission(call);
        UUID actor = call.actorId();
        var observed = time.now();
        long offset = (long) (page - 1) * size;
        var selected = new ArrayList<Listed>(size);
        long total;
        if (operationId != null) {
            var matched = classifyRows(shares.listOperation(actor, operationId), actor, observed).stream()
                    .filter(row -> status == null || status.equals(row.state())).toList();
            total = matched.size();
            if (offset == 0) selected.addAll(matched);
        } else if (status == null || !shares.requiresHistory(actor, observed)) {
            total = shares.countByCreator(actor, status, observed);
            if (offset < total) {
                selected.addAll(classifyRows(shares.listByCreator(actor, status, observed, offset, size), actor, observed));
            }
        } else {
            // 混合列表不可仅凭当前 ACL 或额度决定状态。按稳定游标读取，内存只保留一批及目标页。
            // 到达页尾仍需继续计数，确保空页与末页也能返回准确总数。
            total = 0;
            final int batchSize = 500;
            Share cursor = null;
            while (true) {
                var batch = shares.nextBatch(actor, cursor, batchSize);
                for (var row : classifyRows(batch, actor, observed)) {
                    if (!status.equals(row.state())) continue;
                    if (total >= offset && selected.size() < size) selected.add(row);
                    total++;
                }
                if (batch.size() < batchSize) break;
                cursor = batch.getLast().share();
            }
        }
        var invitations = shares.pageInvitations(selected.stream().map(e -> e.row().share().id()).toList());
        var delegated = selected.stream().map(entry -> entry.row().file().info())
                .filter(info -> !actor.equals(info.owner())).map(FileInfo::id).distinct().toList();
        var visible = shares.visibleFiles(actor, delegated, observed);
        var items = selected.stream().map(entry -> {
            var row = entry.row();
            var share = row.share();
            var info = row.file().info();
            var name = actor.equals(info.owner()) || visible.contains(info.id()) ? info.name() : "文件已不可见";
            return view(share, name, entry.state(), reason(share, entry.state()), row.passwordRequired(),
                    invitations.getOrDefault(share.id(), List.of()));
        }).toList();
        return new Page(items, page, size, total);
    }

    private record Listed(Listing row, String state) {}

    /** 仅非所有者需要证明分享创建起每个动作均连续覆盖。批内按文件去重读取授权历史。 */
    private List<Listed> classifyRows(List<Listing> rows, UUID actor, LocalDateTime observed) {
        var delegated = rows.stream().filter(r -> !actor.equals(r.file().info().owner())
                && r.share().revokedReason() == null && observed.isBefore(r.share().expiry()))
                .map(r -> r.share().file()).distinct().toList();
        // 仓储超过 100 个文件时会按创建者关联全部历史。按 100 个文件分组，防止混合列表
        // 的每批 500 行都重新载入该成员所有其他文件的授权区间。
        var histories = new HashMap<UUID, List<ShareInterval>>();
        for (int start = 0; start < delegated.size(); start += 100) {
            var files = Set.copyOf(delegated.subList(start, Math.min(start + 100, delegated.size())));
            histories.putAll(authority.listingHistory(files, actor));
        }
        return rows.stream().map(row -> {
            var share = row.share();
            String state = classify(share, row.file(), observed, false, () -> actor.equals(row.file().info().owner())
                    || ShareAuthority.covered(histories.getOrDefault(share.file(), List.of()), share.download(),
                                             share.created(), observed));
            return new Listed(row, state);
        }).toList();
    }

    /** 在文件与分享均已加锁时回读创建者详情，检查并记录创建者失权引发的终止。 */
    @Override
    public View detail(RequestContext call, UUID id) {
        Locked locked = owned(call, id);
        var status = reconcile(call, locked, time.now(), false);
        return view(locked.share(), locked.file(), status, reason(locked.share(), status));
    }

    /** 撤销本人创建的整条分享，清除全部已签发凭证。已终止时直接返回，不覆盖原有终止原因。 */
    @Override
    public void revoke(RequestContext call, UUID id) {
        var locked = owned(call, id);
        var now = time.now();
        if ("REVOKED".equals(reconcile(call, locked, now, false))) return;
        shares.revoke(id, now);
        shares.invalidateTickets(id, null);
        audit(call, locked.share(), "SHARE_REVOKED", "SUCCESS", null, "SHARE_REVOKED", now);
    }

    /** 按分享编号和受邀账号撤回单份邀请。不存在时返回 404，已经撤回时保留首次撤回时间。 */
    @Override
    public void revokeInvitation(RequestContext call, UUID id, UUID recipient) {
        var locked = owned(call, id);
        var now = time.now();
        var invitation = shares.invitation(id, recipient).orElseThrow(() -> error(404, "NOT_FOUND"));
        if (invitation.revokedAt() != null) return;
        shares.revokeInvitation(id, recipient, now);
        shares.invalidateTickets(id, recipient);
        audit(call, locked.share(), "SHARE_INVITATION_REVOKED", "SUCCESS", recipient, "SHARE_INVITATION_REVOKED", now);
    }

    /** 根据链接检查当前账号能否领取。只返回领取条件，不签发凭证，也不消耗领取额度。 */
    @Override
    public Entry inspect(RequestContext call, String link) {
        var locked = linked(call,link);
        checkRecipient(call, locked, "SHARE_INSPECT", time.now(), true);
        var share = locked.share();
        // 给收件人展示还能领取到何时。审批留档和发件人的原约定期限不随保留期变化而改写。
        var deadline = locked.file().retentionUntil();
        var claimUntil = deadline != null && deadline.isBefore(share.expiry()) ? deadline : share.expiry();
        return new Entry("ACTIVE", "INVITED", instant(claimUntil),
                share.max() == null ? null : share.max() - share.used(), share.passwordHash() != null);
    }

    /** 整条分享锁内完成身份与口令确认、签发及计数，失败的兑换没有计数副作用。 */
    @Override
    public Access redeem(RequestContext call, UUID loginSession, String link, String password) {
        var locked = linked(call,link);
        var share = locked.share();
        var now = time.now();
        checkRecipient(call, locked, "SHARE_REDEEM", now, true);
        if (share.passwordHash() != null && !credentials.passwordMatches(password, share.passwordHash())) {
            throw deny(call, share, "SHARE_REDEEM", 403, "SHARE_PASSWORD_INVALID", null, now);
        }
        // 口令校验耗时，期间分享或创建者授权可能过期。重新取当前时间并复核，再签发凭证。
        var checkedAt = time.now();
        checkRecipient(call, locked, "SHARE_REDEEM", checkedAt, true);
        var ticket = credentials.mint();
        var expiry = checkedAt.plus(TICKET_TTL);
        // 即便刚刚领取，凭证也不能延长分享本身的截止时间。
        if (expiry.isAfter(share.expiry())) expiry = share.expiry();
        var deadline = locked.file().retentionUntil();
        if (deadline != null && expiry.isAfter(deadline)) expiry = deadline;
        shares.issueTicket(share.id(), call.actorId(), loginSession, credentials.digest(ticket), checkedAt, expiry);
        audit(call, share, "SHARE_REDEEM", "SUCCESS", call.actorId(), null, checkedAt);
        return new Access(ticket, Math.max(1, Duration.between(checkedAt, expiry).toSeconds()),
                instant(expiry), share.max() == null ? null : share.max() - share.used() - 1,
                locked.file().info().name(), share.permission(), share.watermark());
    }

    /**
     * 每次预览或下载都要核对当前受邀资格、分享状态和凭证所属登录会话。
     * 凭证无效返回 401，申请下载但分享仅允许预览时返回 403。通过后才读取文件并按实际结果写审计。
     */
    @Override
    public FilePayload content(RequestContext call, UUID loginSession, String link, String ticket,
                               boolean download, int page) {
        var action = download ? "SHARE_DOWNLOAD" : "SHARE_PREVIEW";
        var locked = linked(call,link);
        var share = locked.share();
        var now = time.now();
        checkRecipient(call, locked, action, now, false);
        // 分享链接只定位分享。临时凭证还须匹配当前账号及登录会话，换会话后必须重新领取。
        boolean ticketValid = credentials.isToken(ticket)
                && shares.validTicket(share.id(), call.actorId(), loginSession, credentials.digest(ticket), now);
        if (!ticketValid) throw deny(call, share, action, 401, "INVALID_SHARE_TICKET", null, now);
        if (download && !share.download()) throw deny(call, share, action, 403, "DOWNLOAD_NOT_GRANTED", null, now);
        var version = locked.file().info().versionId();
        FilePayload payload;
        try {
            String watermark = share.watermark() ? "Miyu  |  " + call.actorId() : null;
            payload = readSharedContent(locked.file().info(), download, page, watermark);
        } catch (PrivateFileStorage.ReadFailure failure) {
            // 邀请和领取凭证均已通过；磁盘交付失败不会伪装成拒绝访问，也不改变已授予的分享权限。
            authority.auditDelivery(call, share, version, null, action, "FAILURE", failure.code(), now);
            throw failure;
        } catch (FileWorkflowException invalid) {
            // 页码超界或不支持预览都没有返回页面。不能再次走 deny 追加第二条审计。
            authority.auditDelivery(call, share, version, null, action, "DENIED", invalid.code(), now);
            throw error(invalid.status(), invalid.code());
        } catch (java.io.UncheckedIOException renderFailure) {
            authority.auditDelivery(call, share, version, null, action, "FAILURE", "PREVIEW_UNAVAILABLE", now);
            throw error(503, "PREVIEW_UNAVAILABLE");
        }
        authority.auditDelivery(call, share, version, payload.previewPage(), action, "SUCCESS", null, now);
        return payload;
    }

    /**
     * 只允许 content 在文件锁内通过收件人、票据、期限和动作检查后调用。
     * 复用私有正文的解密与完整性检查。预览只交付重新生成的 PNG。
     */
    private FilePayload readSharedContent(FileInfo file, boolean download, int page, String watermark) {
        ContentVersion version = files.contentVersion(file.id(), file.versionId());
        if (!download && !UploadPolicy.canPreview(version.mediaType())) throw new FileWorkflowException(415, "PREVIEW_UNSUPPORTED");
        byte[] bytes = integrity.read(file.id(), file.versionId(), version);
        if (download) return new FilePayload(file.name(), version.mediaType(), bytes, null, null);
        SharedPreview.Page preview = SharedPreview.render(bytes, version.mediaType(), page, watermark);
        return new FilePayload("preview-" + page + ".png", "image/png", preview.png(), page, preview.total());
    }

    /**
     * 核验调用人仍是受邀账号，并按整体状态和个人撤回记录判断。
     * newTicket 为真表示准备领取，需要剩余额度。已签发凭证读取文件不重复扣减领取次数。
     */
    private void checkRecipient(RequestContext call, Locked locked, String action, LocalDateTime now, boolean newTicket) {
        var share = locked.share();
        var invitation = shares.invitation(share.id(), call.actorId()).orElse(null);
        if (invitation == null || !authority.canWorkWithFiles(call.actorId())) {
            throw deny(call, share, action, 403, "SHARE_AUDIENCE_DENIED", null, now);
        }
        String status = reconcile(call, locked, now, !newTicket);
        // 整体终止优先于单个邀请；仅耗尽额度时仍能说明该收件人的邀请已被撤销。
        if (!"ACTIVE".equals(status) && !"EXHAUSTED".equals(status)) {
            throw deny(call, share, action, 410, "SHARE_UNAVAILABLE", status, now);
        }
        if (invitation.revokedAt() != null) {
            throw deny(call, share, action, 403, "SHARE_INVITATION_REVOKED", null, now);
        }
        if ("EXHAUSTED".equals(status)) throw deny(call, share, action, 410, "SHARE_UNAVAILABLE", status, now);
    }

    /** 在持锁状态下计算最新分享状态。若首次发现创建者失权，保存终止记录并清理全部凭证。 */
    private String reconcile(RequestContext call, Locked locked, LocalDateTime now, boolean existingTicket) {
        var share = locked.share();
        var status = status(share, locked.file(), now, existingTicket);
        if ("REVOKED".equals(status) && share.revokedReason() == null) {
            authority.terminate(call, share.file(), share.id(), share.creator(), null, share.download(), now);
        }
        return status;
    }

    /**
     * 按撤销、到期、创建者授权连续性、文件状态和领取额度的顺序推导状态，只读不更新。
     * 最后一次领取会用完额度，已领到的凭证仍须能在有效期内使用，因此只对新领取检查额度。
     */
    private String status(Share share, ShareTarget target, LocalDateTime now, boolean existingTicket) {
        return classify(share, target, now, existingTicket, () -> authority.continuous(share.file(),
                target.info().owner(), share.creator(), share.download(), share.created(), now));
    }

    /** 列表与实时交付使用相同优先级。只有创建者资格的取数方式不同，已撤销或到期时不触发回查。 */
    private static String classify(Share share, ShareTarget target, LocalDateTime now, boolean existingTicket,
                                   BooleanSupplier continuous) {
        if (share.revokedReason() != null) return "REVOKED";
        if (!now.isBefore(share.expiry())) return "EXPIRED";
        if (!continuous.getAsBoolean()) return "REVOKED";
        // 口令核对可能跨过保留期限。每次判定都重新比较业务时间，不缓存上次的通过结果。
        if (!target.allowed(now)) return "UNAVAILABLE";
        if (!existingTicket && share.exhausted()) return "EXHAUSTED";
        return "ACTIVE";
    }

    /**
     * 角色配置事务删除文件能力后执行。按账号加锁可串行化同一创建者多个角色的并发撤权，
     * 同时与创建分享互斥。只终止已失去最后一份文件能力的创建者所发出的有效分享。
     */
    @Override
    public RoleClosure terminateAfterRoleChange(RequestContext call, String roleId) {
        var ended = new HashSet<UUID>();
        var closed = new HashSet<UUID>();
        var members = shares.lockMembers(roleId);
        var at = time.now();
        for (String account : members) {
            UUID creator = UUID.fromString(account);
            if (authority.canWorkWithFiles(creator)) continue;
            // 岗位权限失效时关闭待审批分享。重新获得岗位不应使中途断权的旧单再次可批。
            for (var file : reviews.pendingShares(creator)) {
                findFile(file,true);
                closed.addAll(reviews.closePending(call,file,creator,"CREATOR_PERMISSION_LOST",at));
            }
            var active = shares.activeByCreator(account, at);
            for (Locator locator : active) {
                // 与手动撤销及凭证兑换统一先锁文件再锁分享。重新取得的记录可能已被其他事务终止。
                var share = locked(locator).share();
                if (share.revokedReason() == null) {
                    authority.terminate(call, share.file(), share.id(), creator, null, share.download(), at);
                    ended.add(share.id());
                }
            }
        }
        return new RoleClosure(ended, closed);
    }

    /** 创建者查看或管理本人分享前必须仍具有文件功能，失去该功能时返回 403。 */
    private void requireFilePermission(RequestContext call) {
        if (!authority.canWorkWithFiles(call.actorId())) throw error(403, "FORBIDDEN");
    }

    /** 按业务编号和当前创建者共同定位分享。查无记录或属于其他人时均返回 404。 */
    private Locked owned(RequestContext call, UUID id) {
        users.lockForAuthorization(call.actorId());
        requireFilePermission(call);
        var locator = shares.findOwned(id, call.actorId()).orElseThrow(() -> error(404, "NOT_FOUND"));
        return locked(locator);
    }

    /**
     * 站内邀请使用单独的编号命名空间，先按当前账号查收件关系。编号本身永远不能当成领取凭证。
     * 两个入口都要继续持锁执行 checkRecipient 和会话核验，撤销后不能绕到另一条路径访问。
     */
    private Locked linked(RequestContext call, String link) {
        // 领取和读正文都与收件人的撤岗串行，按账号、文件、分享顺序取锁。
        users.lockForAuthorization(call.actorId());
        if (link != null && link.startsWith("inbox.")) {
            UUID reference;
            try { reference = UUID.fromString(link.substring(6)); }
            catch (IllegalArgumentException invalid) { throw error(404,"NOT_FOUND"); }
            if (!link.equals("inbox." + reference)) throw error(404,"NOT_FOUND");
            return locked(shares.findInvitation(reference,call.actorId()).orElseThrow(() -> error(404,"NOT_FOUND")));
        }
        if (!credentials.isToken(link)) throw error(404, "NOT_FOUND");
        var locator = shares.findByLink(credentials.digest(link)).orElseThrow(() -> error(404, "NOT_FOUND"));
        return locked(locator);
    }

    /** 遵循文件、分享的统一加锁顺序。行锁持续到外层业务事务结束。 */
    private Locked locked(Locator locator) {
        ShareTarget file = findFile(locator.file(), true);
        Share share = shares.lockShare(locator.id());
        return new Locked(share, file);
    }

    /** 根据文件编号读取分享目标。管理和领取流程可要求锁定文件，未找到时返回 404。 */
    private ShareTarget findFile(UUID id, boolean lock) {
        return shares.findFile(id, lock).orElseThrow(() -> error(404, "NOT_FOUND"));
    }

    /** 将受邀记录和 UTC 时间转换为创建者使用的详情。口令只返回是否启用，不暴露校验值。 */
    private View view(Share share, ShareTarget target, String status, String reason) {
        var info = target.info();
        boolean visible = share.creator().equals(info.owner())
                || shares.visibleFiles(share.creator(),List.of(info.id()),time.now()).contains(info.id());
        return view(share, visible ? info.name() : "文件已不可见", status, reason, share.passwordHash() != null,
                shares.invitations(share.id()));
    }

    private View view(Share share, String name, String status, String reason, boolean passwordRequired,
                      List<ShareRepository.Invite> invitations) {
        var invitees = invitations.stream()
                .map(row -> new Invitation(row.invitee(), instant(row.revokedAt()))).toList();
        return new View(share.id(), share.file(), name, instant(share.created()), instant(share.expiry()),
                status, "INVITED", share.permission(), share.watermark(), passwordRequired,
                share.used(), share.max(), reason, invitees);
    }

    /** 先记录具体拒绝原因，再构造交给上层抛出的业务异常。创建者失权单独标明，供页面解释分享为何终止。 */
    private FileWorkflowException deny(RequestContext call, Share share, String action, int status, String code,
                                       String state, LocalDateTime now) {
        String why = "REVOKED".equals(state) && !"MANUAL".equals(share.revokedReason()) ? reason(share, state)
                : state == null ? code : "SHARE_" + state;
        audit(call, share, action, "DENIED", call.actorId(), why, now);
        if ("REVOKED".equals(state) && !"MANUAL".equals(share.revokedReason())) return new FileWorkflowException(status, code, Map.of("status", state, "reasonCode", why));
        return state == null ? error(status, code) : new FileWorkflowException(status, code, Map.of("status", state));
    }

    /** 用分享、文件和受影响账号的业务编号关联事件，同时记录允许的动作和截止时间。 */
    private void audit(RequestContext call, Share share, String action, String outcome, UUID subject, String reason, LocalDateTime now) {
        authority.audit(call, action, outcome, share.file(), share.id(), subject, null, reason, share.download(), share.expiry(), now);
    }

    /** 只有 REVOKED 状态才展示终止原因。未落库的动态终止来自创建者失权。 */
    private static String reason(Share share, String state) {
        if (!"REVOKED".equals(state)) return null;
        return share.revokedReason() == null ? "CREATOR_PERMISSION_LOST" : share.revokedReason();
    }

    private static Instant instant(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC); }

    /** 构造仅含 HTTP 状态与业务码的错误，避免将链接信息带入响应详情。 */
    private static FileWorkflowException error(int status, String code) { return new FileWorkflowException(status, code); }
}
