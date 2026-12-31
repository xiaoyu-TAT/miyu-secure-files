package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 申请进度和授权状态，文件名称按当前可见范围回传。 */
public record RequestView(
        // 申请人提交的内容
        UUID id,                  // 权限申请单 ID，用于查看进度和提交审批
        UUID fileId,              // 申请访问的文件 ID
        String fileName,          // 当前允许显示的文件名称，失去可见性时可为空
        User applicant,           // 提交申请的账号 ID 和显示名
        List<String> permissions, // 申请的文件动作，例如查看或下载
        String reason,            // 申请人填写的用途说明

        // 申请进度与处理结果。申请已批准后，授权仍可能到期或被撤销
        String status,            // 申请进度，PENDING 待审、APPROVED 已批准、REJECTED 已驳回、WITHDRAWN 已撤回、CLOSED 已关闭
        Instant createdAt,        // 提交申请的时间
        Instant decidedAt,        // 审批完成时间，待审时为空
        String decisionReason,    // 审批意见，驳回时必须给出理由
        Instant expiresAt,        // 批准所得授权的到期时间，无授权时为空
        User decidedBy,           // 完成审批的账号信息，尚未处理时为空
        UUID aclId,               // 批准后产生的直接授权 ID，未批准时为空
        Boolean previewAvailable, // 当前身份可获知的文件格式能力
        Instant downloadRestoresUntil, // 补查看后可能恢复的原下载截止时间
        List<String> coveredPermissions, // 待审时其他独立来源已提供的动作
        List<String> proposedPermissions, // 待审时需要补齐的动作，提交时作为确认条件
        List<String> grantedPermissions,  // 此申请产生的 ACL 原始动作，与是否仍有效分开
        String grantStatus        // 授权现状，ACTIVE 有效、EXPIRED 已过期、REVOKED 已撤销，无授权时为空
) {}
