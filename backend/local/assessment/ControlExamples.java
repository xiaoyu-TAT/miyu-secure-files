package com.miyu.backend.security;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 仅供 run_examples.py 在临时项目中按需编译。每个测试独立建会话，结束时回滚。
 * 验证的是既有业务规则及错误状态。MockMvc 模拟安全连接，传输由同文件 HTTPS 专项另验。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_CONTROL_EXAMPLES", matches = "true")
@ActiveProfiles({"mysql", "https"})
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=true"})
@Transactional
class ControlExamples {
    @Autowired WebApplicationContext context;
    @Autowired LocalSessions sessions;
    @Autowired ObjectMapper json;
    private MockMvc mvc;
    private static final String API = "/api/v1";
    private static final String KB = API + "/knowledge-bases/hutb-public";
    private static final String MANAGEMENT = KB + "/management";

    @BeforeEach
    void setUp() {
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    /** 使用一次性演示身份，复用项目会话服务。令牌只在当前测试内存中使用。 */
    private String session(String name, String role) {
        var result = sessions.login(name, null, System.getenv("MIYU_DEMO_" + role), false, UUID.randomUUID(), "127.0.0.1");
        return "Bearer " + result.body().accessToken();
    }

    /** 断言状态后才登记计数。业务标识不写入报告，明文路径在本进程内映射到契约操作名。 */
    private JsonNode send(String who, AbstractMockHttpServletRequestBuilder<?> req, int expected) throws Exception {
        String[] call = new String[2];
        var result = mvc.perform(req.secure(true).header("Authorization", who).with(sample -> {
            call[0] = sample.getMethod();
            call[1] = sample.getRequestURI();
            return sample;
        })).andExpect(status().is(expected)).andReturn().getResponse();
        ContractCounts.note("ControlExamples", call[0], call[1], result.getStatus());
        return result.getContentAsByteArray().length == 0 ? null : json.readTree(result.getContentAsByteArray());
    }

    /** 临时实例未装入本地分类器。入口关闭时，已有样例也不能提交推理。 */
    @Test
    void disabledLocalModelDoesNotAcceptFixtures() throws Exception {
        String owner = session("jw", "OWNER");
        send(owner, get(API + "/file-classification-fixtures/PUBLIC_NOTICE"), 404);
        send(owner, post(API + "/file-classification-suggestions").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("fixtureId", "PUBLIC_NOTICE"))), 404);
    }

    /** 改密前失败不改变会话，更新后两个旧会话都失效。仅操作本次临时数据库。 */
    @Test
    void changeRequiresValidInputAndRetiresBothSessions() throws Exception {
        String first = session("jw", "OWNER"), second = session("jw", "OWNER");
        String path = API + "/me/password";
        String old = System.getenv("MIYU_DEMO_OWNER");
        send(first, put(path).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("currentPassword", old, "newPassword", ""))), 400);
        send(first, get(API + "/file-capabilities"), 200);
        send(second, get(API + "/knowledge-bases"), 200);
        send(first, put(path).contentType("application/json").content(json.writeValueAsBytes(
                Map.of("currentPassword", old, "newPassword", UUID.randomUUID().toString()))), 204);
        send(first, get(API + "/file-capabilities"), 401);
        // 第二个页面使用旧会话重复提交时，必须在业务判断前重新认证。
        send(second, put(path).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("currentPassword", old, "newPassword", UUID.randomUUID().toString()))), 401);
        send(second, get(API + "/knowledge-bases"), 401);
    }

    /** 审计员与资料员的角色互不替代。不存在的告警使用合成业务编号，仅校验访问前置条件。 */
    @Test
    void workspacesKeepRoleBoundaries() throws Exception {
        String owner = session("jw", "OWNER"), auditor = session("sj", "AUDITOR");
        send(auditor, get(API + "/trash"), 403);
        send(auditor, post(API + "/folders").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("name", "合成目录", "securityLevel", "INTERNAL"))), 403);
        send(auditor, get(API + "/directory/users"), 403);
        send(auditor, get(API + "/shares"), 403);
        send(owner, get(API + "/audit-summary"), 403);
        send(auditor, get(API + "/audit-summary"), 200);
        send(owner, get(API + "/security-alerts/" + UUID.randomUUID()), 403);
    }

    /** 指定申请人只能申请，获得查看权后仍不能撤销所有者的授权。 */
    @Test
    void grantDoesNotConferManagementRights() throws Exception {
        String owner = session("jw", "OWNER"), member = session("js", "APPLICANT");
        String person = send(member, get(API + "/me"), 200).get("id").asString();
        var saved = upload(owner, person);
        String file = API + "/files/" + saved.get("id").asString();
        var favorite = json.writeValueAsBytes(Map.of("favorite", true));
        send(member, put(file + "/favorite").contentType("application/json").content(favorite), 403);
        send(session("sj", "AUDITOR"), post(file + "/access-requests").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("permissions", List.of("VIEW"), "reason", "合成验收"))), 404);
        var request = send(member, post(file + "/access-requests").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("permissions", List.of("VIEW"), "reason", "合成验收"))), 201);
        String detail = API + "/access-requests/" + request.get("id").asString();
        send(owner, get(detail), 404);
        send(member, get(detail), 200);
        send(member, post(detail + "/decisions").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("decision", "APPROVE", "expectedGrantPermissions", List.of("VIEW")))), 403);
        assertThat(send(member, get(detail), 200).get("status").asString()).isEqualTo("PENDING");
        String acl = file + "/acl";
        var granted = send(owner, post(acl).contentType("application/json").content(json.writeValueAsBytes(
                Map.of("subjectType", "USER", "subjectId", person, "permissions", List.of("VIEW")))), 201);
        String current = acl + "/" + granted.get("id").asString();
        send(member, put(file + "/favorite").contentType("application/json").content(favorite), 204);
        send(member, get(acl), 403);
        send(member, delete(current), 403);
        send(owner, get(acl), 200);
        send(owner, delete(current), 204);
        send(member, put(file + "/favorite").contentType("application/json").content(favorite), 403);
    }

    /** 合成正文与知识库临时语料完全分开。 */
    private JsonNode upload(String who, String person) throws Exception {
        return send(who, multipart(API + "/files").file(new MockMultipartFile("file", "合成复核.txt",
                "text/plain", "仅供本地测试".getBytes(StandardCharsets.UTF_8)))
                .param("securityLevel", "INTERNAL").param("requestApplicantId", person), 201);
    }

    /** 收件人与创建人对同一分享有不同职责，撤销一人的邀请后仍可由创建人关闭整条。 */
    @Test
    void recipientDoesNotManageAnInvitation() throws Exception {
        String owner = session("jw", "OWNER"), member = session("js", "APPLICANT");
        String who = send(member, get(API + "/me"), 200).get("id").asString();
        var saved = upload(owner, who);
        String file = saved.get("id").asString();
        String shares = API + "/shares";
        var data = json.writeValueAsBytes(Map.of("fileId", file, "audience", "INVITED", "permission", "PREVIEW",
                "expectedCurrentVersionId", saved.get("currentVersionId").asString(), "operationId", UUID.randomUUID().toString(),
                "inviteeIds", List.of(who), "expiresAt", Instant.now().plusSeconds(3600).toString()));
        send(member, post(shares).contentType("application/json").content(data), 403);
        var created = send(owner, post(shares).contentType("application/json").content(data), 201);
        String item = shares + "/" + created.get("id").asString();
        String recipient = item + "/invitees/" + who;
        // 仅在内存提取邀请标识，计数和报告使用契约操作名。终止前后均检查领取条件。
        String href = created.get("url").asString();
        String invitation = API + "/public/shares/" + href.substring(href.indexOf('#') + 1);
        assertThat(send(owner, get(shares), 200).path("total").asInt()).isOne();
        send(member, get(invitation), 200);
        send(member, get(item), 404);
        send(member, delete(item), 404);
        send(member, delete(recipient), 404);
        assertThat(send(owner, get(item), 200).has("url")).isFalse();
        send(owner, delete(recipient), 204);
        // 分享仍有效但个人邀请已撤销。实际发起领取，不能用检查链接的 GET 结果代替兑换拒绝。
        String redeem = invitation + "/sessions";
        var refused = send(member, post(redeem).contentType("application/json").content("{}"), 403);
        assertThat(refused.path("code").asString()).isEqualTo("SHARE_INVITATION_REVOKED");
        assertThat(refused.has("accessTicket")).isFalse();
        assertThat(send(owner, get(item), 200).get("usedAccessCount").asLong()).isZero();
        send(owner, delete(item), 204);
        send(member, get(invitation), 410);
        // 整条分享关闭后，整体终止优先于个人撤销。两次拒绝都不能签发临时凭证。
        var closed = send(member, post(redeem).contentType("application/json").content("{}"), 410);
        assertThat(closed.path("code").asString()).isEqualTo("SHARE_UNAVAILABLE");
        assertThat(closed.path("details").path("status").asString()).isEqualTo("REVOKED");
        assertThat(closed.has("accessTicket")).isFalse();
        send(owner, delete(API + "/files/" + file), 204);
    }

    /** 只导入临时目录的一份合成资料。清洗后无查询词时不出网，撤销成员后不再允许处理。 */
    @Test
    void campusAdministrationAndReadMembershipAreIndependent() throws Exception {
        String manager = session("gl", "SUPERADMIN"), teacher = session("js", "APPLICANT");
        String person = send(teacher, get(API + "/me"), 200).get("id").asString();
        String membership = MANAGEMENT + "/members/" + person;
        String sync = MANAGEMENT + "/import";
        send(teacher, post(sync), 403);
        assertThat(send(manager, post(sync), 200).get("added").asInt()).isOne();
        assertThat(send(manager, post(sync), 200).get("unchanged").asInt()).isOne();
        var docs = send(manager, get(MANAGEMENT), 200).get("documents");
        assertThat(docs.size()).isOne();
        String source = MANAGEMENT + "/sources/" + docs.get(0).get("id").asString()
                + "/versions/" + docs.get(0).get("versionId").asString();
        var publish = json.writeValueAsBytes(Map.of("published", true));
        var enable = json.writeValueAsBytes(Map.of("enabled", true));
        send(teacher, put(source).contentType("application/json").content(publish), 403);
        send(teacher, put(membership).contentType("application/json").content(enable), 403);
        assertThat(send(manager, put(source).contentType("application/json").content(publish), 200)
                .get("status").asString()).isEqualTo("PUBLISHED");
        send(manager, put(membership).contentType("application/json").content(enable), 200);
        assertThat(send(teacher, get(KB + "/topics"), 200).size()).isOne();
        var question = json.writeValueAsBytes(Map.of("question", "https://example.invalid/"));
        for (String phase : List.of("/web-results", "/web-summary")) {
            var answer = send(teacher, post(KB + phase).contentType("application/json").content(question), 200);
            assertThat(answer.get("status").asString()).isEqualTo("SKIPPED");
        }
        send(manager, put(membership).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("enabled", false))), 200);
        for (String phase : List.of("/web-results", "/web-summary")) {
            send(teacher, post(KB + phase).contentType("application/json").content(question), 404);
        }
    }
}
