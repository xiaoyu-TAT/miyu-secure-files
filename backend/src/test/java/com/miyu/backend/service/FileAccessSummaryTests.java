package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.pojo.vo.FileAccessSummary.Invitation;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.FileAccessSummaryRepository;
import com.miyu.backend.repository.FileAccessSummaryRepository.Candidate;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.ShareAuthority;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 使用固定时刻和合成记录核对汇总资格，数据库投影与实际撤销由 FileWorkflowTests 复核。 */
class FileAccessSummaryTests {
    private final UUID file = UUID.randomUUID(), actor = UUID.randomUUID(), employee = UUID.randomUUID();
    private final RequestContext call = new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0);
    private final FileAccessPolicy policy = mock(FileAccessPolicy.class);
    private final ApprovalRepository grants = mock(ApprovalRepository.class);
    private final ShareAuthority authority = mock(ShareAuthority.class);
    private final FileAccessSummaryRepository invites = mock(FileAccessSummaryRepository.class);
    private final FileAccessSummaryService service = new FileAccessSummaryService(policy, grants, invites, authority);

    private void manager(UUID owner, String level) {
        var info = new FileInfo(file, UUID.randomUUID(), "合成台账.txt", owner, level);
        when(policy.requireAclRead(call, file)).thenReturn(new FileAccessPolicy.AclRead(new FileRow(info, null, false), now));
    }

    private Candidate invite(int minutes, String action, boolean redeem, boolean held) {
        return new Candidate(now.minusMinutes(minutes), new Invitation(UUID.randomUUID(), action,
                now.plusHours(1).toInstant(ZoneOffset.UTC), redeem, held ? now.plusMinutes(2).toInstant(ZoneOffset.UTC) : null));
    }

    @Test
    void noManagementRightStopsBeforeAnyMemberLookup() {
        when(policy.requireAclRead(call, file)).thenThrow(new FileWorkflowException(403, "FORBIDDEN"));
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> service.read(call, file, employee))
                .satisfies(error -> assertThat(error.status()).isEqualTo(403));
        verifyNoInteractions(authority, grants, invites);
    }

    @Test
    void disabledMemberHasNoAvailableRoute() {
        manager(actor, "INTERNAL");
        var summary = service.read(call, file, employee);
        assertThat(summary.scope()).isEqualTo("OWN_INVITATIONS_ONLY");
        assertThat(summary.directGrants()).isEmpty();
        assertThat(summary.invitations()).isEmpty();
        verifyNoInteractions(grants, invites);
    }

    @Test
    void restrictedFileDoesNotListInvitations() {
        manager(actor, "RESTRICTED");
        when(authority.canWorkWithFiles(employee)).thenReturn(true);
        assertThat(service.read(call, file, employee).invitations()).isEmpty();
        verifyNoInteractions(invites);
    }

    @Test
    void distinguishAnOutstandingClaimFromUnusedQuotaAndCheckEachInvitationStart() {
        manager(UUID.randomUUID(), "INTERNAL");
        when(authority.canWorkWithFiles(employee)).thenReturn(true);
        var held = invite(4, "PREVIEW", false, true);
        var available = invite(3, "DOWNLOAD", true, false);
        when(invites.invitations(file, actor, employee, now)).thenReturn(List.of(
                invite(6, "PREVIEW", true, false), invite(5, "DOWNLOAD", true, false), held, available,
                invite(2, "DOWNLOAD", false, false)));
        // 预览资格有五分钟，下载只有三分钟。早于各自起点的两份邀请不能恢复。
        when(authority.listingHistory(Set.of(file), actor)).thenReturn(Map.of(file, List.of(
                new ShareInterval(now.minusMinutes(5), now.plusHours(1), true, true, false),
                new ShareInterval(now.minusMinutes(3), now.plusHours(1), false, false, true))));
        assertThat(service.read(call, file, employee).invitations()).containsExactly(held.invitation(), available.invitation());
    }
}
