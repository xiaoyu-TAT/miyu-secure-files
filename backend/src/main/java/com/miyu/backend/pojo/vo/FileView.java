package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 文件列表及详情。权限来自当前账号，指定申请人只对所有者可见。 */
public record FileView(
        // 文件位置、类型与大小
        UUID id,                  // 文件条目 ID，查看详情或申请权限时使用
        UUID parentId,            // 上级目录 ID，根层条目可为空
        String name,              // 文件或目录的展示名称
        String kind,              // 条目类型，用于区分文件和目录
        Long sizeBytes,           // 当前版本的字节数，没有内容版本时可为空
        String mediaType,         // 当前版本的媒体类型，例如 application/pdf

        // 归属与文件保护
        UUID departmentId,        // 文件归属部门的编号
        String departmentName,    // 归属部门的显示名称
        User owner,               // 文件所有者的账号编号和显示名
        String securityLevel,     // 最终确认的文件密级，例如 INTERNAL 表示内部
        boolean encrypted,        // 当前版本是否登记了加密信息
        UUID currentVersionId,    // 当前内容版本 ID，同一文件换版后该编号会变化

        // 当前用户视角与版本信息
        Integer versionNumber,    // 当前版本序号，目录为空
        Instant lastCheckedAt,    // 最近一次执行校验的时刻
        UUID latestCheckId,       // 仅文件管理者可查询最近一次校验任务
        boolean favorite,         // 当前用户收藏标记
        Instant lastAccessedAt,   // 当前用户最后一次成功预览或直接下载，单看详情不更新
        List<String> permissions, // 当前用户在该文件上的可用动作，实际访问时服务端会再次校验
        Instant viewUntil,        // 当前账号有效查看授权中最晚的截止。所有者和目录没有该期限
        Instant downloadUntil,    // 仅有下载授权还不够，交付原件必须同时处于查看与下载有效期
        Instant createdAt,        // 文件条目创建时间
        Instant updatedAt,        // 文件条目最近修改时间
        String sha256,            // 当前版本的 SHA-256 摘要，使用十六进制表示
        String integrityStatus,   // 完整性检查状态，没有媒体类型时返回 NOT_APPLICABLE
        boolean previewAvailable, // 媒体格式是否支持预览，不能据此判断当前用户是否有查看权
        UUID requestApplicantId,  // 所有者指定的申请人 ID，仅所有者可见，未指定时为空
        User requestApplicant     // 详情中的核对信息，非所有者、未指定或成员已失去申请资格时为空
) {}
