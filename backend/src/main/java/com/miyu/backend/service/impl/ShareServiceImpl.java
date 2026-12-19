package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.repository.ShareRepository.Locator;
import com.miyu.backend.repository.ShareRepository.Listing;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import com.miyu.backend.security.ShareAuthority;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.service.ShareService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.SharedPreview;
import com.miyu.backend.storage.UploadPolicy;
import com.miyu.backend.utils.BusinessTime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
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
    // 链接参数和凭证都来自 32 字节随机值，去掉填充后长度固定。
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED", "UNAVAILABLE");

    private final ShareRepository shares;
    private final ShareAuthority authority;
    private final FileRepository files;
    private final IntegrityService integrity;
    private final BusinessTime time;
    private final SecureRandom random = new SecureRandom();
    private final Pbkdf2PasswordEncoder passwords = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final BCryptPasswordEncoder previousPasswords = new BCryptPasswordEncoder();

    ShareServiceImpl(ShareRepository shares, ShareAuthority authority, FileRepository files,
                     IntegrityService integrity, BusinessTime time) {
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
        if (input.fileId() == null || input.audience() == null || input.expiresAt() == null
                || input.inviteeIds() == null || input.inviteeIds().isEmpty()
                || input.inviteeIds().stream().anyMatch(Objects::isNull)
                || input.inviteeIds().size() != new HashSet<>(input.inviteeIds()).size()
                || (!"PREVIEW".equals(input.permission()) && !"DOWNLOAD".equals(input.permission()))
                || (input.maxAccessCount() != null && (input.maxAccessCount() < 1 || input.maxAccessCount() > 10000))) {
            throw error(400, "INVALID_INPUT");
        }
        boolean download = "DOWNLOAD".equals(input.permission());
        if (!"INVITED".equals(input.audience())) throw error(422, "POLICY_BLOCKED");
        if (input.password() != null && !validPassword(input.password())) throw error(400, "INVALID_INPUT");
        // 与角色撤权使用同一账号锁，防止撤权已扫描完旧分享后又提交一个先前获准的新分享。
        shares.lockCreator(call.actorId());
        var target = findFile(input.fileId(), true);
        var now = time.now();
        if (!authority.continuous(input.fileId(), target.info().owner(), call.actorId(), download, now, now)) {
            authority.audit(call, "SHARE_CREATED", "DENIED", input.fileId(), null, call.actorId(),
                    null, "NO_GRANT", download, null, now);
            throw error(403, "FORBIDDEN");
        }
        if (!target.allowed() || input.inviteeIds().stream().anyMatch(id -> id.equals(call.actorId()) || !authority.canWorkWithFiles(id))) {
            throw error(422, "POLICY_BLOCKED");
        }
        if (!download && !UploadPolicy.canPreview(target.mediaType())) throw error(415, "PREVIEW_UNSUPPORTED");
        var expiry = LocalDateTime.ofInstant(input.expiresAt().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!expiry.isAfter(now) || expiry.isAfter(now.plusDays(MAX_DAYS))) throw error(422, "SHARE_EXPIRY_INVALID");
        var id = UUID.randomUUID();
        var token = mint();
        // 分享记录只存链接摘要和可选的口令校验值。逐个写入邀请，才能独立撤回某位收件人。
        var hash = input.password() == null ? null : passwords.encode(input.password());
        var share = new Share(id, input.fileId(), call.actorId(), input.permission(), hash,
                input.watermark() == null || input.watermark(), now, expiry, input.maxAccessCount(), 0, null);
        shares.insert(share, digest(token));
        for (var invitee : input.inviteeIds()) {
            shares.invite(id, invitee);
            audit(call, share, "SHARE_CREATED", "SUCCESS", invitee, null, now);
        }
        return new Created(view(share, target, "ACTIVE", null), token);
    }

    /** 只读快照内统一文件权限、状态及邀请。指定状态时必须先筛选，历史不足一页仍返回正确总数。 */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Page list(RequestContext call, String status, int page, int size) {
        if (page < 1 || size < 1 || size > 100 || (status != null && !STATUSES.contains(status))) throw error(400, "INVALID_INPUT");
        requireFilePermission(call);
        UUID actor = call.actorId();
        var observed = time.now();
        long offset = (long) (page - 1) * size;
        var rows = shares.listByCreator(actor, status != null, offset, size);
        // 成员身份来自同一会话。仅非所有者需要证明分享创建起每个动作均连续覆盖。
        var delegated = rows.stream().filter(r -> !actor.equals(r.file().info().owner())
                && r.share().revokedReason() == null && observed.isBefore(r.share().expiry()))
                .map(r -> r.share().file()).collect(Collectors.toSet());
        var histories = authority.listingHistory(delegated, actor);
        record Entry(Listing row, String state) {}
        var matches = rows.stream().map(row -> {
            var share = row.share();
            String state = classify(share, row.file(), observed, false, () -> actor.equals(row.file().info().owner())
                    || ShareAuthority.covered(histories.getOrDefault(share.file(), List.of()), share.download(),
                                             share.created(), observed));
            return new Entry(row, state);
        }).filter(e -> status == null || status.equals(e.state())).toList();
        long total = status == null ? shares.countByCreator(actor) : matches.size();
        var selected = status == null ? matches : matches.stream().skip(offset).limit(size).toList();
        var invitations = shares.pageInvitations(selected.stream().map(e -> e.row().share().id()).toList());
        var items = selected.stream().map(entry -> {
            var row = entry.row();
            var share = row.share();
            return view(share, row.file(), entry.state(), reason(share, entry.state()), row.passwordRequired(),
                    invitations.getOrDefault(share.id(), List.of()));
        }).toList();
        return new Page(items, page, size, total);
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
        var locked = linked(link);
        checkRecipient(call, locked, "SHARE_INSPECT", time.now(), true);
        var share = locked.share();
        return new Entry("ACTIVE", "INVITED", instant(share.expiry()),
                share.max() == null ? null : share.max() - share.used(), share.passwordHash() != null);
    }

    /** 整条分享锁内完成身份与口令确认、签发及计数，失败的兑换没有计数副作用。 */
    @Override
    public Access redeem(RequestContext call, UUID loginSession, String link, String password) {
        var locked = linked(link);
        var share = locked.share();
        var now = time.now();
        checkRecipient(call, locked, "SHARE_REDEEM", now, true);
        if (share.passwordHash() != null && !passwordMatches(password, share.passwordHash())) {
            throw deny(call, share, "SHARE_REDEEM", 403, "SHARE_PASSWORD_INVALID", null, now);
        }
        // 口令校验耗时，期间分享或创建者授权可能过期。重新取当前时间并复核，再签发凭证。
        var checkedAt = time.now();
        checkRecipient(call, locked, "SHARE_REDEEM", checkedAt, true);
        var ticket = mint();
        var expiry = checkedAt.plus(TICKET_TTL);
        // 即便刚刚领取，凭证也不能延长分享本身的截止时间。
        if (expiry.isAfter(share.expiry())) expiry = share.expiry();
        shares.issueTicket(share.id(), call.actorId(), loginSession, digest(ticket), checkedAt, expiry);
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
        var locked = linked(link);
        var share = locked.share();
        var now = time.now();
        checkRecipient(call, locked, action, now, false);
        // 分享链接只定位分享。临时凭证还须匹配当前账号及登录会话，换会话后必须重新领取。
        boolean ticketValid = isToken(ticket)
                && shares.validTicket(share.id(), call.actorId(), loginSession, digest(ticket), now);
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
            shares.invalidateTickets(share.id(), null);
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
        if (!target.allowed()) return "UNAVAILABLE";
        if (!existingTicket && share.exhausted()) return "EXHAUSTED";
        return "ACTIVE";
    }

    /**
     * 角色配置事务删除文件能力后执行。按账号加锁可串行化同一创建者多个角色的并发撤权，
     * 同时与创建分享互斥。只终止已失去最后一份文件能力的创建者所发出的有效分享。
     */
    @Override
    public Set<UUID> terminateAfterRoleChange(RequestContext call, String roleId) {
        var ended = new HashSet<UUID>();
        var members = shares.lockMembers(roleId);
        var at = time.now();
        for (String account : members) {
            UUID creator = UUID.fromString(account);
            if (authority.canWorkWithFiles(creator)) continue;
            var active = shares.activeByCreator(account, at);
            for (Locator locator : active) {
                // 与手动撤销及凭证兑换统一先锁文件再锁分享。重新取得的记录可能已被其他事务终止。
                var share = locked(locator).share();
                if (share.revokedReason() == null) {
                    authority.terminate(call, share.file(), share.id(), creator, null, share.download(), at);
                    shares.invalidateTickets(share.id(), null);
                    ended.add(share.id());
                }
            }
        }
        return Set.copyOf(ended);
    }

    /** 创建者查看或管理本人分享前必须仍具有文件功能，失去该功能时返回 403。 */
    private void requireFilePermission(RequestContext call) {
        if (!authority.canWorkWithFiles(call.actorId())) throw error(403, "FORBIDDEN");
    }

    /** 按业务编号和当前创建者共同定位分享。查无记录或属于其他人时均返回 404。 */
    private Locked owned(RequestContext call, UUID id) {
        requireFilePermission(call);
        var locator = shares.findOwned(id, call.actorId()).orElseThrow(() -> error(404, "NOT_FOUND"));
        return locked(locator);
    }

    /** 先校验链接参数格式，再用摘要查找分享。格式错误或链接不存在时均返回 404。 */
    private Locked linked(String link) {
        if (!isToken(link)) throw error(404, "NOT_FOUND");
        var locator = shares.findByLink(digest(link)).orElseThrow(() -> error(404, "NOT_FOUND"));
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
        return view(share, target, status, reason, share.passwordHash() != null, shares.invitations(share.id()));
    }

    private View view(Share share, ShareTarget target, String status, String reason, boolean passwordRequired,
                      List<ShareRepository.Invite> invitations) {
        var invitees = invitations.stream()
                .map(row -> new Invitation(row.invitee(), instant(row.revokedAt()))).toList();
        return new View(share.id(), share.file(), target.info().name(), instant(share.created()), instant(share.expiry()),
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

    /** 按 Unicode 码点计算口令长度，允许 6 至 64 个字符，拒绝控制字符。 */
    private static boolean validPassword(String password) {
        if (password == null || password.length() > 128) return false;
        int length = password.codePointCount(0, password.length());
        return length >= 6 && length <= 64 && password.codePoints().noneMatch(Character::isISOControl);
    }

    /** 按历史记录所用编码方式验证分享口令，格式不合规时直接判定不匹配。 */
    private boolean passwordMatches(String password, String hash) {
        if (!validPassword(password)) return false;
        // 早先本机生成的 BCrypt 分享继续可用，新记录采用支持多字节口令的 PBKDF2。
        if (hash.startsWith("$2")) {
            return password.getBytes(StandardCharsets.UTF_8).length <= 72 && previousPasswords.matches(password, hash);
        }
        return passwords.matches(password, hash);
    }

    /** 生成链接或领取凭证所需的随机值。每次创建分享或成功领取都单独生成。 */
    private String mint() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static boolean isToken(String value) { return value != null && TOKEN.matcher(value).matches(); }

    /** 将随机值转换为供存储和查询使用的摘要，原值只在创建或领取响应中交付。 */
    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)); }
        catch (NoSuchAlgorithmException cause) { throw new IllegalStateException("缺少 SHA-256", cause); }
    }

    private static Instant instant(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC); }

    /** 构造仅含 HTTP 状态与业务码的错误，避免将链接信息带入响应详情。 */
    private static FileWorkflowException error(int status, String code) { return new FileWorkflowException(status, code); }
}
