package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.AclView;
import com.miyu.backend.pojo.vo.Decision;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 在同一事务中批复申请、维护直接授权和记录审计。 */
public interface ApprovalService {
    /** 省略截止日期时，批准与工作台展示都使用此有效天数。 */
    int APPROVAL_DEFAULT_DAYS = 7;

    /**
     * 复核审批资格和最新状态，批准时返回授权编号，拒绝时保留理由。
     * requestId 标识待处理申请单。禁止审批本人申请，重复批复返回冲突，拒绝时必须提供理由。
     */
    default Decision decide(RequestContext call, UUID requestId, boolean approve, Instant expiresAt, String reason) {
        return decide(call, requestId, approve, expiresAt, reason, null);
    }

    /** 附带审批人核对过的独立下载有效期。以锁内状态重新计算，不能用此字段延长期限。 */
    Decision decide(RequestContext call, UUID requestId, boolean approve, Instant expiresAt, String reason, Instant confirmDownloadUntil);

    /** 手工限时授予查看或查看与下载。只补齐缺失动作，不能给自己授予任何权限。 */
    AclView grant(RequestContext call, UUID fileId, UUID subject, boolean download, Instant expiresAt,
                  Instant confirmDownloadUntil);

    /** 撤销一个直接授权，重复操作不产生第二条撤销审计。 */
    void revoke(RequestContext call, UUID fileId, UUID grantId);

    /** 核验管理权后查询当前文件的直接授权。 */
    List<AclView> acl(RequestContext call, UUID fileId);
}
