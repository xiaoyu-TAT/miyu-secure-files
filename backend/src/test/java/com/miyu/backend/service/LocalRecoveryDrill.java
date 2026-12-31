package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Audit;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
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
 * 由 local/recovery/drill.py 在两套一次性 MySQL 中分别运行。源库建立合成授权历史，
 * 恢复库只能读取快照中的原记录，禁止重新造数。两次均通过业务服务验证正文、授权与审计。
 * 直接提供已识别的合成身份，演练不涉及 HTTP、登录或任何日常账号。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_RECOVERY_STEP", matches = "seed|verify")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class LocalRecoveryDrill {
    private static final byte[] BODY = "合成恢复演练正文".getBytes(StandardCharsets.UTF_8);
    private static final UUID OWNER = new UUID(0, 101);
    private static final UUID READER = new UUID(0, 102);
    private static final UUID REVIEWER = new UUID(0, 103);

    @Autowired private FileService workflow;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private ApprovalService approvalService;
    @Autowired private AuditService auditService;
    @Autowired private JdbcClient db;
    @Autowired private Environment environment;

    /** 对照恢复前后的原件与撤权状态，检查数据可读取的同时也保留拒绝结果。 */
    @Test
    void checkEncryptedFileAndRevokedDownload() throws Exception {
        boolean source = "seed".equals(System.getenv("MIYU_RECOVERY_STEP"));
        if (source) seed();
        var file = db.sql("""
                SELECT f.id, v.storage_key FROM file_entries f
                JOIN file_versions v ON v.id = f.current_version_id AND v.file_id = f.id
                WHERE f.owner_id = ? AND f.security_level = 'CONFIDENTIAL' AND v.integrity_status = 'VERIFIED'
                """).param(OWNER.toString()).query().singleRow();
        UUID id = UUID.fromString((String) file.get("id"));
        Path directory = Path.of(environment.getRequiredProperty("miyu.storage.directory"));
        assertThat(Files.readAllBytes(directory.resolve((String) file.get("storage_key")))).isNotEqualTo(BODY);

        // 恢复库必须先看到原拒绝事件，再产生本轮事件，防止用新写入的记录替代历史证据。
        var revoked = db.sql("""
                SELECT id, source_access_request_id FROM file_acl
                WHERE file_id = ? AND subject_id = ? AND revoked_at IS NOT NULL
                """).params(id.toString(), READER.toString()).query().singleRow();
        Predicate<Audit> denied = event -> "FILE_DOWNLOAD".equals(event.action())
                && "DENIED".equals(event.outcome()) && "ACL_REVOKED".equals(event.reasonCode())
                && revoked.get("id").equals(String.valueOf(event.grantId()))
                && revoked.get("source_access_request_id").equals(String.valueOf(event.accessRequestId()));
        var history = auditService.auditTrail(call(REVIEWER), id);
        if (!source) assertThat(history).anyMatch(denied);
        assertThat(workflow.download(call(OWNER), id)).containsExactly(BODY);
        assertThat(workflow.readContent(call(READER), id, false).body()).containsExactly(BODY);
        var request = call(READER);
        assertThatExceptionOfType(FileWorkflowException.class)
                .isThrownBy(() -> workflow.download(request, id)).satisfies(error -> {
                    assertThat(error.status()).isEqualTo(403);
                    assertThat(error.code()).isEqualTo("ACL_REVOKED");
                });
        assertThat(auditService.auditTrail(call(REVIEWER), id)).hasSize(history.size() + 3)
                .anyMatch(event -> request.requestId().equals(event.requestId()) && denied.test(event));
    }

    /** 迁移账号只建合成身份。上传、申请、审批、撤权均走真实的事务与应用账号。 */
    private void seed() {
        assertThat(db.sql("SELECT COUNT(*) FROM accounts").query(Integer.class).single()).isZero();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        String department = UUID.randomUUID().toString();
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成演练部')").param(department).update();
        addAccount(fixtures, department, OWNER, "EMPLOYEE");
        addAccount(fixtures, department, READER, "COLLABORATOR");
        addAccount(fixtures, department, REVIEWER, "ADMIN");

        var id = workflow.upload(call(OWNER), "合成演练.txt", BODY, "CONFIDENTIAL", READER).id();
        var first = accessRequests.request(call(READER), id, true, true, "合成查看和下载");
        var approval = approvalService.decide(call(REVIEWER), first, true, null, null, null, Set.of("VIEW", "DOWNLOAD"));
        assertThat(workflow.download(call(READER), id)).containsExactly(BODY);
        approvalService.revoke(call(OWNER), id, approval.grantId());
        // 重新审批只授予查看，确保恢复后既有可用权限，又有应持续拒绝的历史授权。
        var second = accessRequests.request(call(READER), id, true, false, "合成仅查看");
        approvalService.decide(call(REVIEWER), second, true, null, null, null, Set.of("VIEW"));
    }

    private static void addAccount(JdbcClient fixtures, String department, UUID account, String role) {
        String id = account.toString();
        fixtures.sql("""
                INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                VALUES (?, ?, ?, '合成演练账号', ?, 'fixture-no-login', 'ACTIVE')
                """).params(id, department, id, id + "@example.invalid").update();
        fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, role).update();
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }
}
