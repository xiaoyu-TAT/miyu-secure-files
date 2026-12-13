package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * 本机 HTTPS 登录的短时图形挑战。签发接口只返回随机编号、PNG 和有效时长。
 * 登录提交按编号原子取走答案，再判断字符和时效；账号是否存在不影响验证码错误反馈。
 */
@Service
@Profile("mysql & https")
public class LoginCaptchas {
    private static final String LETTERS = "ABCDEFGHJKMNPQRTUVWXYZ";
    private static final String DIGITS = "2346789";
    private static final String ALPHABET = LETTERS + DIGITS;
    private static final Duration LIFETIME = Duration.ofMinutes(2);
    private static final int MAX_PENDING = 256;
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;
    private final Map<String, Pending> pending = new HashMap<>();

    LoginCaptchas() { this(Clock.systemUTC()); }
    LoginCaptchas(Clock clock) { this.clock = clock; }

    /** 发给浏览器的题目，答案仅保存在服务端。 */
    public record Challenge(
            String challengeId, // 提交登录表单时一同传回的题目编号
            String image,       // 供浏览器显示的 PNG 图片数据地址
            long expiresIn      // 题目有效秒数
    ) {}

    /** 按题目编号暂存在本机内存的校验信息。 */
    private record Pending(
            String answer,     // 用于一次性校验的正确答案
            Instant expiresAt  // 题目截止时刻，到点即失效
    ) {}

    /** 清理到期条目；满额时返回限流错误，已经发出的有效题仍可使用。 */
    public synchronized Challenge issue() {
        Instant now = clock.instant();
        pending.values().removeIf(entry -> !entry.expiresAt().isAfter(now));
        if (pending.size() >= MAX_PENDING) throw new FileWorkflowException(429, "RATE_LIMITED");
        String id = UUID.randomUUID().toString();
        String answer = newAnswer();
        String image = render(answer);
        pending.put(id, new Pending(answer, clock.instant().plus(LIFETIME)));
        return new Challenge(id, image, LIFETIME.toSeconds());
    }

    /** 每次提交消耗对应的题，包括打错、留空及随后密码不符的情况。并发请求中仅第一个有机会通过。 */
    public synchronized void consume(String id, String input) {
        // 先取出并移除，再核验答案。方法同步执行，防止多个请求同时消费同一题。
        Pending entry = pending.remove(id);
        if (entry == null || !entry.expiresAt().isAfter(clock.instant()) || input == null
                || input.length() != 4 || !input.chars().allMatch(c -> c < 128)
                || !entry.answer().equals(input.toUpperCase(Locale.ROOT))) {
            throw new FileWorkflowException(400, "INVALID_CAPTCHA");
        }
    }

    /** 固定长度，先分别选一个字母和数字，再填两位并随机洗牌，首位也可以是数字。 */
    String newAnswer() {
        char[] code = {pick(LETTERS), pick(DIGITS), pick(ALPHABET), pick(ALPHABET)};
        for (int i = code.length - 1; i > 0; i--) {
            int other = random.nextInt(i + 1);
            char temp = code[i];
            code[i] = code[other];
            code[other] = temp;
        }
        return new String(code);
    }

    private char pick(String alphabet) { return alphabet.charAt(random.nextInt(alphabet.length())); }

    /** 双倍分辨率绘制等宽字形。背景中的细线与颗粒先绘制，避免遮挡笔画。PNG 不携带答案元数据。 */
    private String render(String answer) {
        var image = new BufferedImage(280, 88, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(34, 35, 39));
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.setColor(new Color(65, 67, 74));
            for (int i = 0; i < 85; i++) g.fillOval(random.nextInt(280), random.nextInt(88), 2, 2);
            g.setStroke(new BasicStroke(1.2f));
            for (int i = 0; i < 3; i++) g.drawLine(0, random.nextInt(88), 280, random.nextInt(88));

            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 54));
            g.setColor(new Color(236, 237, 242));
            for (int i = 0; i < answer.length(); i++) {
                int x = 29 + i * 63;
                int baseline = 62 + random.nextInt(7) - 3;
                var initial = g.getTransform();
                g.rotate(Math.toRadians(random.nextInt(13) - 6), x + 16, baseline - 20);
                g.drawString(String.valueOf(answer.charAt(i)), x, baseline);
                g.setTransform(initial);
            }
        } finally { g.dispose(); }

        try (var out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (IOException error) {
            throw new UncheckedIOException("无法绘制登录验证码", error);
        }
    }
}
