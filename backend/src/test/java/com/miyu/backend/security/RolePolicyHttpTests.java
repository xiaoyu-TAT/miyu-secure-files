package com.miyu.backend.security;

import java.security.SecureRandom;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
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

/** 使用真实 MVC 拦截器、令牌、策略服务和 MySQL，验证同一登录会话在角色保存后的权限。 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles({"mysql","https"})
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=false"})
@Transactional
class RolePolicyHttpTests {
    @TempDir static Path uploadParts;
    @Autowired WebApplicationContext context;
    @Autowired Environment environment;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @MockitoSpyBean LoginCaptchas captchas;
    private final String department = UUID.randomUUID().toString();
    private final String role = "TEST_" + UUID.randomUUID();
    private final String manager = UUID.randomUUID().toString();
    private final String member = UUID.randomUUID().toString();
    private final String password = UUID.randomUUID().toString();
    private MockMvc http;
    private JdbcClient fixtures;

    @DynamicPropertySource
    static void localKeys(DynamicPropertyRegistry registry) {
        registry.add("miyu.https.parts", () -> uploadParts.toString());
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        registry.add("MIYU_SESSION_SIGNING_KEY", () -> Base64.getEncoder().encodeToString(bytes));
    }

    /** 建立具有不同角色的独立会话测试账号，供本轮策略变更使用。 */
    @BeforeTransaction
    void seedAccounts() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成配置测试组')").param(department).update();
        fixtures.sql("INSERT INTO roles (id, name) VALUES (?, '合成配置角色')").param(role).update();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (String account : List.of(member, manager)) {
            fixtures.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成账号', ?, ?, 'ACTIVE')
                    """).params(account, department, "user-" + account, account + "@example.invalid", hash).update();
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)")
                    .params(account, manager.equals(account) ? "SUPER_ADMIN" : role).update();
        }
        http = MockMvcBuilders.webAppContextSetup(context).build();
    }

    /** 清理本轮模拟账号和策略变更涉及的测试数据。 */
    @AfterTransaction
    void cleanFixtures() {
        fixtures.sql("DELETE FROM account_roles WHERE account_id IN (?,?)").params(member, manager).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id = ?").param(department).update();
        fixtures.sql("DELETE FROM roles WHERE id = ?").param(role).update();
        fixtures.sql("DELETE FROM departments WHERE id = ?").param(department).update();
    }

    /** 复用已登录会话修改菜单和功能权限，验证提交后旧会话也看到新策略。 */
    @Test
    void authenticatesAndChangesBothPolicyDimensionsForAnExistingSession() throws Exception {
        assertThat(send(post("/api/v1/auth/login").contentType("application/json").content(
                json.writeValueAsBytes(Map.of("email", "missing-at-sign", "password", password,
                        "captchaId", newChallenge(), "captchaAnswer", "N3Q7"))), 400).get("code").asString())
                .isEqualTo("INVALID_INPUT");
        send(get("/api/v1/role-policies"), 401);
        String admin = login(manager), user = login(member);
        send(get("/api/v1/role-policies").header("Authorization", user), 403);
        assertThat(send(get("/api/v1/role-policies").header("Authorization", admin), 200).get("roles").size())
                .isGreaterThanOrEqualTo(5);
        send(save("SUPER_ADMIN", 1, List.of(), List.of(), admin), 403);
        send(save(role, 1, List.of("MANAGE_ROLES"), List.of(), admin), 400);
        send(preview(role, 1, List.of("EXPORT_AUDIT"), List.of(), admin), 400);
        send(save(role, 1, List.of("UPLOAD_FILES"), List.of(), admin), 400);
        send(save(role, 1, List.of("REQUEST_ACCESS"), List.of(), admin), 400);
        send(save(role, 1, List.of("VIEW_AUDIT"), List.of("AUDIT_EVENTS"), user), 403);
        assertThat(send(get("/api/v1/me").header("Authorization", user), 200).get("menus").size()).isZero();
        send(get("/api/v1/audit-events").header("Authorization", user), 403);

        send(confirmed(role, 1, List.of("VIEW_AUDIT"), List.of("AUDIT_EVENTS"), admin), 200);
        var profile = send(get("/api/v1/me").header("Authorization", user), 200);
        assertThat(profile.get("menus").get(0).asString()).isEqualTo("AUDIT_EVENTS");
        assertThat(profile.get("permissions").get(0).asString()).isEqualTo("VIEW_AUDIT");
        send(get("/api/v1/audit-events").header("Authorization", user), 200);
        send(save(role, 1, List.of(), List.of(), admin), 409);
        send(confirmed(role, 2, List.of("VIEW_AUDIT"), List.of(), admin), 200);
        assertThat(send(get("/api/v1/me").header("Authorization", user), 200).get("menus").size()).isZero();
        send(get("/api/v1/audit-events").header("Authorization", user), 200);
        send(confirmed(role, 3, List.of(), List.of(), admin), 200);
        send(get("/api/v1/audit-events").header("Authorization", user), 403);
        send(confirmed(role, 4, List.of("MANAGE_FILES", "UPLOAD_FILES"), List.of("FILES"), admin), 200);
        var uploader = send(get("/api/v1/me").header("Authorization", user), 200).get("permissions");
        assertThat(uploader.get(0).asString()).isEqualTo("MANAGE_FILES");
        assertThat(uploader.get(1).asString()).isEqualTo("UPLOAD_FILES");
        send(confirmed(role, 5, List.of("MANAGE_FILES", "REQUEST_ACCESS"), List.of("FILES"), admin), 200);
        var applicant = send(get("/api/v1/me").header("Authorization", user), 200).get("permissions");
        assertThat(applicant.size()).isEqualTo(2);
        assertThat(applicant.get(1).asString()).isEqualTo("REQUEST_ACCESS");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE policy_role_id=? AND action='ROLE_POLICY_UPDATED'")
                .param(role).query(Integer.class).single()).isEqualTo(5);
    }

    /** 同一个管理员还持有目标角色。其平台角色已经具备所选能力，应只计一位实际获权成员。 */
    @Test
    void previewsEffectiveChangesAndRequiresConfirmationForThisDraft() throws Exception {
        fixtures.sql("INSERT INTO account_roles(account_id, role_id) VALUES (?,?)").params(manager,role).update();
        String admin = login(manager);
        String user = login(member);
        var rights = List.of("VIEW_AUDIT");
        var menus = List.of("AUDIT_EVENTS");
        send(preview(role,1,rights,menus,user),403);
        send(preview("SUPER_ADMIN",1,List.of(),List.of(),admin),403);
        var summary = send(preview(role,1,rights,menus,admin),200);
        assertThat(summary.get("accounts").asInt()).isEqualTo(2);
        assertThat(summary.get("gained").get("VIEW_AUDIT").asInt()).isOne();
        assertThat(summary.get("changedAccounts").asInt()).isOne();
        assertThat(summary.get("menuChanges").asInt()).isOne();
        assertThat(summary.get("endingShares").asInt()).isZero();
        assertThat(summary.toString()).doesNotContain(member,manager);
        var fingerprint = summary.get("impactKey").asString();
        assertThat(fingerprint).matches("[a-f0-9]{64}");
        assertThat(send(save(role,1,rights,menus,admin),409).get("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        var different = put("/api/v1/role-policies/{code}", role).header("Authorization",admin)
                .contentType("application/json").content(json.writeValueAsBytes(Map.of("version",1,
                        "permissions",rights, "menus",List.of(), "impactKey",fingerprint)));
        assertThat(send(different,409).get("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE policy_role_id=?")
                .param(role).query(Integer.class).single()).isZero();
        send(confirmed(role,1,rights,menus,admin),200);
        var hide = send(preview(role,2,rights,List.of(),admin),200);
        assertThat(hide.get("changedAccounts").asInt()).isZero();
        assertThat(hide.get("menuChanges").asInt()).isOne();
        assertThat(hide.get("endingShares").asInt()).isZero();
        assertThat(send(preview(role,1,rights,menus,admin),409).get("code").asString()).isEqualTo("ROLE_POLICY_CHANGED");
    }

    /** 用户名和邮箱能定位同一账号，每次登录只能按一种标识提交。 */
    @Test
    void usernameAndEmailResolveTheSameAccountAndRequireOneIdentifier() throws Exception {
        for (String identifier : List.of(" USER-" + member.toUpperCase(java.util.Locale.ROOT) + " ",
                member + "@example.invalid")) {
            var response = send(post("/api/v1/auth/login").contentType("application/json").content(
                    json.writeValueAsBytes(Map.of("loginName", identifier, "password", password,
                            "captchaId", newChallenge(), "captchaAnswer", "N3Q7"))), 200);
            assertThat(send(get("/api/v1/me").header("Authorization", "Bearer " + response.get("accessToken").asString()),
                    200).get("id").asString()).isEqualTo(member);
        }
        var ambiguous = Map.of("loginName", "user-" + member, "email", manager + "@example.invalid",
                "password", password, "captchaId", newChallenge(), "captchaAnswer", "N3Q7");
        assertThat(send(post("/api/v1/auth/login").contentType("application/json").content(json.writeValueAsBytes(ambiguous)),
                400).get("code").asString()).isEqualTo("INVALID_INPUT");
    }

    /** 先核对请求来源和一次性验证码，账号校验失败也不能重复提交原验证码。 */
    @Test
    void requiresSameOriginChallengeAndConsumesItBeforeCheckingCredentials() throws Exception {
        send(post("/api/v1/auth/captcha"), 403);
        send(post("/api/v1/auth/captcha").header("Origin", "https://example.invalid"), 403);
        LoginInput plain = new LoginInput(member + "@example.invalid", password, null, null);
        assertThat(loginFailure(plain, 400)).isEqualTo("INVALID_CAPTCHA");
        String id = newChallenge();
        assertThat(loginFailure(new LoginInput(plain.email, "incorrect-password", id, "n3q7"), 401))
                .isEqualTo("INVALID_CREDENTIALS");
        assertThat(loginFailure(new LoginInput(plain.email, password, id, "N3Q7"), 400))
                .isEqualTo("INVALID_CAPTCHA");
    }

    /** 登录测试请求体。不要在断言输出中打印整个对象。 */
    private record LoginInput(
            String email,         // 合成账号邮箱
            String password,      // 测试中仅用于提交的密码
            String captchaId,     // 本次签发的验证码编号
            String captchaAnswer  // 该验证码对应的合成答案
    ) {}

    /** 同一合成会话从登录到退出。只断言 Cookie 属性和等值关系，失败时也不输出凭证内容。 */
    @Test
    void protectsCookieOperationsAndRotatesRefreshCredentials() throws Exception {
        String origin = "https://localhost:8443";
        var login = post("/api/v1/auth/login").header("Origin", origin).contentType("application/json")
                .content(json.writeValueAsBytes(new LoginInput(member + "@example.invalid", password, newChallenge(), "N3Q7")));
        var issued = response(login, 200);
        var original = issued.getCookie("refreshToken");
        assertThat(original != null).isTrue();
        assertThat(original.isHttpOnly() && original.getSecure()).isTrue();
        assertThat(original.getPath()).isEqualTo("/api/v1/auth");
        assertThat(original.getAttribute("SameSite")).isEqualToIgnoringCase("Lax");
        assertThat(issued.getHeader("Cache-Control")).contains("no-store");

        // 拒绝缺失或不匹配来源时不能轮换凭证、撤销会话或返回新的 Set-Cookie。
        for (String action : List.of("refresh", "logout")) {
            for (String source : List.of("", "https://example.invalid")) {
                var request = post("/api/v1/auth/" + action).cookie(original);
                if (!source.isEmpty()) request.header("Origin", source);
                var denied = response(request, 403);
                assertThat(denied.containsHeader("Set-Cookie")).isFalse();
                assertThat(json.readTree(denied.getContentAsByteArray()).get("code").asString()).isEqualTo("FORBIDDEN");
            }
        }
        var refreshed = response(post("/api/v1/auth/refresh").header("Origin", origin).cookie(original), 200);
        var current = refreshed.getCookie("refreshToken");
        assertThat(current != null && !current.getValue().equals(original.getValue())).isTrue();
        // 续期与首次签发保持同样的浏览器约束，响应体中不提供续期凭据。
        assertThat(current.isHttpOnly() && current.getSecure()).isTrue();
        assertThat(current.getPath()).isEqualTo("/api/v1/auth");
        assertThat(current.getAttribute("SameSite")).isEqualToIgnoringCase("Lax");
        assertThat(refreshed.getHeader("Cache-Control")).contains("no-store");
        assertThat(json.readTree(refreshed.getContentAsByteArray()).has("refreshToken")).isFalse();
        response(post("/api/v1/auth/refresh").header("Origin", origin).cookie(original), 401);
        String bearer = "Bearer " + json.readTree(refreshed.getContentAsByteArray()).get("accessToken").asString();
        response(get("/api/v1/me").header("Authorization", bearer), 200);
        var cleared = response(post("/api/v1/auth/logout").header("Origin", origin).cookie(current), 204);
        assertThat(cleared.getCookie("refreshToken").getMaxAge()).isZero();
        response(get("/api/v1/me").header("Authorization", bearer), 401);
        response(post("/api/v1/auth/refresh").header("Origin", origin).cookie(current), 401);
    }

    /** 匿名拒绝也要带浏览器约束，防止只有登录成功路径得到保护。 */
    @Test
    void constrainsBrowserFeaturesAndFormSubmissionOnDeniedRequests() throws Exception {
        var denied = response(get("/api/v1/me"), 401);
        assertThat(denied.getHeader("Content-Security-Policy"))
                .contains("script-src 'self'", "frame-ancestors 'none'", "form-action 'self'", "object-src 'none'");
        assertThat(denied.getHeader("Permissions-Policy")).contains("camera=()", "microphone=()", "geolocation=()");
        assertThat(denied.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(denied.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(denied.getHeader("Cache-Control")).contains("no-store");
    }

    private String loginFailure(LoginInput input, int status) throws Exception {
        return send(post("/api/v1/auth/login").contentType("application/json").content(json.writeValueAsBytes(input)),
                status).get("code").asString();
    }

    private String newChallenge() throws Exception {
        // 固定答案仅注入当前测试中的绘图服务，领取、一次性验证和真实凭据校验都走 MVC。
        doReturn("N3Q7").when(captchas).newAnswer();
        var issued = send(post("/api/v1/auth/captcha").header("Origin", "https://localhost:8443"), 200);
        assertThat(issued.size()).isEqualTo(3);
        assertThat(issued.get("image").asString()).startsWith("data:image/png;base64,");
        return issued.get("challengeId").asString();
    }

    private String login(String account) throws Exception {
        return "Bearer " + send(post("/api/v1/auth/login").contentType("application/json").content(
                json.writeValueAsBytes(Map.of("email", " " + account + "@example.invalid ", "password", password,
                        "captchaId", newChallenge(), "captchaAnswer", "n3q7"))), 200)
                .get("accessToken").asString();
    }

    private MockHttpServletRequestBuilder preview(String code, long version, List<String> permissions, List<String> menus, String token) {
        return post("/api/v1/role-policies/{code}/preview", code).header("Authorization", token).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("version", version, "permissions", permissions, "menus", menus)));
    }

    /** 正常客户端先预览再确认。拒绝分支保留未核对的输入，覆盖错误优先级。 */
    private MockHttpServletRequestBuilder confirmed(String code, long version, List<String> permissions,
                                                     List<String> menus, String token) throws Exception {
        var summary = send(preview(code,version,permissions,menus,token),200);
        return put("/api/v1/role-policies/{code}", code).header("Authorization",token).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("version",version,"permissions",permissions,"menus",menus,
                        "impactKey",summary.get("impactKey").asString())));
    }

    private MockHttpServletRequestBuilder save(String code, long version, List<String> permissions, List<String> menus, String token) {
        return put("/api/v1/role-policies/{code}", code).header("Authorization", token).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("version", version, "permissions", permissions, "menus", menus)));
    }

    private JsonNode send(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        return json.readTree(response(request, expectedStatus).getContentAsByteArray());
    }

    private org.springframework.mock.web.MockHttpServletResponse response(
            MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        return http.perform(request.secure(true).with(r -> { r.setServerPort(8443); return r; }))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse();
    }
}
