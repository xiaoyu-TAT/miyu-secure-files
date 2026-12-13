package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 审计时使用的文件与版本编号，不携带原文。 */
public record AuditKnowledgeSource(
        UUID fileId,    // 回答或管理操作涉及的文件或校园文档 ID
        UUID versionId  // 事件关联的版本 ID，换版后仍能追溯当时的内容版本
) {}
