package com.miyu.backend.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;

import com.miyu.backend.files.FileWorkflowException;
import com.miyu.backend.files.RolePermissions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账号或邮箱登录、短期 JWT 与可撤销的数据库会话。JWT 只携带账号和会话编号，
 * 每个受保护请求都复查会话和账号状态，文件服务另按当前权限表决定是否授权。
 */
@Service
@Profile("mysql & https")
class LocalSessions {

    private static final Duration ACCESS_LIFE = Duration.ofMinutes(15);
    private static final String ISSUER = "miyu-local";
    private final JdbcClient db;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash = passwords.encode(randomToken());
    private final NimbusJwtEncoder encoder;
    private final NimbusJwtDecoder decoder;

    LocalSessions(JdbcClient db, @Value("${MIYU_SESSION_SIGNING_KEY}") String encodedKey) {
        this.db = db;
        byte[] bytes = Base64.getDecoder().decode(encodedKey);
        if (bytes.length != 32) throw new IllegalArgumentException("本机会话签名需要 32 字节密钥");
        var key = new SecretKeySpec(bytes, "HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER)));
    }

    record Identity(UUID account, UUID session, boolean mustChangePassword) {}
    record SessionView(String accessToken, String tokenType, long expiresIn, boolean mustChangePassword) {}
    record Issued(SessionView body, String refreshToken, Duration cookieLifetime) {}
    record ProfileView(UUID id, String name, String email, UUID departmentId, String departmentName,
                       List<String> roleCodes, List<String> roleNames, List<String> permissions, List<String> menus, String theme) {}
    private record LoginAccount(UUID id, String passwordHash, String status, boolean mustChangePassword) {}
    private record RefreshSession(UUID id, UUID account, LocalDateTime createdAt, LocalDateTime expiresAt, boolean mustChange) {}

    /** 正确密码才暴露锁定状态。不存在的账户走相同的哈希检查，失败不返回账户详情。 */
    @Transactional(noRollbackFor = FileWorkflowException.class)
    public Issued login(String loginName, String email, String password, boolean remember, UUID trace, String ip) {
        if ((loginName == null) == (email == null) || !validPasswordInput(password)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        String identifier = (loginName == null ? email : loginName).strip();
        // 旧 email 字段继续严格要求邮箱。新字段按有无 @ 区分邮箱和用户名，避免跨列歧义。
        boolean byEmail = email != null || identifier.contains("@");
        if (byEmail ? !validEmail(identifier) : !validUsername(identifier)) throw new FileWorkflowException(400, "INVALID_INPUT");
        String column = byEmail ? "email" : "username";
        LoginAccount account = db.sql("SELECT id, password_hash, status, must_change_password FROM accounts WHERE " + column + " = ?")
                .param(identifier.toLowerCase(Locale.ROOT)).query((row, index) -> new LoginAccount(
                        UUID.fromString(row.getString("id")), row.getString("password_hash"), row.getString("status"),
                        row.getBoolean("must_change_password"))).optional().orElse(null);
        String hash = account == null || !account.passwordHash().startsWith("$2") ? dummyHash : account.passwordHash();
        boolean matches = passwords.matches(password, hash);
        if (!matches || account == null || "DISABLED".equals(account.status())) {
            loginAudit(null, trace, ip, "DENIED", "INVALID_CREDENTIALS");
            throw new FileWorkflowException(401, "INVALID_CREDENTIALS");
        }
        if ("LOCKED".equals(account.status())) {
            loginAudit(account.id(), trace, ip, "DENIED", "ACCOUNT_LOCKED");
            throw new FileWorkflowException(423, "ACCOUNT_LOCKED");
        }

        // 先独占账号行，再写引用该账号的会话行，避免两次登录均先持有外键共享锁后尝试升级。
        LoginAccount current = db.sql("""
                SELECT id, password_hash, status, must_change_password FROM accounts WHERE id = ? FOR UPDATE
                """).param(account.id().toString()).query((row, index) -> new LoginAccount(account.id(),
                row.getString("password_hash"), row.getString("status"), row.getBoolean("must_change_password")))
                .optional().orElseThrow(LocalSessions::unauthenticated);
        if (!"ACTIVE".equals(current.status()) || !current.passwordHash().equals(account.passwordHash())) {
            throw new FileWorkflowException(401, "INVALID_CREDENTIALS");
        }
        UUID session = UUID.randomUUID();
        String refresh = randomToken();
        Duration lifetime = remember ? Duration.ofDays(7) : Duration.ofHours(8);
        LocalDateTime now = now();
        db.sql("UPDATE accounts SET last_login_at = ? WHERE id = ?").params(now, account.id().toString()).update();
        db.sql("""
                INSERT INTO account_sessions (id, account_id, refresh_token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """).params(session.toString(), account.id().toString(), digest(refresh), now, now.plus(lifetime)).update();
        loginAudit(account.id(), trace, ip, "SUCCESS", null);
        return issue(account.id(), session, current.mustChangePassword(), refresh, remember ? lifetime : null);
    }

    /** 刷新以旧凭证摘要定位和锁定会话。轮换后旧 Cookie 立即失效，会话总时长保持原期限。 */
    @Transactional
    public Issued refresh(String refresh) {
        if (refresh == null || refresh.length() != 43) throw unauthenticated();
        byte[] hash = digest(refresh);
        String account = db.sql("SELECT account_id FROM account_sessions WHERE refresh_token_hash = ?")
                .param(hash).query(String.class).optional().orElseThrow(LocalSessions::unauthenticated);
        // 刷新与改密同样先锁账号，再锁会话。第二次查询才以当前摘要、期限和撤销状态为准。
        boolean mustChange = db.sql("SELECT must_change_password FROM accounts WHERE id = ? AND status = 'ACTIVE' FOR UPDATE")
                .param(account).query(Boolean.class).optional().orElseThrow(LocalSessions::unauthenticated);
        LocalDateTime now = now();
        RefreshSession session = db.sql("""
                SELECT id, account_id, created_at, expires_at FROM account_sessions
                WHERE refresh_token_hash = ? AND account_id = ? AND revoked_at IS NULL AND expires_at > ?
                FOR UPDATE
                """).params(hash, account, now).query((row, index) -> new RefreshSession(
                        UUID.fromString(row.getString("id")), UUID.fromString(row.getString("account_id")),
                        row.getObject("created_at", LocalDateTime.class), row.getObject("expires_at", LocalDateTime.class),
                        mustChange)).optional().orElseThrow(LocalSessions::unauthenticated);
        String next = randomToken();
        db.sql("UPDATE account_sessions SET refresh_token_hash = ? WHERE id = ?")
                .params(digest(next), session.id().toString()).update();
        boolean persistent = Duration.between(session.createdAt(), session.expiresAt()).compareTo(Duration.ofHours(8)) > 0;
        return issue(session.account(), session.id(), session.mustChange(), next,
                persistent ? Duration.between(now, session.expiresAt()) : null);
    }

    /** 鉴别当前请求的带签名身份并以数据库决定能否继续，旧角色和失效状态不会从 JWT 恢复。 */
    Identity identity(String authorization, boolean allowingPasswordChange) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 2048) {
            throw unauthenticated();
        }
        UUID account;
        UUID session;
        try {
            var jwt = decoder.decode(authorization.substring(7));
            account = UUID.fromString(jwt.getSubject());
            session = UUID.fromString(jwt.getClaimAsString("sid"));
            if (jwt.getExpiresAt() == null) throw unauthenticated();
        } catch (JwtException | IllegalArgumentException | NullPointerException exception) {
            throw unauthenticated();
        }
        boolean change = db.sql("""
                SELECT a.must_change_password FROM account_sessions s JOIN accounts a ON a.id = s.account_id
                WHERE s.id = ? AND a.id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND a.status = 'ACTIVE'
                """).params(session.toString(), account.toString(), now()).query(Boolean.class).optional()
                .orElseThrow(LocalSessions::unauthenticated);
        if (change && !allowingPasswordChange) throw new FileWorkflowException(403, "PASSWORD_CHANGE_REQUIRED");
        return new Identity(account, session, change);
    }

    @Transactional
    public void logout(String refresh, String authorization) {
        if (refresh != null && refresh.length() == 43) {
            if (db.sql("UPDATE account_sessions SET revoked_at = ? WHERE refresh_token_hash = ? AND revoked_at IS NULL")
                    .params(now(), digest(refresh)).update() > 0) return;
        }
        if (authorization != null) {
            Identity identity = identity(authorization, true);
            db.sql("UPDATE account_sessions SET revoked_at = ? WHERE id = ?")
                    .params(now(), identity.session().toString()).update();
        }
    }

    @Transactional
    public void changePassword(Identity identity, String oldPassword, String newPassword) {
        if (!validPasswordInput(oldPassword) || !validPasswordInput(newPassword) || newPassword.length() < 8) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        String hash = db.sql("SELECT password_hash FROM accounts WHERE id = ? FOR UPDATE")
                .param(identity.account().toString()).query(String.class).single();
        if (!passwords.matches(oldPassword, hash)) throw new FileWorkflowException(401, "INVALID_CREDENTIALS");
        db.sql("UPDATE accounts SET password_hash = ?, must_change_password = FALSE WHERE id = ?")
                .params(passwords.encode(newPassword), identity.account().toString()).update();
        db.sql("UPDATE account_sessions SET revoked_at = ? WHERE account_id = ? AND revoked_at IS NULL")
                .params(now(), identity.account().toString()).update();
    }

    /** 会话恢复和工作台刷新使用同一个已提交的角色配置快照。角色代码、名称按相同顺序对应。 */
    @Transactional(readOnly = true)
    public ProfileView profile(Identity identity) {
        record Membership(String code, String name) {}
        var memberships = db.sql("""
                SELECT r.id, r.name FROM account_roles ar JOIN roles r ON r.id = ar.role_id
                WHERE ar.account_id = ? ORDER BY r.id
                """).param(identity.account().toString()).query((r, i) -> new Membership(r.getString(1), r.getString(2))).list();
        var roles = memberships.stream().map(Membership::code).toList();
        var names = memberships.stream().map(Membership::name).toList();
        var permissions = RolePermissions.permissions(db, identity.account());
        var menus = db.sql("""
                SELECT DISTINCT rm.menu_code FROM account_roles ar JOIN role_menus rm ON rm.role_id = ar.role_id
                WHERE ar.account_id = ? ORDER BY rm.menu_code
                """).param(identity.account().toString()).query(String.class).list();
        return db.sql("""
                SELECT a.display_name, a.email, d.id, d.name FROM accounts a JOIN departments d ON d.id = a.department_id
                WHERE a.id = ?
                """).param(identity.account().toString()).query((row, index) -> new ProfileView(identity.account(),
                row.getString("display_name"), row.getString("email"), UUID.fromString(row.getString("id")),
                row.getString("name"), roles, names, permissions, menus, "SYSTEM")).single();
    }

    private Issued issue(UUID id, UUID session, boolean mustChange, String refresh, Duration lifetime) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(ISSUER).subject(id.toString()).issuedAt(now)
                .expiresAt(now.plus(ACCESS_LIFE)).claim("sid", session.toString()).build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return new Issued(new SessionView(token, "Bearer", ACCESS_LIFE.toSeconds(), mustChange), refresh, lifetime);
    }

    private void loginAudit(UUID id, UUID trace, String ip, String outcome, String reason) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, actor_id, source_ip,
                    outcome, reason_code, permissions, occurred_at)
                VALUES (?, ?, 'LOGIN', 'LOGIN', ?, ?, ?, ?, JSON_ARRAY(), ?)
                """).params(UUID.randomUUID().toString(), trace.toString(), id == null ? null : id.toString(), ip,
                outcome, reason, now()).update();
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] digest(String refresh) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(refresh.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前运行时缺少 SHA-256", exception);
        }
    }

    // 对齐浏览器 email 控件的 ASCII 邮箱语法，域标每段最多 63 字符；数据库字段为 254 字符。
    private static final String DOMAIN_LABEL = "[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?";
    private static final Pattern EMAIL = Pattern.compile("[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@" + DOMAIN_LABEL
            + "(?:[.]" + DOMAIN_LABEL + ")*");

    private static final Pattern USERNAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}");

    static boolean validUsername(String username) {
        return username != null && USERNAME.matcher(username).matches();
    }

    static boolean validEmail(String email) {
        return email != null && email.length() <= 254 && EMAIL.matcher(email).matches();
    }

    static boolean validPasswordInput(String password) {
        return password != null && !password.isEmpty() && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static LocalDateTime now() { return LocalDateTime.now(ZoneOffset.UTC); }

    private static FileWorkflowException unauthenticated() { return new FileWorkflowException(401, "UNAUTHENTICATED"); }
}
