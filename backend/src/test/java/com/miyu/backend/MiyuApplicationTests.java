package com.miyu.backend;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 通过本机 HTTP 验证真实 Tomcat 的端点配置。由系统分配测试端口，开发服务占用 8080 时也能运行。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("framework")
class MiyuApplicationTests {

    @LocalServerPort
    private int port;

    /** 健康检查只暴露服务整体状态，避免把内部组件信息返回给匿名访问者。 */
    @Test
    void healthReportsOnlyOverallStatus() throws IOException, InterruptedException {
        HttpResponse<String> response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
    }

    /** 直接访问管理入口和环境信息，确认未开放的接口不会被自动暴露。 */
    @Test
    void actuatorDiscoveryAndEnvironmentAreUnavailable() throws IOException, InterruptedException {
        assertThat(get("/actuator").statusCode()).isEqualTo(404);
        assertThat(get("/actuator/env").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
