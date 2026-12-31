package com.miyu.backend.security;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.ShareService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真 MySQL、真实登录过滤链和受控业务时间下的企业协作验收。每项新操作都有成功和拒绝请求。
 * 使用合成账号、随机文件密钥与临时目录，接口断言只读必要字段，禁止输出整份请求、响应或凭证。
 */
@EnabledIfEnvironmentVariable(named="MIYU_TEST_MYSQL",matches="true")
@ActiveProfiles({"mysql","https"})
@SpringBootTest(properties={"server.ssl.enabled=false","miyu.https.demo=false","miyu.retention.delay-ms=3600000",
        "miyu.integrity.delay-ms=3600000","miyu.search.delay-ms=3600000"})
@Transactional
class EnterpriseFlowTests {
    private static final String IP = "127.0.0.1";
    private static final Instant START = Instant.parse("2026-12-12T00:00:00Z");
    private static final Instant EXPIRY = START.plusSeconds(120);
    private static final String MARKER = "synthetic-content-" + UUID.randomUUID();
    private static final byte[] BODY = MARKER.getBytes(StandardCharsets.UTF_8);
    private static final byte[] FILE_KEY = randomKey();
    @TempDir static Path directory;

    @Autowired WebApplicationContext context;
    @Autowired Environment environment;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired LocalSessions sessions;
    @Autowired FileService files;
    @Autowired com.miyu.backend.service.LifecycleService lifecycle;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private ApprovalService approvalService;
    @Autowired ShareService shares;
    @Autowired com.miyu.backend.service.IntegrityService integrity;
    @Autowired com.miyu.backend.config.IntegrityDispatcher dispatcher;
    @Autowired com.miyu.backend.config.RetentionDispatcher retention;
    @MockitoBean Clock clock;
    @MockitoBean com.miyu.backend.search.ModelTransport model;
    @Autowired com.miyu.backend.search.SearchWorker searchWorker;
    @Autowired com.miyu.backend.search.AiProcessing aiProcessing;

    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID reader = UUID.randomUUID();
    private final UUID approver = UUID.randomUUID();
    private final UUID auditor = UUID.randomUUID();
    private final String password = UUID.randomUUID().toString();
    private JdbcClient fixtures;
    private MockMvc http;

    private static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        String signingKey = Base64.getEncoder().encodeToString(randomKey());
        properties.add("MIYU_SESSION_SIGNING_KEY", () -> signingKey);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(FILE_KEY));
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
        properties.add("miyu.https.parts", () -> directory.resolve("parts").toString());
    }

    /** 只有建立与移除合成账号需要迁移账号。业务数据、会话及审计使用应用账号，在测试事务结束时回滚。 */
    @BeforeTransaction
    void seedAccounts() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成正文验收组')").param(department.toString()).update();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (UUID id : List.of(owner, reader, approver, auditor)) {
            fixtures.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成验收账号', ?, ?, 'ACTIVE')
                    """).params(id.toString(), department.toString(), id.toString(), id + "@example.invalid", hash).update();
            String role = id.equals(approver) ? "ADMIN" : id.equals(auditor) ? "AUDITOR" : "EMPLOYEE";
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id.toString(), role).update();
        }
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    /** 清除本轮单独建立的合成账号，防止后续用例继承身份状态。 */
    @AfterTransaction
    void removeAccounts() {
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }

    private static RequestContext call(UUID account) {
        return new RequestContext(account, UUID.randomUUID(), IP);
    }

    /** 从真实会话服务取得签名身份，仅在内存中交给请求构造器。验证码另有登录接口测试。 */
    private Client login(UUID account) {
        var issued = sessions.login(null, account + "@example.invalid", password, false, UUID.randomUUID(), IP);
        return new Client(account, "Bearer " + issued.body().accessToken());
    }

    /** 把测试身份与本次会话绑定，审计断言只对照账号编号。 */
    private record Client(
            UUID account,         // 测试账号 ID
            String authorization  // 仅在请求中传递的认证头内容
    ) {
        @Override public String toString() { return "合成会话"; }
    }

    /** 统一真实请求入口。验收观察器仅在状态断言成功后记录操作、计数和返回码。 */
    private MockHttpServletResponse exchange(Client client, AbstractMockHttpServletRequestBuilder<?> request, int expected)
            throws Exception {
        return http.perform(request.secure(true).header("Authorization",client.authorization()))
                .andExpect(status().is(expected)).andReturn().getResponse();
    }

    private JsonNode send(Client client, AbstractMockHttpServletRequestBuilder<?> request, int expected) throws Exception {
        return json.readTree(exchange(client,request,expected).getContentAsByteArray());
    }

    private JsonNode submit(Client client, String path, Object payload, int expected) throws Exception {
        return send(client,post(path).contentType("application/json").content(json.writeValueAsBytes(payload)),expected);
    }

    private static String path(UUID file) { return "/api/v1/files/"+file; }
    private static final String REVIEWS="/api/v1/file-reviews";
    private static final String INVITES="/api/v1/workspace/invitations";
    private static final String PROPOSE="/api/v1/share-reviews";
    private static final String LEVEL="/api/v1/file-level-advice";
    private static final String ARCHIVES="/api/v1/workspace/archives";
    private static final String SHARED="/api/v1/public/shares/inbox.";
    private static final byte[] DETAILS="合成客户资料。联系电话 １３８－００００－００００".getBytes(StandardCharsets.UTF_8);

    private ShareService.Input invitation(FileInfo file, UUID recipient, String permission, String pin) {
        return new ShareService.Input(file.id(),"INVITED",List.of(recipient),permission,EXPIRY,1,true,pin,
                file.versionId(),UUID.randomUUID());
    }

    private JsonNode decide(Client reviewer, JsonNode item, String decision, String comment, int expected) throws Exception {
        return submit(reviewer,REVIEWS+"/"+item.get("id").asString()+"/decisions",
                Map.of("decision",decision,"expectedCurrentVersionId",item.get("versionId").asString(),"comment",comment),expected);
    }

    /** 三种旧入口分别复查，排除因分享额度耗尽或时间自然到期造成的假通过。 */
    @Test
    void escalatingVersionEndsDirectAndInvitedAccessTogether() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var manager=login(approver);
        var file=files.upload(call(owner),"合成对账.txt",BODY,"INTERNAL",reader);
        var url=path(file.id());
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var direct=shares.create(call(owner),invitation(file,reader,"DOWNLOAD",null));
        String inbox=SHARED+direct.share().id();
        assertThat(send(member,get(INVITES),200).path("total").asInt()).isOne();
        assertThat(send(member,get("/api/v1/dashboard"),200).path("receivedShares").asInt()).isOne();
        send(manager,get(inbox),404);
        send(member,get(inbox),200);
        var ticket=submit(member,inbox+"/sessions",Map.of(),201).path("accessTicket").asString();
        assertThat(send(member,get(INVITES),200).path("total").asInt()).isZero();
        assertThat(exchange(member,get(inbox+"/download").header("X-Share-Ticket",ticket),200).getContentAsByteArray()).isEqualTo(BODY);
        assertThat(exchange(member,get(url+"/download"),200).getContentAsByteArray()).isEqualTo(BODY);
        var sample=new MockMultipartFile("file","合成对账.txt","text/plain",DETAILS);
        var advice=send(creator,multipart(LEVEL).file(sample),200);
        assertThat(advice.path("suggestedSecurityLevel").asString()).isEqualTo("CONFIDENTIAL");
        assertThat(advice.toString()).doesNotContain("１３８","合成客户资料");
        send(login(auditor),multipart(LEVEL).file(sample),403);
        var denied=send(creator,multipart(url+"/versions").file(sample)
                .param("expectedCurrentVersionId",file.versionId().toString()),409);
        assertThat(denied.path("code").asString()).isEqualTo("LEVEL_CONFIRMATION_REQUIRED");
        assertThat(files.download(call(reader),file.id())).isEqualTo(BODY);
        assertThat(files.view(call(owner),file.id()).currentVersionId()).isEqualTo(file.versionId());
        send(creator,multipart(url+"/versions").file(sample).param("expectedCurrentVersionId",file.versionId().toString())
                .param("confirmedSecurityLevel","CONFIDENTIAL"),400);
        send(creator,multipart(url+"/versions").file(sample).param("expectedCurrentVersionId",file.versionId().toString())
                .param("expectedSecurityLevel","INTERNAL").param("confirmedSecurityLevel","CONFIDENTIAL"),201);
        assertThat(files.view(call(owner),file.id()).securityLevel()).isEqualTo("CONFIDENTIAL");
        assertThat(shares.detail(call(owner),direct.share().id()).revocationReason()).isEqualTo("LEVEL_RAISED");
        send(member,get(url+"/download"),403);
        send(member,get(url+"/versions/"+file.versionId()+"/download"),403);
        send(member,get(inbox+"/download").header("X-Share-Ticket",ticket),410);
        send(member,get("/api/v1/public/shares/"+direct.linkToken()),410);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action IN ('ACL_REVOKED','SHARE_REVOKED') AND reason_code='LEVEL_RAISED'")
                .param(file.id().toString()).query(Integer.class).single()).isEqualTo(2);
        assertThat(db.sql("SELECT COUNT(*) FROM file_versions WHERE file_id=? AND saved_level='CONFIDENTIAL' AND suggested_level='CONFIDENTIAL' AND JSON_CONTAINS(level_reasons,JSON_QUOTE('MOBILE_PATTERN'))")
                .param(file.id().toString()).query(Integer.class).single()).isOne();
        // 完成新一轮审批不使旧邀请重新生效。
        var req=accessRequests.request(call(reader),file.id(),true,true,"重新对账");
        approvalService.decide(call(approver),req,true,EXPIRY,null,null,Set.of("VIEW","DOWNLOAD"));
        assertThat(files.download(call(reader),file.id())).isEqualTo(DETAILS);
        send(member,get(inbox+"/download").header("X-Share-Ticket",ticket),410);
    }

    /** 机密审批不能产生提前领取、明文回放或额外的直接下载授权。 */
    @Test
    void confidentialInvitationRequiresIndependentApprovalAndStillChecksRecipient() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var manager=login(approver);
        var file=files.upload(call(owner),"合成报价.txt",DETAILS,"CONFIDENTIAL",null);
        String pin=UUID.randomUUID().toString();
        var invite=invitation(file,reader,"PREVIEW",pin);
        var payload=Map.of("share",invite,"reason","核对报价");
        assertThat(submit(creator,"/api/v1/shares",invite,422).path("code").asString()).isEqualTo("SHARE_REVIEW_REQUIRED");
        var item=submit(creator,PROPOSE,payload,201);
        assertThat(item.path("status").asString()).isEqualTo("PENDING");
        assertThat(item.toString()).doesNotContain(pin,"passwordHash","linkToken","accessTicket");
        submit(creator,PROPOSE,payload,409);
        submit(creator,PROPOSE,Map.of("share",invite,"reason"," "),400);
        var receipt=send(creator,get(REVIEWS).param("scope","MINE").param("operationId",invite.operationId().toString()),200);
        assertThat(receipt.path("total").asInt()).isOne();
        assertThat(send(member,get(REVIEWS).param("scope","MINE"),200).path("total").asInt()).isZero();
        send(member,get(REVIEWS).param("scope","PENDING"),403);
        assertThat(send(manager,get(REVIEWS).param("scope","PENDING"),200).at("/items/0/id")).isEqualTo(item.get("id"));
        assertThat(send(member,get(INVITES),200).path("total").asInt()).isZero();
        assertThat(send(manager,get("/api/v1/dashboard"),200).path("pendingFileReviews").asInt()).isOne();
        assertThat(shares.list(call(owner),null,1,5).total()).isZero();
        decide(manager,item,"REJECT"," ",400);
        var approved=decide(manager,item,"APPROVE","已核对",200);
        decide(manager,item,"APPROVE","已核对",409);
        assertThat(approved.toString()).doesNotContain(pin,"passwordHash","url","linkToken");
        assertThat(approved.path("permission").asString()).isEqualTo("PREVIEW");
        assertThat(approved.get("expiresAt")).isEqualTo(item.get("expiresAt"));
        assertThat(approved.at("/invitees/0/id").asString()).isEqualTo(reader.toString());
        String inbox=SHARED+approved.path("shareId").asString();
        var notices=send(member,get(INVITES),200);
        assertThat(notices.toString()).doesNotContain(pin,"合成报价","passwordHash","linkToken","accessTicket");
        assertThat(notices.path("total").asInt()).isOne();
        send(manager,get(inbox),404);
        send(login(auditor),get(INVITES),403);
        submit(member,inbox+"/sessions",Map.of("password","无效演示口令"),403);
        var ticket=submit(member,inbox+"/sessions",Map.of("password",pin),201).path("accessTicket").asString();
        exchange(member,get(inbox+"/preview").header("X-Share-Ticket",ticket),200);
        send(member,get(inbox+"/download").header("X-Share-Ticket",ticket),403);
        send(member,get(path(file.id())+"/download"),404);
        assertThat(shares.list(call(owner),null,1,5).total()).isOne();
        assertThat(db.sql("SELECT COUNT(*) FROM file_reviews WHERE file_id=? AND password_hash IS NOT NULL")
                .param(file.id().toString()).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE file_review_id=? AND action='SHARE_REVIEW_APPROVED' AND actor_id=? AND share_id=?")
                .params(item.path("id").asString(),approver.toString(),approved.path("shareId").asString()).query(Integer.class).single()).isOne();
    }


    /** 入库限制独立于是否请求建议。降级待审时保留较严级别，拒绝、错误版本与重复批准不改变文件。 */
    @Test
    void loweringNeedsReviewedSavedVersionAndRecordsReason() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var manager=login(approver);
        var member=login(reader);
        var input=new MockMultipartFile("file","合成工资.txt","text/plain",DETAILS);
        var refusal=send(creator,multipart("/api/v1/files").file(input).param("securityLevel","INTERNAL"),422);
        assertThat(refusal.path("code").asString()).isEqualTo("CLASSIFICATION_REVIEW_REQUIRED");
        assertThat(files.usedBytes(call(owner))).isZero();
        var file=files.upload(call(owner),"合成工资.txt",DETAILS,"RESTRICTED",null);
        var path=path(file.id())+"/classification-reviews";
        var proposal=Map.of("expectedCurrentVersionId",file.versionId(),"reason","合成演示误标","expectedSecurityLevel","RESTRICTED","targetLevel","CONFIDENTIAL",
                "operationId",UUID.randomUUID());
        submit(member,path,proposal,404);
        var item=submit(creator,path,proposal,201);
        submit(creator,path,proposal,409);
        submit(creator,"/api/v1/shares",invitation(file,reader,"PREVIEW",null),422);
        submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","核对"),422);
        assertThat(files.view(call(owner),file.id()).securityLevel()).isEqualTo("RESTRICTED");
        var denial=decide(manager,item,"REJECT","仍有敏感数据",200);
        assertThat(denial.path("comment").asString()).isEqualTo("仍有敏感数据");
        assertThat(files.view(call(owner),file.id()).securityLevel()).isEqualTo("RESTRICTED");
        assertThat(send(creator,get("/api/v1/dashboard"),200).path("reviewUpdates").asInt()).isOne();
        var second=submit(creator,path,Map.of("expectedCurrentVersionId",file.versionId(),"reason","安全组已复核","expectedSecurityLevel","RESTRICTED","targetLevel","CONFIDENTIAL",
                "operationId",UUID.randomUUID()),201);
        submit(manager,REVIEWS+"/"+second.get("id").asString()+"/decisions",
                Map.of("decision","APPROVE","expectedCurrentVersionId",UUID.randomUUID()),409);
        decide(manager,second,"APPROVE","",200);
        decide(manager,second,"APPROVE","",409);
        assertThat(files.view(call(owner),file.id()).securityLevel()).isEqualTo("CONFIDENTIAL");
        assertThat(db.sql("SELECT saved_level FROM file_versions WHERE id=?")
                .param(file.versionId().toString()).query(String.class).single()).isEqualTo("RESTRICTED");
        assertThat(approvalService.acl(call(owner),file.id())).isEmpty();

        // 版本号未变，但另一名负责人已降档，旧页面不能把原密级重新写回或按旧判断继续降档。
        var stale = submit(creator,path,Map.of("expectedCurrentVersionId",file.versionId(),"reason","复核",
                "expectedSecurityLevel","RESTRICTED","targetLevel","INTERNAL","operationId", UUID.randomUUID()),409);
        assertThat(stale.path("code").asString()).isEqualTo("VERSION_CHANGED");
        var obsolete = send(creator,multipart(path(file.id())+"/versions")
                .file(new MockMultipartFile("file",file.name(),"text/plain",BODY))
                .param("expectedCurrentVersionId",file.versionId().toString())
                .param("confirmedSecurityLevel","RESTRICTED").param("expectedSecurityLevel","RESTRICTED"),409);
        assertThat(obsolete.path("code").asString()).isEqualTo("VERSION_CHANGED");
        // 对照组，新提交的待审单在换版后不能用于降低新内容。
        var third=submit(creator,path,Map.of("expectedCurrentVersionId",file.versionId(),"reason","修订","expectedSecurityLevel","CONFIDENTIAL","targetLevel","INTERNAL",
                "operationId",UUID.randomUUID()),201);
        lifecycle.upload(call(owner),file.id(),file.versionId(),file.name(),BODY,"修订说明");
        decide(manager,third,"APPROVE","",409);
        assertThat(files.view(call(owner),file.id()).securityLevel()).isEqualTo("CONFIDENTIAL");
    }

    /** 同一个人拥有多个岗位时仍禁止审批自己的申请或批准自己领取。期限从最初提交计算。 */
    @Test
    void rejectionWithdrawalConflictAndExpiryNeverIssueAnInvitation() throws Exception {
        when(clock.instant()).thenReturn(START);
        // 附加审批角色，排除仅因角色不够而拒绝。收件人即使切到审批视图也看不到本单。
        for (UUID id:List.of(owner,reader)) {
            fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'ADMIN')").param(id.toString()).update();
        }
        var creator=login(owner);
        var member=login(reader);
        var manager=login(approver);
        var file=files.upload(call(owner),"合成例会.txt",DETAILS,"CONFIDENTIAL",null);
        var first=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"DOWNLOAD",null),"reason","报表核对"),201);
        String url=REVIEWS+"/"+first.get("id").asString();
        send(member,delete(url),404);
        exchange(creator,delete(url),204);
        send(creator,delete(url),409);
        decide(manager,first,"APPROVE","",409);
        var next=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"DOWNLOAD",null),"reason","核对"),201);
        assertThat(send(member,get(REVIEWS).param("scope","PENDING"),200).get("total").asInt()).isZero();
        decide(creator,next,"APPROVE","",403);
        decide(member,next,"APPROVE","",403);
        decide(manager,next,"REJECT","改用脱敏稿",200);
        assertThat(send(creator,get(REVIEWS).param("scope","MINE"),200).get("items").toString()).contains("改用脱敏稿");
        var expiring=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"DOWNLOAD",UUID.randomUUID().toString()),
                "reason","等待超时"),201);
        when(clock.instant()).thenReturn(EXPIRY);
        decide(manager,expiring,"APPROVE","",409);
        verifyExpired(expiring);
        assertThat(send(manager,get(REVIEWS).param("scope","PENDING"),200).path("total").asInt()).isZero();
        assertThat(shares.list(call(owner),null,1,10).total()).isZero();
        assertThat(send(member,get(INVITES),200).path("total").asInt()).isZero();
    }

    /** 额度用尽但仍有有效临时凭证时，到期也不得再取件。演练先等到截止，再显式触发自动归档。 */
    @Test
    void retentionBlocksAtDeadlineAndArchivesOnceEvenAfterTrash() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var file=files.upload(call(owner),"合成归档.txt",BODY,"INTERNAL",reader);
        var url=path(file.id())+"/retention";
        send(member,get(url),404);
        send(login(auditor),get(ARCHIVES),403);
        var initial=send(creator,get(url),200);
        assertThat(initial.path("retentionUntil").isNull()).isTrue();
        var at=START.plusSeconds(10);
        var plan=Map.of("expectedCurrentVersionId",file.versionId(),"revision",0,"retentionUntil",at);
        send(creator,put(url).contentType("application/json").content(json.writeValueAsBytes(
                Map.of("expectedCurrentVersionId",file.versionId(),"revision",0))),400);
        send(member,put(url).contentType("application/json").content(json.writeValueAsBytes(plan)),404);
        var saved=send(creator,put(url).contentType("application/json").content(json.writeValueAsBytes(plan)),200);
        assertThat(saved.get("revision").asInt()).isOne();
        send(creator,put(url).contentType("application/json").content(json.writeValueAsBytes(plan)),409);
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var share=shares.create(call(owner),invitation(file,reader,"DOWNLOAD",null));
        String link=SHARED+share.share().id();
        var claim=submit(member,link+"/sessions",Map.of(),201);
        assertThat(Instant.parse(claim.get("validUntil").asString())).isEqualTo(at);
        String ticket=claim.get("accessTicket").asString();
        var task=integrity.submit(call(owner),file.id());
        long before=files.usedBytes(call(owner));
        when(clock.instant()).thenReturn(at.minusNanos(1000));
        assertThat(files.download(call(reader),file.id())).isEqualTo(BODY);
        when(clock.instant()).thenReturn(at);
        send(member,get(path(file.id())+"/download"),404);
        send(creator,get(path(file.id())+"/download"),404);
        send(member,get(link+"/download").header("X-Share-Ticket",ticket),410);
        assertThat(send(creator,get(ARCHIVES),200).path("total").asInt()).isZero();
        retention.dispatch();
        retention.dispatch();
        assertThat(send(creator,get(ARCHIVES),200).path("total").asInt()).isOne();
        assertThat(send(member,get(ARCHIVES),200).path("total").asInt()).isZero();
        assertThat(files.usedBytes(call(owner))).isEqualTo(before);
        assertThat(db.sql("SELECT reason_code FROM integrity_checks WHERE id=?")
                .param(task.id().toString()).query(String.class).single()).isEqualTo("FILE_ARCHIVED");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE action='FILE_ARCHIVED' AND target_id=? AND actor_id IS NULL")
                .param(file.id().toString()).query(Integer.class).single()).isOne();
        assertThat(shares.detail(call(owner),share.share().id()).revocationReason()).isEqualTo("FILE_ARCHIVED");
        assertThat(db.sql("SELECT COUNT(*) FROM file_acl WHERE file_id=? AND revoked_at IS NULL")
                .param(file.id().toString()).query(Integer.class).single()).isZero();

        var second=files.upload(call(owner),"合成已回收.txt",BODY,"INTERNAL",null);
        send(creator,put(path(second.id())+"/retention").contentType("application/json").content(json.writeValueAsBytes(
                Map.of("expectedCurrentVersionId",second.versionId(),"revision",0,"retentionUntil",at.plusSeconds(2)))),200);
        lifecycle.trash(call(owner),second.id(),null);
        when(clock.instant()).thenReturn(at.plusSeconds(2));
        assertThatThrownBy(() -> lifecycle.restore(call(owner),second.id(),false,null,null,null))
                .isInstanceOf(com.miyu.backend.exception.FileWorkflowException.class);
        retention.dispatch();
        assertThat(send(creator,get(ARCHIVES),200).path("total").asInt()).isEqualTo(2);
    }


    /** 滚动窗口不计入预览、拒绝和其他人的下载。新命中必须让旧处置表单失效。 */
    @Test
    void downloadsCombineThreeSourcesAndPreserveIndependentAlertHistory() throws Exception {
        when(clock.instant()).thenReturn(START);
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'SUPER_ADMIN')").param(approver.toString()).update();
        var ownerClient=login(owner);
        var member=login(reader);
        var file=files.upload(call(owner),"合成月报.txt",BODY,"INTERNAL",null);
        var url=path(file.id());
        send(member,get(url+"/download"),404);
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        lifecycle.upload(call(owner),file.id(),file.versionId(),file.name(),BODY,"月报二版");
        var updated=files.view(call(owner),file.id());
        var invite=new ShareService.Input(file.id(),"INVITED",List.of(reader),"DOWNLOAD",EXPIRY,1,true,null,
                updated.currentVersionId(),UUID.randomUUID());
        var shared=shares.create(call(owner),invite);
        String link=SHARED+shared.share().id();
        String ticket=submit(member,link+"/sessions",Map.of(),201).get("accessTicket").asString();
        for (int i=0;i<8;i++) files.download(call(reader),file.id());
        exchange(member,get(url+"/versions/"+file.versionId()+"/download"),200);
        exchange(member,get(url+"/preview"),200);
        exchange(ownerClient,get(url+"/download"),200);
        assertThat(integrity.alerts(call(auditor),null,null,file.id(),1,10).total()).isZero();
        exchange(member,get(link+"/download").header("X-Share-Ticket",ticket),200);
        var alert=integrity.alerts(call(auditor),null,null,file.id(),1,10).items().getFirst();
        assertThat(alert.type()).isEqualTo("DOWNLOAD_VOLUME");
        assertThat(alert.downloadActorId()).isEqualTo(reader);
        assertThat(alert.downloadCount()).isEqualTo(10);
        assertThat(alert.windowSeconds()).isEqualTo(300);
        files.download(call(reader),file.id());
        var repeated=integrity.alert(call(auditor),alert.id());
        assertThat(repeated.occurrences()).isEqualTo(2);
        assertThat(repeated.downloadCount()).isEqualTo(11);
        assertThatThrownBy(() -> integrity.handle(call(approver),alert.id(),"RESOLVED","旧结论",alert.revision()))
                .isInstanceOf(com.miyu.backend.exception.FileWorkflowException.class);
        integrity.handle(call(approver),alert.id(),"RESOLVED","已核对月份",repeated.revision());
        files.download(call(reader),file.id());
        assertThat(integrity.alerts(call(auditor),null,null,file.id(),1,10).total()).isEqualTo(2);
        assertThat(integrity.alert(call(auditor),alert.id()).status()).isEqualTo("RESOLVED");
        assertThat(files.view(call(owner),file.id()).integrityStatus()).isEqualTo("VERIFIED");
    }

    /** 恰好一分钟之前的下载不属于当前窗口。更严格的统计按账号区分，不能以版本去重。 */
    @Test
    void sensitiveThresholdUsesRollingTimeAndSeparatesAccounts() {
        when(clock.instant()).thenReturn(START);
        var file=files.upload(call(owner),"合成机密.txt",DETAILS,"CONFIDENTIAL",null);
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        files.download(call(owner),file.id());
        when(clock.instant()).thenReturn(START.plusSeconds(60));
        for (int i=0;i<2;i++) {
            files.download(call(owner),file.id());
            files.download(call(reader),file.id());
        }
        assertThat(integrity.alerts(call(auditor),null,null,file.id(),1,10).total()).isZero();
        files.download(call(owner),file.id());
        files.download(call(reader),file.id());
        var found=integrity.alerts(call(auditor),null,null,file.id(),1,10);
        assertThat(found.total()).isEqualTo(2);
        assertThat(found.items()).extracting(x -> x.downloadActorId()).containsExactlyInAnyOrder(owner,reader);
        for (var alert:found.items()) {
            assertThat(alert.reasonCode()).isEqualTo("SENSITIVE_DOWNLOAD_VOLUME");
            assertThat(alert.windowSeconds()).isEqualTo(60);
            assertThat(alert.downloadCount()).isEqualTo(3);
        }
    }

    /** 收回后当场重授分享资格，审批人也不能让旧申请生效。另行申请才可创建新邀请。 */
    @Test
    void delegatedApprovalCannotCrossARevocationOrAContentChange() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(reader);
        var manager=login(approver);
        var file=files.upload(call(owner),"合成委托.txt",DETAILS,"CONFIDENTIAL",null);
        var original=approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        UUID access=addSharing(file);
        var item=submit(creator,PROPOSE,Map.of("share",invitation(file,owner,"DOWNLOAD",null),"reason","委托核对"),201);
        approvalService.revoke(call(owner),file.id(),access);
        addSharing(file);
        decide(manager,item,"APPROVE","",409);
        assertThat(shares.list(call(reader),null,1,10).total()).isZero();
        var next=submit(creator,PROPOSE,Map.of("share",invitation(file,owner,"DOWNLOAD",null),"reason","重新申请"),201);
        var issued=decide(manager,next,"APPROVE","",200);
        var receiver=login(owner);
        assertThat(send(receiver,get(INVITES),200).path("total").asInt()).isOne();
        var latest=submit(creator,PROPOSE,Map.of("share",invitation(file,owner,"PREVIEW",null),"reason","追加预览"),201);
        lifecycle.upload(call(owner),file.id(),file.versionId(),file.name(),BODY,"新内容");
        decide(manager,latest,"APPROVE","",409);
        send(receiver,get(SHARED+issued.path("shareId").asString()),410);
        assertThat(send(receiver,get(INVITES),200).path("total").asInt()).isZero();
        // 申请进度可以继续核对。失去原件查看资格后，历史分享和申请都不得暴露后来起的新名字。
        approvalService.revoke(call(owner),file.id(),original.id());
        db.sql("UPDATE file_entries SET name='仅原件持有人可见.txt' WHERE id=?").param(file.id().toString()).update();
        assertThat(shares.list(call(reader),null,1,10).items().getFirst().fileName()).isEqualTo("文件已不可见");
        assertThat(shares.detail(call(reader),UUID.fromString(issued.get("shareId").asString())).fileName()).isEqualTo("文件已不可见");
        assertThat(send(creator,get(REVIEWS).param("scope","MINE"),200).get("items").toString())
                .contains("文件已不可见").doesNotContain("仅原件持有人可见");
    }

    private void verifyExpired(JsonNode review) {
        var id=review.get("id").asString();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_reviews WHERE id=? AND status='EXPIRED' AND decided_at=expires_at
                  AND password_hash IS NULL AND password_required AND share_id IS NULL AND decided_by IS NULL
                """).param(id).query(Integer.class).single()).isOne();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE file_review_id=? AND action='SHARE_REVIEW_EXPIRED'
                  AND actor_id IS NULL AND outcome='SUCCESS'
                """).param(id).query(Integer.class).single()).isOne();
    }

    /** 覆盖先调度、先换版两种顺序。原截止时间确定终态，调度不会二次清理或重复记账。 */
    @Test
    void expiredFormsLosePasswordsExactlyOnceBeforeOrAfterARevision() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator = login(owner);
        var a=files.upload(call(owner),"合成到期一.txt",DETAILS,"CONFIDENTIAL",null);
        var b=files.upload(call(owner),"合成到期二.txt",DETAILS,"CONFIDENTIAL",null);
        String pin=UUID.randomUUID().toString();
        var first=submit(creator,PROPOSE,Map.of("share",invitation(a,reader,"PREVIEW",pin),"reason","待调度"),201);
        var second=submit(creator,PROPOSE,Map.of("share",invitation(b,reader,"PREVIEW",pin),"reason","待换版"),201);
        when(clock.instant()).thenReturn(EXPIRY.plusSeconds(1));
        assertThat(send(creator,get("/api/v1/dashboard"),200).path("reviewUpdates").asInt()).isEqualTo(2);
        lifecycle.upload(call(owner),b.id(),b.versionId(),b.name(),DETAILS,"修订");
        verifyExpired(second);
        retention.dispatch();
        lifecycle.upload(call(owner),a.id(),a.versionId(),a.name(),DETAILS,"补充");
        retention.dispatch();
        verifyExpired(first);
        verifyExpired(second);
        assertThat(send(creator,get("/api/v1/dashboard"),200).path("reviewUpdates").asInt()).isEqualTo(2);
        assertThat(shares.list(call(owner),null,1,10).total()).isZero();
    }

    /** 模拟口令核对前后跨过文件保留截止。此时邀请本身尚未过期，不能临时签发或扣减次数。 */
    @Test
    void retentionDeadlineWhileCheckingPasswordCannotSpendAClaim() throws Exception {
        when(clock.instant()).thenReturn(START);
        var file=files.upload(call(owner),"合成快速归档.txt",BODY,"INTERNAL",null);
        var at=START.plusSeconds(3);
        var plan=Map.of("expectedCurrentVersionId",file.versionId(),"revision",0,"retentionUntil",at);
        send(login(owner),put(path(file.id())+"/retention").contentType("application/json")
                .content(json.writeValueAsBytes(plan)),200);
        String pin=UUID.randomUUID().toString();
        var share=shares.create(call(owner),invitation(file,reader,"DOWNLOAD",pin));
        when(clock.instant()).thenReturn(at.minusNanos(1000),at);
        assertThatThrownBy(() -> shares.redeem(call(reader),UUID.randomUUID(),share.linkToken(),pin))
                .isInstanceOfSatisfying(com.miyu.backend.exception.FileWorkflowException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(410);
                    assertThat(failure.code()).isEqualTo("SHARE_UNAVAILABLE");
                });
        var id=share.share().id().toString();
        assertThat(shares.detail(call(owner),share.share().id()).usedAccessCount()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM file_share_sessions WHERE share_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE share_id=? AND action='SHARE_REDEEM' AND outcome='DENIED'")
                .param(id).query(Integer.class).single()).isOne();
    }

    /** 只有文件菜单时仍能站内收到邀请，两个入口都被关闭时不得签发只能在站内领取的机密分享。 */
    @Test
    void sensitiveShareNeedsAReachableInboxAtSubmissionAndDecision() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var manager=login(approver);
        var member=login(reader);
        var file=files.upload(call(owner),"合成收件人.txt",DETAILS,"CONFIDENTIAL",null);
        db.sql("DELETE FROM role_menus WHERE role_id='EMPLOYEE' AND menu_code='SHARES'").update();
        var first=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","站内核对"),201);
        decide(manager,first,"APPROVE","",200);
        assertThat(send(member,get(INVITES),200).path("total").asInt()).isOne();
        assertThat(send(member,get("/api/v1/dashboard"),200).path("receivedShares").asInt()).isOne();
        var second=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","核对新入口"),201);
        db.sql("DELETE FROM role_menus WHERE role_id='EMPLOYEE' AND menu_code='FILES'").update();
        send(member,get(INVITES),403);
        decide(manager,second,"APPROVE","",409);
        submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","无入口"),422);
        assertThat(shares.list(call(owner),null,1,10).total()).isOne();
    }

    /** 同一文件的不同申请不可混查。即使另一文件名称恰好包含第一单编号，也只命中该申请的审计。 */
    @Test
    void exactFileReviewNumberLinksOnlyThisDecisionAndKeepsCommentsPrivate() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var manager=login(approver);
        var observer=login(auditor);
        var file=files.upload(call(owner),"合成审计关联.txt",DETAILS,"CONFIDENTIAL",null);
        var first=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","独立用途甲"),201);
        var second=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"DOWNLOAD",null),"reason","独立用途乙"),201);
        decide(manager,first,"APPROVE","仅限核对",200);
        decide(manager,second,"REJECT","撤回敏感稿",200);
        files.upload(call(owner),first.get("id").asString()+".txt",BODY,"INTERNAL",null);
        var path="/api/v1/audit-events";
        for (var record:List.of(first,second)) {
            var number=record.get("id").asString();
            var result=send(observer,get(path).param("q",number),200);
            assertThat(result.get("total").asInt()).isEqualTo(2);
            for (var event:result.get("items")) assertThat(event.path("fileReviewId").asString()).isEqualTo(number);
            assertThat(result.toString()).doesNotContain("独立用途","仅限核对","撤回敏感稿","passwordHash");
            send(creator,get(path).param("q",number),403);
        }
    }

    /** 岗位预览要同时绑定正式分享和仍待审批的申请，连同数量相同的换单也需要重新核对。 */
    @Test
    void roleImpactRequiresTheExactPendingShareReviews() throws Exception {
        when(clock.instant()).thenReturn(START);
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'SUPER_ADMIN')")
                .param(approver.toString()).update();
        // 协作成员另有一个可用的文件角色，其申请不能因 EMPLOYEE 失去功能而被关闭。
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'COLLABORATOR')")
                .param(reader.toString()).update();
        var caller = login(owner);
        var platform = login(approver);
        var file = files.upload(call(owner),"合成岗位复核.txt",DETAILS,"CONFIDENTIAL",null);
        var route = "/api/v1/role-policies/EMPLOYEE";
        long version = db.sql("SELECT policy_version FROM roles WHERE id='EMPLOYEE'").query(Long.class).single();
        var change = new java.util.HashMap<String,Object>();
        change.put("version",version);
        change.put("permissions",List.of());
        change.put("menus",List.of());
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        addSharing(file);
        var separate = submit(login(reader),PROPOSE,Map.of("share",invitation(file,owner,"PREVIEW",null),
                "reason","合成另一角色核对"),201);
        var noReview = submit(platform,route+"/preview",change,200);
        assertThat(noReview.get("endingShares").asInt()).isZero();
        assertThat(noReview.get("endingShareReviews").asInt()).isZero();
        var first = submit(caller,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","合成待审"),201);
        change.put("impactKey",noReview.get("impactKey").asString());
        var conflict = send(platform,put(route).contentType("application/json").content(json.writeValueAsBytes(change)),409);
        assertThat(conflict.get("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        var previous = submit(platform,route+"/preview",change,200);
        assertThat(previous.get("endingShareReviews").asInt()).isOne();
        exchange(caller,delete(REVIEWS+"/"+first.get("id").asString()),204);
        var replacement = submit(caller,PROPOSE,Map.of("share",invitation(file,reader,"DOWNLOAD",UUID.randomUUID().toString()),
                "reason","合成替换审批范围"),201);
        change.put("impactKey",previous.get("impactKey").asString());
        var changed = send(platform,put(route).contentType("application/json").content(json.writeValueAsBytes(change)),409);
        assertThat(changed.get("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        assertThat(db.sql("SELECT COUNT(*) FROM file_reviews WHERE file_id=? AND status='PENDING'")
                .param(file.id().toString()).query(Long.class).single()).isEqualTo(2);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND action='ROLE_POLICY_UPDATED'")
                .param(approver.toString()).query(Long.class).single()).isZero();

        var confirmed = submit(platform,route+"/preview",change,200);
        assertThat(confirmed.get("endingShares").asInt()).isZero();
        assertThat(confirmed.get("endingShareReviews").asInt()).isOne();
        assertThat(confirmed.get("impactKey")).isNotEqualTo(previous.get("impactKey"));
        assertThat(confirmed.toString()).doesNotContain(file.name(),replacement.get("id").asString());
        change.put("impactKey",confirmed.get("impactKey").asString());
        send(platform,put(route).contentType("application/json").content(json.writeValueAsBytes(change)),200);
        var id = replacement.get("id").asString();
        assertThat(db.sql("SELECT COUNT(*) FROM file_reviews WHERE id=? AND status='CLOSED' AND password_hash IS NULL")
                .param(id).query(Long.class).single()).isOne();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE file_review_id=? AND action='FILE_REVIEW_CLOSED'")
                .param(id).query(Long.class).single()).isOne();
        assertThat(db.sql("SELECT status FROM file_reviews WHERE id=?").param(separate.get("id").asString())
                .query(String.class).single()).isEqualTo("PENDING");
    }

    /** 分享发起人尚有独立来源时保留有效凭证。撤销最后一项必需授权，凭证和分享必须一起终止。 */
    @Test
    void removingTheLastShareGrantClearsClaimedTicketsOnce() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator = login(reader);
        var file = files.upload(call(owner),"合成委托核对.txt",DETAILS,"CONFIDENTIAL",null);
        approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var source = addSharing(file);
        var alternative = addSharing(file);
        var proposal = submit(creator,PROPOSE,Map.of("share",invitation(file,owner,"PREVIEW",null),"reason","合成复核"),201);
        var issued = decide(login(approver),proposal,"APPROVE","",200);
        var recipient = login(owner);
        var id = issued.get("shareId").asString();
        var ticket = submit(recipient,SHARED+id+"/sessions",Map.of(),201).get("accessTicket").asString();
        // 领取次数已耗尽，但只要必要授权连续，刚领取的访问资格仍有效。
        when(clock.instant()).thenReturn(START.plusSeconds(1));
        approvalService.revoke(call(owner),file.id(),source);
        assertThat(db.sql("SELECT COUNT(*) FROM file_share_sessions WHERE share_id=?")
                .param(id).query(Long.class).single()).isOne();
        exchange(recipient,get(SHARED+id+"/preview").header("X-Share-Ticket",ticket),200);
        when(clock.instant()).thenReturn(START.plusSeconds(2));
        approvalService.revoke(call(owner),file.id(),alternative);
        // 在领取人重试之前查库，确保清理发生在撤销事务内。
        assertThat(db.sql("SELECT COUNT(*) FROM file_share_sessions WHERE share_id=?")
                .param(id).query(Long.class).single()).isZero();
        approvalService.revoke(call(owner),file.id(),alternative);
        send(recipient,get(SHARED+id+"/preview").header("X-Share-Ticket",ticket),410);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE share_id=? AND action='SHARE_AUTHORITY_LOST'")
                .param(id).query(Long.class).single()).isOne();
    }

    /** 本人核对决定只能查到自己的回执。待审列前还有多少新单，都不得挤走近七天结果入口。 */
    @Test
    void recentAndOwnDecisionNeverConfuseAnotherReview() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var manager=login(approver);
        var file=files.upload(call(owner),"合成回执.txt",DETAILS,"CONFIDENTIAL",null);
        var first=submit(creator,PROPOSE,Map.of("share",invitation(file,reader,"PREVIEW",null),"reason","仅供复核"),201);
        String id=first.get("id").asString();
        String path=REVIEWS+"?scope=DECIDED&reviewId="+id;
        assertThat(send(manager,get(path),200).path("total").asInt()).isZero();
        decide(manager,first,"APPROVE","仅限本次检查",200);
        var own=send(manager,get(path),200);
        assertThat(own.path("items").path(0).path("id").asString()).isEqualTo(id);
        assertThat(own.path("items").path(0).path("status").asString()).isEqualTo("APPROVED");
        send(creator,get(path),403);
        send(manager,get(REVIEWS+"?scope=DECIDED"),400);
        send(creator,get(REVIEWS+"?scope=RECENT&reviewId="+id),400);
        for (int n=0;n<6;n++) {
            when(clock.instant()).thenReturn(START.plusSeconds(n+1));
            var extra=files.upload(call(owner),"合成待办"+n+".txt",DETAILS,"CONFIDENTIAL",null);
            submit(creator,PROPOSE,Map.of("share",invitation(extra,reader,"PREVIEW",null),"reason","独立检查"),201);
        }
        var recent=send(creator,get(REVIEWS+"?scope=RECENT&page=1&size=1"),200);
        assertThat(recent.path("total").asInt()).isOne();
        assertThat(recent.path("items").path(0).path("id").asString()).isEqualTo(id);
        assertThat(send(manager,get(REVIEWS+"?scope=DECIDED&reviewId="+UUID.randomUUID()),200)
                .path("total").asInt()).isZero();
    }

    private static final String SEARCH="/api/v1/enterprise-search/query";
    private static final String RESOLVE="/api/v1/enterprise-search/sources/resolve";
    private static final String EXTERNAL="/api/v1/ai-reviews";
    private static final String GUIDE="部门例会安排已放在内网，参会同事请提前准备。";
    private static final String QUESTION="部门例会如何安排";

    private FileInfo indexGuide() {
        var file=files.upload(call(owner),"办公日程.txt",GUIDE.getBytes(StandardCharsets.UTF_8),"INTERNAL",reader);
        searchWorker.local(file.id());
        return file;
    }

    private static Map<String,Object> question(UUID file) {
        return Map.of("scope","FILE","targetId",file,"cloud",true,"question",QUESTION);
    }

    private static Map<String,Object> basis(JsonNode item) {
        return Map.of("expectedCurrentVersionId",item.path("versionId").asString(),
                "expectedGeneration",item.path("generation").asString(),"expectedPolicy",item.path("policy").asString(),
                "expectedSecurityLevel",item.path("securityLevel").asString());
    }

    private static Map<String,Object> proposal(JsonNode state) {
        var result=new java.util.HashMap<>(basis(state));
        result.putAll(Map.of("operationId",UUID.randomUUID(),"reason","核对部门例会","expiresAt",EXPIRY));
        return result;
    }

    private static Map<String,Object> reference(JsonNode source) {
        return Map.of("fileId",source.path("fileId").asString(),"versionId",source.path("versionId").asString(),
                "generation",source.path("generation").asString(),"number",source.path("number").asInt());
    }

    @Test
    void localSearchRechecksCurrentReaderAndSourceAfterRebuildOrRevocation() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var file=indexGuide();
        var filePath=path(file.id());
        var input=question(file.id());
        submit(member,SEARCH,input,404);
        send(member,get(filePath+"/index-status"),404);
        submit(login(auditor),SEARCH,input,403);
        submit(creator,SEARCH,Map.of("scope","MINE","targetId",file.id(),"question","部门"),400);
        var grant=approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        var response=submit(member,SEARCH,input,200);
        assertThat(response.path("route").asString()).isEqualTo("LOCAL");
        assertThat(response.path("sources").size()).isOne();
        var source=response.path("sources").get(0);
        var ref=reference(source);
        assertThat(submit(member,RESOLVE,ref,200).path("excerpt").asString()).contains("例会");
        var rebuild=Map.of("expectedCurrentVersionId",file.versionId(),"expectedGeneration",source.get("generation").asString());
        submit(member,filePath+"/index-rebuilds",rebuild,404);
        submit(creator,filePath+"/index-rebuilds",rebuild,202);
        submit(creator,filePath+"/index-rebuilds",rebuild,409);
        searchWorker.local(file.id());
        submit(member,RESOLVE,ref,409);
        var updated=submit(member,SEARCH,input,200);
        approvalService.revoke(call(owner),file.id(),grant.id());
        submit(member,RESOLVE,reference(updated.path("sources").get(0)),404);
        var all=submit(member,SEARCH,Map.of("scope","READABLE","question",QUESTION),200);
        assertThat(all.path("scopeCount").asInt()).isZero();
        assertThat(all.path("sources").size()).isZero();
        org.mockito.Mockito.verify(model,org.mockito.Mockito.never()).embed(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
    }

    /** 拒绝、他人撤回、同一操作改写请求和失效批次都不得产生有效许可。 */
    @Test
    void aiReviewIsSeparateAndLockedToFileVersionAndGeneration() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var manager=login(approver);
        var file=indexGuide();
        var url=path(file.id());
        var current=send(creator,get(url+"/index-status"),200);
        assertThat(current.path("reason").asString()).isEqualTo("ELIGIBLE");
        var data=proposal(current);
        submit(member,url+"/ai-reviews",data,404);
        submit(creator,url+"/ai-reviews",Map.of("reason","缺少目标"),400);
        var request=submit(creator,url+"/ai-reviews",data,200);
        var id=request.path("id").asString();
        assertThat(submit(creator,url+"/ai-reviews",data,200).path("id").asString()).isEqualTo(id);
        var lookup=EXTERNAL+"?scope=SUBMITTED&operationId="+data.get("operationId");
        assertThat(send(creator,get(lookup),200).path("items").path(0).path("id").asString()).isEqualTo(id);
        assertThat(send(member,get(lookup),200).path("total").asInt()).isZero();
        assertThat(send(member,get(EXTERNAL+"?scope=MINE&reviewId="+id),200).path("total").asInt()).isZero();
        send(manager,get(EXTERNAL+"?scope=PENDING&operationId="+data.get("operationId")),400);
        send(creator,get(lookup+"&reviewId="+id),400);
        send(creator,get(EXTERNAL+"?scope=SUBMITTED"),400);
        data.put("reason","替换用途");
        submit(creator,url+"/ai-reviews",data,409);
        send(member,get(EXTERNAL+"?scope=PENDING"),403);
        assertThat(send(manager,get(EXTERNAL+"?scope=PENDING"),200).path("total").asInt()).isOne();
        var body=new java.util.HashMap<>(basis(request));
        body.put("decision","REJECT");
        String decide=EXTERNAL+"/"+id+"/decisions";
        submit(manager,decide,body,400);
        body.put("reason","用途不符");
        submit(creator,decide,body,403);
        assertThat(submit(manager,decide,body,200).path("status").asString()).isEqualTo("REJECTED");
        submit(manager,decide,body,409);
        var receipt=EXTERNAL+"?scope=DECIDED&reviewId="+id;
        assertThat(send(manager,get(receipt),200).path("items").path(0).path("status").asString()).isEqualTo("REJECTED");
        send(creator,get(receipt),403);
        send(manager,get(EXTERNAL+"?scope=DECIDED"),400);
        send(manager,get(EXTERNAL+"?scope=PENDING&reviewId="+id),400);
        assertThat(send(manager,get(EXTERNAL+"?scope=DECIDED&reviewId="+UUID.randomUUID()),200)
                .path("total").asInt()).isZero();
        var next=submit(creator,url+"/ai-reviews",proposal(current),200);
        String withdraw=EXTERNAL+"/"+next.path("id").asString();
        exchange(member,delete(withdraw),404);
        exchange(creator,delete(withdraw),204);
        exchange(creator,delete(withdraw),409);
        var stopped=send(creator,get(EXTERNAL+"?scope=MINE&reviewId="+next.path("id").asString()),200);
        assertThat(stopped.path("items").path(0).path("status").asString()).isEqualTo("WITHDRAWN");
        searchWorker.local(file.id());
        submit(creator,url+"/ai-reviews",proposal(current),409);
        assertThat(send(creator,get(EXTERNAL+"?scope=MINE"),200).path("total").asInt()).isEqualTo(2);
    }

    /** 替身只在隔离事务内生成确定向量。统计实际送达调用的文本，避免仅凭响应路径推论没有外发。 */
    private static final class Calls {
        final java.util.List<String> sent=new java.util.ArrayList<>();
        int answers;
        Runnable atAnswer=()->{};
        List<Integer> matches=List.of(1);
    }

    private Calls modelSubstitute() {
        return modelSubstitute(QUESTION);
    }

    /** 每个场景仍要逐字核对实际发出的问题，避免把其他请求误算成本轮问答。 */
    private Calls modelSubstitute(String expectedQuestion) {
        var calls=new Calls();
        when(model.enabled()).thenReturn(true);
        when(model.embed(org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.any())).thenAnswer(invocation->{
            java.util.function.BooleanSupplier gate=invocation.getArgument(1);
            assertThat(gate.getAsBoolean()).isTrue();
            List<String> texts=invocation.getArgument(0);
            calls.sent.addAll(texts);
            return texts.stream().map(item -> {
                var vector=new float[1024];
                vector[0]=1.0f;
                return vector;
            }).toList();
        });
        when(model.select(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(invocation->{
            java.util.function.BooleanSupplier gate=invocation.getArgument(2);
            assertThat(gate.getAsBoolean()).isTrue();
            calls.answers++;
            String text=invocation.getArgument(0);
            List<String> evidence=invocation.getArgument(1);
            assertThat(text).isEqualTo(expectedQuestion);
            assertThat(evidence).hasSize(1).allMatch(item->item.contains("例会"));
            calls.atAnswer.run();
            return calls.matches;
        });
        return calls;
    }

    private String allowExternal(FileInfo file, Client creator, Client manager) throws Exception {
        var url=path(file.id());
        var state=send(creator,get(url+"/index-status"),200);
        var item=submit(creator,url+"/ai-reviews",proposal(state),200);
        assertThat(send(manager,get("/api/v1/dashboard"),200).path("pendingAiReviews").asInt()).isOne();
        assertThat(send(creator,get("/api/v1/dashboard"),200).path("pendingAiReviews").asInt()).isZero();
        var decision=new java.util.HashMap<>(basis(item));
        String id=item.path("id").asString();
        String endpoint=EXTERNAL+"/"+id+"/decisions";
        decision.put("decision","APPROVE");
        decision.put("expectedGeneration",UUID.randomUUID());
        submit(manager,endpoint,decision,409);
        decision.putAll(basis(item));
        assertThat(submit(manager,endpoint,decision,200).path("status").asString()).isEqualTo("APPROVED");
        assertThat(send(manager,get("/api/v1/dashboard"),200).path("pendingAiReviews").asInt()).isZero();
        return id;
    }

    @Test
    void onlyApprovedOrdinaryScopeMayUseMaskedCloudAndVerifiedCitations() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var member=login(reader);
        var file=indexGuide();
        var secret=files.upload(call(owner),"本地机密.txt",DETAILS,"CONFIDENTIAL",null);
        searchWorker.local(secret.id());
        var blocked=send(creator,get(path(secret.id())+"/index-status"),200);
        assertThat(blocked.path("canRequest").asBoolean()).isFalse();
        var local=submit(creator,SEARCH,Map.of("scope","FILE","targetId",secret.id(),"question","客户资料","cloud",true),200);
        assertThat(local.path("sources").size()).isOne();
        assertThat(local.toString()).doesNotContain("１３８","1380000");
        assertThat(calls.sent).isEmpty();
        var id=allowExternal(file,creator,login(approver));
        assertThat(searchWorker.pendingVectors()).contains(file.id());
        searchWorker.vectorize(file.id());
        assertThat(calls.sent).hasSize(1);
        assertThat(calls.sent.getFirst()).contains("例会").doesNotContain(".txt",file.id().toString());
        var mixed=submit(creator,SEARCH,Map.of("scope","MINE","cloud",true,"question",QUESTION),200);
        assertThat(mixed.path("reason").asString()).isEqualTo("PROTECTED_SCOPE");
        assertThat(mixed.path("scopeCount").asInt()).isEqualTo(2);
        var privateQuestion=submit(creator,SEARCH,Map.of("scope","FILE","targetId",file.id(),"cloud",true,
                "question","参会人员的个人手机号码是什么"),200);
        assertThat(privateQuestion.path("reason").asString()).isEqualTo("SENSITIVE_QUESTION");
        assertThat(privateQuestion.path("attempt").asString()).isEqualTo("NONE");
        for (Object ambiguous: List.of("true",1,"开启")) {
            submit(creator,SEARCH,Map.of("scope","FILE","targetId",file.id(),"cloud",ambiguous,"question",QUESTION),400);
        }
        submit(creator,SEARCH,Map.of("scope","MINE","cloud",true,"unrecognizedFilter","txt","question",QUESTION),400);
        submit(member,SEARCH,question(file.id()),404);
        var onDevice=submit(creator,SEARCH,Map.of("scope","FILE","targetId",file.id(),"question",QUESTION),200);
        assertThat(onDevice.path("route").asString()).isEqualTo("LOCAL");
        assertThat(calls.sent).hasSize(1);
        assertThat(calls.answers).isZero();
        var ok=submit(creator,SEARCH,Map.of("scope","MINE","level","INTERNAL","format","txt","cloud",true,"question",QUESTION),200);
        assertThat(ok.path("route").asString()).isEqualTo("HYBRID");
        assertThat(ok.path("attempt").asString()).isEqualTo("CONTEXT");
        assertThat(ok.path("answer").asString()).isEqualTo(ok.path("sources").path(0).path("excerpt").asString()+" [1]");
        assertThat(calls.sent).hasSize(2);
        assertThat(calls.answers).isOne();
        calls.matches=List.of(99);
        var bad=submit(creator,SEARCH,question(file.id()),200);
        assertThat(bad.path("route").asString()).isEqualTo("LOCAL");
        assertThat(bad.path("attempt").asString()).isEqualTo("CONTEXT");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE action='FILE_SEARCH_CONTEXT' AND ai_review_id=?")
                .param(id).query(Long.class).single()).isEqualTo(2);
        assertThat(bad.path("citations").size()).isZero();
        assertThat(bad.path("sources").size()).isOne();
        org.mockito.Mockito.when(model.enabled()).thenReturn(false);
        var offline=submit(creator,SEARCH,question(file.id()),200);
        assertThat(offline.path("reason").asString()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(offline.path("attempt").asString()).isEqualTo("NONE");
        assertThat(offline.path("sources").size()).isOne();
        exchange(creator,delete(EXTERNAL+"/"+id),204);
        assertThat(db.sql("SELECT COUNT(*) FROM file_search_state WHERE vector_blob IS NOT NULL AND file_id=?")
                .param(file.id().toString()).query(Long.class).single()).isZero();
        searchWorker.local(file.id());
        assertThat(submit(creator,SEARCH,question(file.id()),200).path("reason").asString()).isEqualTo("NOT_APPROVED");
        assertThat(calls.sent).hasSize(3);
        assertThat(calls.answers).isEqualTo(2);
        var audit=send(login(auditor),get("/api/v1/audit-events").param("q",id),200);
        assertThat(audit.path("total").asInt()).isGreaterThanOrEqualTo(8);
        for (var event:audit.path("items")) assertThat(event.path("aiReviewId").asString()).isEqualTo(id);
        assertThat(audit.toString()).doesNotContain(QUESTION,GUIDE,"核对部门例会","参会同事","[1]");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE ai_review_id=? AND action='FILE_AI_WITHDRAWN'")
                .param(id).query(Long.class).single()).isOne();
    }

    @Test
    void providerReturningAfterLastGrantIsWithdrawnCannotDeliverAnything() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var member=login(reader);
        var file=indexGuide();
        var acl=approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        allowExternal(file,creator,login(approver));
        searchWorker.vectorize(file.id());
        calls.atAnswer=()->approvalService.revoke(call(owner),file.id(),acl.id());
        var refused=submit(member,SEARCH,question(file.id()),404);
        assertThat(refused.toString()).doesNotContain("例会",QUESTION,"办公日程");
        assertThat(calls.answers).isOne();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND action='FILE_SEARCH_SOURCE'")
                .param(reader.toString()).query(Long.class).single()).isZero();
    }

    /**
     * 云端问答等待期间允许所有者停止处理，原文件的读取权和当前版本均保持不变。
     * 合成问题和原文没有相同词项，但替身向量相同，保证能进入问答且回到全文检索时零命中。
     * 这样无需依赖测试事务提交后才发生的内存清理，就能验证未命中的旧批次也会被逐一复核。
     */
    @Test
    void withdrawalDuringFailedAnswerCannotReportSearchedMissingGeneration() throws Exception {
        when(clock.instant()).thenReturn(START);
        String question="周报提交时间";
        var calls=modelSubstitute(question);
        var creator=login(owner);
        var file=indexGuide();
        UUID review=UUID.fromString(allowExternal(file,creator,login(approver)));
        searchWorker.vectorize(file.id());
        var input=Map.of("scope","FILE","targetId",file.id(),"question",question,"cloud",true);

        // 对照组只让问答服务失败。此时确实查过一份本机文件，允许返回零命中。
        Runnable unavailable=()->{ throw new com.miyu.backend.search.ModelTransport.Unavailable(); };
        calls.atAnswer=unavailable;
        var local=submit(creator,SEARCH,input,200);
        assertThat(local.path("route").asString()).isEqualTo("LOCAL");
        assertThat(local.path("attempt").asString()).isEqualTo("CONTEXT");
        assertThat(local.path("reason").asString()).isEqualTo("MODEL_UNAVAILABLE");
        assertThat(local.path("searchableCount").asInt()).isOne();
        assertThat(local.path("sources").size()).isZero();

        // 第二次只增加一步真实的许可撤回。原批次失效，没有来源也不能沿用原来的已检索数。
        calls.atAnswer=()->{
            aiProcessing.withdraw(call(owner),review);
            unavailable.run();
        };
        var changed=submit(creator,SEARCH,input,409);
        assertThat(changed.path("code").asString()).isEqualTo("SEARCH_SCOPE_CHANGED");
        assertThat(changed.toString()).doesNotContain("searchableCount",question,GUIDE);
        assertThat(calls.answers).isEqualTo(2);
        assertThat(calls.sent).hasSize(3);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND action='FILE_SEARCH' AND outcome='SUCCESS'")
                .param(owner.toString()).query(Long.class).single()).isOne();
    }

    @Test
    void approvedButNotSentWorkCannotSurviveExpiryTrashAndSameVersionRestore() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var manager=login(approver);
        var file=indexGuide();
        allowExternal(file,creator,manager);
        lifecycle.trash(call(owner),file.id(),null);
        lifecycle.restore(call(owner),file.id(),false,null,null,null);
        searchWorker.local(file.id());
        searchWorker.vectorize(file.id());
        assertThat(calls.sent).isEmpty();
        var next=send(creator,get(path(file.id())+"/index-status"),200);
        assertThat(next.path("versionId").asString()).isEqualTo(file.versionId().toString());
        assertThat(next.path("canRequest").asBoolean()).isTrue();
        allowExternal(file,creator,manager);
        when(clock.instant()).thenReturn(EXPIRY);
        // 许可在到期瞬间停止生效。后台尚未清理旧批次时，不能把这段等待显示成可重新申请。
        var ending=send(creator,get(path(file.id())+"/index-status"),200);
        assertThat(ending.path("canRequest").asBoolean()).isFalse();
        assertThat(ending.path("cloudState").asString()).isEqualTo("LOCAL_ONLY");
        assertThat(ending.path("reason").asString()).isEqualTo("REVIEW_ENDING");
        assertThat(ending.path("reviewId").isNull()).isTrue();
        searchWorker.vectorize(file.id());
        searchWorker.local(file.id());
        assertThat(calls.sent).isEmpty();
        assertThat(send(creator,get(EXTERNAL+"?scope=MINE"),200).path("items").toString())
                .contains("EXPIRED","CLOSED");
    }

    /** 同一岗位的两个员工，其中一个还保留其他文件岗位。撤下后立即恢复，中间不运行调度。 */
    @Test
    void roleLossRetiresOnlyAffectedApprovalsAndQueuedRequestsBeforeAnImmediateRestore() throws Exception {
        when(clock.instant()).thenReturn(START);
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'SUPER_ADMIN')")
                .param(approver.toString()).update();
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'COLLABORATOR')")
                .param(reader.toString()).update();
        var calls=modelSubstitute();
        var mine=login(owner);
        var coworker=login(reader);
        var platform=login(approver);
        var admin="/api/v1/role-policies/EMPLOYEE";
        var old=db.sql("SELECT policy_version FROM roles WHERE id='EMPLOYEE'").query(Long.class).single();
        var previous=db.sql("SELECT permission_code FROM role_permissions WHERE role_id='EMPLOYEE'").query(String.class).list();
        var menus=db.sql("SELECT menu_code FROM role_menus WHERE role_id='EMPLOYEE'").query(String.class).list();
        var another=files.upload(call(reader),"双岗位日程.txt",GUIDE.getBytes(StandardCharsets.UTF_8),"INTERNAL",owner);
        searchWorker.local(another.id());
        var untouched=allowExternal(another,coworker,platform);
        searchWorker.vectorize(another.id());

        var change=new java.util.HashMap<String,Object>();
        change.putAll(Map.of("version",old,"permissions",List.of(),"menus",List.of()));
        var file=indexGuide();
        var first=send(mine,get(path(file.id())+"/index-status"),200);
        var ticket=submit(mine,path(file.id())+"/ai-reviews",proposal(first),200);
        var pending=submit(platform,admin+"/preview",change,200);
        assertThat(pending.path("endingAiRequests").asInt()).isOne();
        assertThat(pending.path("endingAiApprovals").asInt()).isZero();
        var decision=new java.util.HashMap<>(basis(ticket));
        decision.put("decision","APPROVE");
        var id=ticket.path("id").asString();
        submit(platform,EXTERNAL+"/"+id+"/decisions",decision,200);
        searchWorker.vectorize(file.id());
        // 总笔数相同，但待审已经变成批准，不能再用审批前的确认值。
        change.put("impactKey",pending.get("impactKey").asString());
        assertThat(send(platform,put(admin).contentType("application/json")
                .content(json.writeValueAsBytes(change)),409).path("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        var extra=files.upload(call(owner),"待审批文件.txt",GUIDE.getBytes(StandardCharsets.UTF_8),"INTERNAL",reader);
        searchWorker.local(extra.id());
        var current=send(mine,get(path(extra.id())+"/index-status"),200);
        var other=submit(mine,path(extra.id())+"/ai-reviews",proposal(current),200);
        var checked=submit(platform,admin+"/preview",change,200);
        assertThat(checked.path("endingAiRequests").asInt()).isOne();
        assertThat(checked.path("endingAiApprovals").asInt()).isOne();
        assertThat(checked.toString()).doesNotContain(id,untouched,other.path("id").asString(),file.name());
        change.put("impactKey",checked.path("impactKey").asString());
        send(platform,put(admin).contentType("application/json").content(json.writeValueAsBytes(change)),200);
        change=new java.util.HashMap<>(Map.of("version",old+1,"permissions",previous,"menus",menus));
        change.put("impactKey",submit(platform,admin+"/preview",change,200).path("impactKey").asString());
        send(platform,put(admin).contentType("application/json").content(json.writeValueAsBytes(change)),200);
        assertThat(db.sql("SELECT COUNT(*) FROM file_ai_reviews WHERE applicant_id=? AND status='CLOSED'")
                .param(owner.toString()).query(Long.class).single()).isEqualTo(2);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE action='FILE_AI_CLOSED' AND reason_code='CREATOR_PERMISSION_LOST' AND subject_id=?")
                .param(owner.toString()).query(Long.class).single()).isEqualTo(2);
        assertThat(db.sql("SELECT COUNT(*) FROM file_search_state WHERE file_id IN (?,?) AND vector_blob IS NULL")
                .params(file.id().toString(),extra.id().toString()).query(Long.class).single()).isEqualTo(2);
        searchWorker.local(file.id());
        searchWorker.vectorize(file.id());
        assertThat(submit(mine,SEARCH,question(file.id()),200).path("reason").asString()).isEqualTo("NOT_APPROVED");
        assertThat(calls.sent).hasSize(2);
        assertThat(submit(coworker,SEARCH,question(another.id()),200).path("route").asString()).isEqualTo("HYBRID");
        assertThat(calls.answers).isOne();
    }

    /** 领取中显示真实进度。模拟重启遗留的记录，只处理超时，不重复向外发一批片段。 */
    @Test
    void interruptedVectorJobIsRetiredWithoutAutomaticResend() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var file=indexGuide();
        var id=allowExternal(file,creator,login(approver));
        var endpoint=path(file.id())+"/index-status";
        assertThat(send(creator,get(endpoint),200).path("cloudState").asString()).isEqualTo("WAITING");
        db.sql("UPDATE file_search_state SET embedding='RUNNING', updated_at=? WHERE file_id=?")
                .params(java.time.LocalDateTime.ofInstant(START,java.time.ZoneOffset.UTC),file.id().toString()).update();
        searchWorker.pendingLocal();
        assertThat(send(creator,get(endpoint),200).path("cloudState").asString()).isEqualTo("RUNNING");
        // 测试许可只有两分钟。将开始时间前移模拟旧进程，不让此处的超时被许可到期分支覆盖。
        db.sql("UPDATE file_search_state SET updated_at=DATE_SUB(updated_at,INTERVAL 3 MINUTE) WHERE file_id=?")
                .param(file.id().toString()).update();
        searchWorker.pendingLocal();
        searchWorker.pendingLocal();
        assertThat(searchWorker.pendingVectors()).doesNotContain(file.id());
        searchWorker.vectorize(file.id());
        assertThat(send(creator,get(endpoint),200).path("cloudState").asString()).isEqualTo("FAILED");
        assertThat(submit(creator,SEARCH,question(file.id()),200).path("route").asString()).isEqualTo("LOCAL");
        assertThat(calls.sent).isEmpty();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE ai_review_id=? AND reason_code='VECTOR_INTERRUPTED'")
                .param(id).query(Long.class).single()).isOne();
    }

    /** 保留期缩短时立即关闭越界的云端许可，避免批准旧页面，或延长保留期后再捡回过期的批次。 */
    @Test
    void earlierRetentionEndsOnlyOverlongAiReviewsAndCannotReviveThem() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var manager=login(approver);
        var file=indexGuide();
        var url=path(file.id());
        var initial=send(creator,get(url+"/index-status"),200);
        var proposed=submit(creator,url+"/ai-reviews",proposal(initial),200);
        var decision=new java.util.HashMap<>(basis(proposed));
        decision.put("decision","APPROVE");
        String pending=proposed.path("id").asString();

        changeRetention(creator,file,0,START.plusSeconds(60));
        assertThat(submit(manager,EXTERNAL+"/"+pending+"/decisions",decision,409).path("code").asString())
                .isEqualTo("AI_POLICY_CHANGED");
        assertThat(send(manager,get(EXTERNAL+"?scope=PENDING"),200).path("total").asInt()).isZero();
        assertThat(calls.sent).isEmpty();
        changeRetention(creator,file,1,EXPIRY.plusSeconds(7200));
        searchWorker.local(file.id());
        var next=send(creator,get(url+"/index-status"),200);
        assertThat(next.path("generation").asString()).isNotEqualTo(initial.path("generation").asString());
        assertThat(next.path("canRequest").asBoolean()).isTrue();

        String approved=allowExternal(file,creator,manager);
        searchWorker.vectorize(file.id());
        assertThat(calls.sent).hasSize(1);
        // 同一时刻合法，无需重建索引。缩短一秒则要求一份新的许可。
        changeRetention(creator,file,2,EXPIRY);
        assertThat(send(creator,get(url+"/index-status"),200).path("reviewId").asString()).isEqualTo(approved);
        changeRetention(creator,file,3,EXPIRY.minusSeconds(1));
        changeRetention(creator,file,4,EXPIRY.plusSeconds(3600));
        assertThat(db.sql("SELECT COUNT(*) FROM file_search_state WHERE file_id=? AND vector_blob IS NULL AND embedding='NONE'")
                .param(file.id().toString()).query(Long.class).single()).isOne();
        assertThat(db.sql("SELECT COUNT(*) FROM file_ai_reviews WHERE id IN (?,?) AND status='CLOSED'")
                .params(pending,approved).query(Long.class).single()).isEqualTo(2);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE action='FILE_AI_CLOSED' AND reason_code='RETENTION_CHANGED'
                  AND ai_review_id IN (?,?)
                """).params(pending,approved).query(Long.class).single()).isEqualTo(2);
        searchWorker.local(file.id());
        var local=submit(creator,SEARCH,Map.of("scope","FILE","targetId",file.id(),"question","部门例会","cloud",true),200);
        assertThat(local.path("attempt").asString()).isEqualTo("NONE");
        assertThat(local.path("sources").size()).isOne();
        assertThat(calls.sent).hasSize(1);
    }

    private void changeRetention(Client actor, FileInfo file, int revision, Instant deadline) throws Exception {
        var body=Map.of("expectedCurrentVersionId",file.versionId(),"revision",revision,"retentionUntil",deadline);
        send(actor,put(path(file.id())+"/retention").contentType("application/json").content(json.writeValueAsBytes(body)),200);
    }

    /** 文件夹按本人直接子项查。即使只有普通文件命中了提问，机密同级项也必须阻止整个查询外发。 */
    @Test
    void mixedFolderAndTicketOnlyReaderCannotSendOrRetrieveOutsideTheirScope() throws Exception {
        when(clock.instant()).thenReturn(START);
        var calls=modelSubstitute();
        var creator=login(owner);
        var member=login(reader);
        var folder=submit(creator,"/api/v1/folders",Map.of("name","本机日程","securityLevel","INTERNAL"),201);
        var parent=UUID.fromString(folder.path("id").asString());
        var file=files.upload(call(owner),"会议说明.txt",GUIDE.getBytes(StandardCharsets.UTF_8),"INTERNAL",null,null,parent);
        searchWorker.local(file.id());
        allowExternal(file,creator,login(approver));
        searchWorker.vectorize(file.id());
        assertThat(calls.sent).hasSize(1);
        var secret=files.upload(call(owner),"报价说明.txt",DETAILS,"CONFIDENTIAL",null,null,parent);
        searchWorker.local(secret.id());
        var outside=indexGuide();
        var input=Map.of("scope","FOLDER","targetId",parent,"cloud",true,"question",QUESTION);
        var local=submit(creator,SEARCH,input,200);
        assertThat(local.path("reason").asString()).isEqualTo("PROTECTED_SCOPE");
        assertThat(local.path("attempt").asString()).isEqualTo("NONE");
        assertThat(local.path("scopeCount").asInt()).isEqualTo(2);
        assertThat(local.path("sources").path(0).path("fileId").asString()).isEqualTo(file.id().toString());
        assertThat(local.toString()).doesNotContain(outside.id().toString());
        submit(member,SEARCH,input,404);
        // 本人确实能凭邀请取件，也不能把该资格当成无需凭证的检索依据。
        var direct=shares.create(call(owner),invitation(file,reader,"DOWNLOAD",null));
        String inbox=SHARED+direct.share().id();
        var ticket=submit(member,inbox+"/sessions",Map.of(),201).path("accessTicket").asString();
        assertThat(exchange(member,get(inbox+"/download").header("X-Share-Ticket",ticket),200).getContentAsByteArray())
                .isEqualTo(GUIDE.getBytes(StandardCharsets.UTF_8));
        submit(member,SEARCH,question(file.id()),404);
        submit(member,RESOLVE,reference(local.path("sources").get(0)),404);
        var readable=submit(member,SEARCH,Map.of("scope","READABLE","question",QUESTION,"cloud",true),200);
        assertThat(readable.path("scopeCount").asInt()).isZero();
        assertThat(readable.path("sources").size()).isZero();
        assertThat(calls.sent).hasSize(1);
    }

    /** 不支持在线预览的附件，原件的两项授权缺一不可。撤回下载后，已获取的片段标识也不能再用。 */
    @Test
    void officeSearchRequiresBothPermissionsAndRechecksOnSourceLookup() throws Exception {
        when(clock.instant()).thenReturn(START);
        var creator=login(owner);
        var member=login(reader);
        var file=files.upload(call(owner),"日程.docx",com.miyu.backend.storage.ArchiveSamples.meetingAgenda(),"INTERNAL",null);
        searchWorker.local(file.id());
        var input=Map.of("scope","FILE","targetId",file.id(),"format","docx","question","部门例会","cloud",false);
        var ownerResult=submit(creator,SEARCH,input,200);
        assertThat(ownerResult.path("sources").size()).isOne();
        var key=reference(ownerResult.path("sources").get(0));
        var view=approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        submit(member,SEARCH,input,404);
        submit(member,RESOLVE,key,404);
        var both=approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var hit=submit(member,SEARCH,input,200);
        assertThat(hit.path("sources").get(0).path("excerpt").asString()).contains("汇报材料");
        submit(member,RESOLVE,key,200);
        approvalService.revoke(call(owner),file.id(),both.id());
        submit(member,RESOLVE,key,404);
        submit(member,SEARCH,input,404);
        approvalService.revoke(call(owner),file.id(),view.id());
    }

    private UUID addSharing(FileInfo file) {
        UUID grant=UUID.randomUUID();
        db.sql("""
                INSERT INTO file_acl(id,file_id,subject_id,granted_by,permissions,created_at,expires_at)
                VALUES (?,?,?,?,JSON_ARRAY('SHARE'),?,?)
                """).params(grant.toString(),file.id().toString(),reader.toString(),owner.toString(),
                        java.time.LocalDateTime.ofInstant(START,java.time.ZoneOffset.UTC),
                        java.time.LocalDateTime.ofInstant(EXPIRY,java.time.ZoneOffset.UTC)).update();
        return grant;
    }
}
