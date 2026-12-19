package com.miyu.backend.security;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 对已导入的校园演示准备库检查侧栏配置、目录和问答。业务操作随测试事务回滚。 */
@ActiveProfiles({"mysql", "https"})
@EnabledIfEnvironmentVariable(named = "MIYU_VERIFY_KNOWLEDGE_MENUS", matches = "true")
@SpringBootTest(properties = {"miyu.https.demo=true", "miyu.https.knowledge-demo=true",
        "miyu.knowledge.hutb-enabled=true", "server.ssl.enabled=false"})
@Transactional
class KnowledgeMenuAcceptance {
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @MockitoSpyBean LoginCaptchas captchas;
    MockMvc http;

    /** 切换已保存的角色菜单，再从目录和问答两处验证具体文档的访问资格。 */
    @Test
    void menusTrackSavedRoleAndCatalogsRequireDocumentRights() throws Exception {
        http = MockMvcBuilders.webAppContextSetup(context).build();
        // 使用项目的测试验证码夹具，仍通过正常 MVC 身份校验建立五个独立会话。
        doReturn("N3Q7").when(captchas).newAnswer();
        var tokens = new java.util.HashMap<String, String>();
        for (var item : Map.of("jw","OWNER","js","APPLICANT","sp","ADMIN","gl","SUPERADMIN","sj","AUDITOR").entrySet()) {
            String token = login(item.getKey(), item.getValue());
            tokens.put(item.getKey(), token);
            var menus = send(get("/api/v1/me").header("Authorization",token), 200).get("menus");
            var scopes = send(get("/api/v1/knowledge-bases").header("Authorization",token), 200);
            if (item.getKey().equals("sj")) {
                assertThat(scopes.size()).isZero();
                assertThat(strings(menus)).doesNotContain("TEAM_KNOWLEDGE","CAMPUS_KNOWLEDGE");
                send(get("/api/v1/knowledge-bases/campus-team/topics").header("Authorization",token),404);
                continue;
            }
            assertThat(strings(menus)).contains("TEAM_KNOWLEDGE","CAMPUS_KNOWLEDGE");
            assertThat(scopes.size()).isEqualTo(2);
            var sources = send(get("/api/v1/knowledge-bases/campus-team/topics").header("Authorization",token),200);
            assertThat(sources.size()).isPositive();
            var source = sources.get(0);
            var answer = send(post("/api/v1/knowledge-bases/campus-team/questions").header("Authorization",token)
                    .contentType("application/json").content(json.writeValueAsBytes(Map.of("question",source.get("question").asString()))),200);
            assertThat(answer.get("status").asString()).isEqualTo("ANSWERED");
            assertThat(answer.get("citations").get(0).get("versionId").asString()).isEqualTo(source.get("versionId").asString());
            if (item.getKey().equals("jw") || item.getKey().equals("js")) {
                assertThat(send(get("/api/v1/knowledge-bases/hutb-public/topics").header("Authorization",token),200).size()).isPositive();
            } else {
                send(get("/api/v1/knowledge-bases/hutb-public/topics").header("Authorization",token),404);
                send(get("/api/v1/knowledge-bases/hutb-public/management").header("Authorization",token),200);
            }
        }
        // 管理员对资料员角色隐藏再打开菜单，同一登录会话应在两次 /me 请求中看到相应变化。
        String manager = tokens.get("gl"), owner = tokens.get("jw");
        var role = send(get("/api/v1/role-policies").header("Authorization",manager),200).get("roles")
                .valueStream().filter(entry -> entry.get("code").asString().equals("EMPLOYEE")).findFirst().orElseThrow();
        List<String> original = strings(role.get("menus"));
        var without = new ArrayList<>(original);
        without.remove("TEAM_KNOWLEDGE");
        var saved = save(manager,role,without);
        assertThat(strings(send(get("/api/v1/me").header("Authorization",owner),200).get("menus"))).doesNotContain("TEAM_KNOWLEDGE");
        save(manager,saved,original);
        assertThat(strings(send(get("/api/v1/me").header("Authorization",owner),200).get("menus"))).contains("TEAM_KNOWLEDGE");
    }

    /** 用同名演练原件的已知摘要同时核验详情、内联预览和下载，单有一条文件记录不足以通过。 */
    @Test
    void teacherCanPreviewAndDownloadRoleReviewOriginal() throws Exception {
        http = MockMvcBuilders.webAppContextSetup(context).build();
        doReturn("N3Q7").when(captchas).newAnswer();
        String token = login("js", "APPLICANT");
        String name = "人事与岗位交接 · 岗位调整权限复核.txt";
        String digest = "828fe846520dc46057df24745fe431903ec27540ec73d5bcdea4c0ab01f94fe5";
        var found = send(get("/api/v1/files").header("Authorization", token).param("q", name), 200).get("items");
        assertThat(found.size()).isEqualTo(1);
        String path = "/api/v1/files/" + found.get(0).get("id").asString();
        var detail = send(get(path).header("Authorization", token), 200);
        assertThat(detail.get("name").asString()).isEqualTo(name);
        assertThat(detail.get("sizeBytes").asLong()).isEqualTo(1226L);
        assertThat(detail.get("sha256").asString()).isEqualTo(digest);
        for (String action : List.of("preview", "download")) {
            var result = http.perform(get(path + "/" + action).header("Authorization", token)
                    .secure(true).with(r -> { r.setServerPort(8443); return r; }))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(result.getHeader("Content-Disposition")).startsWith(action.equals("preview") ? "inline" : "attachment");
            byte[] delivered = result.getContentAsByteArray();
            assertThat(delivered.length).as(action).isEqualTo(1226);
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(delivered)))
                    .as(action).isEqualTo(digest);
        }
    }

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
    private JsonNode send(MockHttpServletRequestBuilder request, int expected) throws Exception {
        var result = http.perform(request.secure(true).with(r -> { r.setServerPort(8443); return r; }))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(result.getContentAsByteArray());
    }
}
