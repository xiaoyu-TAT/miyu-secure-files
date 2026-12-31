package com.miyu.backend.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 集中处理分享口令和随机凭证，供新建、机密审批及本人领取共用。禁止将口令或随机值记录到应用日志。 */
@Component
@Profile("mysql")
public class ShareCredentials {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final SecureRandom random = new SecureRandom();
    private final Pbkdf2PasswordEncoder passwords = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final BCryptPasswordEncoder previousPasswords = new BCryptPasswordEncoder();

    /** 仅在验证完输入后调用，机密审批流程不会存储可逆的口令。 */
    public String encode(String password) { return password == null ? null : passwords.encode(password); }

    /** 按 Unicode 码点计算口令长度，允许 6 至 64 个字符，拒绝控制字符。 */
    public boolean validPassword(String password) {
        if (password == null || password.length() > 128) return false;
        int length = password.codePointCount(0, password.length());
        return length >= 6 && length <= 64 && password.codePoints().noneMatch(Character::isISOControl);
    }

    /** 按历史记录所用编码方式验证分享口令，格式不合规时直接判定不匹配。 */
    public boolean passwordMatches(String password, String hash) {
        if (!validPassword(password)) return false;
        // 早先本机生成的 BCrypt 分享继续可用，新记录采用支持多字节口令的 PBKDF2。
        if (hash.startsWith("$2")) {
            return password.getBytes(StandardCharsets.UTF_8).length <= 72 && previousPasswords.matches(password, hash);
        }
        return passwords.matches(password, hash);
    }

    /** 生成链接或领取凭证所需的随机值。每次创建分享或成功领取都单独生成。 */
    public String mint() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    public boolean isToken(String value) { return value != null && TOKEN.matcher(value).matches(); }

    /** 将随机值转换为供存储和查询使用的摘要，原值只在创建或领取响应中交付。 */
    public byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)); }
        catch (NoSuchAlgorithmException cause) { throw new IllegalStateException("缺少 SHA-256", cause); }
    }

}
