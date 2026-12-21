package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * 仅由 online.py 放进临时 Maven 副本运行。写入端用文件标志与备份脚本同步，恢复端不创建数据。
 * 两端均使用真实文件服务、事务、加密存储和审计。只向本机检测服务送检本次生成的合成 TXT。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_ONLINE_PHASE", matches = "write|verify")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OnlineRecoveryDrill {
    private static final UUID OWNER = new UUID(0, 201);
    private static final UUID READER = new UUID(0, 202);
    private static final String NAME = "合成对账单.txt";

    @Autowired private FileService files;
    @Autowired private LifecycleService versions;
    @Autowired private ApprovalService approvals;
    @Autowired private JdbcClient db;
    @Autowired private Environment environment;

    @Test
    void continuousWritesAndRestoredReads() throws Exception {
        if ("write".equals(System.getenv("MIYU_ONLINE_PHASE"))) {
            write(Path.of(System.getenv("MIYU_ONLINE_MARKERS")));
        } else {
            verifyRestored();
        }
    }

    /** 仅临时迁移账号能插入两个不可登录的合成身份。应用账号执行其余全部业务写入。 */
    private void fixtures() {
        assertThat(db.sql("SELECT COUNT(*) FROM accounts").query(Integer.class).single()).isZero();
        JdbcClient fixture = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        String department = UUID.randomUUID().toString();
        fixture.sql("INSERT INTO departments (id, name) VALUES (?, '合成恢复部')").param(department).update();
        for (UUID person : new UUID[]{OWNER, READER}) {
            String id = person.toString();
            fixture.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成账号', ?, 'fixture-no-login', 'ACTIVE')
                    """).params(id, department, id, id + "@example.invalid").update();
            fixture.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)")
                    .params(id, person.equals(OWNER) ? "EMPLOYEE" : "COLLABORATOR").update();
        }
    }

    /** 服务返回时业务事务已经提交。每个标志只创建一次，脚本据此确认备份窗口内确有写入。 */
    private void write(Path markers) throws Exception {
        fixtures();
        var file = files.upload(call(OWNER), NAME, body(1), "CONFIDENTIAL", READER);
        var grant = approvals.grant(call(OWNER), file.id(), READER, true, Instant.now().plusSeconds(3600), null);
        assertThat(files.download(call(READER), file.id())).containsExactly(body(1));
        UUID current = file.versionId();
        boolean revoked = false;
        long deadline = System.nanoTime() + 120_000_000_000L;
        for (int number = 2; !Files.exists(markers.resolve("stop")); number++) {
            if (System.nanoTime() > deadline || number > 1000) throw new IllegalStateException("备份协调超时");
            if (!revoked && Files.exists(markers.resolve("revoke"))) {
                approvals.revoke(call(OWNER), file.id(), grant.id());
                denied(file.id());
                revoked = true;
                Files.createFile(markers.resolve("revoked"));
            }
            var next = versions.upload(call(OWNER), file.id(), current, NAME, body(number), "合成追加");
            assertThat(next.number()).isEqualTo(number);
            current = next.id();
            Files.createFile(markers.resolve(number + ".committed"));
            Thread.sleep(25);
        }
        assertThat(revoked).isTrue();
    }

    /** 按编号重建期望原文。逐版校验能发现只保留最新版、错误复用旧密文或指针错位。 */
    private void verifyRestored() {
        UUID file = UUID.fromString(db.sql("SELECT id FROM file_entries").query(String.class).single());
        var history = versions.versions(call(OWNER), file);
        assertThat(history.size()).isGreaterThan(1);
        int number = history.size();
        assertThat(files.download(call(OWNER), file)).containsExactly(body(number));
        for (var version : history) {
            assertThat(version.current()).isEqualTo(number == history.size());
            assertThat(version.number()).isEqualTo(number);
            assertThat(versions.download(call(OWNER), file, version.id()).body()).containsExactly(body(number--));
        }
        denied(file);
    }

    /** 只有明确的撤权拒绝才算成功，其他拒绝原因或存储异常都不能掩盖恢复错误。 */
    private void denied(UUID file) {
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> files.download(call(READER), file))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(403);
                    assertThat(error.code()).isEqualTo("ACL_REVOKED");
                });
    }

    private static byte[] body(int number) {
        return ("合成业务编号 A01，合成版本 " + number).getBytes(StandardCharsets.UTF_8);
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }
}
