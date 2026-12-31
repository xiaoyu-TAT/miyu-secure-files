package com.miyu.backend.filter;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.security.LocalSessions;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * 在 Spring Security 安装匿名身份之前核对 HTTPS、同源与数据库会话。
 * 只向当前请求放入已经验证的账号和会话编号，不复制访问令牌、刷新 Cookie 或可变化的角色权限。
 * 安全链在请求结束时清除上下文，后续请求即使复用连接或工作线程也必须重新认证。
 */
public final class SessionAuthenticationFilter extends OncePerRequestFilter {
    private static final String LOGIN = "/api/v1/auth/login";
    private static final Set<String> SAME_ORIGIN = Set.of("/api/v1/auth/captcha", "/api/v1/auth/refresh",
            "/api/v1/auth/logout");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1");
    private final LocalSessions sessions;
    private final HandlerExceptionResolver errors;

    public SessionAuthenticationFilter(LocalSessions sessions, HandlerExceptionResolver errors) {
        this.sessions = sessions;
        this.errors = errors;
    }

    /** 授权匹配与下面的同源检查复用一份精确清单。新增会话接口不自动具有匿名权限。 */
    public static boolean isSessionEndpoint(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "POST".equals(request.getMethod()) && (LOGIN.equals(path) || SAME_ORIGIN.contains(path));
    }

    /** 先设定浏览器约束。认证失败在进入 MVC 前发生，也要保留统一响应与隐私策略。 */
    public static void headers(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        // 文件响应另由交付控制器设置更严格的 sandbox，不能在其返回后重写。
        response.setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; "
                + "img-src 'self' data: blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
                + "form-action 'self'");
        if (request.getRequestURI().startsWith("/api/")) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader("X-Request-Id", LocalWebConfiguration.trace(request).toString());
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        headers(request, response);
        try {
            if (request.getRequestURI().startsWith("/api/")) authenticate(request);
        } catch (RuntimeException failure) {
            // 只接管本过滤器的异常。下游事务或正文处理失败仍由各自的处理链决定，禁止重复送出响应。
            reject(request, response, failure);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 直连和网关之间均使用 TLS。Host 由本机入口约束，绝不从客户端转发头推断可信连接或身份。 */
    private void authenticate(HttpServletRequest request) {
        if (!request.isSecure() || !LOOPBACK_HOSTS.contains(request.getServerName())) {
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
        if (isSessionEndpoint(request)) {
            String origin = request.getHeader(HttpHeaders.ORIGIN);
            String expected = "https://" + request.getServerName() + ":" + request.getServerPort();
            // 登录允许无 Origin 的原有客户端。取图、续期和退出缺少 Origin 时一律拒绝。
            if ((origin != null || !LOGIN.equals(request.getRequestURI())) && !expected.equals(origin)) {
                throw new FileWorkflowException(403, "FORBIDDEN");
            }
            return;
        }
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        // 没有令牌时不创建主体，由 Spring Security 的 authenticated 规则触发项目 401 入口。
        if (authorization == null) return;
        boolean passwordChange = "PUT".equals(request.getMethod()) && "/api/v1/me/password".equals(request.getRequestURI());
        var identity = sessions.identity(authorization, passwordChange);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(identity, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    /** 交给原 LocalResponses，确保请求号、业务码、认证挑战及缓存头与进入控制器后的异常一致。 */
    public void reject(HttpServletRequest request, HttpServletResponse response, RuntimeException failure) {
        if (errors.resolveException(request, response, null, failure) == null) {
            // 防止异常解析器被意外移除后返回默认成功状态。不要将异常原文写入响应或日志。
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }
}
