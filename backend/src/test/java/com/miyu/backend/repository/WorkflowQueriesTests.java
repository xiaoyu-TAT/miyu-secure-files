package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.ReviewFilter;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.AuditDay;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.User;
import java.util.Map;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 在 MySQL 8.4 的真实排序规则、身份范围及时间边界下核对工作台分页投影。 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class WorkflowQueriesTests {
    @Autowired JdbcClient db;
    @Autowired com.miyu.backend.utils.BusinessTime time;
    @Autowired Environment environment;
    @Autowired TransactionTemplate transaction;

    /** 带标点的业务名称只能按字面值查找。相同名称出现在两个账号时，查询结果仍限当前所有者。 */
    @Test
    void bindsPunctuationAsTextAndRestrictsQueryOptions() {
        var queries = new FileRepository(db, time);
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), colleague = UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        String name = "合成 A&B's_50% 报表.txt";
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成检索组')").param(department.toString()).update();
            for (UUID account : List.of(owner, colleague)) {
                fixtures.sql("""
                        INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                        VALUES (?, ?, ?, '合成检索员工', ?, 'fixture-no-login', 'ACTIVE')
                        """).params(account.toString(), department.toString(), account.toString(), account + "@example.invalid").update();
            }
            transaction.executeWithoutResult(tx -> {
                UUID visible = UUID.randomUUID();
                file(visible, owner, department, name);
                file(UUID.randomUUID(), colleague, department, name);
                file(UUID.randomUUID(), owner, department, "合成 A&B's 500 报表.txt");
                var page = queries.files(owner, "B's_50%", "ALL", null, null, null, null, null, "NAME_ASC", 1, 10);
                assertThat(page.total()).isOne();
                assertThat(page.items()).extracting(FileView::id).containsExactly(visible);
                // 范围和排序只能从已有选项选择，不允许把请求值拼入 SQL 结构。
                assertThatThrownBy(() -> queries.files(owner, "", "ALL", null, null, null, null, null, "UNLISTED", 1, 10))
                        .isInstanceOfSatisfying(FileWorkflowException.class, error -> assertThat(error.status()).isEqualTo(400));
                assertThatThrownBy(() -> queries.files(owner, "", "UNLISTED", null, null, null, null, null, "NAME_ASC", 1, 10))
                        .isInstanceOfSatisfying(FileWorkflowException.class, error -> assertThat(error.status()).isEqualTo(400));
                tx.setRollbackOnly();
            });
        } finally {
            fixtures.sql("DELETE FROM accounts WHERE department_id = ?").param(department.toString()).update();
            fixtures.sql("DELETE FROM departments WHERE id = ?").param(department.toString()).update();
        }
    }

    /** 分别用中文和业务编号查询审计，再验证本人申请列表不会返回其他账号的记录。 */
    @Test
    void auditTextAndIdsUseTheirOwnCharacterSetsAndMineStaysWithinApplicant() {
        var queries = new AuditRepository(db);
        var requests = new AccessRequestRepository(db, time);
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), applicant = UUID.randomUUID();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), third = UUID.randomUUID();
        String chinese = "合成重名-" + department + ".txt", english = "audit-" + department + ".txt";
        Instant start = Instant.parse("2026-12-05T16:00:00Z"), end = start.plusSeconds(86400);
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成审计组')").param(department.toString()).update();
            for (UUID person : new UUID[]{owner, applicant}) {
                fixtures.sql("""
                        INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                        VALUES (?, ?, ?, '合成审计员工', ?, 'fixture-no-login', 'ACTIVE')
                        """).params(person.toString(), department.toString(), person.toString(),
                                person + "@example.invalid").update();
            }
            // 账号夹具以外的操作均走应用账号。应用只追加审计，测试退出时回滚整组业务行。
            transaction.executeWithoutResult(tx -> {
                file(first, owner, department, chinese);
                file(second, applicant, department, chinese);
                file(third, owner, department, english);
                auditEvent(first, owner, start.minusSeconds(1));
                for (int index = 0; index < 50; index++) auditEvent(first, owner, start.plusSeconds(index));
                auditEvent(second, applicant, end.minusSeconds(1));
                auditEvent(first, owner, end);
                auditEvent(third, owner, start);
                auditEvent(first, owner, start, "DENIED");

                var page = queries.audit(chinese, null, null, "SUCCESS", null, "合成审计员工", start, end, 1, 50);
                assertThat(page.total()).isEqualTo(51);
                assertThat(page.items()).hasSize(50).extracting(AuditView::targetId).contains(first, second);
                var last = queries.audit(chinese, null, null, "SUCCESS", null, null, start, end, 2, 50);
                assertThat(last.items()).singleElement().satisfies(event -> assertThat(event.occurredAt()).isEqualTo(start));
                assertThat(queries.audit(chinese, null, null, "DENIED", null, null, start, end, 1, 50).total()).isOne();
                assertThat(queries.audit(first.toString(), null, null, "SUCCESS", null, null, start, end, 1, 50).total()).isEqualTo(50);
                assertThat(queries.audit(english, null, null, null, null, null, null, null, 1, 5).items())
                        .extracting(AuditView::targetId).containsExactly(third);
                for (String term : new String[]{"无匹配-" + department, "missing-" + department}) {
                    var empty = queries.audit(term, null, null, null, null, null, null, null, 1, 50);
                    assertThat(empty.total()).isZero();
                    assertThat(empty.items()).isEmpty();
                }

                request(first, applicant);
                request(second, owner);
                request(third, applicant);
                assertThat(requests.requests(applicant, false, null, null, ReviewFilter.ALL, 2, 1).total()).isEqualTo(2);
                var mine = requests.requests(applicant, false, "PENDING", first, ReviewFilter.ALL, 1, 20);
                assertThat(mine.items()).singleElement().satisfies(item -> {
                    assertThat(item.applicant().id()).isEqualTo(applicant);
                    assertThat(item.fileId()).isEqualTo(first);
                });
                assertThat(requests.requests(applicant, false, null, second, ReviewFilter.ALL, 1, 20).items()).isEmpty();
                assertThat(requests.requests(owner, false, null, first, ReviewFilter.ALL, 1, 20).total()).isZero();
                assertThat(requests.requests(applicant, false, "REJECTED", first, ReviewFilter.ALL, 1, 20).total()).isZero();
                tx.setRollbackOnly();
            });
        } finally {
            fixtures.sql("DELETE FROM accounts WHERE id IN (?, ?)").params(owner.toString(), applicant.toString()).update();
            fixtures.sql("DELETE FROM departments WHERE id = ?").param(department.toString()).update();
        }
    }

    /** 人员选择器依据当前角色能力过滤候选，并排除发起人本人。 */
    @Test
    void directoryUsesCurrentFileCapabilityForEveryRoleAndOmitsTheCaller() {
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        var queries = new UserRepository(db);
        String marker = UUID.randomUUID().toString();
        UUID caller = UUID.randomUUID(), manager = UUID.randomUUID(), platform = UUID.randomUUID(), custom = UUID.randomUUID();
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成目录组')").param(marker).update();
            fixtures.sql("INSERT INTO roles (id, name) VALUES (?, '合成目录角色')").param(marker).update();
            for (var entry : java.util.Map.of(caller, "COLLABORATOR", manager, "ADMIN", platform, "SUPER_ADMIN", custom, marker).entrySet()) {
                String id = entry.getKey().toString();
                fixtures.sql("""
                        INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                        VALUES (?, ?, ?, ?, ?, 'fixture-no-login', 'ACTIVE')
                        """).params(id, marker, id, marker, id + "@example.invalid").update();
                fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, entry.getValue()).update();
            }
            assertThat(queries.people(caller, marker, false)).extracting(User::id).containsExactlyInAnyOrder(manager, platform);
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'MANAGE_FILES')").param(marker).update();
            assertThat(queries.people(caller, marker, false)).extracting(User::id).containsExactlyInAnyOrder(manager, platform, custom);
            assertThat(queries.people(caller, marker, true)).extracting(User::id).containsExactlyInAnyOrder(manager, platform);
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'REQUEST_ACCESS')").param(marker).update();
            assertThat(queries.people(caller, marker, true)).extracting(User::id).containsExactlyInAnyOrder(manager, platform, custom);
            fixtures.sql("UPDATE accounts SET status = 'DISABLED' WHERE id = ?").param(custom.toString()).update();
            assertThat(queries.people(caller, marker, false)).extracting(User::id).containsExactlyInAnyOrder(manager, platform);
        } finally {
            fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id = r.account_id WHERE a.department_id = ?")
                    .param(marker).update();
            fixtures.sql("DELETE FROM accounts WHERE department_id = ?").param(marker).update();
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ?").param(marker).update();
            fixtures.sql("DELETE FROM roles WHERE id = ?").param(marker).update();
            fixtures.sql("DELETE FROM departments WHERE id = ?").param(marker).update();
        }
    }

    /** 用上海零点两侧的事件检查七日窗口，未发生操作的日期也应保留零值。 */
    @Test
    void auditSummaryIncludesSevenShanghaiDatesWithMidnightBoundariesAndEmptyDays() {
        var queries = new AuditRepository(db);
        // 远离演示数据时间且全部回滚，避免测试与本机正常审计互相计数。
        LocalDate through = LocalDate.of(2055, 3, 1);
        LocalDate first = through.minusDays(6);
        Instant start = first.atStartOfDay(AuditRepository.AUDIT_ZONE).toInstant();
        Instant end = through.plusDays(1).atStartOfDay(AuditRepository.AUDIT_ZONE).toInstant();
        UUID file = UUID.randomUUID(), actor = UUID.randomUUID();
        transaction.executeWithoutResult(tx -> {
            auditEvent(file, actor, start.minusSeconds(1));
            auditEvent(file, actor, start);
            auditEvent(file, actor, start, "DENIED");
            auditEvent(file, actor, end.minusSeconds(1), "FAILURE");
            auditEvent(file, actor, end, "DENIED");
            var summary = queries.auditSummary(through);
            assertThat(summary.timeZone()).isEqualTo("Asia/Shanghai");
            assertThat(summary.from()).isEqualTo(first);
            assertThat(summary.through()).isEqualTo(through);
            assertThat(summary.todayOperations()).isOne();
            assertThat(summary.activeActors()).isOne();
            assertThat(summary.blockedOperations()).isZero();
            assertThat(summary.days()).hasSize(7);
            assertThat(summary.days().getFirst()).isEqualTo(new AuditDay(first, 1, 1, 0));
            assertThat(summary.days().get(1)).isEqualTo(new AuditDay(first.plusDays(1), 0, 0, 0));
            assertThat(summary.days().getLast()).isEqualTo(new AuditDay(through, 0, 0, 1));
            tx.setRollbackOnly();
        });
    }

    private void file(UUID id, UUID owner, UUID department, String name) {
        db.sql("""
                INSERT INTO file_entries (id, owner_id, department_id, name, kind, security_level, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'FILE', 'INTERNAL', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """).params(id.toString(), owner.toString(), department.toString(), name).update();
    }

    private void auditEvent(UUID target, UUID actor, Instant occurredAt) {
        auditEvent(target, actor, occurredAt, "SUCCESS");
    }

    private void auditEvent(UUID target, UUID actor, Instant occurredAt, String outcome) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, permissions, occurred_at)
                VALUES (?, ?, 'FILE', 'FILE_VIEW', ?, ?, ?, JSON_ARRAY(), ?)
                """).params(UUID.randomUUID().toString(), UUID.randomUUID().toString(), outcome, actor.toString(),
                        target.toString(), LocalDateTime.ofInstant(occurredAt, ZoneOffset.UTC)).update();
    }

    private void request(UUID file, UUID applicant) {
        db.sql("""
                INSERT INTO access_requests (id, file_id, applicant_id, requested_download, reason, created_at)
                VALUES (?, ?, ?, FALSE, '合成用途', UTC_TIMESTAMP(6))
                """).params(UUID.randomUUID().toString(), file.toString(), applicant.toString()).update();
    }
}
