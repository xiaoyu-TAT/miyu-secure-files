package com.miyu.backend.security;

import com.miyu.backend.storage.ClamAvScanner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static com.miyu.backend.storage.ClamAvScanner.Verdict.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 仅由 scan_examples.py 在一次性项目副本编译。受控返回三种引擎判定，覆盖旧版在规则变更后被拒绝的情境。
 * 此处测量 HTTP 层、数据库、私有存储和审计，真实引擎命中由独立的 FileWorkflowTests 记录。
 */
@ActiveProfiles({"mysql","https"})
@SpringBootTest(properties={"server.ssl.enabled=false","miyu.https.demo=true"})
class ScanExamples {
    @Autowired WebApplicationContext context;
    @Autowired LocalSessions sessions;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @MockitoBean ClamAvScanner scanner;
    private MockMvc mvc;
    private String who;
    private static final String PATH = "/api/v1/files";
    private static final byte[] FIRST = "合成第一份".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEXT = "合成第二份".getBytes(StandardCharsets.UTF_8);

    @BeforeEach void prepare() {
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
        who = "Bearer " + sessions.login("jw", null, System.getenv("MIYU_DEMO_OWNER"),
                false, UUID.randomUUID(), "127.0.0.1").body().accessToken();
    }

    /** 不把请求或响应转储到报告。通过真实业务追踪号回查已提交的审计行。 */
    private JsonNode send(AbstractMockHttpServletRequestBuilder<?> req, int expected, String action) throws Exception {
        var response = mvc.perform(req.secure(true).header("Authorization",who))
                .andExpect(status().is(expected)).andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        if (expected != 201) {
            String code = expected == 422 ? "FILE_THREAT_DETECTED" : "FILE_SCAN_UNAVAILABLE";
            String outcome = expected == 422 ? "DENIED" : "FAILURE";
            String trace = response.getHeader("X-Request-Id");
            assertThat(body.path("code").asString()).isEqualTo(code);
            assertThat(body.path("requestId").asString()).isEqualTo(trace);
            assertThat(body.path("message").asString()).contains("安全检测");
            assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action=? AND outcome=? AND reason_code=?")
                    .params(trace,action,outcome,code).query(Integer.class).single()).isOne();
        }
        return body;
    }

    private MockMultipartFile txt(byte[] bytes) {
        return new MockMultipartFile("file", UUID.randomUUID()+".txt", "text/plain", bytes);
    }

    /** 逐次比较全库文件数、版本数、配额用量、对象总数与当前指针，避免只根据按钮或 HTTP 码判断。 */
    private String snapshot(String id) throws Exception {
        try (var paths=Files.walk(Path.of(System.getenv("MIYU_FILE_STORAGE_DIRECTORY")))) {
            return db.sql("""
                    SELECT CONCAT((SELECT COUNT(*) FROM file_entries),':',COUNT(*),':',SUM(size_bytes),':',
                                  (SELECT current_version_id FROM file_entries WHERE id=?)) FROM file_versions
                    """).param(id).query(String.class).single() + ":" + paths.filter(Files::isRegularFile).count();
        }
    }

    private void fixture(ClamAvScanner.Verdict decision, int expected) throws Exception {
        when(scanner.inspect(any(byte[].class))).thenReturn(CLEAN);
        var file=send(multipart(PATH).file(txt(FIRST)).param("securityLevel","INTERNAL"),201,"FILE_UPLOAD");
        String id=file.path("id").asString();
        String first=file.path("currentVersionId").asString();
        String versions=PATH+"/"+id+"/versions";
        String next=send(multipart(versions).file(txt(NEXT)).param("expectedCurrentVersionId",first),
                201,"FILE_VERSION_UPLOADED").path("id").asString();
        String baseline=snapshot(id);
        assertThat(baseline).contains(next);
        when(scanner.inspect(any(byte[].class))).thenReturn(decision);
        send(multipart(PATH).file(txt(NEXT)).param("securityLevel","INTERNAL"),expected,"FILE_UPLOAD");
        assertThat(snapshot(id)).isEqualTo(baseline);
        send(multipart(versions).file(txt(NEXT)).param("expectedCurrentVersionId",next),expected,"FILE_VERSION_UPLOADED");
        assertThat(snapshot(id)).isEqualTo(baseline);
        String restore=versions+"/"+first+"/restorations";
        String input="{\"expectedCurrentVersionId\":\""+next+"\"}";
        send(post(restore).contentType("application/json").content(input),expected,"FILE_VERSION_RESTORED");
        assertThat(snapshot(id)).isEqualTo(baseline);
        // 检测恢复后，仅手工发起的一次新请求才可推进版本，原始历史字节须重新进入检测。
        when(scanner.inspect(any(byte[].class))).thenAnswer(call -> {
            assertThat((byte[])call.getArgument(0)).isEqualTo(FIRST);
            return CLEAN;
        });
        var restored=send(post(restore).contentType("application/json").content(input),201,"FILE_VERSION_RESTORED");
        assertThat(restored.path("number").asInt()).isEqualTo(3);
        assertThat(restored.path("restoreFromId").asString()).isEqualTo(first);
    }

    @Test void blocksAllWrites() throws Exception { fixture(BLOCKED,422); }
    @Test void failsClosedOnAllWrites() throws Exception { fixture(UNAVAILABLE,503); }
}
