package com.miyu.backend.web;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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

/** 在 MySQL 8.4 的真实排序规则、身份范围及时间边界下核对工作台分页投影。 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class WorkflowQueriesTests {
    @Autowired JdbcClient db;
    @Autowired Environment environment;
    @Autowired TransactionTemplate transaction;

    @Test
    void auditTextAndIdsUseTheirOwnCharacterSetsAndMineStaysWithinApplicant() {
        WorkflowQueries queries = new WorkflowQueries(db);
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
                assertThat(page.items()).hasSize(50).extracting(WorkflowQueries.AuditView::targetId).contains(first, second);
                var last = queries.audit(chinese, null, null, "SUCCESS", null, null, start, end, 2, 50);
                assertThat(last.items()).singleElement().satisfies(event -> assertThat(event.occurredAt()).isEqualTo(start));
                assertThat(queries.audit(chinese, null, null, "DENIED", null, null, start, end, 1, 50).total()).isOne();
                assertThat(queries.audit(first.toString(), null, null, "SUCCESS", null, null, start, end, 1, 50).total()).isEqualTo(50);
                assertThat(queries.audit(english, null, null, null, null, null, null, null, 1, 5).items())
                        .extracting(WorkflowQueries.AuditView::targetId).containsExactly(third);
                for (String term : new String[]{"无匹配-" + department, "missing-" + department}) {
                    var empty = queries.audit(term, null, null, null, null, null, null, null, 1, 50);
                    assertThat(empty.total()).isZero();
                    assertThat(empty.items()).isEmpty();
                }

                request(first, applicant);
                request(second, owner);
                request(third, applicant);
                assertThat(queries.requests(applicant, false, null, null, 2, 1).total()).isEqualTo(2);
                var mine = queries.requests(applicant, false, "PENDING", first, 1, 20);
                assertThat(mine.items()).singleElement().satisfies(item -> {
                    assertThat(item.applicant().id()).isEqualTo(applicant);
                    assertThat(item.fileId()).isEqualTo(first);
                });
                assertThat(queries.requests(applicant, false, null, second, 1, 20).items()).isEmpty();
                assertThat(queries.requests(owner, false, null, first, 1, 20).total()).isZero();
                assertThat(queries.requests(applicant, false, "REJECTED", first, 1, 20).total()).isZero();
                tx.setRollbackOnly();
            });
        } finally {
            fixtures.sql("DELETE FROM accounts WHERE id IN (?, ?)").params(owner.toString(), applicant.toString()).update();
            fixtures.sql("DELETE FROM departments WHERE id = ?").param(department.toString()).update();
        }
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
