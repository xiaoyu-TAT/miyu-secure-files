package com.miyu.backend.config;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.security.LocalSessions;
import com.miyu.backend.storage.UploadPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 配置直连工作台的静态资源和上传上限。统一认证由 LocalSecurityConfiguration 建立，这里只读取本次身份。 */
@Configuration(proxyBeanMethods = false)
@Profile("mysql & https")
public class LocalWebConfiguration implements WebMvcConfigurer {

    private static final String TRACE = LocalWebConfiguration.class.getName() + ".trace";
    private final Path frontend;

    LocalWebConfiguration(@Value("${miyu.https.frontend}") Path frontend) {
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

    /** 为一次请求生成或复用追踪号，让过滤器、响应头和审计事件能按同一编号核对。 */
    public static UUID trace(HttpServletRequest request) {
        if (request.getAttribute(TRACE) instanceof UUID trace) return trace;
        UUID trace = UUID.randomUUID();
        request.setAttribute(TRACE, trace);
        return trace;
    }

    /** 只读取 Spring Security 本次请求内已验证的身份。未装配过滤链或身份类型不符时关闭业务入口。 */
    public static LocalSessions.Identity identity(HttpServletRequest request) {
        if (request.getUserPrincipal() instanceof Authentication auth && auth.isAuthenticated()
                && auth.getPrincipal() instanceof LocalSessions.Identity principal) {
            return principal;
        }
        throw new FileWorkflowException(401, "UNAUTHENTICATED");
    }

    /** 组合账号、追踪号和请求来源供业务层使用，防止请求正文中的同名字段替换实际操作人。 */
    public static RequestContext call(HttpServletRequest request) {
        return new RequestContext(identity(request).account(), trace(request), request.getRemoteAddr());
    }
}
