package com.miyu.backend.security;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.repository.ShareAuthorityRepository;

import java.time.LocalDateTime;
import java.util.List;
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
        var history = grants.history(file, creator);
        return covers(history, "VIEW", since, now) && covers(history, "SHARE", since, now)
                && (!download || covers(history, "DOWNLOAD", since, now));
    }

    private static boolean covers(List<ShareInterval> history, String permission, LocalDateTime since, LocalDateTime now) {
        var cursor = since;
        for (var grant : history) {
            if (!grant.grants(permission) || !grant.until().isAfter(cursor)) continue;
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
        for (var share : shares) {
            if (!continuous(file, owner, subject, share.download(), share.created(), now)) {
                terminate(call, file, share.id(), subject, changedAcl, share.download(), now);
            }
        }
    }

    public void terminate(RequestContext call, UUID file, UUID share, UUID creator, UUID acl,
                          boolean download, LocalDateTime now) {
        if (grants.terminate(share, now)) {
            audit(call, "SHARE_AUTHORITY_LOST", "SUCCESS", file, share, creator, acl,
                    "CREATOR_PERMISSION_LOST", download, null, now);
        }
    }

    /** 写审计只传业务编号与结构化判定。URL、口令、摘要和访问凭证都不进入此入口。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID share, UUID subject,
                      UUID acl, String reason, Boolean download, LocalDateTime expiry, LocalDateTime now) {
        grants.audit(call, action, outcome, file, share, subject, acl, reason, download, expiry, now);
    }
}
