package com.miyu.backend.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 复用 workspace_check.py --catalog 建立的隔离目录，验证角色菜单、资料和阅读权限。业务操作随测试事务回滚。 */
@ActiveProfiles({"mysql", "https"})
@EnabledIfEnvironmentVariable(named = "MIYU_ISOLATED_WORKSPACE", matches = "true")
@SpringBootTest(properties = {"miyu.https.demo=true", "server.ssl.enabled=false"})
@Transactional
class KnowledgeMenuAcceptance {
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @MockitoSpyBean LoginCaptchas captchas;
    MockMvc http;

    /** 切换已保存的角色菜单，再从目录和问答两处验证具体文档的访问资格。 */
    @Test
    void menusTrackSavedRoleAndCatalogsRequireDocumentRights() throws Exception {
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
        // 使用项目的测试验证码夹具，仍通过正常 MVC 身份校验建立五个独立会话。
        doReturn("N3Q7").when(captchas).newAnswer();
        var tokens = new java.util.HashMap<String, String>();
        for (var item : Map.of("jw","OWNER","js","APPLICANT","sp","ADMIN","gl","SUPERADMIN","sj","AUDITOR").entrySet()) {
            String token = login(item.getKey(), item.getValue());
            tokens.put(item.getKey(), token);
            var menus = send(get("/api/v1/me").header("Authorization",token), 200).get("menus");
            var scopes = send(get("/api/v1/knowledge-bases").header("Authorization",token), 200);
            assertThat(strings(menus)).doesNotContain("TEAM_KNOWLEDGE");
            // 教务资料员拥有功能和菜单，验收夹具只将教师加入阅读范围。管理员只有维护资格。
            boolean reader = item.getKey().equals("js");
            boolean manager = item.getKey().equals("gl") || item.getKey().equals("sp");
            assertThat(strings(menus).contains("CAMPUS_KNOWLEDGE")).isEqualTo(!item.getKey().equals("sj"));
            assertThat(scopes.size()).isEqualTo(reader || manager ? 1 : 0);
            if (reader || manager) {
                var scope = scopes.get(0);
                assertThat(scope.get("id").asString()).isEqualTo("hutb-public");
                assertThat(scope.get("name").asString()).isEqualTo("湖南工商大学知识库");
                assertThat(scope.get("canRead").asBoolean()).isEqualTo(reader);
                assertThat(scope.get("manage").asBoolean()).isEqualTo(manager);
                assertThat(scope.has("advisor")).isFalse();
            }
            send(get(BASE + "/topics").header("Authorization",token), reader ? 200 : 404);
            send(get(BASE + "/management").header("Authorization",token), manager ? 200 : 403);
        }
        String manager = tokens.get("gl"), owner = tokens.get("jw"), teacher = tokens.get("js");
        var catalog = send(get("/api/v1/role-policies").header("Authorization",manager),200);
        assertThat(catalog.toString()).doesNotContain("TEAM_KNOWLEDGE");
        var role = catalog.get("roles").valueStream()
                .filter(entry -> entry.get("code").asString().equals("EMPLOYEE")).findFirst().orElseThrow();
        List<String> original = strings(role.get("menus"));
        var without = new ArrayList<>(original);
        without.remove("CAMPUS_KNOWLEDGE");
        var saved = save(manager,role,without);
        assertThat(strings(send(get("/api/v1/me").header("Authorization",owner),200).get("menus")))
                .doesNotContain("CAMPUS_KNOWLEDGE");
        save(manager,saved,original);
        assertThat(strings(send(get("/api/v1/me").header("Authorization",owner),200).get("menus")))
                .contains("CAMPUS_KNOWLEDGE");

        // 只用本地合成问法，确认同一资料版本能打开，撤销阅读资格后旧引用也必须被拒绝。
        var topics = send(get(BASE + "/topics").header("Authorization",teacher),200);
        assertThat(topics.size()).isEqualTo(14);
        var source = topics.get(0);
        // 让具备知识阅读资格的教师本人上传一个同题合成文件。即使他同时有两边的权限，
        // 普通文件也不能进入校方资料目录、问答、引用或校方资料详情接口。
        String marker = "合成文件隔离专用标记";
        byte[] privateBody = (source.get("question").asString() + marker).getBytes(StandardCharsets.UTF_8);
        var uploaded = send(multipart("/api/v1/files")
                .file(new MockMultipartFile("file", marker + ".txt", "text/plain", privateBody))
                .param("securityLevel", "CONFIDENTIAL").header("Authorization", teacher), 201);
        var ordinaryId = uploaded.get("id").asString();
        var ordinaryVersion = uploaded.get("currentVersionId").asString();
        assertThat(send(get(BASE + "/topics").header("Authorization", teacher), 200)).isEqualTo(topics);
        send(get(BASE + "/sources/" + ordinaryId + "/versions/" + ordinaryVersion)
                .header("Authorization", teacher), 404);
        var body = json.writeValueAsBytes(Map.of("question",source.get("question").asString()));
        var answer = send(post(BASE + "/questions").param("localOnly","true").header("Authorization",teacher)
                .contentType("application/json").content(body),200);
        assertThat(answer.get("status").asString()).isEqualTo("ANSWERED");
        assertThat(answer.toString()).doesNotContain(marker, ordinaryId, ordinaryVersion);
        var cited = answer.get("citations").get(0);
        assertThat(cited.get("fileId")).isEqualTo(source.get("fileId"));
        assertThat(cited.get("versionId")).isEqualTo(source.get("versionId"));
        String detail = BASE + "/sources/" + cited.get("fileId").asString() + "/versions/" + cited.get("versionId").asString();
        send(get(detail).header("Authorization",teacher),200);
        send(get(detail).header("Authorization",manager),404);
        // 已移除的路径即使由有效成员直接访问，也不能将问题送入当前问答服务。
        for (String old : List.of("campus-team", "reimbursement-demo")) {
            String path = "/api/v1/knowledge-bases/" + old;
            send(get(path + "/topics").header("Authorization",teacher),404);
            send(post(path + "/questions").header("Authorization",teacher).contentType("application/json").content(body),404);
        }
        var account = send(get("/api/v1/me").header("Authorization",teacher),200).get("id").asString();
        send(put(BASE + "/management/members/" + account).header("Authorization",manager)
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("enabled",false))),200);
        send(get(detail).header("Authorization",teacher),404);
        send(get(BASE + "/topics").header("Authorization", teacher), 404);
        send(post(BASE + "/questions").param("localOnly", "true").header("Authorization", teacher)
                .contentType("application/json").content(body), 404);
        // 反向证明撤销知识库资格没有动到上传者本人文件的直接访问权。
        var download = http.perform(get("/api/v1/files/" + ordinaryId + "/download")
                .secure(true).header("Authorization", teacher))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(download.getContentAsByteArray()).isEqualTo(privateBody);
        assertThat(send(get("/api/v1/knowledge-bases").header("Authorization",teacher),200).size()).isZero();
    }

    private static final String BASE = "/api/v1/knowledge-bases/hutb-public";

    private String login(String name, String account) throws Exception {
        var challenge = send(post("/api/v1/auth/captcha").header("Origin", "https://localhost:8443"), 200);
        var input = Map.of("loginName", name, "password", System.getenv("MIYU_DEMO_" + account),
                "captchaId", challenge.get("challengeId").asString(), "captchaAnswer", "n3q7");
        return "Bearer " + send(post("/api/v1/auth/login").contentType("application/json")
                .content(json.writeValueAsBytes(input)), 200).get("accessToken").asString();
    }

    private JsonNode save(String token, JsonNode role, List<String> menus) throws Exception {
        var body = new java.util.HashMap<String,Object>();
        body.put("version", role.get("version").asLong());
        body.put("permissions", strings(role.get("permissions")));
        body.put("menus", menus);
        var impact = send(post("/api/v1/role-policies/EMPLOYEE/preview").header("Authorization",token)
                .contentType("application/json").content(json.writeValueAsBytes(body)),200);
        body.put("impactKey",impact.get("impactKey").asString());
        return send(put("/api/v1/role-policies/EMPLOYEE").header("Authorization",token)
                .contentType("application/json").content(json.writeValueAsBytes(body)),200);
    }
    private List<String> strings(JsonNode values) { return values.valueStream().map(JsonNode::asString).toList(); }
    private JsonNode send(AbstractMockHttpServletRequestBuilder<?> request, int expected) throws Exception {
        var result = http.perform(request.secure(true).with(r -> { r.setServerPort(8443); return r; }))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(result.getContentAsByteArray());
    }
}
