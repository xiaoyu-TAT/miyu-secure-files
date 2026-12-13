package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FilePayload;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 指定收件人分享的业务边界。操作者身份取自已认证请求，分享凭证与个人直接授权分开校验。
 * 输入中的口令和响应中的原始凭证仅用于本次交付，禁止写入日志、审计或故障详情。
 */
public interface ShareService {
    int MAX_DAYS = 7;

    record Input(UUID fileId, String audience, List<UUID> inviteeIds, String permission, Instant expiresAt,
                 Integer maxAccessCount, Boolean watermark, String password) {}
    record Invitation(UUID inviteeId, Instant revokedAt) {}
    record View(UUID id, UUID fileId, String fileName, Instant createdAt, Instant expiresAt,
                String status, String audience, String permission, boolean watermark, boolean passwordRequired,
                long usedAccessCount, Integer maxAccessCount, String revocationReason, List<Invitation> invitations) {}
    record Created(View share, String linkToken) {}
    record Entry(String status, String audience, boolean passwordRequired) {}
    record Access(String accessTicket, long expiresIn, String fileName, String permission, boolean watermark) {}
    record Page(List<View> items, int page, int size, long total) {}

    /** 创建邀请，原始链接仅在创建成功时返回一次。 */
    Created create(RequestContext call, Input input);

    /** 按同一观察时刻计算当前创建者的分享状态，再按状态筛选和分页。 */
    Page list(RequestContext call, String status, int page, int size);

    /** 读取本人创建的分享，必要时保存创建者失权的终止状态。 */
    View detail(RequestContext call, UUID id);

    /** 终止整个分享，并清理它已签发的全部凭证。 */
    void revoke(RequestContext call, UUID id);

    /** 单独撤回一份邀请，不影响其他受邀人。 */
    void revokeInvitation(RequestContext call, UUID id, UUID recipient);

    /** 仅向当前有效收件人返回领取条件。 */
    Entry inspect(RequestContext call, String link);

    /** 验证邀请、口令和剩余额度，签发绑定到当前登录会话的临时凭证。 */
    Access redeem(RequestContext call, UUID loginSession, String link, String password);

    /** 按使用时的身份、邀请和分享状态复核凭证，交付预览页或允许下载的原件。 */
    FilePayload content(RequestContext call, UUID loginSession, String link, String ticket, boolean download, int page);

    /** 由角色配置服务在同一事务内调用，检查受影响创建者的所有未过期分享。 */
    void terminateAfterRoleChange(RequestContext call, String roleId);
}
