package com.miyu.backend.security;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.repository.ShareAuthorityRepository;
import com.miyu.backend.repository.ShareAuthorityRepository.ActiveShare;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 同一文件多条分享既有不同的起点，也有不同的必要动作。核对批量读取和逐条读取的判定。 */
class ShareAuthorityTests {
    private final ShareAuthorityRepository repo = mock(ShareAuthorityRepository.class);
    private final ShareAuthority policy = new ShareAuthority(repo);
    private final UUID owner = UUID.randomUUID(), file = UUID.randomUUID(), creator = UUID.randomUUID();
    private final RequestContext call = new RequestContext(owner, UUID.randomUUID(), "127.0.0.1");
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 21, 12, 0);
    private final ActiveShare preview = new ActiveShare(UUID.randomUUID(), false, now.minusMinutes(2));
    private final ActiveShare early = new ActiveShare(UUID.randomUUID(), true, preview.created());
    private final ActiveShare late = new ActiveShare(UUID.randomUUID(), true, now.minusSeconds(20));

    /** 授权首尾接续时，已有邀请仍按各自的起点和必要动作判定。 */
    @Test
    void contiguousGrantsPreserveEarlierInvitations() {
        checkHistoryReadAndActions(0);
    }

    /** 间断一秒时，依赖中断动作的早期邀请失效，后续邀请按新起点判断。 */
    @Test
    void interruptedGrantsEndEarlierInvitations() {
        checkHistoryReadAndActions(1);
    }

    /** 对比逐条判断与一次读取历史后批量判断的结果，并核对每轮实际查询次数。 */
    private void checkHistoryReadAndActions(int gapSeconds) {
        var edge = now.minusMinutes(1);
        var history = List.of(
                new ShareInterval(now.minusMinutes(3), now.plusHours(1), true, true, false),
                new ShareInterval(preview.created(), edge, false, false, true),
                new ShareInterval(edge.plusSeconds(gapSeconds), now.plusHours(1), false, false, true));
        var shares = List.of(preview, early, late);
        when(repo.activeShares(file, creator, now)).thenReturn(shares);
        when(repo.canWorkWithFiles(creator)).thenReturn(true);
        when(repo.history(file, creator)).thenReturn(history);
        var separate = shares.stream().map(s ->
                policy.continuous(file, owner, creator, s.download(), s.created(), now)).toList();
        assertThat(separate).containsExactly(true, gapSeconds == 0, true);
        clearInvocations(repo);
        policy.afterAuthorityChange(call, file, owner, creator, UUID.randomUUID(), now);
        verify(repo).history(file, creator);
        verify(repo).canWorkWithFiles(creator);
        for (int i = 0; i < shares.size(); i++) {
            verify(repo, times(separate.get(i) ? 0 : 1)).terminate(shares.get(i).id(), now);
        }

        // 下一次撤权移除了全部历史来源，仍在列表里的分享必须重新核验。
        when(repo.history(file, creator)).thenReturn(List.of());
        when(repo.activeShares(file, creator, now.plusSeconds(1))).thenReturn(List.of(preview, late));
        policy.afterAuthorityChange(call, file, owner, creator, UUID.randomUUID(), now.plusSeconds(1));
        verify(repo, times(2)).history(file, creator);
        verify(repo).terminate(preview.id(), now.plusSeconds(1));
        verify(repo).terminate(late.id(), now.plusSeconds(1));
    }

    @Test
    void ownersStillNeedFileFunctionAndNeverNeedDirectGrants() {
        when(repo.activeShares(file, owner, now)).thenReturn(List.of(early));
        when(repo.canWorkWithFiles(owner)).thenReturn(true, false);
        policy.afterAuthorityChange(call, file, owner, owner, null, now);
        verify(repo, never()).terminate(early.id(), now);
        policy.afterAuthorityChange(call, file, owner, owner, null, now);
        verify(repo).terminate(early.id(), now);
        verify(repo, never()).history(file, owner);
    }
}
