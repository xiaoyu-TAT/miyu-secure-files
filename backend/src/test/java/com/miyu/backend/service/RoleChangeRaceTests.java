package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.RolePolicyRepository;
import com.miyu.backend.storage.ClamAvScanner;
import com.miyu.backend.storage.PrivateFileStorage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static com.miyu.backend.service.FileWorkflowTests.rejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

/**
 * 岗位策略与正文操作的真实 MySQL 事务顺序。直接调用服务，不使用测试外层事务；
 * 暂停点只控制线程推进，权限变更、原件读写、审计和事务提交仍走生产实现。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles({"mysql", "https"})
// 本套件有独立的密钥和存储目录。不要让缓存的 Spring 上下文异步处理其他套件的文件。
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=false", "miyu.search.delay-ms=3600000",
        "miyu.integrity.delay-ms=3600000", "miyu.retention.delay-ms=3600000"})
class RoleChangeRaceTests {
    private static final byte[] FIRST = "合成初版".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEXT = "合成修订版".getBytes(StandardCharsets.UTF_8);
    @TempDir static Path directory;
    @Autowired private Environment environment;
    @Autowired private JdbcClient db;
    @Autowired private FileService files;
    @Autowired private LifecycleService lifecycle;
    @Autowired private ApprovalService approvals;
    @Autowired private AccessRequestService requests;
    @Autowired private WorkspaceService workspace;
    @Autowired private RolePolicyService roles;
    @MockitoSpyBean private ClamAvScanner scanner;
    @MockitoSpyBean private PrivateFileStorage storage;
    @MockitoSpyBean private RolePolicyRepository policies;

    private final UUID department = UUID.randomUUID(), member = UUID.randomUUID(), manager = UUID.randomUUID();
    private final String role = "TEST_" + UUID.randomUUID();
    private final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    private JdbcClient fixtures;
    private UUID owner = member;

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        var random = new SecureRandom();
        for (String key : List.of("MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY")) {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            properties.add(key, () -> Base64.getEncoder().encodeToString(bytes));
        }
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
        properties.add("miyu.https.parts", () -> directory.resolve("parts").toString());
    }

    /** 迁移账号仅用于建立、清理独立夹具。变更随机岗位，避免污染其他测试的内置岗位。 */
    @BeforeEach
    void prepare() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成岗位并发组')").param(department.toString()).update();
        fixtures.sql("INSERT INTO roles (id, name) VALUES (?, '合成并发岗位')").param(role).update();
        for (String permission : List.of("MANAGE_FILES", "UPLOAD_FILES", "REQUEST_ACCESS")) {
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)")
                    .params(role, permission).update();
        }
        FileWorkflowTests.addAccount(fixtures, department, manager, "SUPER_ADMIN");
        FileWorkflowTests.addAccount(fixtures, department, member, role);
    }

    @AfterEach
    void cleanup() {
        fixtures.sql("DELETE FROM audit_events WHERE actor_id IN (?,?,?)")
                .params(member.toString(), manager.toString(), owner.toString()).update();
        FileWorkflowTests.cleanup(fixtures, department, owner);
        fixtures.sql("DELETE FROM role_permissions WHERE role_id=?").param(role).update();
        fixtures.sql("DELETE FROM roles WHERE id=?").param(role).update();
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    /** 使用真实预览产生的确认值，排除预览失效、配置过期等无关拒绝。 */
    private RolePolicyService.Update change(List<String> retained) {
        var draft = new RolePolicyService.Update(retained, List.of(), 1L, null);
        var impact = roles.preview(manager, role, draft);
        assertThat(impact.changedAccounts()).isOne();
        return new RolePolicyService.Update(retained, List.of(), 1L, impact.impactKey());
    }

    private void save(RequestContext request, RolePolicyService.Update update) {
        var result = roles.save(request, role, update);
        assertThat(result.version()).isEqualTo(2);
        assertThat(result.permissions()).containsExactlyInAnyOrderElementsOf(update.permissions());
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE request_id=? AND actor_id=? AND policy_role_id=?
                  AND policy_version=2 AND action='ROLE_POLICY_UPDATED' AND outcome='SUCCESS'
                """).params(request.requestId().toString(), manager.toString(), role).query(Integer.class).single()).isOne();
    }

    /** 暂停在业务动作内部。等待和释放都有上限，防止失败路径遗留持锁线程。 */
    private void pause() throws InterruptedException {
        entered.countDown();
        assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
    }

    private long storedFiles() throws IOException {
        try (var paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    /** 文件已通过首次资格判断，扫描尚未返回时只撤上传权。后续入库须重查，且不得遗留配额或原件。 */
    @Test
    void uploadRoleRemovedDuringScanRejectsPersistence() throws Exception {
        var request = call(member);
        var update = change(List.of("MANAGE_FILES", "REQUEST_ACCESS"));
        long before = storedFiles();
        assertThat(files.usedBytes(call(member))).isZero();
        doAnswer(invocation -> {
            pause();
            return invocation.callRealMethod();
        }).when(scanner).inspect(FIRST);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var upload = workers.submit(() -> rejected(() ->
                    files.upload(request, "合成岗位检查.txt", FIRST, "INTERNAL", null), 403, "FORBIDDEN"));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                workers.submit(() -> save(call(manager), update)).get(10, TimeUnit.SECONDS);
                assertThat(upload.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            upload.get(10, TimeUnit.SECONDS);
        }
        assertThat(files.usedBytes(call(member))).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM file_entries WHERE owner_id=?").param(member.toString())
                .query(Integer.class).single()).isZero();
        assertThat(storedFiles()).isEqualTo(before);
        deniedAudit(request, "FILE_UPLOAD", "NO_GRANT", null);
    }

    private record Subject(UUID file, UUID first, UUID current, UUID grant) {}

    /** 用独立所有者先换版再授予直接下载权，两份不同正文必须均可读取，防止错误版本也被视为正确拒绝。 */
    private Subject readableVersions() {
        owner = UUID.randomUUID();
        FileWorkflowTests.addAccount(fixtures, department, owner, "EMPLOYEE");
        var file = files.upload(call(owner), "合成岗位复核.txt", FIRST, "INTERNAL", null);
        var next = lifecycle.upload(call(owner), file.id(), file.versionId(), file.name(), NEXT, "合成修订");
        var grant = approvals.grant(call(owner), file.id(), member, true, null, null);
        assertThat(files.download(call(member), file.id())).isEqualTo(NEXT);
        assertThat(lifecycle.download(call(member), file.id(), file.versionId()).body()).isEqualTo(FIRST);
        return new Subject(file.id(), file.versionId(), next.id(), grant.id());
    }

    private void deniedAudit(RequestContext request, String action, String reason, UUID file) {
        // 同一请求应只有该条拒绝记录。若还出现成功事件，single() 也会使测试失败。
        var row = db.sql("SELECT actor_id, target_id, action, outcome, reason_code FROM audit_events WHERE request_id=?")
                .param(request.requestId().toString()).query().singleRow();
        assertThat(row).containsEntry("actor_id", member.toString()).containsEntry("action", action)
                .containsEntry("target_id", file == null ? null : file.toString())
                .containsEntry("outcome", "DENIED").containsEntry("reason_code", reason);
    }

    private void deniedDownload(Subject subject, boolean historical) {
        var request = call(member);
        if (historical) {
            rejected(() -> lifecycle.download(request, subject.file(), subject.first()), 404, "NOT_FOUND");
        } else {
            rejected(() -> files.download(request, subject.file()), 404, "NOT_FOUND");
        }
        deniedAudit(request, historical ? "FILE_VERSION_DOWNLOAD" : "FILE_DOWNLOAD", "NOT_FOUND", subject.file());
    }

    private void checkGrant(Subject subject) {
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_acl WHERE id=? AND file_id=? AND subject_id=?
                  AND revoked_at IS NULL AND expires_at>UTC_TIMESTAMP(6)
                  AND JSON_CONTAINS(permissions, JSON_QUOTE('VIEW'))
                  AND JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD'))
                """).params(subject.grant().toString(), subject.file().toString(), member.toString())
                .query(Integer.class).single()).isOne();
    }

    private long waiting() {
        return db.sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_current_waits'").query((row, i) -> row.getLong(2)).single();
    }

    /** 独立实例的等待数从零升至预期值，并且请求仍未返回，才能释放持锁事务。轮询间隔不决定先后。 */
    private void awaitWaiters(Future<?>... pending) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (waiting() != pending.length) {
            for (var task : pending) {
                if (task.isDone()) {
                    task.get();
                    throw new AssertionError("预期等待账号锁的请求过早完成");
                }
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }
        for (var task : pending) assertThat(task.isDone()).isFalse();
    }

    /** 停在策略审计完成但岗位变更尚未提交时，让各业务请求真正排到账号锁之后，再放行变更事务。 */
    private void roleChangeFirst(RolePolicyService.Update update, Runnable... actions) throws Exception {
        var request = call(manager);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            pause();
            return result;
        }).when(policies).audit(request, role, 2L);
        assertThat(waiting()).isZero();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var change = workers.submit(() -> save(request, update));
            var pending = new Future<?>[actions.length];
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < actions.length; i++) pending[i] = workers.submit(actions[i]);
                awaitWaiters(pending);
                assertThat(policies.permissions(role)).contains("MANAGE_FILES", "UPLOAD_FILES", "REQUEST_ACCESS");
            } finally {
                release.countDown();
            }
            change.get(10, TimeUnit.SECONDS);
            for (var task : pending) task.get(10, TimeUnit.SECONDS);
        }
    }

    /** 两个下载请求须等待岗位变更提交，不能沿用先前可见的权限。 */
    @Test
    void roleChangeFirstBlocksCurrentAndHistoricalDownloads() throws Exception {
        var subject = readableVersions();
        roleChangeFirst(change(List.of()), () -> deniedDownload(subject, false), () -> deniedDownload(subject, true));
        checkGrant(subject);
    }

    /** 目录写操作本身已串行，关键是拿到所有者行锁后必须依据新岗位判断，拒绝时保持原件及目录不变。 */
    @Test
    void roleChangeFirstBlocksTrashAndFolderCreation() throws Exception {
        var file = files.upload(call(member), "合成回收检查.txt", FIRST, "INTERNAL", null);
        var trash = call(member);
        var folder = call(member);
        roleChangeFirst(change(List.of()),
                () -> rejected(() -> lifecycle.trash(trash, file.id(), null), 403, "FORBIDDEN"),
                () -> rejected(() -> workspace.create(folder, null, "合成工作目录", "INTERNAL"), 403, "FORBIDDEN"));
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_entries WHERE owner_id=? AND id=? AND current_version_id=?
                  AND state='ACTIVE' AND deleted_at IS NULL AND deleted_by IS NULL
                """).params(member.toString(), file.id().toString(), file.versionId().toString())
                .query(Integer.class).single()).isOne();
        assertThat(db.sql("SELECT COUNT(*) FROM file_entries WHERE owner_id=? AND kind='FOLDER'")
                .param(member.toString()).query(Integer.class).single()).isZero();
        deniedAudit(folder, "FILE_FOLDER_CREATED", "NO_GRANT", null);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND outcome='SUCCESS'")
                .param(trash.requestId().toString()).query(Integer.class).single()).isZero();
    }

    /** 只撤申请资格，保留文件功能。使用不携带交接版本号的手工入口，不应新建申请或消费原始提醒。 */
    @Test
    void roleChangeFirstBlocksManualAccessRequest() throws Exception {
        owner = UUID.randomUUID();
        FileWorkflowTests.addAccount(fixtures, department, owner, "EMPLOYEE");
        var file = files.upload(call(owner), "合成手工申请.txt", FIRST, "INTERNAL", member);
        var request = call(member);
        roleChangeFirst(change(List.of("MANAGE_FILES", "UPLOAD_FILES")), () ->
                rejected(() -> requests.request(request, file.id(), true, false, "合成交接用途"), 403, "FORBIDDEN"));
        deniedAudit(request, "ACCESS_REQUEST_SUBMITTED", "NO_GRANT", file.id());
        assertThat(db.sql("SELECT COUNT(*) FROM access_requests WHERE file_id=?")
                .param(file.id().toString()).query(Integer.class).single()).isZero();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_entries WHERE id=? AND current_version_id=?
                  AND request_applicant_id=? AND request_notice_pending=TRUE
                """).params(file.id().toString(), file.versionId().toString(), member.toString())
                .query(Integer.class).single()).isOne();
    }

    /** 当前下载先拿到账号和文件锁。直到真实原件读完、成功审计提交后，岗位修改才能替换权限。 */
    @Test
    void readFirstFinishesBeforeRoleChange() throws Exception {
        var subject = readableVersions();
        var update = change(List.of());
        var request = call(member);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            pause();
            return result;
        }).when(storage).read(any(PrivateFileStorage.Stored.class));
        doAnswer(invocation -> {
            // 在变更事务内按请求、版本、实际授权依据核对，避免把前置成功读当成本轮证据。
            assertThat(db.sql("""
                    SELECT COUNT(*) FROM audit_events WHERE request_id=? AND actor_id=? AND target_id=?
                      AND action='FILE_DOWNLOAD' AND outcome='SUCCESS' AND version_id=? AND acl_id=? AND view_acl_id=?
                    """).params(request.requestId().toString(), member.toString(), subject.file().toString(),
                    subject.current().toString(), subject.grant().toString(), subject.grant().toString())
                    .query(Integer.class).single()).isOne();
            return invocation.callRealMethod();
        }).when(policies).replace(role, update.permissions(), update.menus(), 2L);
        assertThat(waiting()).isZero();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = workers.submit(() -> files.download(request, subject.file()));
            Future<?> change;
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                change = workers.submit(() -> save(call(manager), update));
                awaitWaiters(change);
            } finally {
                release.countDown();
            }
            assertThat(read.get(10, TimeUnit.SECONDS)).isEqualTo(NEXT);
            change.get(10, TimeUnit.SECONDS);
        }
        verify(policies).replace(role, update.permissions(), update.menus(), 2L);
        checkGrant(subject);
        deniedDownload(subject, false);
        deniedDownload(subject, true);
    }
}
