package com.miyu.backend.config;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.filter.SessionAuthenticationFilter;
import com.miyu.backend.security.LocalSessions;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * 密屿只使用一个请求安全链。先区分是否启用了完整工作台，再核对会话入口、业务 API 和只读页面。
 * 身份由 LocalSessions 逐次查库，Spring Security 只保存当前请求的主体。岗位、菜单、ACL 和邀请
 * 仍在业务操作发生时核对，不能从登录时的角色快照推断当前授权。
 */
@Configuration(proxyBeanMethods = false)
// 无 Web 容器的批处理、升级和事务测试没有 HttpSecurity，也不应尝试建立 HTTP 入口。
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class LocalSecurityConfiguration {

    // 与 WorkspaceEntry 的显式页面和静态目录对应。不能把 /api/v1/public/shares 当成公开页面。
    private static final String[] READ_ONLY_PAGES = {"/", "/employee", "/admin", "/auditor", "/files/{id}",
            "/login", "/shares", "/s", "/settings/roles", "/audit/overview", "/audit/denied",
            "/knowledge/hutb-public", "/knowledge/hutb-public/source/{documentId}/{versionId}",
            "/assets/**", "/actuator/health"};

    /** 网关和直连 HTTPS 使用同一条链。只向四个精确的会话 POST 和只读工作台入口开放匿名访问。 */
    @Bean
    @Profile("mysql & https")
    SecurityFilterChain workbench(HttpSecurity http, LocalSessions sessions,
                                  @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
        // 过滤器只在安全链内实例化。避免再作为 Servlet 过滤器注册而重复核对身份或在上下文建立前执行。
        var auth = new SessionAuthenticationFilter(sessions, errors);
        return common(http)
                .addFilterBefore(auth, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(SessionAuthenticationFilter::isSessionEndpoint).permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .requestMatchers(HttpMethod.GET, READ_ONLY_PAGES).permitAll()
                        .requestMatchers(HttpMethod.HEAD, READ_ONLY_PAGES).permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(failures -> failures
                        .authenticationEntryPoint((request, response, failure) -> auth.reject(request, response,
                                new FileWorkflowException(401, "UNAUTHENTICATED")))
                        .accessDeniedHandler((request, response, failure) -> auth.reject(request, response,
                                new FileWorkflowException(403, "FORBIDDEN"))))
                .build();
    }

    /** 请求格式在进入安全链前已被框架拒绝时也使用项目错误体，不将原始请求或框架诊断直接返回。 */
    @Bean
    @Profile("mysql & https")
    WebSecurityCustomizer rejectedRequests(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        return web -> web.requestRejectedHandler((request, response, failure) -> {
            SessionAuthenticationFilter.headers(request, response);
            if (errors.resolveException(request, response, null, new FileWorkflowException(400, "INVALID_INPUT")) == null) {
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            }
        });
    }

    /** 默认和仅 MySQL 模式只提供本机整体健康状态。未开放的路径保持 404，不出现框架的登录页或挑战。 */
    @Bean
    @Profile("!mysql | !https")
    SecurityFilterChain healthOnly(HttpSecurity http) throws Exception {
        return common(http)
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/actuator/health").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(failures -> failures
                        .authenticationEntryPoint((request, response, failure) ->
                                response.setStatus(HttpServletResponse.SC_NOT_FOUND))
                        .accessDeniedHandler((request, response, failure) ->
                                response.setStatus(HttpServletResponse.SC_NOT_FOUND)))
                .build();
    }

    /** 禁止用容器会话、表单或 Basic 作为另一条认证路径，退出和续期均由原会话接口处理。 */
    private static HttpSecurity common(HttpSecurity http) throws Exception {
        return http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                // 业务写操作必须显式携带 Bearer。使用 Cookie 的两个入口另由过滤器逐次强制同源，
                // 取验证码和密码登录也保留原 Origin 规则，不额外建立 Servlet 会话签发 CSRF 令牌。
                .csrf(csrf -> csrf.disable())
                // 本机还有单独的 HTTP 健康联调端口，不能因一个 HTTPS 工作台强制整个 localhost 升级。
                .headers(headers -> headers.httpStrictTransportSecurity(hsts -> hsts.disable()));
    }
}
