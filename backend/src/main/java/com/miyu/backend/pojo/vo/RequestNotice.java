package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/**
 * 指定成员尚未提交的交接。此时没有文件查看权，不能复用带文件名、密级和目录的 FileView。
 * 工作台只展示发送人的公开姓名、成员号、交接时间和文件号末段，完整编号用于提交和复核。
 * previewAvailable 说明仅申请查看能否在线阅读，不能作为预览许可。
 */
public record RequestNotice(UUID fileId, UUID versionId, String ownerName, String ownerCode,
                            Instant createdAt, boolean previewAvailable) {}
