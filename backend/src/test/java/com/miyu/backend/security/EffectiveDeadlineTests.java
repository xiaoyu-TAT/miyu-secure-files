package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.service.FileReviewService;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.RetentionService;
import com.miyu.backend.service.ShareService;
import com.miyu.backend.service.WorkspaceService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * 用隔离的 MySQL 和受控时钟核对文件保留期与两种协作路径。服务使用应用账号，测试事务回滚业务记录。
 * 不依赖定时器先归档，保留截止前后的可见范围与可领取时间均由本次读取决定。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Transactional
class EffectiveDeadlineTests {
    private static final Instant START = Instant.parse("2026-12-08T00:00:00Z");
    private static final Instant WEEK = START.plus(Duration.ofDays(7));

    @TempDir static Path directory;
    @Autowired Environment environment;
    @Autowired FileService files;
    @Autowired RetentionService retention;
    @Autowired AccessRequestService requests;
    @Autowired ApprovalService approvals;
    @Autowired WorkspaceService workspace;
    @Autowired ShareService shares;
    @Autowired FileReviewService reviews;
    @MockitoBean Clock clock;

    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID reader = UUID.randomUUID();
    private final UUID approver = UUID.randomUUID();
    private JdbcClient fixtures;

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(key));
        properties.add("miyu.storage.directory", () -> directory.toString());
    }

    /** 迁移账号仅用于布置合成岗位。服务层传入身份，不创建能用于登录的口令。 */
    @BeforeTransaction
    void seedAccounts() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成保留期组')").param(department.toString()).update();
        for (UUID actor : List.of(owner, reader, approver)) {
            String id = actor.toString();
            fixtures.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成协作成员', ?, 'fixture-no-login', 'ACTIVE')
                    """).params(id, department.toString(), id, id + "@example.invalid").update();
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)")
                    .params(id, actor.equals(approver) ? "ADMIN" : "EMPLOYEE").update();
        }
    }

    @AfterTransaction
    void removeAccounts() {
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    /** 摘要与明细的 72 小时窗口一致；同一文件有多笔授权也只能提示一次。 */
    private void verifyAccess(FileInfo file, Instant view, Instant download, String kind, Instant end) {
        var detail = files.view(call(reader), file.id());
        var page = files.files(call(reader), "", "SHARED", null, null, null, null, null, "UPDATED_DESC", 1, 10);
        assertThat(page.total()).isOne();
        for (var item : List.of(detail, page.items().getFirst())) {
            assertThat(item.id()).isEqualTo(file.id());
            assertThat(item.viewUntil()).isEqualTo(view);
            assertThat(item.downloadUntil()).isEqualTo(download);
        }
        var summary = workspace.dashboard(call(reader), "SUMMARY");
        var dashboard = workspace.dashboard(call(reader), "DETAIL");
        assertThat(summary.expiring()).isEmpty();
        assertThat(summary.expiringFiles()).isEqualTo(dashboard.expiringFiles());
        if (end == null) {
            assertThat(dashboard.expiringFiles()).isZero();
            assertThat(dashboard.expiring()).isEmpty();
        } else {
            assertThat(dashboard.expiringFiles()).isOne();
            assertThat(dashboard.expiring()).singleElement().satisfies(notice -> {
                assertThat(notice.fileId()).isEqualTo(file.id());
                assertThat(notice.kind()).isEqualTo(kind);
                assertThat(notice.at()).isEqualTo(end);
            });
        }
    }

    @Test
    void retentionBoundsFileTimesAndDashboardWithoutChangingApproval() {
        when(clock.instant()).thenReturn(START);
        var file = files.upload(call(owner), "合成进度.txt", "synthetic".getBytes(StandardCharsets.UTF_8), "INTERNAL", reader);
        var view = requests.request(call(reader), file.id(), true, false, "核对进度");
        approvals.decide(call(approver), view, true, WEEK, null, null, Set.of("VIEW"));
        var nextDay = START.plus(Duration.ofDays(1));
        retention.set(call(owner), file.id(), file.versionId(), 0, nextDay);
        verifyAccess(file, nextDay, null, "VIEW_ENDING", nextDay);

        // 只补下载，原查看截止仍是七天。保留到明天，今天即应提示两项一起失效。
        var download = requests.request(call(reader), file.id(), false, true, "下载核对");
        var fifthDay = START.plus(Duration.ofDays(5));
        approvals.decide(call(approver), download, true, fifthDay, null, null, Set.of("DOWNLOAD"));
        verifyAccess(file, nextDay, nextDay, "BOTH_ENDING", nextDay);
        var owned = files.view(call(owner), file.id());
        assertThat(owned.viewUntil()).isNull();
        assertThat(owned.downloadUntil()).isNull();
        assertThat(workspace.dashboard(call(owner), "DETAIL").expiringFiles()).isZero();
        assertThat(requests.detail(call(reader), view).expiresAt()).isEqualTo(WEEK);
        assertThat(requests.detail(call(reader), download).expiresAt()).isEqualTo(fifthDay);

        // 精确到库中的微秒，72 小时整仍应提示，延长 1 微秒后应从窗口消失。
        var boundary = START.plus(Duration.ofHours(72));
        retention.set(call(owner), file.id(), file.versionId(), 1, boundary);
        verifyAccess(file, boundary, boundary, "BOTH_ENDING", boundary);
        var beyond = boundary.plusNanos(1000);
        retention.set(call(owner), file.id(), file.versionId(), 2, beyond);
        verifyAccess(file, beyond, beyond, null, null);
        retention.set(call(owner), file.id(), file.versionId(), 3, null);
        verifyAccess(file, WEEK, fifthDay, null, null);
        when(clock.instant()).thenReturn(START.plus(Duration.ofDays(2)));
        verifyAccess(file, WEEK, fifthDay, "DOWNLOAD_ENDING", fifthDay);
    }

    /** 原始审批和正式分享均保留约定截止，站内通知和领取前检查只显示当前实际可领取时间。 */
    private void verifyInvitation(UUID operation, UUID share, Instant expected) {
        var notices = workspace.invitations(call(reader), 1, 5);
        assertThat(notices.total()).isOne();
        var invite = notices.items().getFirst();
        assertThat(invite.shareId()).isEqualTo(share);
        assertThat(invite.expiresAt()).isEqualTo(expected);
        assertThat(shares.inspect(call(reader), "inbox." + share).expiresAt()).isEqualTo(expected);
        assertThat(shares.detail(call(owner), share).expiresAt()).isEqualTo(WEEK);
        assertThat(reviews.list(call(owner), "MINE", operation, 1, 5).items().getFirst().expiresAt()).isEqualTo(WEEK);
        assertThat(workspace.dashboard(call(reader), "SUMMARY").expiringFiles()).isZero();
    }

    @Test
    void invitationAndInspectionFollowRetentionWithoutExtendingTickets() {
        when(clock.instant()).thenReturn(START);
        var file = files.upload(call(owner), "合成邀请.txt", "synthetic".getBytes(StandardCharsets.UTF_8), "CONFIDENTIAL", null);
        UUID operation = UUID.randomUUID();
        var terms = new ShareService.Input(file.id(), "INVITED", List.of(reader), "DOWNLOAD",
                WEEK, null, true, null, file.versionId(), operation);
        var proposal = reviews.propose(call(owner), new FileReviewService.ShareProposal(terms, "核对合成资料"));
        var decision = new FileReviewService.Decision("APPROVE", file.versionId(), null);
        var share = reviews.decide(call(approver), proposal.id(), decision).shareId();
        verifyInvitation(operation, share, WEEK);

        var shortDeadline = START.plusSeconds(90);
        retention.set(call(owner), file.id(), file.versionId(), 0, shortDeadline);
        verifyInvitation(operation, share, shortDeadline);
        UUID session = UUID.randomUUID();
        String entry = "inbox." + share;
        var ticket = shares.redeem(call(reader), session, entry, null);
        assertThat(ticket.validUntil()).isEqualTo(shortDeadline);
        retention.set(call(owner), file.id(), file.versionId(), 1, WEEK.plusSeconds(60));
        verifyInvitation(operation, share, WEEK);
        retention.set(call(owner), file.id(), file.versionId(), 2, null);
        verifyInvitation(operation, share, WEEK);

        // 已签发的短期凭证不随计划取消而续期。原分享仍有效，收件人能够再次主动领取。
        when(clock.instant()).thenReturn(shortDeadline);
        assertThatThrownBy(() -> shares.content(call(reader), session, entry, ticket.accessTicket(), true, 1))
                .isInstanceOfSatisfying(FileWorkflowException.class, error -> {
                    assertThat(error.status()).isEqualTo(401);
                    assertThat(error.code()).isEqualTo("INVALID_SHARE_TICKET");
                });
        assertThat(shares.redeem(call(reader), session, entry, null).validUntil()).isAfter(shortDeadline);
    }
}
