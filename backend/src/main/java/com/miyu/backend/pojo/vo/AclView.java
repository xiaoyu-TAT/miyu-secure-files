package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 文件直接授权明细，保留授权来源与生效时间。 */
public record AclView(
        // 授权给谁、允许做什么
        UUID id,                  // 授权记录 ID，撤权时用于定位具体授权
        String subjectType,       // 授权对象类型，当前查询返回 USER（账号）
        UUID subjectId,           // 获得权限的账号 ID
        String memberCode,        // 被授权人的成员号，供同名核对
        User grantedBy,           // 实际经办人，手工记录没有审批单
        String subjectName,       // 被授权人的显示名
        List<String> permissions, // 该条授权包含的动作，例如 VIEW 和 DOWNLOAD

        // 授权来源和生效情况
        String source,            // 授权来源，当前查询返回 DIRECT（直接授予）
        UUID sourceFileId,        // 产生该授权的文件 ID，直接授权时就是当前文件
        boolean inheritable,      // 该权限是否可向下继承，当前直接授权返回 false
        String status,            // 当前状态，ACTIVE 有效、EXPIRED 已到期、REVOKED 已撤销
        UUID accessRequestId,     // 产生该授权的访问申请单 ID
        Instant createdAt,        // 授权创建时间
        Instant revokedAt,        // 撤销时间，未撤销时为空
        Instant expiresAt         // 授权失效时间，到期后保留历史记录
) {}
