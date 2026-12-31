package com.miyu.backend.security;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/** 用操作系统分配的回环端口检查仅健康联调模式，不接触任何数据库或私有账号。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("framework")
class SessionAuthenticationTests {
    @Autowired ApplicationContext application;
    @LocalServerPort int port;

    /** 新依赖不能自动生成一套账号、登录页或 HTTP Basic 入口。健康联调仍只提供整体状态。 */
    @Test
    void keepsFrameworkModeHealthOnly() throws Exception {
        assertThat(application.getBeansOfType(SecurityFilterChain.class)).containsOnlyKeys("healthOnly");
        assertThat(application.getBeansOfType(UserDetailsService.class)).isEmpty();
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            for (String path : List.of("/login", "/api/v1/me", "/api/v1/auth/login", "/actuator/env")) {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(5));
                if (path.endsWith("/auth/login")) request.POST(HttpRequest.BodyPublishers.noBody());
                var reply = client.send(request.build(), HttpResponse.BodyHandlers.discarding());
                assertThat(reply.statusCode()).isEqualTo(404);
                for (String header : List.of("Location", "WWW-Authenticate", "Set-Cookie")) {
                    assertThat(reply.headers().firstValue(header)).isEmpty();
                }
            }
        }
    }
}
