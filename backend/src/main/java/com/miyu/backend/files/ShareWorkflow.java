package com.miyu.backend.files;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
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
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理指定企业账号的邀请、兑换和内容访问。变更统一先锁文件再锁分享；
 * 业务拒绝保留审计及已经确认的永久终止状态，意外错误回滚整个事务。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class ShareWorkflow {
    public static final int MAX_DAYS = 7;
    private static final Duration TICKET_TTL = Duration.ofMinutes(5);
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final List<String> STATUSES = List.of("ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED", "UNAVAILABLE");

    private final JdbcClient db;
    private final ShareAuthority authority;
    private final FileWorkflow files;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Pbkdf2PasswordEncoder passwords = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final BCryptPasswordEncoder previousPasswords = new BCryptPasswordEncoder();

    ShareWorkflow(JdbcClient db, ShareAuthority authority, FileWorkflow files, ObjectProvider<Clock> clocks) {
        this.db = db;
        this.authority = authority;
        this.files = files;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    public record Input(UUID fileId, String audience, List<UUID> inviteeIds, String permission, Instant expiresAt,
                        Integer maxAccessCount, Boolean watermark, String password) {}
    public record Invitation(UUID inviteeId, Instant revokedAt) {}
    public record View(UUID id, UUID fileId, String fileName, Instant createdAt, Instant expiresAt,
                       String status, String audience, String permission, boolean watermark, boolean passwordRequired,
                       long usedAccessCount, Integer maxAccessCount, String revocationReason, List<Invitation> invitations) {}
    public record Created(View share, String linkToken) {}
    public record Entry(String status, String audience, boolean passwordRequired) {}
    public record Access(String accessTicket, long expiresIn, String fileName, String permission, boolean watermark) {}
    public record Page(List<View> items, int page, int size, long total) {}
    private record Locator(UUID id, UUID file) {}
    private record Target(FileWorkflow.FileInfo info, String state, String mediaType) {
        boolean allowed() { return "ACTIVE".equals(state) && info.versionId() != null && !"RESTRICTED".equals(info.securityLevel()); }
    }
    private record Share(UUID id, UUID file, UUID creator, String permission, String passwordHash, boolean watermark,
                         LocalDateTime created, LocalDateTime expiry, Integer max, long used, String revokedReason) {
        boolean download() { return "DOWNLOAD".equals(permission); }
        boolean exhausted() { return max != null && used >= max; }
    }
    private record Locked(Share share, Target file) {}
    private record Invite(LocalDateTime revokedAt) {}

    public Created create(FileWorkflow.Call call, Input input) {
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
        db.sql("SELECT id FROM accounts WHERE id = ? FOR SHARE").param(call.actorId().toString()).query(String.class).single();
        var target = lockFile(input.fileId());
        var now = now();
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
        var hash = input.password() == null ? null : passwords.encode(input.password());
        var share = new Share(id, input.fileId(), call.actorId(), input.permission(), hash,
                input.watermark() == null || input.watermark(), now, expiry, input.maxAccessCount(), 0, null);
        db.sql("""
                INSERT INTO file_shares (id, file_id, creator_id, link_hash, permission, password_hash,
                    watermark, created_at, expires_at, max_access_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(id.toString(), input.fileId().toString(), call.actorId().toString(), digest(token),
                        share.permission(), hash, share.watermark(), now, expiry, share.max()).update();
        for (var invitee : input.inviteeIds()) {
            db.sql("INSERT INTO file_share_invitations (share_id, invitee_id) VALUES (?, ?)")
                    .params(id.toString(), invitee.toString()).update();
            audit(call, share, "SHARE_CREATED", "SUCCESS", invitee, null, now);
        }
        return new Created(view(share, target, "ACTIVE", null), token);
    }

    public Page list(FileWorkflow.Call call, String status, int page, int size) {
        if (page < 1 || size < 1 || size > 100 || (status != null && !STATUSES.contains(status))) throw error(400, "INVALID_INPUT");
        requireFilePermission(call);
        var observed = now();
        var mine = db.sql("SELECT * FROM file_shares WHERE creator_id = ? ORDER BY created_at DESC, id")
                .param(call.actorId().toString()).query(ShareWorkflow::row).list();
        // 列表按观察时点计算状态。详情和所有写操作在文件锁内保存创建者失权终止。
        record Listing(Share share, Target file, String status) {}
        var entries = mine.stream().map(share -> {
            var file = findFile(share.file(), false);
            return new Listing(share, file, status(share, file, observed, false));
        }).filter(entry -> status == null || status.equals(entry.status())).toList();
        var items = entries.stream().skip((long) (page - 1) * size).limit(size).map(entry ->
                view(entry.share(), entry.file(), entry.status(), reason(entry.share(), entry.status()))).toList();
        return new Page(items, page, size, entries.size());
    }

    public View detail(FileWorkflow.Call call, UUID id) {
        Locked locked = owned(call, id);
        var status = reconcile(call, locked, now(), false);
        return view(locked.share(), locked.file(), status, reason(locked.share(), status));
    }

    public void revoke(FileWorkflow.Call call, UUID id) {
        var locked = owned(call, id);
        var now = now();
        if ("REVOKED".equals(reconcile(call, locked, now, false))) return;
        db.sql("UPDATE file_shares SET revoked_at = ?, revocation_reason = 'MANUAL' WHERE id = ?")
                .params(now, id.toString()).update();
        invalidateTickets(id, null);
        audit(call, locked.share(), "SHARE_REVOKED", "SUCCESS", null, "SHARE_REVOKED", now);
    }

    public void revokeInvitation(FileWorkflow.Call call, UUID id, UUID recipient) {
        var locked = owned(call, id);
        var now = now();
        var invitation = invitation(id, recipient);
        if (invitation == null) throw error(404, "NOT_FOUND");
        if (invitation.revokedAt() != null) return;
        db.sql("UPDATE file_share_invitations SET revoked_at = ? WHERE share_id = ? AND invitee_id = ?")
                .params(now, id.toString(), recipient.toString()).update();
        invalidateTickets(id, recipient);
        audit(call, locked.share(), "SHARE_INVITATION_REVOKED", "SUCCESS", recipient, "SHARE_INVITATION_REVOKED", now);
    }

    public Entry inspect(FileWorkflow.Call call, String link) {
        var locked = linked(link);
        checkRecipient(call, locked, "SHARE_INSPECT", now(), true);
        return new Entry("ACTIVE", "INVITED", locked.share().passwordHash() != null);
    }

    /** 整条分享锁内完成身份与口令确认、签发及计数，失败的兑换没有计数副作用。 */
    public Access redeem(FileWorkflow.Call call, UUID loginSession, String link, String password) {
        var locked = linked(link);
        var share = locked.share();
        var now = now();
        checkRecipient(call, locked, "SHARE_REDEEM", now, true);
        if (share.passwordHash() != null && !passwordMatches(password, share.passwordHash())) {
            throw deny(call, share, "SHARE_REDEEM", 403, "SHARE_PASSWORD_INVALID", null, now);
        }
        var checkedAt = now();
        checkRecipient(call, locked, "SHARE_REDEEM", checkedAt, true);
        var ticket = mint();
        var expiry = checkedAt.plus(TICKET_TTL);
        if (expiry.isAfter(share.expiry())) expiry = share.expiry();
        db.sql("DELETE FROM file_share_sessions WHERE share_id = ? AND expires_at <= ?")
                .params(share.id().toString(), checkedAt).update();
        db.sql("""
                INSERT INTO file_share_sessions (ticket_hash, share_id, invitee_id, account_session_id, expires_at)
                    VALUES (?, ?, ?, ?, ?)
                """).params(digest(ticket), share.id().toString(), call.actorId().toString(), loginSession.toString(), expiry).update();
        db.sql("UPDATE file_shares SET used_access_count = used_access_count + 1 WHERE id = ?")
                .param(share.id().toString()).update();
        audit(call, share, "SHARE_REDEEM", "SUCCESS", call.actorId(), null, checkedAt);
        return new Access(ticket, Math.max(1, Duration.between(checkedAt, expiry).toSeconds()),
                locked.file().info().name(), share.permission(), share.watermark());
    }

    public FileWorkflow.FilePayload content(FileWorkflow.Call call, UUID loginSession, String link, String ticket,
                                           boolean download, int page) {
        var action = download ? "SHARE_DOWNLOAD" : "SHARE_PREVIEW";
        var locked = linked(link);
        var share = locked.share();
        var now = now();
        checkRecipient(call, locked, action, now, false);
        boolean ticketValid = isToken(ticket) && db.sql("""
                SELECT EXISTS(SELECT 1 FROM file_share_sessions
                    WHERE ticket_hash = ? AND share_id = ? AND invitee_id = ? AND account_session_id = ? AND expires_at > ?)
                """).params(digest(ticket), share.id().toString(), call.actorId().toString(), loginSession.toString(), now)
                .query(Boolean.class).single();
        if (!ticketValid) throw deny(call, share, action, 401, "INVALID_SHARE_TICKET", null, now);
        if (download && !share.download()) throw deny(call, share, action, 403, "DOWNLOAD_NOT_GRANTED", null, now);
        FileWorkflow.FilePayload payload;
        try {
            String watermark = share.watermark() ? "Miyu  |  " + call.actorId() : null;
            payload = files.readSharedContent(locked.file().info(), download, page, watermark);
        } catch (PrivateFileStorage.ReadFailure failure) {
            // 邀请和领取凭证均已通过；磁盘交付失败不会伪装成拒绝访问，也不改变已授予的分享权限。
            audit(call, share, action, "FAILURE", call.actorId(), failure.code(), now);
            throw failure;
        } catch (FileWorkflowException error) {
            throw deny(call, share, action, error.status(), error.code(), null, now);
        }
        audit(call, share, action, "SUCCESS", call.actorId(), null, now);
        return payload;
    }

    private void checkRecipient(FileWorkflow.Call call, Locked locked, String action, LocalDateTime now, boolean newTicket) {
        var share = locked.share();
        var invitation = invitation(share.id(), call.actorId());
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

    private String reconcile(FileWorkflow.Call call, Locked locked, LocalDateTime now, boolean existingTicket) {
        var share = locked.share();
        var status = status(share, locked.file(), now, existingTicket);
        if ("REVOKED".equals(status) && share.revokedReason() == null) {
            authority.terminate(call, share.file(), share.id(), share.creator(), null, share.download(), now);
            invalidateTickets(share.id(), null);
        }
        return status;
    }

    private String status(Share share, Target target, LocalDateTime now, boolean existingTicket) {
        if (share.revokedReason() != null) return "REVOKED";
        if (!now.isBefore(share.expiry())) return "EXPIRED";
        if (!authority.continuous(share.file(), target.info().owner(), share.creator(), share.download(), share.created(), now)) {
            return "REVOKED";
        }
        if (!target.allowed()) return "UNAVAILABLE";
        if (!existingTicket && share.exhausted()) return "EXHAUSTED";
        return "ACTIVE";
    }

    /**
     * 角色配置事务删除文件能力后执行。按账号加锁可串行化同一创建者多个角色的并发撤权，
     * 同时与创建分享互斥。只终止已失去最后一份文件能力的创建者所发出的有效分享。
     */
    public void terminateAfterRoleChange(FileWorkflow.Call call, String roleId) {
        var members = db.sql("""
                SELECT a.id FROM accounts a JOIN account_roles r ON r.account_id = a.id
                WHERE r.role_id = ? ORDER BY a.id FOR UPDATE OF a
                """).param(roleId).query(String.class).list();
        var at = now();
        for (String account : members) {
            UUID creator = UUID.fromString(account);
            if (authority.canWorkWithFiles(creator)) continue;
            var active = db.sql("""
                    SELECT id, file_id FROM file_shares
                    WHERE creator_id = ? AND revoked_at IS NULL AND expires_at > ? ORDER BY file_id, id
                    """).params(account, at).query(ShareWorkflow::locator).list();
            for (Locator locator : active) {
                // 与手动撤销及凭证兑换统一先锁文件再锁分享。重新取得的记录可能已被其他事务终止。
                var share = locked(locator).share();
                if (share.revokedReason() == null) {
                    authority.terminate(call, share.file(), share.id(), creator, null, share.download(), at);
                    invalidateTickets(share.id(), null);
                }
            }
        }
    }

    private void requireFilePermission(FileWorkflow.Call call) {
        if (!authority.canWorkWithFiles(call.actorId())) throw error(403, "FORBIDDEN");
    }

    private void invalidateTickets(UUID id, UUID recipient) {
        if (recipient == null) db.sql("DELETE FROM file_share_sessions WHERE share_id = ?").param(id.toString()).update();
        else db.sql("DELETE FROM file_share_sessions WHERE share_id = ? AND invitee_id = ?")
                .params(id.toString(), recipient.toString()).update();
    }

    private Locked owned(FileWorkflow.Call call, UUID id) {
        requireFilePermission(call);
        var locator = db.sql("SELECT id, file_id FROM file_shares WHERE id = ? AND creator_id = ?")
                .params(id.toString(), call.actorId().toString()).query(ShareWorkflow::locator).optional()
                .orElseThrow(() -> error(404, "NOT_FOUND"));
        return locked(locator);
    }

    private Locked linked(String link) {
        if (!isToken(link)) throw error(404, "NOT_FOUND");
        var locator = db.sql("SELECT id, file_id FROM file_shares WHERE link_hash = ?")
                .param(digest(link)).query(ShareWorkflow::locator).optional().orElseThrow(() -> error(404, "NOT_FOUND"));
        return locked(locator);
    }

    private Locked locked(Locator locator) {
        Target file = lockFile(locator.file());
        Share share = db.sql("SELECT * FROM file_shares WHERE id = ? FOR UPDATE").param(locator.id().toString())
                .query(ShareWorkflow::row).single();
        return new Locked(share, file);
    }

    private Target lockFile(UUID id) { return findFile(id, true); }

    private Target findFile(UUID id, boolean lock) {
        return db.sql("""
                SELECT f.*, v.media_type FROM file_entries f LEFT JOIN file_versions v ON v.id = f.current_version_id
                WHERE f.id = ? AND f.kind = 'FILE'
                """ + (lock ? " FOR UPDATE OF f" : "")).param(id.toString()).query((row, index) ->
                        new Target(new FileWorkflow.FileInfo(id, uuid(row, "current_version_id"), row.getString("name"),
                                uuid(row, "owner_id"), row.getString("security_level")),
                                row.getString("state"), row.getString("media_type")))
                .optional().orElseThrow(() -> error(404, "NOT_FOUND"));
    }

    private Invite invitation(UUID id, UUID recipient) {
        return db.sql("SELECT revoked_at FROM file_share_invitations WHERE share_id = ? AND invitee_id = ?")
                .params(id.toString(), recipient.toString()).query((row, index) -> new Invite(time(row, "revoked_at")))
                .optional().orElse(null);
    }

    private View view(Share share, Target target, String status, String reason) {
        var invitees = db.sql("SELECT invitee_id, revoked_at FROM file_share_invitations WHERE share_id = ? ORDER BY invitee_id")
                .param(share.id().toString()).query((row, index) -> new Invitation(uuid(row, "invitee_id"),
                        instant(time(row, "revoked_at")))).list();
        return new View(share.id(), share.file(), target.info().name(), instant(share.created()), instant(share.expiry()),
                status, "INVITED", share.permission(), share.watermark(), share.passwordHash() != null,
                share.used(), share.max(), reason, invitees);
    }

    private FileWorkflowException deny(FileWorkflow.Call call, Share share, String action, int status, String code,
                                       String state, LocalDateTime now) {
        String why = "REVOKED".equals(state) && !"MANUAL".equals(share.revokedReason()) ? "CREATOR_PERMISSION_LOST"
                : state == null ? code : "SHARE_" + state;
        audit(call, share, action, "DENIED", call.actorId(), why, now);
        if ("CREATOR_PERMISSION_LOST".equals(why)) return new FileWorkflowException(status, code, Map.of("status", state, "reasonCode", why));
        return state == null ? error(status, code) : new FileWorkflowException(status, code, Map.of("status", state));
    }

    private void audit(FileWorkflow.Call call, Share share, String action, String outcome, UUID subject, String reason, LocalDateTime now) {
        authority.audit(call, action, outcome, share.file(), share.id(), subject, null, reason, share.download(), share.expiry(), now);
    }

    private static String reason(Share share, String state) {
        if (!"REVOKED".equals(state)) return null;
        return share.revokedReason() == null ? "CREATOR_PERMISSION_LOST" : share.revokedReason();
    }
    private static Locator locator(ResultSet row, int index) throws SQLException {
        return new Locator(uuid(row, "id"), uuid(row, "file_id"));
    }
    private static Share row(ResultSet row, int index) throws SQLException {
        return new Share(uuid(row, "id"), uuid(row, "file_id"), uuid(row, "creator_id"), row.getString("permission"),
                row.getString("password_hash"), row.getBoolean("watermark"), time(row, "created_at"),
                time(row, "expires_at"), row.getObject("max_access_count", Integer.class), row.getLong("used_access_count"),
                row.getString("revocation_reason"));
    }
    private static boolean validPassword(String password) {
        if (password == null || password.length() > 128) return false;
        int length = password.codePointCount(0, password.length());
        return length >= 6 && length <= 64 && password.codePoints().noneMatch(Character::isISOControl);
    }
    private boolean passwordMatches(String password, String hash) {
        if (!validPassword(password)) return false;
        // 早先本机生成的 BCrypt 分享继续可用，新记录采用支持多字节口令的 PBKDF2。
        if (hash.startsWith("$2")) {
            return password.getBytes(StandardCharsets.UTF_8).length <= 72 && previousPasswords.matches(password, hash);
        }
        return passwords.matches(password, hash);
    }
    private String mint() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
    private static boolean isToken(String value) { return value != null && TOKEN.matcher(value).matches(); }
    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)); }
        catch (NoSuchAlgorithmException cause) { throw new IllegalStateException("缺少 SHA-256", cause); }
    }
    private static UUID uuid(ResultSet row, String field) throws SQLException {
        String value = row.getString(field);
        return value == null ? null : UUID.fromString(value);
    }
    private static LocalDateTime time(ResultSet row, String field) throws SQLException {
        return row.getObject(field, LocalDateTime.class);
    }
    private static Instant instant(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC); }
    private static FileWorkflowException error(int status, String code) { return new FileWorkflowException(status, code); }
}
