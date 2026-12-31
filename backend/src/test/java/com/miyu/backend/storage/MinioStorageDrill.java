package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.RetentionRepository;
import com.miyu.backend.service.ArchiveDownloadService;
import com.miyu.backend.service.DestructionDispatcher;
import com.miyu.backend.service.DestructionService;
import com.miyu.backend.service.RetentionService;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.LifecycleService;
import io.minio.DeleteBucketPolicyArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.ErrorResponseException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * 仅供 local/minio_check.py 在同一套临时 MySQL、私有桶和目录上分阶段启动。
 * 各阶段都经业务服务读写合成文件，验证进程重启、回滚与损坏；不代替 HTTP 和会话验收。
 * 用受限凭据独立取密文、模拟故障。匿名请求仅用于确认桶拒绝直接访问。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_MINIO_DRILL", matches = "isolated")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class MinioStorageDrill {
    private static final UUID OWNER = new UUID(0, 301);
    private static final UUID OTHER = new UUID(0, 302);
    private static final String NAME = "合成混合历史.txt";
    private static final byte[] ORIGINAL = "合成原件 A".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEXT = "合成换版 B".getBytes(StandardCharsets.UTF_8);

    @Autowired private Environment env;
    @Autowired private JdbcClient db;
    @Autowired private TransactionTemplate transaction;
    @Autowired private FileService workflow;
    @Autowired private LifecycleService history;
    @Autowired private IntegrityService integrity;
    @Autowired private FileRepository files;
    @Autowired private PrivateFileStorage storage;
    @Autowired private BusinessTime time;
    @Autowired private RetentionRepository retention;
    @Autowired private RetentionService plans;
    @Autowired private ArchiveDownloadService archives;
    @Autowired private DestructionService reviews;
    @Autowired private DestructionDispatcher worker;

    @Test
    void seedLocalVersion() {
        assertThat(db.sql("SELECT COUNT(*) FROM accounts").query(Integer.class).single()).isZero();
        // 只有建立初始合成身份时使用迁移账号，其余步骤均使用受限的应用账号。
        var fixtures = JdbcClient.create(new DriverManagerDataSource(env.getRequiredProperty("spring.flyway.url"),
                env.getRequiredProperty("spring.flyway.user"), env.getRequiredProperty("spring.flyway.password")));
        String department = UUID.randomUUID().toString();
        fixtures.sql("INSERT INTO departments (id,name) VALUES (?, '合成演示部')").param(department).update();
        for (var actor : List.of(OWNER, OTHER)) {
            fixtures.sql("""
                    INSERT INTO accounts(id,department_id,username,display_name,email,password_hash,status)
                    VALUES (?,?,?,'合成演示成员',?,'fixture-no-login','ACTIVE')
                    """).params(actor.toString(), department, actor.toString(), actor + "@example.invalid").update();
            fixtures.sql("INSERT INTO account_roles(account_id, role_id) VALUES (?, 'EMPLOYEE')").param(actor.toString()).update();
        }
        // 另一个账号兼有审批职责，但没有直接读取第一个账号文件的权利。
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,'ADMIN')").param(OTHER.toString()).update();
        var file = workflow.upload(owner(), NAME, ORIGINAL, "INTERNAL", null);
        var local = files.contentVersion(file.id(), file.versionId()).metadata();
        assertThat(local.backend()).isEqualTo(PrivateFileStorage.Backend.LOCAL);
        assertThat(directory().resolve(local.key().toString())).isRegularFile();
        assertThat(workflow.download(owner(), file.id())).containsExactly(ORIGINAL);
    }

    @Test
    void writePrivateVersionsAndRollback() throws Exception {
        var id = file();
        var first = history.versions(owner(), id).getFirst().id();
        var old = files.contentVersion(id, first).metadata();
        assertThat(history.download(owner(), id, first).body()).containsExactly(ORIGINAL);
        var second = history.upload(owner(), id, first, NAME, NEXT, null).id();
        var third = history.restoreVersion(owner(), id, first, second, null).id();
        var separate = workflow.upload(owner(), "合成桶首版.txt", NEXT, "INTERNAL", null);
        assertThat(files.contentVersion(separate.id(), separate.versionId()).metadata().backend())
                .isEqualTo(PrivateFileStorage.Backend.MINIO);
        assertThat(files.contentVersion(id, second).metadata().backend()).isEqualTo(PrivateFileStorage.Backend.MINIO);
        var remote = files.contentVersion(id, third).metadata();
        assertThat(remote.backend()).isEqualTo(PrivateFileStorage.Backend.MINIO);
        assertThat(remote.key()).isNotEqualTo(old.key());
        assertThat(history.download(owner(), id, second).body()).containsExactly(NEXT);
        assertThat(workflow.readContent(owner(), id, false).body()).containsExactly(ORIGINAL);
        assertThat(workflow.download(owner(), separate.id())).containsExactly(NEXT);
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() ->
                workflow.download(new RequestContext(OTHER, UUID.randomUUID(), "127.0.0.1"), id))
                .satisfies(error -> assertThat(error.status()).isEqualTo(404));

        try (var client = client()) {
            byte[] ciphertext = raw(client, remote.key());
            assertThat(ciphertext).hasSize(ORIGINAL.length + 16);
            assertThat(Arrays.equals(Arrays.copyOf(ciphertext, ORIGINAL.length), ORIGINAL)).isFalse();
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(
                    env.getRequiredProperty("MIYU_FILE_STORAGE_KEY")), "AES"), new GCMParameterSpec(128, remote.nonce()));
            cipher.updateAAD(remote.key().toString().getBytes(StandardCharsets.US_ASCII));
            assertThat(cipher.doFinal(ciphertext)).containsExactly(ORIGINAL);
            denyAnonymousAndManagement(client, remote.key());
            // 以另一次写入碰撞已有存储编号，核对条件写入没有覆盖原件。测试仅向 S3 发送合成密文字节。
            var transport = new MinioCiphertextStore(env.getRequiredProperty("miyu.storage.minio.endpoint"), bucket(),
                    env.getRequiredProperty("miyu.storage.minio.access-key"), env.getRequiredProperty("miyu.storage.minio.secret-key"));
            try {
                var otherCiphertext = raw(client, files.contentVersion(id, second).metadata().key());
                assertThatExceptionOfType(PrivateFileStorage.WriteFailure.class)
                        .isThrownBy(() -> transport.put(remote.key(), otherCiphertext));
                assertThat(raw(client, remote.key())).containsExactly(ciphertext);
            } finally {
                transport.close();
            }

            // 刻意放置同键、完全可以解密的副本。停机和缺失时若误读本地，就会错误地返回成功。
            assertThat(directory().resolve(remote.key().toString())).doesNotExist();
            Files.write(directory().resolve(remote.key().toString()), ciphertext, StandardOpenOption.CREATE_NEW);
            // 反方向也放一份不同密文。旧版本仍必须只访问旧目录。
            replace(client, old.key(), ciphertext);
            assertThat(history.download(owner(), id, first).body()).containsExactly(ORIGINAL);

            var request = owner();
            var rolledBack = transaction.execute(status -> {
                var candidate = workflow.upload(request, "合成回滚.txt", NEXT, "INTERNAL", null);
                var stored = files.contentVersion(candidate.id(), candidate.versionId()).metadata();
                assertThat(storage.read(stored)).containsExactly(NEXT);
                status.setRollbackOnly();
                return stored.key();
            });
            assertThat(db.sql("SELECT COUNT(*) FROM file_versions WHERE storage_key=?")
                    .param(rolledBack.toString()).query(Integer.class).single()).isZero();
            assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=?")
                    .param(request.requestId().toString()).query(Integer.class).single()).isZero();
            assertThatExceptionOfType(ErrorResponseException.class).isThrownBy(() -> raw(client, rolledBack))
                    .satisfies(error -> assertThat(error.errorResponse().code()).isEqualTo("NoSuchKey"));
            assertThat(raw(client, remote.key())).containsExactly(ciphertext);
        }
    }

    @Test
    void reportOutageWithoutFallback() throws Exception {
        UUID id = file();
        var versions = history.versions(owner(), id);
        UUID latest = versions.getFirst().id(), first = versions.getLast().id();
        var used = workflow.usedBytes(owner());
        assertThat(history.download(owner(), id, first).body()).containsExactly(ORIGINAL);
        expectFailure("FILE_DOWNLOAD", "FILE_CONTENT_UNREADABLE", call -> workflow.download(call, id));
        expectFailure("FILE_UPLOAD", "FILE_STORAGE_UNAVAILABLE",
                call -> workflow.upload(call, "合成停机写入.txt", ORIGINAL, "INTERNAL", null));
        expectFailure("FILE_VERSION_UPLOADED", "FILE_STORAGE_UNAVAILABLE",
                call -> history.upload(call, id, latest, NAME, NEXT, null));
        expectFailure("FILE_VERSION_RESTORED", "FILE_STORAGE_UNAVAILABLE",
                call -> history.restoreVersion(call, id, first, latest, null));
        assertThat(history.versions(owner(), id)).isEqualTo(versions);
        assertThat(workflow.usedBytes(owner())).isEqualTo(used);
        try (var local = Files.list(directory())) {
            assertThat(local.count()).isEqualTo(2); // 旧原件和刻意放置的同键副本，没有回退写入。
        }
    }

    @Test
    void verifyRestartMissingDamageAndRepair() throws Exception {
        UUID id = file();
        var versions = history.versions(owner(), id);
        var current = versions.getFirst();
        var metadata = files.contentVersion(id, current.id()).metadata();
        assertThat(current.number()).isEqualTo(3);
        assertThat(workflow.download(owner(), id)).containsExactly(ORIGINAL);
        // 即使只启用目录模式，远端版本也不能被本地同键对象接管。
        var localOnly = new PrivateFileStorage(directory(), env.getRequiredProperty("MIYU_FILE_STORAGE_KEY"));
        assertThatExceptionOfType(PrivateFileStorage.ReadFailure.class).isThrownBy(() -> localOnly.read(metadata))
                .satisfies(error -> assertThat(error.code()).isEqualTo("FILE_CONTENT_UNREADABLE"));

        try (var client = client()) {
            UUID key = metadata.key();
            byte[] ciphertext = raw(client, key);
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket()).object(key.toString()).build());
            expectFailure("FILE_DOWNLOAD", "FILE_CONTENT_MISSING", call -> workflow.download(call, id));
            replace(client, key, Arrays.copyOf(ciphertext, ciphertext.length + 1));
            expectFailure("FILE_DOWNLOAD", "FILE_INTEGRITY_FAILED", call -> workflow.download(call, id));
            byte[] damaged = ciphertext.clone();
            damaged[0] ^= 1;
            replace(client, key, damaged);
            var failed = integrity.submit(owner(), id);
            integrity.process(failed.id());
            var measured = integrity.check(owner(), failed.id());
            assertThat(measured.status()).isEqualTo("FAILED");
            assertThat(measured.actualSha256()).isNull();
            replace(client, key, ciphertext);
            // 恢复密文不解除隔离，需要真正完成复检并登记实测摘要。
            expectFailure("FILE_DOWNLOAD", "FILE_INTEGRITY_FAILED", call -> workflow.download(call, id));
            var repair = integrity.submit(owner(), id);
            integrity.process(repair.id());
            var result = integrity.check(owner(), repair.id());
            assertThat(result.status()).isEqualTo("VERIFIED");
            assertThat(result.actualSha256()).isEqualTo(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(ORIGINAL)));
        }
        assertThat(workflow.download(owner(), id)).containsExactly(ORIGINAL);
        assertThat(history.download(owner(), id, versions.getLast().id()).body()).containsExactly(ORIGINAL);

        // 尚未开启对象版本管理的私桶也必须能核对及删除，不能把空版本编号误发为普通删除标记。
        var probe = storage.write(NEXT);
        assertThat(storage.hasCiphertext(probe.backend(),probe.key())).isTrue();
        storage.eraseCiphertext(probe.backend(),probe.key());
        assertThat(storage.hasCiphertext(probe.backend(),probe.key())).isFalse();
    }

    /**
     * 同一份档案有 1 个目录版本和 2 个私桶版本。桶内另存同名历史密文和删除标记，
     * 还要保留其他文件、同前缀对象以及此前演练故意放在另一存储的同键对照。
     */
    @Test
    void verifyApprovedMixedDestruction() throws Exception {
        UUID id = file();
        var versions = history.versions(owner(),id);
        var latest = versions.getFirst().id();
        var local = files.contentVersion(id,versions.getLast().id()).metadata();
        var second = files.contentVersion(id,versions.get(1).id()).metadata();
        var current = files.contentVersion(id,latest).metadata();
        var control = UUID.fromString(db.sql("SELECT id FROM file_entries WHERE id<>?")
                .param(id.toString()).query(String.class).single());
        long otherBytes = workflow.usedBytes(owner()) - versions.stream().mapToLong(v -> v.sizeBytes()).sum();
        assertThat(otherBytes).isEqualTo(NEXT.length);
        retention.set(id,time.now().minusSeconds(1));
        plans.archive(new RetentionRepository.Candidate(OWNER,id));
        assertThat(archives.download(owner(),id,latest).body()).containsExactly(ORIGINAL);
        var scope = new DestructionService.Scope(latest,3,ORIGINAL.length * 2L + NEXT.length);
        var request = reviews.submit(owner(),id,UUID.randomUUID(),scope,"合成归档到期");
        try (var client = client()) {
            byte[] cipher = raw(client,current.key());
            byte[] foreign = raw(client,local.key());
            verifyVersionedRollback(client,cipher);
            String prefixControl = current.key()+"-other";
            client.putObject(PutObjectArgs.builder().bucket(bucket()).object(prefixControl).data(cipher,cipher.length).build());
            replace(client,current.key(),cipher);
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket()).object(current.key().toString()).build());
            replace(client,current.key(),cipher);
            assertThat(objectVersionCount(client,current.key().toString())).isGreaterThanOrEqualTo(4);
            var approved = reviews.decide(new RequestContext(OTHER,UUID.randomUUID(),null),request.id(),true,scope,null);
            assertThat(approved.status()).isEqualTo("QUEUED");
            assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> archives.download(owner(),id,latest))
                    .satisfies(problem -> assertThat(problem.code()).isEqualTo("DESTRUCTION_APPROVED"));
            worker.dispatch();
            var done = reviews.list(owner(),"MINE",id,1,5).items().getFirst();
            assertThat(done.status()).isEqualTo("COMPLETED");
            assertThat(done.clearedCount()).isEqualTo(3);
            assertThat(directory().resolve(local.key().toString())).doesNotExist();
            assertThat(objectVersionCount(client,second.key().toString())).isZero();
            assertThat(objectVersionCount(client,current.key().toString())).isZero();
            assertThat(objectVersionCount(client,prefixControl)).isOne();
            assertThat(raw(client,local.key())).containsExactly(foreign);
            assertThat(Files.readAllBytes(directory().resolve(current.key().toString()))).containsExactly(cipher);
            assertThat(workflow.download(owner(),control)).containsExactly(NEXT);
            assertThat(workflow.usedBytes(owner())).isEqualTo(otherBytes);
        }
    }

    /**
     * 第五阶段已开启桶版本管理。用一次真实业务上传制造待回滚版本，另外写入同键后继版本和同前缀的对照。
     * 精确回滚必须只减少第一版。普通删除只会增加删除标记，清空同键全部版本又会误删后继版本。
     * 两个对照均使用既有的合成密文，校验后仅按本轮写入回执逐一清除。
     */
    private void verifyVersionedRollback(MinioClient client, byte[] control) throws Exception {
        record Receipt(UUID key, String newer, String neighbor) {}
        var request = owner();
        var receipt = transaction.execute(status -> {
            var candidate = workflow.upload(request,"合成版本桶回滚.txt",NEXT,"INTERNAL",null);
            var stored = files.contentVersion(candidate.id(),candidate.versionId()).metadata();
            assertThat(stored.backend()).isEqualTo(PrivateFileStorage.Backend.MINIO);
            assertThat(storage.read(stored)).containsExactly(NEXT);
            String object = stored.key().toString();
            try {
                var initial = objectVersions(client,object);
                assertThat(initial).hasSize(1);
                assertThat(initial.getFirst()).isNotBlank().isNotEqualTo("null");
                String newer = client.putObject(PutObjectArgs.builder().bucket(bucket()).object(object)
                        .data(control,control.length).build()).versionId();
                String neighbor = client.putObject(PutObjectArgs.builder().bucket(bucket()).object(object+"-control")
                        .data(control,control.length).build()).versionId();
                assertThat(newer).isNotBlank().isNotEqualTo(initial.getFirst());
                assertThat(neighbor).isNotBlank();
                assertThat(objectVersions(client,object)).containsExactlyInAnyOrder(initial.getFirst(),newer);
                assertThat(objectVersions(client,object+"-control")).containsExactly(neighbor);
                status.setRollbackOnly();
                return new Receipt(stored.key(),newer,neighbor);
            } catch (Exception failure) {
                throw new IllegalStateException("无法准备版本回滚对照");
            }
        });
        String object = receipt.key().toString();
        assertThat(db.sql("SELECT COUNT(*) FROM file_versions WHERE storage_key=?")
                .param(object).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE request_id=?")
                .param(request.requestId().toString()).query(Integer.class).single()).isZero();
        assertThat(objectVersions(client,object)).containsExactly(receipt.newer());
        assertThat(raw(client,receipt.key())).containsExactly(control);
        assertThat(objectVersions(client,object+"-control")).containsExactly(receipt.neighbor());
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket()).object(object).versionId(receipt.newer()).build());
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket()).object(object+"-control")
                .versionId(receipt.neighbor()).build());
        assertThat(objectVersions(client,object)).isEmpty();
        assertThat(objectVersions(client,object+"-control")).isEmpty();
    }

    private int objectVersionCount(MinioClient client, String object) throws Exception {
        return objectVersions(client,object).size();
    }

    /** 通过 SDK 独立列出全部版本和删除标记，不能只验证对最新对象的读取已经失败。 */
    private List<String> objectVersions(MinioClient client, String object) throws Exception {
        var versions = new ArrayList<String>();
        var args = ListObjectsArgs.builder().bucket(bucket()).recursive(true).includeVersions(true).build();
        for (var result : client.listObjects(args)) {
            var item = result.get();
            if (item.objectName().equals(object)) versions.add(item.versionId());
        }
        return versions;
    }

    /** 恰好一条对应操作的失败事件，确保业务层真正收到存储故障并保留审计。 */
    private void expectFailure(String action, String code, java.util.function.Consumer<RequestContext> operation) {
        var call = owner();
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> operation.accept(call))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo(code);
                });
        assertThat(db.sql("SELECT CONCAT(outcome,'/',reason_code) FROM audit_events WHERE request_id=? AND action=?")
                .params(call.requestId().toString(), action).query(String.class).list()).containsExactly("FAILURE/" + code);
    }

    private void denyAnonymousAndManagement(MinioClient client, UUID key) throws Exception {
        URI uri = URI.create(env.getRequiredProperty("miyu.storage.minio.endpoint") + "/" + bucket() + "/" + key);
        var request = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        request.setConnectTimeout(2000);
        request.setReadTimeout(2000);
        request.setInstanceFollowRedirects(false);
        try {
            assertThat(request.getResponseCode()).isEqualTo(403);
        } finally {
            request.disconnect();
        }
        // 桶没有匿名策略。受限的应用账号连删除空策略的权限也不应获得。
        assertThatExceptionOfType(ErrorResponseException.class)
                .isThrownBy(() -> client.deleteBucketPolicy(DeleteBucketPolicyArgs.builder().bucket(bucket()).build()))
                .satisfies(error -> assertThat(error.errorResponse().code()).isEqualTo("AccessDenied"));
    }

    private MinioClient client() {
        return MinioClient.builder().endpoint(env.getRequiredProperty("miyu.storage.minio.endpoint"))
                .credentials(env.getRequiredProperty("miyu.storage.minio.access-key"),
                        env.getRequiredProperty("miyu.storage.minio.secret-key")).build();
    }

    private byte[] raw(MinioClient client, UUID key) throws Exception {
        try (var response = client.getObject(GetObjectArgs.builder().bucket(bucket()).object(key.toString()).build())) {
            return response.readAllBytes();
        }
    }

    private void replace(MinioClient client, UUID key, byte[] encrypted) throws Exception {
        client.putObject(PutObjectArgs.builder().bucket(bucket()).object(key.toString()).data(encrypted, encrypted.length).build());
    }

    private UUID file() {
        return UUID.fromString(db.sql("SELECT id FROM file_entries WHERE name=?").param(NAME).query(String.class).single());
    }

    private String bucket() { return env.getRequiredProperty("miyu.storage.minio.bucket"); }
    private Path directory() { return Path.of(env.getRequiredProperty("miyu.storage.directory")); }
    private static RequestContext owner() { return new RequestContext(OWNER, UUID.randomUUID(), "127.0.0.1"); }
}
