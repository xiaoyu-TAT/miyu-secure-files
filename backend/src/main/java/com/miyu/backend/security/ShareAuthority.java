package com.miyu.backend.security;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.repository.ShareAuthorityRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 分享资格由文件主权与直接 ACL 决定，邀请产生的访问能力不参与二次分享。 */
@Component
@Profile("mysql")
public final class ShareAuthority {
    private final ShareAuthorityRepository grants;

    ShareAuthority(ShareAuthorityRepository grants) {
        this.grants = grants;
    }

    /** 查询账号当前是否仍有文件功能，供核验创建者及受邀人使用。 */
    public boolean canWorkWithFiles(UUID account) {
        return grants.canWorkWithFiles(account);
    }

    /**
     * 每个必需动作分别合并授权区间。创建后曾有间断，即使此刻存在新 ACL，也不能恢复旧分享。
     * 只检查到分享期限或当前时刻，在到期的同一瞬间授权已失效。
     */
    public boolean continuous(UUID file, UUID owner, UUID creator, boolean download, LocalDateTime since, LocalDateTime now) {
        if (!canWorkWithFiles(creator)) return false;
        if (creator.equals(owner)) return true;
        // 非所有者须连续持有查看权和分享权。允许下载的分享还须连续持有下载权。
        return covered(grants.history(file, creator), download, since, now);
    }

    /** 用于已验证当前创建者文件功能的只读列表。只在本次事务内复用，不能交给领取或正文写流程。 */
    public Map<UUID,List<ShareInterval>> listingHistory(Set<UUID> files, UUID creator) {
        return grants.histories(files, creator);
    }

    /** 三个动作分别计算连续区间，不能用创建之后补发的新授权填补早期空档。 */
    public static boolean covered(List<ShareInterval> history, boolean download, LocalDateTime since, LocalDateTime now) {
        return covers(history, "VIEW", since, now) && covers(history, "SHARE", since, now)
                && (!download || covers(history, "DOWNLOAD", since, now));
    }

    /**
     * 按起始时间依次合并包含指定动作的授权区间。cursor 表示连续覆盖到的右边界，
     * 授权在截止时刻失效，因此只有右边界严格晚于 now 才能判为覆盖。
     */
    private static boolean covers(List<ShareInterval> history, String permission, LocalDateTime since, LocalDateTime now) {
        var cursor = since;
        for (var grant : history) {
            if (!grant.grants(permission) || !grant.until().isAfter(cursor)) continue;
            // 后续记录按生效时间排序，一旦出现空档，后面的授权也无法补上这个空档。
            if (grant.from().isAfter(cursor)) return false;
            cursor = grant.until();
            if (cursor.isAfter(now)) return true;
        }
        return false;
    }

    /**
     * ACL 写入方持有文件锁。撤销之后及补发之前同步判断同一主体创建的分享，
     * 让旧分享在权限重新增加前保存终止状态。受邀人的独立 ACL 变化不会影响收到的分享。
     */
    public void afterAuthorityChange(RequestContext call, UUID file, UUID owner, UUID subject,
                                     UUID changedAcl, LocalDateTime now) {
        var shares = grants.activeShares(file, subject, now);
        var proposals=grants.proposals(file,subject,now);
        if (shares.isEmpty() && proposals.isEmpty()) return;
        // 文件锁内，这批分享属于同一创建人。终止分享不改变直接授权，只在本次调用复用历史。
        boolean enabled = canWorkWithFiles(subject);
        boolean isOwner = subject.equals(owner);
        List<ShareInterval> history = enabled && !isOwner ? grants.history(file, subject) : List.of();
        // 未批准的机密分享同样依赖提交后的连续权限，但终止审批单不会误记为撤回了一条正式分享。
        for (var proposal:proposals) {
            if (!enabled || (!isOwner && !covered(history,proposal.download(),proposal.created(),now))) {
                grants.closeProposal(call,proposal.id(),now);
            }
        }
        for (var share : shares) {
            // 不能复用判定本身。创建时间可能位于中断的两侧，下载还要多核对一项权限。
            if (!enabled || (!isOwner && !covered(history, share.download(), share.created(), now))) {
                terminate(call, file, share.id(), subject, changedAcl, share.download(), now);
            }
        }
    }

    /** 在分享首次因创建者失权而终止时追加审计。若由具体撤权触发，同时记录相关 ACL 编号。 */
    public void terminate(RequestContext call, UUID file, UUID share, UUID creator, UUID acl,
                          boolean download, LocalDateTime now) {
        if (grants.terminate(share, now)) {
            audit(call, "SHARE_AUTHORITY_LOST", "SUCCESS", file, share, creator, acl,
                    "CREATOR_PERMISSION_LOST", download, null, now);
        }
    }

    /**
     * 已核对邀请、凭证、动作后才能关联锁内版本。下载和未成功交付的预览不填页码。
     * 身份取自当前会话，原始链接和分享票据不会传给持久层。
     */
    public void auditDelivery(RequestContext call, Share share, UUID version, Integer page,
                              String action, String outcome, String reason, LocalDateTime now) {
        grants.audit(call, action, outcome, share.file(), share.id(), call.actorId(), null, reason,
                share.download(), share.expiry(), now, version, page);
    }

    /** 写审计只传业务编号与结构化判定。URL、口令、摘要和访问凭证都不进入此入口。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID share, UUID subject,
                      UUID acl, String reason, Boolean download, LocalDateTime expiry, LocalDateTime now) {
        grants.audit(call, action, outcome, file, share, subject, acl, reason, download, expiry, now);
    }
}
