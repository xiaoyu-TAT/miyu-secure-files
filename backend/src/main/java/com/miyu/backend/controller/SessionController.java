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

    /** 一次登录提交。两种账号字段必须且只能提供一种，验证码只可使用一次。 */
    record Login(
            String loginName,     // 用户名或邮箱，由服务根据是否包含 @ 选择查询列
            String email,         // 兼容旧版登录表单的邮箱字段
            String password,      // 用户本次输入的密码，仅用于比对，不写入日志
            Boolean rememberMe,   // 是否延长会话，只有显式 true 才启用
            String captchaId,     // 发题接口返回的挑战编号，用于定位待验证的题目
            String captchaAnswer  // 用户从图片中读出的四位字符
    ) {}

    /** 修改本人密码时提交，账号由服务端会话确定。 */
    record PasswordChange(
            String currentPassword, // 用于再次核实身份的原密码
            String newPassword      // 校验后重新编码存储的新密码
    ) {}

    /** 匿名浏览器经同源 POST 领取新题；单独限流，发题不会用掉已有账号的登录名额。 */
    @PostMapping("/auth/captcha")
    LoginCaptchas.Challenge captcha() {
        captchaLimit.take();
        return captchas.issue();
    }

    /** 消耗一次登录额度和验证码，验证账号后签发会话。验证码失败时不会进入密码校验。 */
    @PostMapping("/auth/login")
    ResponseEntity<LocalSessions.SessionView> login(@RequestBody Login input, HttpServletRequest request) {
        loginLimit.take();
        captchas.consume(input.captchaId(), input.captchaAnswer());
        return issued(sessions.login(input.loginName(), input.email(), input.password(), Boolean.TRUE.equals(input.rememberMe()),
                LocalWebConfiguration.trace(request), request.getRemoteAddr()));
    }

    /** 验证并轮换 Cookie 中的刷新凭证，同时返回新的访问令牌。凭证过期或被撤销时返回 401。 */
    @PostMapping("/auth/refresh")
    ResponseEntity<LocalSessions.SessionView> refresh(@CookieValue(name = COOKIE, required = false) String refresh) {
        refreshLimit.take();
        return issued(sessions.refresh(refresh));
    }

    /** 请求撤销当前会话，同时让浏览器清除认证 Cookie。成功时返回 204。 */
    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@CookieValue(name = COOKIE, required = false) String refresh, HttpServletRequest request) {
        sessions.logout(refresh, request.getHeader(HttpHeaders.AUTHORIZATION));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    /** 以登录身份读取本人资料和当前角色配置，供工作台恢复导航及可用功能。 */
    @GetMapping("/me")
    ProfileView profile(HttpServletRequest request) {
        return sessions.profile(LocalWebConfiguration.identity(request));
    }

    /** 核对原密码后更换密码，撤销该账号全部会话并清理当前 Cookie，后续须重新登录。 */
    @PutMapping("/me/password")
    ResponseEntity<Void> changePassword(@RequestBody PasswordChange input, HttpServletRequest request) {
        sessions.changePassword(LocalWebConfiguration.identity(request), input.currentPassword(), input.newPassword());
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    /** 把刷新凭证写到响应头，正文仅返回前端调用业务接口需要的会话信息。 */
    private static ResponseEntity<LocalSessions.SessionView> issued(LocalSessions.Issued response) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(response.refreshToken(), response.cookieLifetime())
                .toString()).body(response.body());
    }

    /** 将刷新 Cookie 限定在认证路径。有效期为空时浏览器按会话保存，零时长用于主动清除。 */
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

        /** 同一接口在当前分钟内共享计数。同步更新确保并发请求不能重复占用最后一个名额，超额返回 429。 */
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
