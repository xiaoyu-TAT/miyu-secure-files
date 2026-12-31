package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.vo.FileAccessSummary;
import com.miyu.backend.pojo.vo.FileAccessSummary.Invitation;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.FileAccessSummaryRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.ShareAuthority;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在授权管理范围内合并一名成员的直接授权和本人发出的邀请。结果只供核对，不参与实际交付。 */
@Service
@Profile("mysql")
public class FileAccessSummaryService {
    private static final String SCOPE = "OWN_INVITATIONS_ONLY";
    private final FileAccessPolicy access;
    private final ApprovalRepository approvals;
    private final FileAccessSummaryRepository summaries;
    private final ShareAuthority authority;

    public FileAccessSummaryService(FileAccessPolicy access, ApprovalRepository approvals,
                                    FileAccessSummaryRepository summaries, ShareAuthority authority) {
        this.access = access;
        this.approvals = approvals;
        this.summaries = summaries;
        this.authority = authority;
    }

    /** 与授权列表采用同一管理权限、文件锁和拒绝审计。账号停用或已无文件功能时不具备可用途径。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
    public FileAccessSummary read(RequestContext call, UUID file, UUID subject) {
        if (subject == null) throw new FileWorkflowException(400, "INVALID_INPUT");
        var check = access.requireAclRead(call, file);
        if (!authority.canWorkWithFiles(subject)) {
            return new FileAccessSummary(subject, SCOPE, List.of(), List.of());
        }
        return new FileAccessSummary(subject, SCOPE, approvals.acl(file, subject, check.observedAt()),
                invitations(call.actorId(), subject, check));
    }

    /** 文件锁只匹配在用文件。管理者若受托发出分享，须对每份邀请从各自创建时刻复核所需动作。 */
    private List<Invitation> invitations(UUID actor, UUID subject, FileAccessPolicy.AclRead check) {
        var info = check.file().info();
        if (!new ShareTarget(info, "ACTIVE", null, null).allowed(check.observedAt())) return List.of();
        var now = check.observedAt();
        var candidates = summaries.invitations(info.id(), actor, subject, now);
        if (candidates.isEmpty()) return List.of();
        boolean owner = actor.equals(info.owner());
        List<ShareInterval> history = owner ? List.of()
                : authority.listingHistory(Set.of(info.id()), actor).getOrDefault(info.id(), List.of());
        return candidates.stream().filter(row -> {
            var item = row.invitation();
            // 已用完领取额度时，只有仍持有有效资格的个人需要看到这一撤销入口。
            if (!item.canRedeem() && item.ticketUntil() == null) return false;
            return owner || ShareAuthority.covered(history, "DOWNLOAD".equals(item.permission()), row.createdAt(), now);
        }).map(FileAccessSummaryRepository.Candidate::invitation).toList();
    }
}
