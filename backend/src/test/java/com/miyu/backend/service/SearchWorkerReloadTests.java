package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.search.AiProcessing;
import com.miyu.backend.search.EnterpriseModels.*;
import com.miyu.backend.search.EnterpriseSearch;
import com.miyu.backend.search.ModelTransport;
import com.miyu.backend.search.SearchDocuments;
import com.miyu.backend.search.SearchWorker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * 只运行于临时 MySQL。使用真实上传、分级、加密、审批、审计及本机检索，测试方法不套回滚事务，
 * 每次调度都要重新读取已提交的批次。用清空单批内存模拟重启后的冷读，用目录模拟存储暂时不可读。
 * 传输层始终由内存替身接管，计数只表示代码走到了模型调用入口。
 */
@EnabledIfEnvironmentVariable(named="MIYU_TEST_MYSQL",matches="true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties="miyu.search.delay-ms=3600000")
class SearchWorkerReloadTests {
    private static final Instant START=Instant.parse("2026-12-20T01:00:00Z");
    private static final String GUIDE="部门例会安排已放在内网，参会同事请提前准备。";
    @TempDir static Path root;
    @MockitoBean Clock clock;
    @MockitoBean ModelTransport model;
    @Autowired FileService files;
    @Autowired LifecycleService lifecycle;
    @Autowired SearchWorker worker;
    @MockitoSpyBean SearchDocuments documents;
    @Autowired AiProcessing approval;
    @Autowired EnterpriseSearch search;
    @Autowired JdbcClient db;
    @Autowired Environment environment;

    private final UUID department=UUID.randomUUID(),owner=UUID.randomUUID(),admin=UUID.randomUUID();
    private final AtomicInteger calls=new AtomicInteger();
    private JdbcClient fixtures;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        byte[] key=new byte[32];
        new SecureRandom().nextBytes(key);
        properties.add("MIYU_FILE_STORAGE_KEY",() -> Base64.getEncoder().encodeToString(key));
        properties.add("miyu.storage.directory",() -> root.resolve("files").toString());
        properties.add("miyu.classification.local-enabled",() -> false);
    }

    @BeforeEach
    void prepare() {
        at(0);
        when(model.enabled()).thenReturn(true);
        when(model.embed(anyList(),any())).thenAnswer(invocation -> {
            BooleanSupplier permission=invocation.getArgument(1);
            assertThat(permission.getAsBoolean()).isTrue();
            calls.incrementAndGet();
            float[] vector=new float[1024];
            vector[1]=1f;
            return List.of(vector);
        });
        fixtures=JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"),environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id,name) VALUES (?, '合成重载组')").param(department.toString()).update();
        FileWorkflowTests.addAccount(fixtures,department,owner,"EMPLOYEE");
        FileWorkflowTests.addAccount(fixtures,department,admin,"ADMIN");
    }

    @AfterEach
    void cleanup() {
        // 搜索汇总未指定文件，先按本次唯一操作者移除，再让测试共用夹具清理该部门的一切文件依赖。
        fixtures.sql("DELETE FROM audit_events WHERE actor_id=? AND target_id IS NULL").param(owner.toString()).update();
        FileWorkflowTests.cleanup(fixtures,department,owner);
    }

    private void at(long seconds) { when(clock.instant()).thenReturn(START.plusSeconds(seconds)); }
    private static RequestContext call(UUID user) { return new RequestContext(user,UUID.randomUUID(),"127.0.0.1"); }
    private FileInfo upload(String name) {
        return files.upload(call(owner),name+".txt",GUIDE.getBytes(StandardCharsets.UTF_8),"INTERNAL",null);
    }
    private Review propose(FileInfo file,long duration) {
        worker.local(file.id());
        var state=approval.state(call(owner),file.id());
        assertThat(state.canRequest()).isTrue();
        return approval.propose(call(owner),file.id(),new Proposal(file.versionId(),state.generation(),file.securityLevel(),
                state.policy(),UUID.randomUUID(),"合成例会核对",START.plusSeconds(duration)));
    }
    private void approve(Review review) {
        var result=approval.decide(call(admin),review.id(),new Decision(review.versionId(),review.generation(),
                review.securityLevel(),review.policy(),"APPROVE",null));
        assertThat(result.status()).isEqualTo("APPROVED");
    }
    private Review ready(FileInfo file,long duration) {
        var review=propose(file,duration);
        approve(review);
        worker.vectorize(file.id());
        assertThat(approval.state(call(owner),file.id()).cloudState()).isEqualTo("READY");
        return review;
    }

    /** 测试只移除进程内的片段，持久化字段、存储和业务凭据均保持原样。 */
    private void cold(UUID generation) {
        ReflectionTestUtils.invokeMethod(documents,"drop",generation);
    }
    private Path object(FileInfo file) {
        String key=fixtures.sql("SELECT storage_key FROM file_versions WHERE id=?")
                .param(file.versionId().toString()).query(String.class).single();
        return root.resolve("files").resolve(UUID.fromString(key).toString());
    }
    private void unavailable(FileInfo file) throws IOException {
        var path=object(file);
        Files.move(path,root.resolve(file.versionId().toString()));
        Files.createDirectory(path);
    }
    private void restore(FileInfo file) throws IOException {
        var path=object(file);
        Files.delete(path);
        Files.move(root.resolve(file.versionId().toString()),path);
    }

    private record Attempt(int failures,LocalDateTime after,String state,String embedding,byte[] vectors) {}
    private Attempt current(FileInfo file) {
        return db.sql("SELECT reload_failures,reload_after,state,embedding,vector_blob FROM file_search_state WHERE file_id=?")
                .param(file.id().toString()).query((r,i) -> new Attempt(r.getInt(1),r.getObject(2,LocalDateTime.class),
                        r.getString(3),r.getString(4),r.getBytes(5))).single();
    }

    private void checkWaiting(FileInfo file,int count,long deadline,byte[] original) {
        var now=current(file);
        assertThat(now.state()).isEqualTo("READY");
        assertThat(now.failures()).isEqualTo(count);
        assertThat(now.after()).isEqualTo(LocalDateTime.ofInstant(START.plusSeconds(deadline),ZoneOffset.UTC));
        assertThat(now.embedding()).isEqualTo("READY");
        assertThat(now.vectors()).isEqualTo(original);
        assertThat(approval.state(call(owner),file.id()).state()).isEqualTo("QUEUED");
        assertThat(worker.pendingLocal()).doesNotContain(file.id());
        assertThat(worker.pendingVectors()).doesNotContain(file.id());
    }

    private Result question(FileInfo file,boolean cloud) {
        return search.query(call(owner),new Question("部门例会如何安排","FILE",file.id(),null,null,cloud));
    }

    /**
     * 只在独立夹具里改变这一版的来源标记，模拟换进不配桶的进程。密文仍在本机，
     * 可以反证后台既未走 MINIO，也未偷偷改读同名本地文件。恢复标记只用于验证原许可及向量可复用。
     */
    private void source(FileInfo file,String backend) {
        assertThat(fixtures.sql("UPDATE file_versions SET storage_backend=? WHERE file_id=? AND id=?")
                .params(backend,file.id().toString(),file.versionId().toString()).update()).isOne();
    }

    @Test
    void unconfiguredBucketPreservesApprovalAndVectorsWithoutServingFragments() {
        var remote=upload("合成待接入");
        var granted=ready(remote,600);
        byte[] original=current(remote).vectors();
        assertThat(original).isNotEmpty();
        var pending=upload("合成待审批");
        var waiting=propose(pending,600);
        var local=upload("合成本地对照");
        var available=ready(local,600);
        source(remote,"MINIO");
        source(pending,"MINIO");
        cold(granted.generation());
        cold(waiting.generation());
        calls.set(0);
        clearInvocations(model);
        // 跨越真实故障的全部重试时间。即使队列先前已取得文件编号，锁内也必须重新判断当前版本。
        for (long elapsed:List.of(0L,5L,35L,155L,300L)) {
            at(elapsed);
            for (var file:List.of(remote,pending)) {
                worker.local(file.id());
                worker.vectorize(file.id());
                var saved=current(file);
                assertThat(saved.state()).isEqualTo("READY");
                assertThat(saved.failures()).isZero();
                assertThat(saved.after()).isNull();
            }
            assertThat(worker.pendingLocal()).doesNotContain(remote.id(),pending.id());
        }
        assertThat(current(remote).vectors()).isEqualTo(original);
        assertThat(current(remote).embedding()).isEqualTo("READY");
        var approved=approval.state(call(owner),remote.id());
        assertThat(approved.reviewId()).isEqualTo(granted.id());
        assertThat(approved.state()).isEqualTo("QUEUED");
        assertThat(approved.cloudState()).isEqualTo("WAITING");
        var open=approval.state(call(owner),pending.id());
        assertThat(open.reviewId()).isEqualTo(waiting.id());
        assertThat(open.cloudState()).isEqualTo("PENDING");
        assertThat(open.canRequest() || open.canRebuild()).isFalse();
        assertThat(db.sql("SELECT COUNT(*) FROM security_alerts WHERE file_id IN (?,?)")
                .params(remote.id().toString(),pending.id().toString()).query(Integer.class).single()).isZero();
        assertThat(question(remote,true).sources()).isEmpty();
        var mixed=search.query(call(owner),new Question("部门例会如何安排","MINE",null,null,null,true));
        assertThat(List.of(mixed.route(),mixed.reason(),mixed.attempt(),mixed.scopeCount(),mixed.searchableCount()))
                .containsExactly("LOCAL","INCOMPLETE_SCOPE","NONE",3,1);
        assertThat(mixed.sources()).extracting(Source::generation).containsExactly(available.generation());
        // 已建索引的历史回执不能代替本次重载。主管暂不能批准，申请人仍能主动撤回。
        assertThatThrownBy(() -> approve(waiting)).isInstanceOf(FileWorkflowException.class).hasMessage("AI_POLICY_CHANGED");
        approval.withdraw(call(owner),waiting.id());
        assertThat(approval.list(call(owner),"MINE",waiting.id(),null,1,10).items())
                .extracting(Review::status).containsExactly("WITHDRAWN");
        assertThat(worker.pendingLocal()).doesNotContain(pending.id());
        source(remote,"LOCAL");
        worker.local(remote.id());
        var recovered=approval.state(call(owner),remote.id());
        assertThat(recovered.reviewId()).isEqualTo(granted.id());
        assertThat(recovered.generation()).isEqualTo(granted.generation());
        assertThat(recovered.cloudState()).isEqualTo("READY");
        assertThat(current(remote).vectors()).isEqualTo(original);
        assertThat(question(remote,false).sources()).hasSize(1);
        verify(model,never()).embed(anyList(),any());
        verify(model,never()).select(any(),anyList(),any());
    }

    @Test
    void unconfiguredBucketDoesNotBlockLocalQueueOrPermissionExpiry() {
        // 先填满本地补建的 12 个名额和向量处理的 4 个名额。若在取回候选后才过滤，
        // 后来上传的本地版本就会一直排在不能处理的版本后面。
        for (int i=0;i<12;i++) {
            var file=upload("合成待建"+i);
            source(file,"MINIO");
            worker.local(file.id());
            assertThat(approval.state(call(owner),file.id()).generation()).isNull();
        }
        var waiting=new ArrayList<FileInfo>();
        for (int i=0;i<4;i++) {
            var file=upload("合成等待向量"+i);
            var grant=propose(file,600);
            approve(grant);
            cold(grant.generation());
            source(file,"MINIO");
            waiting.add(file);
        }
        var expiring=upload("合成到期许可");
        var review=ready(expiring,2);
        cold(review.generation());
        source(expiring,"MINIO");
        at(3);
        var fresh=upload("合成本地后到");
        var vector=upload("合成本地待处理");
        var allowed=propose(vector,600);
        approve(allowed);
        assertThat(worker.pendingLocal()).contains(fresh.id(),expiring.id());
        assertThat(worker.pendingVectors()).contains(vector.id()).doesNotContainAnyElementsOf(
                waiting.stream().map(FileInfo::id).toList());
        worker.local(expiring.id());
        worker.local(fresh.id());
        worker.vectorize(vector.id());
        assertThat(approval.state(call(owner),fresh.id()).state()).isEqualTo("READY");
        assertThat(approval.state(call(owner),vector.id()).cloudState()).isEqualTo("READY");
        for (var file:waiting) assertThat(current(file).embedding()).isEqualTo("WAITING");
        assertThat(approval.list(call(owner),"MINE",review.id(),null,1,10).items())
                .extracting(Review::status).containsExactly("EXPIRED");
        assertThat(current(expiring).state()).isEqualTo("QUEUED");
        assertThat(current(expiring).vectors()).isNull();
        assertThat(worker.pendingLocal()).doesNotContain(expiring.id());
        // 账号停用后即使原桶仍未接入，也必须及时结案。二次收到相同调度编号不能写第二份审计。
        assertThat(fixtures.sql("UPDATE accounts SET status='DISABLED' WHERE id=?")
                .param(owner.toString()).update()).isOne();
        assertThat(worker.pendingLocal()).containsAll(waiting.stream().map(FileInfo::id).toList());
        for (var file:waiting) {
            worker.local(file.id());
            worker.local(file.id());
            assertThat(current(file).state()).isEqualTo("QUEUED");
            assertThat(current(file).embedding()).isEqualTo("NONE");
            assertThat(db.sql("""
                    SELECT COUNT(*) FROM file_ai_reviews r JOIN audit_events e ON e.ai_review_id=r.id
                    WHERE r.file_id=? AND r.status='CLOSED' AND e.action='FILE_AI_CLOSED'
                      AND e.reason_code='AI_CONDITIONS_ENDED'
                    """).param(file.id().toString()).query(Integer.class).single()).isOne();
        }
        assertThat(worker.pendingLocal()).doesNotContainAnyElementsOf(waiting.stream().map(FileInfo::id).toList());
        assertThat(calls.get()).isEqualTo(2);
    }

    /**
     * 数据库显示两份文件都已完成索引和审批，但第一次收集候选时只有第一份驻留内存。
     * 在最后一次 contains 已读出 false、尚未返回调用者时完成真实本机重载，稳定重现候选收集与
     * 外发分流之间的变化。只安排调用次序，不伪造可读性、索引内容、授权状态或模型选择依据。
     */
    @Test
    void partialSnapshotStaysLocalEvenIfLastDocumentLoadsBeforeRouting() {
        var pair=List.of(upload("合成例会甲"),upload("合成例会乙")).stream()
                .sorted(java.util.Comparator.comparing(file -> file.id().toString())).toList();
        var first=pair.getFirst();
        var last=pair.getLast();
        var loaded=ready(first,600);
        var absent=ready(last,600);
        cold(absent.generation());
        assertThat(current(first).state()).isEqualTo("READY");
        assertThat(current(last).state()).isEqualTo("READY");
        assertThat(calls.get()).isEqualTo(2);
        calls.set(0);
        clearInvocations(model);
        when(model.select(any(),anyList(),any())).thenAnswer(invocation -> {
            BooleanSupplier permission=invocation.getArgument(2);
            assertThat(permission.getAsBoolean()).isTrue();
            calls.incrementAndGet();
            return List.of(1);
        });
        var gate=new AtomicBoolean();
        // contains 属于检索包内部方法，测试借用 Spring 工具安装单批拦截，避免为夹具扩大生产接口。
        var controlled=doAnswer(invocation -> {
            boolean wasLoaded=(boolean)invocation.callRealMethod();
            if (gate.compareAndSet(false,true)) {
                assertThat(wasLoaded).isFalse();
                worker.local(last.id());
                assertThat(approval.state(call(owner),last.id()).cloudState()).isEqualTo("READY");
            }
            return wasLoaded;
        }).when(documents);
        ReflectionTestUtils.invokeMethod(controlled,"contains",absent.generation());

        var input=new Question("部门例会如何安排","MINE",null,null,null,true);
        var partial=search.query(call(owner),input);
        assertThat(gate.get()).isTrue();
        assertThat(List.of(partial.route(),partial.reason(),partial.attempt(),partial.scopeCount(),
                partial.searchableCount(),calls.get())).containsExactly("LOCAL","INCOMPLETE_SCOPE","NONE",2,1,0);
        assertThat(partial.sources()).extracting(Source::generation).containsExactly(loaded.generation());
        assertThat(partial.answer()).isNull();
        verify(model,never()).embed(anyList(),any());
        verify(model,never()).select(any(),anyList(),any());

        // 下一次重新收集范围，两个批次都已就绪。只调用一次问题向量和一次引用选择。
        var complete=search.query(call(owner),input);
        assertThat(complete.route()).isEqualTo("HYBRID");
        assertThat(complete.attempt()).isEqualTo("CONTEXT");
        assertThat(complete.scopeCount()).isEqualTo(2);
        assertThat(complete.searchableCount()).isEqualTo(2);
        assertThat(complete.sources()).extracting(Source::generation)
                .containsExactlyInAnyOrder(loaded.generation(),absent.generation());
        assertThat(complete.citations()).containsExactly(1);
        verify(model).embed(anyList(),any());
        verify(model).select(any(),anyList(),any());
        assertThat(calls.get()).isEqualTo(2);
    }

    /** 独立核对 5、30、120 秒相对于上次失败的边界。第二次冷启动不能重置累计等待次数。 */
    @Test
    void restoresApprovedVectorsAfterThreeBoundedLocalReadDelays() throws IOException {
        var file=upload("合成例会");
        var review=ready(file,600);
        byte[] original=current(file).vectors();
        assertThat(original).isNotEmpty();
        cold(review.generation());
        unavailable(file);
        long[] due={5,35,155};
        for (int i=0;i<due.length;i++) {
            worker.local(file.id());
            checkWaiting(file,i+1,due[i],original);
            var answer=question(file,true);
            assertThat(answer.searchableCount()).isZero();
            assertThat(answer.sources()).isEmpty();
            assertThat(answer.attempt()).isEqualTo("NONE");
            assertThat(answer.reason()).isEqualTo("INCOMPLETE_SCOPE");
            cold(review.generation());
            at(due[i]-1);
            if (i==2) restore(file);
            worker.local(file.id());
            worker.vectorize(file.id());
            checkWaiting(file,i+1,due[i],original);
            at(due[i]);
            assertThat(worker.pendingLocal()).contains(file.id());
        }
        worker.local(file.id());
        worker.vectorize(file.id());
        var result=approval.state(call(owner),file.id());
        assertThat(result.generation()).isEqualTo(review.generation());
        assertThat(result.reviewId()).isEqualTo(review.id());
        assertThat(result.cloudState()).isEqualTo("READY");
        assertThat(current(file).vectors()).isEqualTo(original);
        assertThat(current(file).failures()).isZero();
        assertThat(current(file).after()).isNull();
        assertThat(question(file,false).sources()).hasSize(1);
        assertThat(calls.get()).isOne();
        verify(model,never()).select(any(),anyList(),any());
        var evidence=db.sql("""
                SELECT request_id,reason_code,outcome FROM audit_events
                WHERE actor_id IS NULL AND subject_id=? AND target_id=? AND version_id=? AND ai_review_id=?
                  AND action='FILE_INDEX_LOCAL' AND reason_code LIKE 'INDEX_RELOAD_%'
                """).params(owner.toString(),file.id().toString(),file.versionId().toString(),review.id().toString())
                .query((r,n) -> List.of(r.getString(1),r.getString(2)+"/"+r.getString(3))).list();
        assertThat(evidence).extracting(row -> row.getFirst()).hasSize(4).doesNotHaveDuplicates();
        assertThat(evidence).extracting(row -> row.getLast()).containsExactlyInAnyOrder(
                "INDEX_RELOAD_DEFERRED/FAILURE","INDEX_RELOAD_DEFERRED/FAILURE",
                "INDEX_RELOAD_DEFERRED/FAILURE","INDEX_RELOAD_RECOVERED/SUCCESS");
    }

    @Test
    void fourthUnreadableReadRequiresExplicitRebuild() throws IOException {
        var file=upload("合成超时");
        var review=ready(file,600);
        cold(review.generation());
        unavailable(file);
        for (long tick:List.of(0L,5L,35L,155L)) {
            at(tick);
            worker.local(file.id());
        }
        restore(file);
        at(340);
        assertThat(worker.pendingLocal()).doesNotContain(file.id());
        worker.local(file.id());
        var failed=approval.state(call(owner),file.id());
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.canRebuild()).isTrue();
        assertThat(failed.reviewId()).isNull();
        assertThat(current(file).after()).isNull();
        assertThat(current(file).vectors()).isNull();
        // 许可应在重试用尽时结束，不能等用户后来重建时才补记关闭。
        assertClosedByExhaustion(file,review);
        approval.rebuild(call(owner),file.id(),new Rebuild(file.versionId(),review.generation()));
        worker.local(file.id());
        assertRetired(file,review);
        assertClosedByExhaustion(file,review);
        assertThat(calls.get()).isOne();
    }

    /** 已批准和待审批两种单据都须有明确的关闭回执，审批结束与本机处理失败分别记账。 */
    private void assertClosedByExhaustion(FileInfo file,Review review) {
        var history=approval.list(call(owner),"MINE",review.id(),null,1,10);
        assertThat(history.items()).extracting(Review::status).containsExactly("CLOSED");
        assertThat(db.sql("""
                SELECT CONCAT(action,'/',outcome) FROM audit_events
                WHERE target_id=? AND version_id=? AND ai_review_id=? AND actor_id IS NULL
                    AND reason_code='INDEX_RELOAD_EXHAUSTED'
                """).params(file.id().toString(),review.versionId().toString(),review.id().toString())
                .query(String.class).list()).containsExactlyInAnyOrder("FILE_AI_CLOSED/SUCCESS","FILE_INDEX_LOCAL/FAILURE");
    }

    /** 等待期间保留撤回入口和待审编号。最后一次读取仍失败后，原审批不能再被办理或静默恢复。 */
    @Test
    void pendingReviewRemainsVisibleDuringBackoffAndClosesOnlyOnExhaustion() throws IOException {
        var file=upload("合成待审重载");
        var review=propose(file,600);
        cold(review.generation());
        unavailable(file);
        for (long tick:List.of(0L,5L,35L)) {
            at(tick);
            worker.local(file.id());
            var pending=approval.state(call(owner),file.id());
            assertThat(pending.state()).isEqualTo("QUEUED");
            assertThat(pending.cloudState()).isEqualTo("PENDING");
            assertThat(pending.reviewId()).isEqualTo(review.id());
            assertThat(pending.canRebuild()).isFalse();
            assertThat(approval.list(call(owner),"MINE",review.id(),null,1,10).items())
                    .extracting(Review::status).containsExactly("PENDING");
        }
        at(155);
        worker.local(file.id());
        var failed=approval.state(call(owner),file.id());
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.reviewId()).isNull();
        assertThat(failed.canRebuild()).isTrue();
        assertClosedByExhaustion(file,review);
        restore(file);
        FileWorkflowTests.rejected(() -> approve(review),409,"AI_POLICY_CHANGED");
        worker.local(file.id());
        worker.vectorize(file.id());
        assertClosedByExhaustion(file,review);
        assertThat(calls.get()).isZero();
        verify(model,never()).embed(anyList(),any());
        verify(model,never()).select(any(),anyList(),any());
    }

    /** 确认缺失不猜测为损坏，确认损坏必须隔离。首次建库需要原件，不能借用只为重载保留的机会。 */
    @Test
    void missingCorruptAndFreshObjectsNeverEnterReloadBackoff() throws IOException {
        var missing=upload("合成缺失");
        var original=ready(missing,600);
        cold(original.generation());
        Files.delete(object(missing));
        worker.local(missing.id());
        assertThat(current(missing).state()).isEqualTo("FAILED");
        assertThat(current(missing).after()).isNull();
        assertThat(current(missing).vectors()).isNull();
        assertThat(integrity(missing)).isNotEqualTo("FAILED");

        var damaged=upload("合成损坏");
        var prior=ready(damaged,600);
        cold(prior.generation());
        Files.write(object(damaged),new byte[]{1});
        worker.local(damaged.id());
        assertThat(integrity(damaged)).isEqualTo("FAILED");
        assertThat(db.sql("SELECT COUNT(*) FROM file_search_state WHERE file_id=?")
                .param(damaged.id().toString()).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT status FROM file_ai_reviews WHERE id=?")
                .param(prior.id().toString()).query(String.class).single()).isEqualTo("CLOSED");

        var fresh=upload("合成首次");
        unavailable(fresh);
        worker.local(fresh.id());
        assertThat(current(fresh).state()).isEqualTo("FAILED");
        assertThat(current(fresh).failures()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE subject_id=? AND reason_code='INDEX_RELOAD_DEFERRED'")
                .param(owner.toString()).query(Integer.class).single()).isZero();
        assertThat(calls.get()).isEqualTo(2);
    }

    private String integrity(FileInfo file) {
        return db.sql("SELECT integrity_status FROM file_versions WHERE id=?")
                .param(file.versionId().toString()).query(String.class).single();
    }

    /** 审批、正文重载、向量任务在不同入口重新核对。尚未发送过的任务也不得绕开等待时间。 */
    @Test
    void waitingApprovalAndVectorJobsCannotBypassReloadDelay() throws IOException {
        var file=upload("合成待办");
        var review=propose(file,600);
        cold(review.generation());
        unavailable(file);
        worker.local(file.id());
        FileWorkflowTests.rejected(() -> approve(review),409,"AI_POLICY_CHANGED");
        restore(file);
        at(5);
        worker.local(file.id());
        approve(review);
        cold(review.generation());
        unavailable(file);
        worker.vectorize(file.id());
        assertThat(current(file).embedding()).isEqualTo("WAITING");
        worker.local(file.id());
        restore(file);
        at(9);
        assertThat(worker.pendingVectors()).doesNotContain(file.id());
        worker.vectorize(file.id());
        worker.local(file.id());
        assertThat(calls.get()).isZero();
        assertThat(current(file).embedding()).isEqualTo("WAITING");
        at(10);
        worker.vectorize(file.id());
        assertThat(calls.get()).isZero();
        worker.local(file.id());
        assertThat(worker.pendingVectors()).contains(file.id());
        worker.vectorize(file.id());
        worker.vectorize(file.id());
        assertThat(calls.get()).isOne();
        assertThat(approval.state(call(owner),file.id()).cloudState()).isEqualTo("READY");
        checkInterruptedVectorDeadline();
    }

    /** 模拟进程在请求发出后失去回执。重读原件不能重置已经过了 120 秒的结果不明期限。 */
    private void checkInterruptedVectorDeadline() throws IOException {
        at(20);
        var file=upload("合成未获回执");
        var review=propose(file,600);
        approve(review);
        int changed=db.sql("""
                UPDATE file_search_state SET embedding='RUNNING',updated_at=?
                WHERE generation=? AND embedding='WAITING'
                """).params(LocalDateTime.ofInstant(START.plusSeconds(20),ZoneOffset.UTC),
                        review.generation().toString()).update();
        assertThat(changed).isOne();
        cold(review.generation());
        unavailable(file);
        at(25);
        worker.local(file.id());
        restore(file);
        at(30);
        worker.local(file.id());
        at(139);
        worker.pendingLocal();
        assertThat(current(file).embedding()).isEqualTo("RUNNING");
        at(140);
        worker.pendingLocal();
        assertThat(current(file).embedding()).isEqualTo("FAILED");
        assertThat(worker.pendingVectors()).doesNotContain(file.id());
        worker.vectorize(file.id());
        assertThat(calls.get()).isOne();
        assertThat(question(file,false).sources()).hasSize(1);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE ai_review_id=? AND reason_code='VECTOR_INTERRUPTED'")
                .param(review.id().toString()).query(Integer.class).single()).isOne();
    }

    private Review suspend(FileInfo file,long expiry) throws IOException {
        var review=ready(file,expiry);
        cold(review.generation());
        unavailable(file);
        worker.local(file.id());
        restore(file);
        assertThat(current(file).failures()).isOne();
        return review;
    }

    /** 新批次可独立建立本机检索，但不能从旧批次继承向量、重试次数或处理权。 */
    private void assertRetired(FileInfo file,Review review) {
        worker.vectorize(file.id());
        var status=approval.state(call(owner),file.id());
        assertThat(status.generation()).isNotEqualTo(review.generation());
        assertThat(status.reviewId()).isNull();
        assertThat(status.state()).isEqualTo("READY");
        assertThat(current(file).failures()).isZero();
        assertThat(current(file).vectors()).isNull();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE ai_review_id=? AND reason_code='INDEX_RELOAD_RECOVERED'")
                .param(review.id().toString()).query(Integer.class).single()).isZero();
    }

    @Test
    void withdrawalExpiryAndReplacementRetireTheOldRetry() throws IOException {
        var withdrawn=upload("合成撤回");
        var first=suspend(withdrawn,600);
        approval.withdraw(call(owner),first.id());
        var expired=upload("合成到期");
        var second=suspend(expired,2);
        var changed=upload("合成换版");
        var third=suspend(changed,600);
        var next=lifecycle.upload(call(owner),changed.id(),changed.versionId(),changed.name(),
                (GUIDE+"请准时参加。").getBytes(StandardCharsets.UTF_8),"调整安排");
        at(5);
        for (var file:List.of(withdrawn,expired,changed)) worker.local(file.id());
        assertRetired(withdrawn,first);
        assertRetired(expired,second);
        assertRetired(changed,third);
        assertThat(approval.state(call(owner),changed.id()).versionId()).isEqualTo(next.id());
        assertThat(calls.get()).isEqualTo(3);
    }
}
