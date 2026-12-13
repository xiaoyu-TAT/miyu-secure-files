package com.miyu.backend.config;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.security.LocalSessions;
import com.miyu.backend.storage.UploadPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** HTTPS 模式同源交付 Vue 和业务 API，集中处理真实会话、请求追踪与上传传输限制。 */
@Configuration(proxyBeanMethods = false)
@Profile("mysql & https")
public class LocalWebConfiguration implements WebMvcConfigurer {

    private static final String TRACE = LocalWebConfiguration.class.getName() + ".trace";
    private static final String IDENTITY = LocalWebConfiguration.class.getName() + ".identity";
    private static final Set<String> COOKIE_ROUTES = Set.of("/api/v1/auth/refresh", "/api/v1/auth/logout");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1");
    private final LocalSessions sessions;
    private final Path frontend;

    LocalWebConfiguration(LocalSessions sessions, @Value("${miyu.https.frontend}") Path frontend) {
        this.sessions = sessions;
        this.frontend = frontend.toAbsolutePath().normalize();
    }

    /** 将上传策略转换成容器的文件与表单上限。私有暂存目录创建失败时阻止启动。 */
    @Bean
    MultipartConfigElement multipartConfig(UploadPolicy policy, @Value("${miyu.https.parts}") Path parts) throws IOException {
        // Servlet 先限制单文件和整个表单。正文暂存进入单独私有目录，Spring 在请求结束时清理。
        Path directory = Files.createDirectories(parts.toAbsolutePath(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        return new MultipartConfigElement(directory.toString(), policy.maxFileBytes(), policy.maxRequestBytes(), 0);
    }

    /** 将工作台构建目录下的 assets 映射到同源静态路径，文件原件另走受控接口。 */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**").addResourceLocations(frontend.resolve("assets").toUri().toString() + "/");
    }

    /** 在控制器之前设置响应策略，再按接口区分同源检查和会话认证。拒绝通过统一错误处理返回。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            /** 普通静态资源只应用通用响应头。业务接口还需本机 HTTPS，认证成功后才把身份放入当前请求。 */
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.setHeader("Referrer-Policy", "no-referrer");
                response.setHeader("X-Frame-Options", "DENY");
                // 工作台只需用户主动选择的文件。页面和错误响应均禁用设备采集及定位，
                // 表单也只能提交给同源服务。文件响应另由交付控制器设置更严格的 sandbox。
                response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
                response.setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; "
                        + "img-src 'self' data: blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
                        + "form-action 'self'");
                String path = request.getRequestURI();
                if (!path.startsWith("/api/v1/")) return true;

                response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                response.setHeader("X-Request-Id", trace(request).toString());
                if (!request.isSecure() || !LOOPBACK_HOSTS.contains(request.getServerName())) {
                    throw new FileWorkflowException(403, "FORBIDDEN");
                }
                if (COOKIE_ROUTES.contains(path) || "/api/v1/auth/captcha".equals(path)) {
                    // 取图时还没有账号会话，因此先核对浏览器 Origin，再交给签发接口。
                    requireSameOrigin(request, true);
                } else if ("/api/v1/auth/login".equals(path)) {
                    requireSameOrigin(request, false);
                } else {
                    request.setAttribute(IDENTITY, sessions.identity(request.getHeader(HttpHeaders.AUTHORIZATION),
                            "/api/v1/me/password".equals(path)));
                }
                return true;
            }
        });
    }

    /** required 为真时缺少来源也拒绝。只要携带来源，就必须与当前 HTTPS 主机和端口一致。 */
    private static void requireSameOrigin(HttpServletRequest request, boolean required) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        String expected = "https://" + request.getServerName() + ":" + request.getServerPort();
        if ((required || origin != null) && !expected.equals(origin)) throw new FileWorkflowException(403, "FORBIDDEN");
    }

    /** 为一次请求生成或复用追踪号，让过滤器、响应头和审计事件能按同一编号核对。 */
    public static UUID trace(HttpServletRequest request) {
        if (request.getAttribute(TRACE) instanceof UUID trace) return trace;
        UUID trace = UUID.randomUUID();
        request.setAttribute(TRACE, trace);
        return trace;
    }

    /** 读取拦截器已验证的会话身份，仅供完成认证的接口使用。 */
    public static LocalSessions.Identity identity(HttpServletRequest request) {
        return (LocalSessions.Identity) request.getAttribute(IDENTITY);
    }

    /** 组合账号、追踪号和请求来源供业务层使用，防止请求正文中的同名字段替换实际操作人。 */
    public static RequestContext call(HttpServletRequest request) {
        return new RequestContext(identity(request).account(), trace(request), request.getRemoteAddr());
    }
}
