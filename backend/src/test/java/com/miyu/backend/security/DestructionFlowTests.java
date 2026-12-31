package com.miyu.backend.security;

import com.miyu.backend.config.IntegrityDispatcher;
import com.miyu.backend.config.RetentionDispatcher;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.service.DestructionDispatcher;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.LifecycleService;
import com.miyu.backend.service.RetentionService;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 合成账号进入实际认证链，验证归档取件与处置决策。整个用例的业务事务最终回滚，
 * 因此独立队列绝不能在这里看到批准结果。真正提交后的删除另见 DestructionCleanupTests。
 */
@EnabledIfEnvironmentVariable(named="MIYU_TEST_MYSQL",matches="true")
@ActiveProfiles({"mysql","https"})
// 本套件有独立的密钥和存储目录。不要让缓存的 Spring 上下文异步处理其他套件的文件。
@SpringBootTest(properties={"server.ssl.enabled=false","miyu.https.demo=false", "miyu.search.delay-ms=3600000","miyu.retention.delay-ms=3600000",
        "miyu.integrity.delay-ms=3600000","miyu.destruction.delay-ms=3600000"})
@Transactional
class DestructionFlowTests {
    @TempDir static Path home;
    @Autowired WebApplicationContext context;
    @Autowired Environment environment;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @Autowired FileService files;
    @Autowired FileRepository contents;
    @Autowired LifecycleService versions;
    @Autowired RetentionService plans;
    @Autowired RetentionDispatcher archive;
    @Autowired IntegrityDispatcher checks;
    @Autowired IntegrityService integrity;
    @Autowired DestructionDispatcher worker;
    @Autowired LocalSessions sessions;
    @MockitoBean Clock clock;
    private JdbcClient fixtures;
    private MockMvc http;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID colleague = UUID.randomUUID();
    private final UUID auditor = UUID.randomUUID();
    private final String password = UUID.randomUUID().toString();
    private final Map<UUID,String> auth = new java.util.HashMap<>();
    private static final String ARCHIVES = "/api/v1/workspace/archives";
    private static final String REVIEWS = "/api/v1/destruction-reviews";
    private static final Instant NOW = Instant.parse("2026-12-30T00:00:00.123456Z");
    private static final byte[] FIRST = "合成历史数据".getBytes(StandardCharsets.UTF_8);
    private static final byte[] LAST = "合成最新数据 2".getBytes(StandardCharsets.UTF_8);
    private static final int SIZE = FIRST.length + LAST.length;

    /** 密钥只在本次测试进程内有效，存储目录由 JUnit 回收。 */
    @DynamicPropertySource
    static void isolated(DynamicPropertyRegistry config) {
        String signing = randomKey(), cipher = randomKey();
        config.add("MIYU_SESSION_SIGNING_KEY", () -> signing);
        config.add("MIYU_FILE_STORAGE_KEY", () -> cipher);
        config.add("miyu.storage.directory", () -> home.resolve("objects").toString());
        config.add("miyu.https.parts", () -> home.resolve("parts").toString());
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @BeforeTransaction
    void seed() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"),environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments(id,name) VALUES (?,'合成归档组')").param(department.toString()).update();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (var id : List.of(owner,manager,colleague,auditor)) {
            fixtures.sql("""
                    INSERT INTO accounts(id,department_id,username,display_name,email,password_hash,status)
                    VALUES (?,?,?,'合成办理人',?,?,'ACTIVE')
                    """).params(id.toString(),department.toString(),id.toString(),id+"@example.invalid",hash).update();
            String role = id.equals(manager) ? "ADMIN" : id.equals(auditor) ? "AUDITOR" : "EMPLOYEE";
            fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,?)").params(id.toString(),role).update();
        }
        // 所有者兼任主管，验证“看不到自己的待审”与“已知编号也不能自审”。
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,'ADMIN')").param(owner.toString()).update();
        // 另一位处理人可以关闭告警，但不因审计岗位自动取得档案正文。
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,'SUPER_ADMIN')").param(manager.toString()).update();
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain",Filter.class)).build();
    }

    @AfterTransaction
    void removeFixtures() {
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }

    private MockHttpServletResponse request(UUID actor, AbstractMockHttpServletRequestBuilder<?> request, int code)
            throws Exception {
        String bearer = auth.computeIfAbsent(actor,id -> "Bearer "+sessions.login(null,id+"@example.invalid",password,
                false,UUID.randomUUID(),"127.0.0.1").body().accessToken());
        return http.perform(request.secure(true).header("Authorization",bearer))
                .andExpect(status().is(code)).andReturn().getResponse();
    }

    private JsonNode send(UUID actor, String url, Map<String,?> data, int code) throws Exception {
        var response = request(actor,post(url).contentType("application/json").content(json.writeValueAsBytes(data)),code);
        return json.readTree(response.getContentAsByteArray());
    }

    private JsonNode list(UUID actor, String scope) throws Exception {
        return json.readTree(request(actor,get(REVIEWS).param("scope",scope),200).getContentAsByteArray());
    }

    private JsonNode lookup(UUID actor,String scope,String key,String id,int code) throws Exception {
        var response=request(actor,get(REVIEWS).param("scope",scope).param(key,id)
                .param("page","1").param("size","1"),code);
        return json.readTree(response.getContentAsByteArray());
    }

    private static JsonNode single(JsonNode page) {
        assertThat(page.path("total").asLong()).isOne();
        assertThat(page.path("items").size()).isOne();
        return page.path("items").get(0);
    }

    /** 两个核对编号是显式可空字段。不能靠遗漏字段或前端自行猜测决定者身份来通过契约检查。 */
    private static void visibleTo(JsonNode row,UUID operation,UUID decidedBy) {
        if (operation==null) assertThat(row.path("operationId").isNull()).isTrue();
        else assertThat(row.path("operationId").asString()).isEqualTo(operation.toString());
        if (decidedBy==null) assertThat(row.path("decidedBy").isNull()).isTrue();
        else assertThat(row.path("decidedBy").asString()).isEqualTo(decidedBy.toString());
    }

    private long disposalEvents(UUID file) {
        return db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action LIKE 'FILE_DESTRUCTION_%'")
                .param(file.toString()).query(Long.class).single();
    }

    private record Target(UUID file, UUID old, UUID current, Path object) {
        String getUrl() { return ARCHIVES+"/"+file+"/download"; }
        String checkUrl() { return "/api/v1/files/"+file+"/integrity-checks"; }
        String submitUrl() { return "/api/v1/files/"+file+"/destruction-reviews"; }
        Map<String,?> form(UUID operation) {
            return Map.of("operationId",operation,"reason","合成资料已到期","expectedCurrentVersionId",current,
                    "expectedVersionCount",2,"expectedTotalBytes",SIZE);
        }
        Map<String,?> approval() {
            return Map.of("decision","APPROVE","expectedCurrentVersionId",current,
                    "expectedVersionCount",2,"expectedTotalBytes",SIZE);
        }
    }

    private Target create() {
        // 只保留本人主管审批能力，取消其查看全量审计元数据的例外，分别验证原所有者与审计员。
        // 本方法在回滚事务内运行，不会改动后续测试使用的默认岗位。
        assertThat(db.sql("DELETE FROM role_permissions WHERE role_id='ADMIN' AND permission_code='VIEW_AUDIT'")
                .update()).isOne();
        when(clock.instant()).thenReturn(NOW);
        var call = new RequestContext(owner,UUID.randomUUID(),"127.0.0.1");
        var file = files.upload(call,"合成归档.txt",FIRST,"CONFIDENTIAL",null);
        var current = versions.upload(call,file.id(),file.versionId(),file.name(),LAST,"合成第二版");
        plans.set(call,file.id(),current.id(),0,NOW.plusSeconds(2));
        when(clock.instant()).thenReturn(NOW.plusSeconds(3));
        archive.dispatch();
        var key = contents.contentVersion(file.id(),current.id()).metadata().key();
        return new Target(file.id(),file.versionId(),current.id(),home.resolve("objects").resolve(key.toString()));
    }

    private String startCheck(Target item) throws Exception {
        var response = request(owner,post(item.checkUrl()).param("versionId",item.current().toString()),202);
        var receipt = json.readTree(response.getContentAsByteArray());
        assertThat(receipt.path("fileId").asString()).isEqualTo(item.file().toString());
        assertThat(receipt.path("versionId").asString()).isEqualTo(item.current().toString());
        assertThat(receipt.path("requestedBy").asString()).isEqualTo(owner.toString());
        assertThat(receipt.path("status").asString()).isEqualTo("PENDING");
        return receipt.path("id").asString();
    }

    private JsonNode readCheck(UUID actor, String id, int code) throws Exception {
        var response = request(actor,get("/api/v1/integrity-checks/"+id),code);
        return json.readTree(response.getContentAsByteArray());
    }

    @Test
    void onlyOwnerCanRetrieveExactVersionAndFailuresNeverCountAsDownloads() throws Exception {
        var item = create();
        var row = json.readTree(request(owner,get(ARCHIVES),200).getContentAsByteArray()).path("items").get(0);
        assertThat(row.path("versionId").asString()).isEqualTo(item.current().toString());
        assertThat(row.path("versionCount").asInt()).isEqualTo(2);
        assertThat(row.path("totalBytes").asLong()).isEqualTo(SIZE);
        request(manager,get(item.getUrl()).param("versionId",item.current().toString()),404);
        request(auditor,get(item.getUrl()).param("versionId",item.current().toString()),403);
        request(owner,get(item.getUrl()).param("versionId",item.old().toString()),409);
        request(owner,get(item.getUrl()),400);
        request(owner,get("/api/v1/files/"+item.file()+"/download"),404);
        for (int i = 0; i < 3; i++) {
            var response = request(owner,get(item.getUrl()).param("versionId",item.current().toString()),200);
            assertThat(response.getContentAsByteArray()).isEqualTo(LAST);
            assertThat(response.getHeader("Content-Disposition")).startsWith("attachment");
        }
        assertThat(db.sql("SELECT download_count FROM security_alerts WHERE live_downloader=?")
                .param(owner.toString()).query(Integer.class).single()).isEqualTo(3);
        byte[] data = Files.readAllBytes(item.object());
        data[0] ^= 1;
        Files.write(item.object(),data);
        request(owner,get(item.getUrl()).param("versionId",item.current().toString()),503);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE action='FILE_ARCHIVE_DOWNLOAD' AND target_id=?
                    AND outcome='SUCCESS' AND download_level='CONFIDENTIAL'
                """).param(item.file().toString()).query(Integer.class).single()).isEqualTo(3);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE action='FILE_ARCHIVE_DOWNLOAD' AND target_id=?
                    AND outcome='FAILURE' AND download_level IS NULL AND reason_code='FILE_INTEGRITY_FAILED'
                """).param(item.file().toString()).query(Integer.class).single()).isOne();

        // 归档后不能靠普通历史入口或猜测版本来发起复检。即使审计员可看结果，也没有正文权限。
        var current = item.current().toString();
        request(owner,post(item.checkUrl()),404);
        request(owner,post(item.checkUrl()).param("versionId",item.old().toString()),404);
        request(colleague,post(item.checkUrl()).param("versionId",current),404);
        request(auditor,post(item.checkUrl()).param("versionId",current),404);
        var failedId = startCheck(item);
        assertThat(startCheck(item)).isEqualTo(failedId);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM integrity_checks c JOIN file_entries f ON f.id=c.file_id
                    JOIN audit_events e ON e.check_id=c.id
                WHERE c.id=? AND c.archive_snapshot=f.archived_at AND MICROSECOND(c.archive_snapshot)=123456
                    AND e.action='FILE_CHECK_REQUESTED' AND e.outcome='SUCCESS'
                """).param(failedId).query(Integer.class).single()).isOne();
        readCheck(colleague,failedId,404);
        checks.dispatch();
        var failed = readCheck(owner,failedId,200);
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        assertThat(failed.path("actualSha256").isNull()).isTrue();
        assertThat(readCheck(auditor,failedId,200).path("status").asString()).isEqualTo("FAILED");

        // 修复密文、关闭告警都不能解除隔离。只有再测得同一版本的正确摘要才能重新取件。
        data[0] ^= 1;
        Files.write(item.object(),data);
        var handler = new RequestContext(manager,UUID.randomUUID(),"127.0.0.1");
        var alert = integrity.alert(handler,UUID.fromString(failed.path("alertId").asString()));
        integrity.handle(handler,alert.id(),"RESOLVED","合成原件已恢复，待复检",alert.revision());
        request(owner,get(item.getUrl()).param("versionId",current),503);
        var repairedId = startCheck(item);
        assertThat(repairedId).isNotEqualTo(failedId);
        checks.dispatch();
        var result = readCheck(owner,repairedId,200);
        assertThat(result.path("status").asString()).isEqualTo("VERIFIED");
        assertThat(result.path("actualSha256").asString()).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(LAST)));
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_entries f JOIN integrity_checks c ON c.file_id=f.id
                WHERE c.id=? AND f.state='ARCHIVED' AND f.current_version_id=c.version_id
                    AND f.archived_at=c.archive_snapshot
                    AND NOT EXISTS (SELECT 1 FROM file_search_state s WHERE s.file_id=f.id)
                """).param(repairedId).query(Integer.class).single()).isOne();
        request(owner,get("/api/v1/files/"+item.file()+"/download"),404);
        request(colleague,get(item.getUrl()).param("versionId",current),404);
        assertThat(request(owner,get(item.getUrl()).param("versionId",current),200).getContentAsByteArray()).isEqualTo(LAST);

        // 处理前原所有者失去最后一个文件岗位，任务结束但不能读取原件或伪造测量值。
        var withdrawn = startCheck(item);
        assertThat(db.sql("DELETE FROM role_permissions WHERE role_id IN ('EMPLOYEE','ADMIN') AND permission_code='MANAGE_FILES'")
                .update()).isEqualTo(2);
        request(owner,post(item.checkUrl()).param("versionId",current),403);
        readCheck(owner,withdrawn,404);
        checks.dispatch();
        var stopped = readCheck(auditor,withdrawn,200);
        assertThat(stopped.path("status").asString()).isEqualTo("SUPERSEDED");
        assertThat(stopped.path("reasonCode").asString()).isEqualTo("NO_GRANT");
        assertThat(stopped.path("attempts").asInt()).isZero();
        assertThat(stopped.path("actualSha256").isNull()).isTrue();
    }

    @Test
    void receiptsAreBoundToTheOriginalApplicantOrDecisionMakerAndNeverReplay() throws Exception {
        var item=create();
        var operation=UUID.randomUUID();
        var input=item.form(operation);
        var receipt=send(owner,item.submitUrl(),input,200);
        var id=receipt.path("id").asString();
        visibleTo(receipt,operation,null);
        visibleTo(single(list(owner,"MINE")),operation,null);
        visibleTo(single(list(manager,"PENDING")),null,null);
        var pending=lookup(owner,"SUBMITTED","operationId",operation.toString(),200);
        assertThat(single(pending)).isEqualTo(receipt);
        assertThat(pending.path("page").asInt()).isOne();
        assertThat(pending.path("size").asInt()).isOne();

        // 主管尚未作出决定，不能从精确查询得知别人是否已经提交。缺失、他人和待办是同一空页。
        var empty=lookup(manager,"DECIDED","reviewId",UUID.randomUUID().toString(),200);
        assertThat(empty.path("total").asLong()).isZero();
        assertThat(empty.path("items").size()).isZero();
        assertThat(lookup(manager,"DECIDED","reviewId",id,200)).isEqualTo(empty);
        assertThat(lookup(colleague,"SUBMITTED","operationId",operation.toString(),200)).isEqualTo(empty);
        assertThat(lookup(owner,"SUBMITTED","operationId",UUID.randomUUID().toString(),200)).isEqualTo(empty);
        lookup(auditor,"SUBMITTED","operationId",operation.toString(),403);
        lookup(colleague,"DECIDED","reviewId",id,403);

        var rejected=send(manager,REVIEWS+"/"+id+"/decisions",
                Map.of("decision","REJECT","reason","合成处置材料需要再核对"),200);
        visibleTo(rejected,null,manager);
        assertThat(single(lookup(manager,"DECIDED","reviewId",id,200))).isEqualTo(rejected);
        // 所有者也兼主管。知道申请号不代表是作出决定的人。
        assertThat(lookup(owner,"DECIDED","reviewId",id,200)).isEqualTo(empty);
        var history=single(lookup(owner,"SUBMITTED","operationId",operation.toString(),200));
        assertThat(history.path("status").asString()).isEqualTo("REJECTED");
        visibleTo(history,operation,null);
        assertThat(send(owner,item.submitUrl(),input,200)).isEqualTo(history);

        // 同一文件另一笔申请已获批。反复核对旧单和新单都必须定位到原操作，不能把批准说成已清理。
        var nextOperation=UUID.randomUUID();
        var next=send(owner,item.submitUrl(),item.form(nextOperation),200).path("id").asString();
        var approved=send(manager,REVIEWS+"/"+next+"/decisions",item.approval(),200);
        visibleTo(approved,null,manager);
        long before=disposalEvents(item.file());
        for (int i=0;i<2;i++) {
            assertThat(single(lookup(owner,"SUBMITTED","operationId",operation.toString(),200))).isEqualTo(history);
            assertThat(single(lookup(manager,"DECIDED","reviewId",id,200))).isEqualTo(rejected);
            assertThat(single(lookup(manager,"DECIDED","reviewId",next,200))).isEqualTo(approved);
            var mine=single(lookup(owner,"SUBMITTED","operationId",nextOperation.toString(),200));
            visibleTo(mine,nextOperation,null);
            assertThat(mine.path("status").asString()).isEqualTo("QUEUED");
            assertThat(mine.path("attempt").asInt()).isOne();
            assertThat(mine.path("clearedCount").asInt()).isZero();
            assertThat(mine.path("completedAt").isNull()).isTrue();
            assertThat(lookup(owner,"DECIDED","reviewId",next,200)).isEqualTo(empty);
        }
        var second=request(manager,get(REVIEWS).param("scope","DECIDED").param("reviewId",id)
                .param("page","2").param("size","1"),200);
        var remaining=json.readTree(second.getContentAsByteArray());
        assertThat(remaining.path("total").asLong()).isOne();
        assertThat(remaining.path("items").size()).isZero();
        assertThat(disposalEvents(item.file())).isEqualTo(before);
        assertThat(db.sql("SELECT COUNT(*) FROM destruction_reviews WHERE file_id=?")
                .param(item.file().toString()).query(Integer.class).single()).isEqualTo(2);
        assertThat(Files.isRegularFile(item.object())).isTrue();

        // 已有会话和正确业务编号不能代替当前权限。仅修改本测试事务内的临时岗位，结束时自动回滚。
        assertThat(db.sql("""
                DELETE FROM role_permissions WHERE role_id IN ('EMPLOYEE','ADMIN','SUPER_ADMIN')
                    AND permission_code IN ('MANAGE_FILES','APPROVE_ACCESS')
                """).update()).isPositive();
        lookup(owner,"SUBMITTED","operationId",operation.toString(),403);
        lookup(manager,"DECIDED","reviewId",id,403);
    }

    @Test
    void receiptScopesRejectMissingMixedOrDuplicateIdentifiers() throws Exception {
        when(clock.instant()).thenReturn(NOW);
        String value=UUID.randomUUID().toString();
        for (String scope:List.of("SUBMITTED","DECIDED")) {
            String key="SUBMITTED".equals(scope)?"operationId":"reviewId";
            String other="SUBMITTED".equals(scope)?"reviewId":"operationId";
            request(owner,get(REVIEWS).param("scope",scope),400);
            lookup(owner,scope,other,value,400);
            lookup(owner,scope,key,"",400);
            lookup(owner,scope,key,"1-1-1-1-1",400);
            lookup(owner,scope,key,"无效编号",400);
            request(owner,get(REVIEWS).param("scope",scope).param(key,value,value),400);
            request(owner,get(REVIEWS).param("scope",scope).param(key,value).param(other,value),400);
            request(owner,get(REVIEWS).param("scope",scope).param(key,value).param("fileId",value),400);
            request(owner,get(REVIEWS).param("scope",scope).param(key,value).param("size","101"),400);
            request(owner,get(REVIEWS).param("scope",scope).param(key,value).param("page","0"),400);
            for (String list:List.of("MINE","PENDING")) {
                lookup(owner,list,key,value,400);
                lookup(owner,list,key,"",400);
            }
        }
        request(owner,get(REVIEWS).param("scope","MINE","MINE"),400);
        request(owner,get(REVIEWS).param("scope","PENDING").param("fileId",""),400);
        request(owner,get(REVIEWS).param("scope","MINE").param("fileId",value,value),400);
        request(owner,get(REVIEWS).param("scope","UNKNOWN"),400);
        request(owner,get(REVIEWS).param("scope","MINE").param("actorId",value),400);
    }

    @Test
    void approvalRequiresIndependentDecisionAndStopsReadsBeforeAnyPhysicalDeletion() throws Exception {
        var item = create();
        UUID operation = UUID.randomUUID();
        var input = item.form(operation);
        send(colleague,item.submitUrl(),input,404);
        send(auditor,item.submitUrl(),input,403);
        send(owner,item.submitUrl(),Map.of("operationId",operation,"reason","合成申请"),400);
        var id = send(owner,item.submitUrl(),input,200).path("id").asString();
        assertThat(send(owner,item.submitUrl(),input,200).path("id").asString()).isEqualTo(id);
        send(owner,item.submitUrl(),item.form(UUID.randomUUID()),409);
        assertThat(list(owner,"MINE").path("total").asLong()).isOne();
        assertThat(list(owner,"PENDING").path("total").asLong()).isZero();
        assertThat(list(manager,"PENDING").path("total").asLong()).isOne();
        request(manager,get(REVIEWS).param("scope","PENDING").param("fileId",item.file().toString()),400);
        var filtered = request(owner,get(REVIEWS).param("scope","MINE").param("fileId",item.file().toString()),200);
        var other = request(colleague,get(REVIEWS).param("scope","MINE").param("fileId",item.file().toString()),200);
        assertThat(json.readTree(filtered.getContentAsByteArray()).path("total").asInt()).isOne();
        assertThat(json.readTree(other.getContentAsByteArray()).path("total").asInt()).isZero();
        request(colleague,get(REVIEWS).param("scope","PENDING"),403);
        request(owner,get(item.getUrl()).param("versionId",item.current().toString()),200);
        String decide = REVIEWS+"/"+id+"/decisions";
        send(owner,decide,item.approval(),403);
        send(manager,decide,Map.of("decision","APPROVE"),400);
        send(manager,decide,Map.of("decision","APPROVE","expectedCurrentVersionId",item.current(),
                "expectedVersionCount",1,"expectedTotalBytes",SIZE),409);
        send(manager,decide,Map.of("decision","REJECT","reason","  "),400);
        var pending = startCheck(item);
        var rejected = send(manager,decide,Map.of("decision","REJECT","reason","合成档案需继续保留"),200);
        assertThat(rejected.path("status").asString()).isEqualTo("REJECTED");
        checks.dispatch();
        assertThat(readCheck(owner,pending,200).path("status").asString()).isEqualTo("VERIFIED");
        request(owner,get(item.getUrl()).param("versionId",item.current().toString()),200);
        send(manager,decide,item.approval(),409);
        UUID nextOperation=UUID.randomUUID();
        String next = send(owner,item.submitUrl(),item.form(nextOperation),200).path("id").asString();
        var blocked = startCheck(item);
        // 模拟未到下一次调度时间的任务，批准销毁须当场结束，不能等到下一次扫描才阻断。
        assertThat(db.sql("UPDATE integrity_checks SET run_after=DATE_ADD(run_after, INTERVAL 20 SECOND) WHERE id=?")
                .param(blocked).update()).isOne();
        var approved = send(manager,REVIEWS+"/"+next+"/decisions",item.approval(),200);
        assertThat(approved.path("status").asString()).isEqualTo("QUEUED");
        assertThat(approved.path("attempt").asInt()).isOne();
        send(manager,REVIEWS+"/"+next+"/decisions",item.approval(),409);
        request(owner,get(item.getUrl()).param("versionId",item.current().toString()),409);
        request(owner,post(item.checkUrl()).param("versionId",item.current().toString()),409);
        readCheck(owner,blocked,404);
        var cancelled = readCheck(auditor,blocked,200);
        assertThat(cancelled.path("status").asString()).isEqualTo("SUPERSEDED");
        assertThat(cancelled.path("reasonCode").asString()).isEqualTo("DESTRUCTION_APPROVED");
        assertThat(cancelled.path("attempts").asInt()).isZero();
        when(clock.instant()).thenReturn(NOW.plusSeconds(25));
        checks.dispatch();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE action='FILE_CHECK_COMPLETED'
                    AND check_id=? AND reason_code='DESTRUCTION_APPROVED' AND outcome='SUCCESS'
                """).param(blocked).query(Integer.class).single()).isOne();
        worker.dispatch();
        assertThat(Files.isRegularFile(item.object())).isTrue();
        // 此用例不提交业务事务。只在本事务内模拟已批准队列发生故障，
        // 通过过滤链核对失败轮次、非本人、正确重试和重复提交。实际故障由独立清理测试制造。
        String retry = REVIEWS+"/"+next+"/retries";
        send(owner,retry,Map.of("expectedAttempt",1),409);
        assertThat(db.sql("UPDATE destruction_reviews SET status='FAILED' WHERE id=? AND status='QUEUED'")
                .param(next).update()).isOne();
        request(owner,post(item.checkUrl()).param("versionId",item.current().toString()),409);
        send(manager,retry,Map.of("expectedAttempt",1),404);
        send(owner,retry,Map.of("expectedAttempt",2),409);
        send(owner,retry,Map.of(),400);
        var retried = send(owner,retry,Map.of("expectedAttempt",1),202);
        visibleTo(retried,nextOperation,null);
        assertThat(retried.path("id").asString()).isEqualTo(next);
        assertThat(retried.path("status").asString()).isEqualTo("QUEUED");
        assertThat(retried.path("attempt").asInt()).isEqualTo(2);
        send(owner,retry,Map.of("expectedAttempt",1),409);
        request(owner,get(item.getUrl()).param("versionId",item.current().toString()),409);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE action='FILE_DESTRUCTION_REQUEST' AND target_id=?
                    AND outcome='SUCCESS'
                """).param(item.file().toString()).query(Integer.class).single()).isEqualTo(2);
    }
}
