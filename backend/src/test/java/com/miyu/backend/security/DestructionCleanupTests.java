package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.DestructionReview;
import com.miyu.backend.repository.DestructionQueueRepository;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.repository.RetentionRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.service.ArchiveDownloadService;
import com.miyu.backend.service.DestructionDispatcher;
import com.miyu.backend.service.DestructionService;
import com.miyu.backend.service.RetentionService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.utils.BusinessTime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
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
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.any;

/**
 * 只在隔离 MySQL 运行。必须真正提交批准、单项进度和重试，不能由一笔测试事务包围。
 * 演练索引故障、第二个对象缺失、确认进度提交前中断，以及对已批准范围的逐项核对。
 */
@EnabledIfEnvironmentVariable(named="MIYU_TEST_MYSQL",matches="true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE)
class DestructionCleanupTests {
    @TempDir static Path temporary;
    @Autowired Environment environment;
    @Autowired JdbcClient db;
    @Autowired UserRepository users;
    @Autowired FileRepository files;
    @Autowired LifecycleRepository history;
    @Autowired RetentionRepository retention;
    @Autowired RetentionService plans;
    @Autowired PrivateFileStorage storage;
    @Autowired BusinessTime time;
    @Autowired TransactionTemplate transaction;
    @Autowired DestructionService service;
    @Autowired DestructionDispatcher worker;
    @Autowired ArchiveDownloadService downloads;
    @MockitoSpyBean SearchLifecycle index;
    @MockitoSpyBean DestructionQueueRepository queue;
    private JdbcClient fixtures;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID file = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();
    private DestructionService.Scope scope;
    private Path oldObject;
    private Path newObject;
    private UUID review;

    @DynamicPropertySource
    static void isolated(DynamicPropertyRegistry config) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        config.add("MIYU_FILE_STORAGE_KEY",() -> Base64.getEncoder().encodeToString(key));
        config.add("miyu.storage.directory",() -> temporary.resolve("objects").toString());
    }

    @BeforeEach
    void prepare() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"),environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments(id,name) VALUES (?,'合成清理组')").param(department.toString()).update();
        for (UUID who : List.of(owner,manager)) {
            fixtures.sql("""
                    INSERT INTO accounts(id,department_id,username,display_name,email,password_hash,status)
                    VALUES (?,?,?,'合成清理组',?,'fixture-no-login','ACTIVE')
                    """).params(who.toString(),department.toString(),who.toString(),who+"@example.invalid").update();
            fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,?)")
                    .params(who.toString(),owner.equals(who) ? "EMPLOYEE" : "ADMIN").update();
        }
        transaction.executeWithoutResult(tx -> {
            // 这两版只走已验证的入库层，上传格式、站内身份和取件响应由另一个真实过滤链测试验证。
            var old = storage.writeInTransaction(new byte[]{1,2});
            files.insert(file,first,users.actor(owner),null,"合成处置.txt","INTERNAL","text/plain",old,time.now(),null);
            var current = storage.writeInTransaction(new byte[]{3,4,5});
            var latest = history.append(file,owner,null,current,"text/plain","",time.now());
            oldObject = temporary.resolve("objects").resolve(old.key().toString());
            newObject = temporary.resolve("objects").resolve(current.key().toString());
            scope = new DestructionService.Scope(latest,2,5);
            retention.set(file,time.now().minusSeconds(1));
        });
        plans.archive(new RetentionRepository.Candidate(owner,file));
        // 用旧进程残留的合成索引模拟恢复情形。即使归档已清理过一次，也要在销毁前再次失效。
        db.sql("""
                INSERT INTO file_search_state(file_id,version_id,generation,security_level,policy,updated_at)
                VALUES (?,?,?,'INTERNAL','synthetic',?)
                """).params(file.toString(),scope.version().toString(),UUID.randomUUID().toString(),time.now()).update();
        review = service.submit(call(owner),file,operation,scope,"合成销毁原因").id();
    }

    private static RequestContext call(UUID actor) { return new RequestContext(actor,UUID.randomUUID(),null); }
    private DestructionReview current() { return service.list(call(owner),"MINE",file,1,1).items().getFirst(); }

    /** 后台每次提交清理进度后，原申请和原决定仍可独立核对。业务状态一致，核对编号只给各自本人。 */
    private void verifyReceipts(DestructionReview progress) {
        var submitted=service.list(call(owner),"SUBMITTED",null,operation,null,1,1);
        var decided=service.list(call(manager),"DECIDED",null,null,review,1,1);
        assertThat(submitted.total()).isOne();
        assertThat(decided.total()).isOne();
        assertThat(submitted.items()).containsExactly(progress);
        assertThat(progress.operationId()).isEqualTo(operation);
        assertThat(progress.decidedBy()).isNull();
        var handled=decided.items().getFirst();
        assertThat(handled.id()).isEqualTo(progress.id());
        assertThat(handled.operationId()).isNull();
        assertThat(handled.decidedBy()).isEqualTo(manager);
        assertThat(handled.decidedAt()).isEqualTo(progress.decidedAt());
        assertThat(handled.status()).isEqualTo(progress.status());
        assertThat(handled.attempt()).isEqualTo(progress.attempt());
        assertThat(handled.clearedCount()).isEqualTo(progress.clearedCount());
        assertThat(handled.completedAt()).isEqualTo(progress.completedAt());
    }

    private int indexRows() {
        return db.sql("SELECT COUNT(*) FROM file_search_state WHERE file_id=?")
                .param(file.toString()).query(Integer.class).single();
    }

    @Test
    void authorizationCommitsBeforeIndexThenStorageAndPartialFailureKeepsQuota() throws Exception {
        var accepted = service.decide(call(manager),review,true,scope,null);
        assertThat(accepted.status()).isEqualTo("QUEUED");
        assertThat(files.usedBytes(owner)).isEqualTo(5);
        assertThat(oldObject).isRegularFile();
        assertThat(newObject).isRegularFile();
        transaction.executeWithoutResult(tx -> doThrow(new IllegalStateException("合成索引故障"))
                .doCallRealMethod().when(index).clearForDestruction(file));
        worker.dispatch();
        assertThat(indexRows()).isOne();
        assertThat(current().status()).isEqualTo("FAILED");
        assertThat(current().clearedCount()).isZero();
        assertThat(oldObject).isRegularFile();
        assertThat(newObject).isRegularFile();
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> service.retry(call(manager),review,1))
                .satisfies(error -> assertThat(error.status()).isEqualTo(404));
        Path held = Files.move(newObject,temporary.resolve(UUID.randomUUID().toString()));
        assertThat(service.retry(call(owner),review,1).attempt()).isEqualTo(2);
        worker.dispatch();
        assertThat(indexRows()).isZero();
        assertThat(current().status()).isEqualTo("FAILED");
        assertThat(current().clearedCount()).isOne();
        verifyReceipts(current());
        assertThat(oldObject).doesNotExist();
        assertThat(files.usedBytes(owner)).isEqualTo(5);
        assertThatExceptionOfType(FileWorkflowException.class)
                .isThrownBy(() -> downloads.download(call(owner),file,scope.version()))
                .satisfies(error -> assertThat(error.code()).isEqualTo("DESTRUCTION_APPROVED"));
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> service.retry(call(owner),review,1))
                .satisfies(error -> assertThat(error.status()).isEqualTo(409));
        Files.move(held,newObject);
        service.retry(call(owner),review,2);
        worker.dispatch();
        worker.dispatch();
        var done = current();
        assertThat(done.status()).isEqualTo("COMPLETED");
        verifyReceipts(done);
        assertThat(done.clearedCount()).isEqualTo(2);
        assertThat(done.completedAt()).isNotNull();
        assertThat(done.decidedAt()).isEqualTo(accepted.decidedAt());
        assertThat(done.attempt()).isEqualTo(3);
        assertThat(files.usedBytes(owner)).isZero();
        assertThat(newObject).doesNotExist();
        assertThat(db.sql("SELECT state FROM file_entries WHERE id=?").param(file.toString())
                .query(String.class).single()).isEqualTo("PURGED");
        assertThat(db.sql("""
                SELECT outcome FROM audit_events WHERE destruction_review_id=?
                    AND action='FILE_DESTRUCTION_CLEANUP' AND actor_id IS NULL
                """).param(review.toString()).query(String.class).list())
                .containsExactlyInAnyOrder("FAILURE","FAILURE","SUCCESS");
        assertThat(service.submit(call(owner),file,operation,scope,"合成销毁原因").id()).isEqualTo(review);
    }

    @Test
    void deletionBeforeProgressCommitIsRecoveredWithoutSecondApproval() {
        service.decide(call(manager),review,true,scope,null);
        doThrow(new IllegalStateException("合成进度写入失败")).doCallRealMethod().when(queue)
                .clear(any(),any(),any());
        worker.dispatch();
        assertThat(oldObject).doesNotExist();
        assertThat(newObject).isRegularFile();
        assertThat(current().clearedCount()).isZero();
        assertThat(current().status()).isEqualTo("FAILED");
        assertThat(files.usedBytes(owner)).isEqualTo(5);
        service.retry(call(owner),review,1);
        worker.dispatch();
        assertThat(current().status()).isEqualTo("COMPLETED");
        assertThat(newObject).doesNotExist();
        assertThat(files.usedBytes(owner)).isZero();
    }

    @Test
    void sameVersionCountAndSizeCannotHideChangedHistoricalObject() {
        // 已提交的归档正常没有改写入口。用夹具模拟错误恢复数据，当前版本和容量均未变化。
        fixtures.sql("UPDATE file_versions SET storage_key=? WHERE file_id=? AND id=?")
                .params(UUID.randomUUID().toString(),file.toString(),first.toString()).update();
        assertThatExceptionOfType(FileWorkflowException.class)
                .isThrownBy(() -> service.decide(call(manager),review,true,scope,null))
                .satisfies(error -> assertThat(error.code()).isEqualTo("DESTRUCTION_CHANGED"));
        worker.dispatch();
        assertThat(current().status()).isEqualTo("PENDING");
        assertThat(indexRows()).isOne();
        assertThat(oldObject).isRegularFile();
        assertThat(newObject).isRegularFile();
    }

    /** 非事务夹具只清理本测试生成的精确文件编号及账号，保留其他隔离演练记录。 */
    @AfterEach
    void removeFixtures() {
        String key = file.toString();
        fixtures.sql("DELETE FROM audit_events WHERE target_id=? OR destruction_review_id=?")
                .params(key,String.valueOf(review)).update();
        fixtures.sql("DELETE FROM destruction_items WHERE file_id=?").param(key).update();
        fixtures.sql("DELETE FROM destruction_reviews WHERE file_id=?").param(key).update();
        fixtures.sql("DELETE FROM file_search_state WHERE file_id=?").param(key).update();
        fixtures.sql("DELETE FROM personal_file_activity WHERE file_id=?").param(key).update();
        fixtures.sql("UPDATE file_entries SET current_version_id=NULL WHERE id=?").param(key).update();
        fixtures.sql("DELETE FROM file_versions WHERE file_id=?").param(key).update();
        fixtures.sql("DELETE FROM file_entries WHERE id=?").param(key).update();
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }
}
