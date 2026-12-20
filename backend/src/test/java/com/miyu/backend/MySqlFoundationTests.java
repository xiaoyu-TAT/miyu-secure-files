package com.miyu.backend;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 使用独立 MySQL 8.4 实例验证迁移和事务。仅在显式设置 MIYU_TEST_MYSQL=true 时运行，
 * 从而使默认框架构建可以脱离数据库。数据库中的输入均为合成测试夹具。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class MySqlFoundationTests {

    @Autowired
    private JdbcClient database;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private Environment environment;

    /** 从数据库元信息核对迁移、存储引擎和应用账号对审计表的操作范围。 */
    @Test
    void versionsStorageEngineAndAuditPrivilegesMatchLocalDesign() {
        assertThat(database.sql("SELECT VERSION()").query(String.class).single()).startsWith("8.4.");
        assertThat(database.sql("""
                SELECT DISTINCT ENGINE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE'
                """).query(String.class).list()).containsExactly("InnoDB");
        assertThat(database.sql("SHOW SESSION STATUS LIKE 'Ssl_cipher'").query().singleRow().get("Value"))
                .isInstanceOf(String.class).asString().isNotBlank();
        assertThatThrownBy(() -> database.sql("SELECT version FROM flyway_schema_history").query().listOfRows())
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("denied");
        assertThatThrownBy(() -> database.sql("UPDATE audit_events SET outcome = 'DENIED' WHERE 1 = 0").update())
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("denied");
        assertThatThrownBy(() -> database.sql("DELETE FROM audit_events WHERE 1 = 0").update())
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("denied");
    }

    /** 单一知识库升级后，应用账号不能读取或重新登记旧范围，菜单约束也拒绝旧编码。 */
    @Test
    void retainsOnlyTheUniversityCatalogAndMenu() {
        assertThat(database.sql("SELECT DISTINCT menu_code FROM role_menus WHERE menu_code LIKE '%KNOWLEDGE'")
                .query(String.class).list()).containsExactly("CAMPUS_KNOWLEDGE");
        assertThat(database.sql("SELECT COUNT(*) FROM hutb_kb_documents").query(Long.class).single()).isNotNegative();
        for (String table : java.util.List.of("knowledge_demo_scopes", "knowledge_demo_members", "knowledge_demo_sources")) {
            // 从应用账号的可见表核对授权，避免把迁移账号能看到的空历史表误当作可用数据源。
            assertThat(database.sql("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema = DATABASE() AND table_name = ?
                    """).param(table).query(Long.class).single()).isZero();
        }
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertThatThrownBy(() -> database.sql("""
                    INSERT INTO role_menus(role_id, menu_code) VALUES ('EMPLOYEE', 'TEAM_KNOWLEDGE')
                    """).update()).isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("ck_role_menu_code");
        });
    }

    /** 把合成申请的审批和审计放进同一个事务，验证回滚不会留下部分办理结果。 */
    @Test
    void writesApprovalAndAuditWithinOneRollbackableTransaction() {
        String department = newId();
        String owner = newId();
        String applicant = newId();
        String file = newId();
        String request = newId();
        String grant = newId();
        String event = newId();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withNano(0);

        // 夹具由迁移账号维护，业务写入和回滚均用权限受限的应用账号完成。
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成测试部')").param(department).update();
            insertFixtureAccount(fixtures, owner, department);
            insertFixtureAccount(fixtures, applicant, department);

            transaction.executeWithoutResult(status -> {
                database.sql("""
                        INSERT INTO file_entries (id, owner_id, department_id, request_applicant_id, name,
                            kind, security_level, created_at, updated_at)
                        VALUES (?, ?, ?, ?, '合成文件.txt', 'FILE', 'INTERNAL', ?, ?)
                        """).params(file, owner, department, applicant, now, now).update();
                insertRequest(request, file, applicant, now);
                assertThatThrownBy(() -> insertRequest(newId(), file, applicant, now))
                        .isInstanceOf(DuplicateKeyException.class);

                database.sql("UPDATE access_requests SET status = 'APPROVED', decided_by = ?, decided_at = ? WHERE id = ?")
                        .params(owner, now, request).update();
                database.sql("""
                        INSERT INTO file_acl (id, file_id, subject_id, granted_by, source_access_request_id,
                            permissions, created_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, JSON_ARRAY('VIEW', 'DOWNLOAD'), ?, ?)
                        """).params(grant, file, applicant, owner, request, now, now.plusDays(7)).update();
                database.sql("""
                        INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id,
                            subject_id, access_request_id, acl_id, permissions, occurred_at)
                        VALUES (?, ?, 'PERMISSION', 'ACCESS_REQUEST_APPROVED', 'SUCCESS', ?, ?, ?, ?, ?,
                            JSON_ARRAY('VIEW', 'DOWNLOAD'), ?)
                        """).params(event, newId(), owner, file, applicant, request, grant, now).update();
                assertThat(database.sql("""
                        SELECT r.status FROM audit_events e JOIN file_acl a ON a.id = e.acl_id
                        JOIN access_requests r ON r.id = a.source_access_request_id WHERE e.id = ?
                        """).param(event).query(String.class).single()).isEqualTo("APPROVED");
                status.setRollbackOnly();
            });
            assertThat(database.sql("SELECT id FROM file_entries WHERE id = ?").param(file).query(String.class).optional()).isEmpty();
            assertThat(database.sql("SELECT id FROM access_requests WHERE id = ?").param(request).query(String.class).optional()).isEmpty();
            assertThat(database.sql("SELECT id FROM file_acl WHERE id = ?").param(grant).query(String.class).optional()).isEmpty();
            assertThat(database.sql("SELECT id FROM audit_events WHERE id = ?").param(event).query(String.class).optional()).isEmpty();
        } finally {
            fixtures.sql("DELETE FROM accounts WHERE id IN (?, ?)").params(owner, applicant).update();
            fixtures.sql("DELETE FROM departments WHERE id = ?").param(department).update();
        }
    }

    private void insertRequest(String request, String file, String applicant, LocalDateTime now) {
        database.sql("""
                INSERT INTO access_requests (id, file_id, applicant_id, requested_download, reason, created_at)
                VALUES (?, ?, ?, TRUE, '合成申请', ?)
                """).params(request, file, applicant, now).update();
    }

    private static void insertFixtureAccount(JdbcClient fixtures, String account, String department) {
        fixtures.sql("""
                INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                VALUES (?, ?, ?, '合成员工', ?, 'fixture-no-login', 'ACTIVE')
                """).params(account, department, account, account + "@example.invalid").update();
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }
}
