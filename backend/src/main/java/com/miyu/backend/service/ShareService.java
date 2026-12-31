package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FilePayload;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 指定收件人分享的业务边界。操作者身份取自已认证请求，分享凭证与个人直接授权分开校验。
 * 输入中的口令和响应中的原始凭证仅用于本次交付，禁止写入日志、审计或故障详情。
 */
public interface ShareService {
    // 分享期限的上限。创建时校验，上传工作台也通过文件能力接口读取该值。
    int MAX_DAYS = 7;

    /** 创建分享的请求。服务端根据当前账号和文件状态校验参数，调用者不能指定创建人。 */
    record Input(
            UUID fileId,            // 被分享文件的稳定编号
            String audience,        // 接收范围，仅允许指定账号 INVITED
            List<UUID> inviteeIds,  // 受邀账号编号列表，必填、不可重复、不可包含创建者
            String permission,      // 分享动作，PREVIEW 仅预览，DOWNLOAD 允许下载
            Instant expiresAt,      // 分享截止时刻，须晚于当前时间且不超过 7 天
            Integer maxAccessCount, // 整条分享可成功领取的总次数，1 至 10000，空值表示不限次数
            Boolean watermark,      // 是否在预览图上叠加水印，省略时默认开启
            String password,         // 可选的分享口令，设置时须为 6 至 64 个字符且不含控制字符
            UUID expectedCurrentVersionId, // 创建者查看并确认的版本，禁止缺省成提交时的最新版
            UUID operationId         // 同一次创建使用同一编号，重试只能核对已有记录，不能重取链接
    ) {}

    /** 一份邀请对应一位收件人，分享整体状态另行判断。 */
    record Invitation(
            UUID inviteeId,    // 受邀账号编号
            Instant revokedAt  // 单独撤回该邀请的时间，未撤回时为空
    ) {}

    /** 创建者视角的分享详情，列表和详情接口共用，不暴露原始凭证。 */
    record View(
            UUID id,                      // 分享业务编号，用于查询、撤销和关联审计
            UUID fileId,                  // 关联文件编号
            String fileName,              // 文件当前名称
            Instant createdAt,            // 创建分享的时间
            Instant expiresAt,            // 分享截止时间
            String status,                // 计算出的状态，如有效、已过期、次数用尽、已撤销或不可用
            String audience,              // 分享接收范围，当前为 INVITED
            String permission,            // 受邀人可执行的动作，PREVIEW 或 DOWNLOAD
            boolean watermark,            // 预览是否显示水印
            boolean passwordRequired,     // 领取时是否需要另行输入分享口令
            long usedAccessCount,         // 所有收件人已成功领取凭证的总次数
            Integer maxAccessCount,       // 总领取次数上限，空值表示不限次数
            String revocationReason,      // 撤销原因，区分主动撤销和创建者失权，未撤销时为空
            List<Invitation> invitations  // 各受邀账号及其独立的撤回时间
    ) {}

    /** 创建事务返回给控制器的结果，用于生成一次性交付的访问地址。 */
    record Created(
            View share,       // 新建分享的管理信息
            String linkToken  // 构造访问地址的随机值，数据库仅保留摘要
    ) {}

    /** 收件人打开链接时能看到的领取条件，此时尚未签发凭证。 */
    record Entry(
            String status,            // 可领取时返回 ACTIVE，不满足条件时返回业务错误
            String audience,          // 限定为指定账号 INVITED
            Instant expiresAt,        // 当前最晚可领取时间，取文件保留截止与原邀请截止中的较早者
            Long remainingClaims,     // 共享领取余量，空值表示无限制
            boolean passwordRequired  // 是否需要展示分享口令输入框
    ) {}

    /** 领取成功后的短期访问结果，仅适用于领取时的账号和登录会话。 */
    record Access(
            String accessTicket, // 预览或下载时放入 X-Share-Ticket 请求头的凭证
            long expiresIn,      // 凭证剩余有效秒数，实际使用时服务端会再次核验期限
            Instant validUntil,   // 本次凭证绝对到期时刻，按上海时区展示
            Long remainingClaims, // 已扣除本次成功领取的次数
            String fileName,     // 可访问的文件名称
            String permission,   // 允许的分享动作，可据此显示下载入口
            boolean watermark    // 是否为预览图添加水印
    ) {}

    /** 创建人按状态筛选后的分享查询结果。 */
    record Page(
            List<View> items, // 本页分享详情
            int page,         // 当前页码，从 1 开始
            int size,         // 每页条数，范围 1 至 100
            long total        // 筛选后、分页前的分享记录数
    ) {}

    /** 创建邀请，原始链接仅在创建成功时返回一次。 */
    Created create(RequestContext call, Input input);

    /** 按同一观察时刻计算当前创建者的分享状态，再按状态筛选和分页。 */
    Page list(RequestContext call, String status, int page, int size);

    /** 操作号只在本人发出的分享中查询，用于核对回执丢失的创建。 */
    Page list(RequestContext call, String status, int page, int size, UUID operationId);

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

    /** 两类业务编号独立核对。即使数量相同，换成了另一份待审申请也须拒绝旧确认。 */
    record RoleClosure(Set<UUID> shares, Set<UUID> reviews) {
        public RoleClosure {
            shares = Set.copyOf(shares);
            reviews = Set.copyOf(reviews);
        }
    }

    /** 由角色配置服务在同一事务内调用，返回实际终止的分享、申请编号供核对。 */
    RoleClosure terminateAfterRoleChange(RequestContext call, String roleId);
}
