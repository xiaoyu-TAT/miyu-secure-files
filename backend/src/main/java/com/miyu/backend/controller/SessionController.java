package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.ProfileView;
import com.miyu.backend.security.LocalSessions;
import com.miyu.backend.security.LoginCaptchas;

import java.time.Duration;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 认证 HTTP 契约。访问 JWT 在响应正文中，刷新凭证只出现在受保护的认证 Cookie。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
class SessionController {

    private static final String COOKIE = "refreshToken";
    private final LocalSessions sessions;
    private final LoginCaptchas captchas;
    private final MinuteLimit captchaLimit = new MinuteLimit(60);
    private final MinuteLimit loginLimit = new MinuteLimit(40);
    private final MinuteLimit refreshLimit = new MinuteLimit(100);

    SessionController(LocalSessions sessions, LoginCaptchas captchas) {
        this.sessions = sessions;
        this.captchas = captchas;
    }

    record Login(String loginName, String email, String password, Boolean rememberMe, String captchaId, String captchaAnswer) {}
    record PasswordChange(String currentPassword, String newPassword) {}

    /** 匿名浏览器经同源 POST 领取新题；单独限流，发题不会用掉已有账号的登录名额。 */
    @PostMapping("/auth/captcha")
    LoginCaptchas.Challenge captcha() {
        captchaLimit.take();
        return captchas.issue();
    }

    @PostMapping("/auth/login")
    ResponseEntity<LocalSessions.SessionView> login(@RequestBody Login input, HttpServletRequest request) {
        loginLimit.take();
        captchas.consume(input.captchaId(), input.captchaAnswer());
        return issued(sessions.login(input.loginName(), input.email(), input.password(), Boolean.TRUE.equals(input.rememberMe()),
                LocalWebConfiguration.trace(request), request.getRemoteAddr()));
    }

    @PostMapping("/auth/refresh")
    ResponseEntity<LocalSessions.SessionView> refresh(@CookieValue(name = COOKIE, required = false) String refresh) {
        refreshLimit.take();
        return issued(sessions.refresh(refresh));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@CookieValue(name = COOKIE, required = false) String refresh, HttpServletRequest request) {
        sessions.logout(refresh, request.getHeader(HttpHeaders.AUTHORIZATION));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    @GetMapping("/me")
    ProfileView profile(HttpServletRequest request) {
        return sessions.profile(LocalWebConfiguration.identity(request));
    }

    @PutMapping("/me/password")
    ResponseEntity<Void> changePassword(@RequestBody PasswordChange input, HttpServletRequest request) {
        sessions.changePassword(LocalWebConfiguration.identity(request), input.currentPassword(), input.newPassword());
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    private static ResponseEntity<LocalSessions.SessionView> issued(LocalSessions.Issued response) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(response.refreshToken(), response.cookieLifetime())
                .toString()).body(response.body());
    }

    private static ResponseCookie cookie(String value, Duration lifetime) {
        var builder = ResponseCookie.from(COOKIE, value).httpOnly(true).secure(true).sameSite("Lax").path("/api/v1/auth");
        if (lifetime != null) builder.maxAge(lifetime);
        return builder.build();
    }

    /** 本机回环只有一个调用来源，用单进程固定窗口限制登录哈希和刷新数据库请求的频率。 */
    private static final class MinuteLimit {
        private final int capacity;
        private long minute;
        private int used;

        MinuteLimit(int capacity) { this.capacity = capacity; }

        synchronized void take() {
            long now = System.currentTimeMillis() / 60_000;
            if (now != minute) {
                minute = now;
                used = 0;
            }
            if (used >= capacity) throw new FileWorkflowException(429, "RATE_LIMITED");
            used++;
        }
    }
}
