package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.ProfileView;
import com.miyu.backend.repository.SessionRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.regex.Pattern;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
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
public class LocalSessions {

    private static final Duration ACCESS_LIFE = Duration.ofMinutes(15);
    private static final String ISSUER = "miyu-local";
    private final SessionRepository sessions;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash = passwords.encode(randomToken());
    private final NimbusJwtEncoder encoder;
    private final NimbusJwtDecoder decoder;

    LocalSessions(SessionRepository sessions, @Value("${MIYU_SESSION_SIGNING_KEY}") String encodedKey) {
        this.sessions = sessions;
        byte[] bytes = Base64.getDecoder().decode(encodedKey);
        if (bytes.length != 32) throw new IllegalArgumentException("本机会话签名需要 32 字节密钥");
        var key = new SecretKeySpec(bytes, "HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER)));
    }

    /** 认证拦截器传递给业务层的当前身份，每次请求都要核对数据库状态。 */
    public record Identity(
            UUID account,               // 已认证的账号编号
            UUID session,               // 本次登录对应的会话编号
            boolean mustChangePassword  // 是否仍须修改密码，限制后续接口访问
    ) {}

    /** 登录和刷新接口可返回给前端的正文。 */
    public record SessionView(
            String accessToken,         // 调用业务接口时携带的短期访问令牌
            String tokenType,           // 授权类型，当前为 Bearer
            long expiresIn,             // 访问令牌有效秒数，区别于服务端会话期限
            boolean mustChangePassword  // 是否应引导用户先修改密码
    ) {}

    /** 凭证签发结果。控制器将可见正文和受保护的刷新 Cookie 分开交付。 */
    public record Issued(
            SessionView body,        // 允许浏览器脚本读取的登录结果
            String refreshToken,     // 只能经受保护的 Cookie 交付的刷新凭证
            Duration cookieLifetime  // 持久 Cookie 的剩余有效时长，空值表示使用会话 Cookie
    ) {}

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
        var account = sessions.findAccount(identifier.toLowerCase(Locale.ROOT), byEmail).orElse(null);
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
        var current = sessions.lockAccount(account.id()).orElseThrow(LocalSessions::unauthenticated);
        if (!"ACTIVE".equals(current.status()) || !current.passwordHash().equals(account.passwordHash())) {
            throw new FileWorkflowException(401, "INVALID_CREDENTIALS");
        }
        UUID session = UUID.randomUUID();
        String refresh = randomToken();
        // 服务端普通会话有效 8 小时，持久会话有效 7 天。访问令牌的有效期更短，需另行刷新。
        Duration lifetime = remember ? Duration.ofDays(7) : Duration.ofHours(8);
        LocalDateTime now = now();
        sessions.open(account.id(), session, digest(refresh), now, now.plus(lifetime));
        loginAudit(account.id(), trace, ip, "SUCCESS", null);
        return issue(account.id(), session, current.mustChangePassword(), refresh, remember ? lifetime : null);
    }

    /** 刷新以旧凭证摘要定位和锁定会话。轮换后旧 Cookie 立即失效，会话总时长保持原期限。 */
    @Transactional
    public Issued refresh(String refresh) {
        if (refresh == null || refresh.length() != 43) throw unauthenticated();
        byte[] hash = digest(refresh);
        String account = sessions.accountByRefresh(hash).orElseThrow(LocalSessions::unauthenticated);
        // 刷新与改密同样先锁账号，再锁会话。第二次查询才以当前摘要、期限和撤销状态为准。
        boolean mustChange = sessions.lockActiveAccount(account).orElseThrow(LocalSessions::unauthenticated);
        LocalDateTime now = now();
        var session = sessions.lockRefresh(hash, account, now).orElseThrow(LocalSessions::unauthenticated);
        String next = randomToken();
        sessions.rotate(session.id(), digest(next));
        boolean persistent = Duration.between(session.createdAt(), session.expiresAt()).compareTo(Duration.ofHours(8)) > 0;
        return issue(session.account(), session.id(), mustChange, next,
                persistent ? Duration.between(now, session.expiresAt()) : null);
    }

    /** 鉴别当前请求的带签名身份并以数据库决定能否继续，旧角色和失效状态不会从 JWT 恢复。 */
    public Identity identity(String authorization, boolean allowingPasswordChange) {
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
        // 签名正确的令牌也可能属于已注销的会话。只有仍有效的会话才会返回强制改密标志。
        boolean change = sessions.changeRequired(session, account, now()).orElseThrow(LocalSessions::unauthenticated);
        if (change && !allowingPasswordChange) throw new FileWorkflowException(403, "PASSWORD_CHANGE_REQUIRED");
        return new Identity(account, session, change);
    }

    /** 优先按刷新凭证撤销会话。未匹配且带有访问令牌时，先验证令牌身份再撤销对应会话。 */
    @Transactional
    public void logout(String refresh, String authorization) {
        if (refresh != null && refresh.length() == 43) {
            if (sessions.revokeByRefresh(digest(refresh), now())) return;
        }
        if (authorization != null) {
            Identity identity = identity(authorization, true);
            sessions.revoke(identity.session(), now());
        }
    }

    /** 锁定当前账号并核验旧密码，核验失败返回 401。更新密码后在同一事务内撤销所有旧会话。 */
    @Transactional
    public void changePassword(Identity identity, String oldPassword, String newPassword) {
        if (!validPasswordInput(oldPassword) || !validPasswordInput(newPassword) || newPassword.length() < 8) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        String hash = sessions.lockPasswordHash(identity.account());
        if (!passwords.matches(oldPassword, hash)) throw new FileWorkflowException(401, "INVALID_CREDENTIALS");
        sessions.setPassword(identity.account(), passwords.encode(newPassword));
        sessions.revokeAll(identity.account(), now());
    }

    /** 会话恢复和工作台刷新使用同一个已提交的角色配置快照。角色代码、名称按相同顺序对应。 */
    @Transactional(readOnly = true)
    public ProfileView profile(Identity identity) {
        return sessions.profile(identity.account());
    }

    /**
     * 按账号和会话编号签发短期令牌，同时向控制器交付刷新凭证及 Cookie 期限。
     * 令牌中不复制角色和菜单，业务请求从数据库读取当前配置。
     */
    private Issued issue(UUID id, UUID session, boolean mustChange, String refresh, Duration lifetime) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(ISSUER).subject(id.toString()).issuedAt(now)
                .expiresAt(now.plus(ACCESS_LIFE)).claim("sid", session.toString()).build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return new Issued(new SessionView(token, "Bearer", ACCESS_LIFE.toSeconds(), mustChange), refresh, lifetime);
    }

    /** 将登录结果与本次请求追踪号、来源地址关联。未能确认身份时不记录输入的登录名。 */
    private void loginAudit(UUID id, UUID trace, String ip, String outcome, String reason) {
        sessions.loginAudit(id, trace, ip, outcome, reason, now());
    }

    /** 为新会话或刷新操作生成独立的随机凭证，原始值只交给认证 Cookie。 */
    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 将刷新凭证转换成会话表用于匹配的摘要，持久化与验证采用相同编码。 */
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

    /** 用户名以字母或数字开头，后续还允许点、下划线及短横线，总长度不超过 100。 */
    static boolean validUsername(String username) {
        return username != null && USERNAME.matcher(username).matches();
    }

    /** 同时检查邮箱格式和字段长度，沿用旧版邮箱登录的约束。 */
    static boolean validEmail(String email) {
        return email != null && email.length() <= 254 && EMAIL.matcher(email).matches();
    }

    /** 登录与改密共用的输入边界。按 UTF-8 字节检查 BCrypt 的长度限制，不能仅按字符个数判断。 */
    static boolean validPasswordInput(String password) {
        return password != null && !password.isEmpty() && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static LocalDateTime now() { return LocalDateTime.now(ZoneOffset.UTC); }

    /** 不同的认证失败原因统一返回 401，由客户端结合登录状态决定是否续期。 */
    private static FileWorkflowException unauthenticated() { return new FileWorkflowException(401, "UNAUTHENTICATED"); }
}
