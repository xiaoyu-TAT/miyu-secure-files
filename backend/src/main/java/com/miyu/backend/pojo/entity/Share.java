package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 分享记录的内部视图。口令摘要只用于服务端核对，不可将本对象直接返回浏览器或写入日志。
 * 领取次数限制针对新凭证，已领取的凭证由访问时的授权检查决定是否可用。
 */
public record Share(
        // 分享对象与允许的操作
        UUID id,               // 分享业务 ID，用于追溯分享、邀请和领取记录
        UUID file,             // 分享所指向的文件 ID
        UUID creator,          // 创建分享的账号 ID，后续交付仍要复核其权限
        String permission,     // 分享允许的操作，PREVIEW 仅预览，DOWNLOAD 还允许下载
        String passwordHash,   // 可选口令的摘要，仅供领取时核验
        boolean watermark,     // 生成分享预览时是否加水印，下载的原件不因此改变

        // 可用时间与领取限制
        LocalDateTime created, // 分享创建时间（UTC），也是判断创建者权限连续性的起点
        LocalDateTime expiry,  // 分享截止时间（UTC），到期后已领取的凭证也不能继续使用
        Integer max,           // 最多允许成功领取的次数，空值表示不设次数上限
        long used,             // 已经成功领取的次数，重复预览不按新领取计数
        String revokedReason   // 撤销原因，例如创建者失去权限，未撤销时为空
) {
    /** 检查分享是否包括下载动作，交付前还要核对收件人和凭证状态。 */
    public boolean download() { return "DOWNLOAD".equals(permission); }

    /** 剩余领取名额为零时拒绝新的领取。此判断不决定已发凭证是否有效。 */
    public boolean exhausted() { return max != null && used >= max; }
}
