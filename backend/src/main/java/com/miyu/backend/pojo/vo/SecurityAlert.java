package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 待处理状态与最近检测结果相互独立。revision 同时防止覆盖其他处置和漏掉新发生的告警。 */
public record SecurityAlert(UUID id, UUID fileId, UUID versionId, UUID checkId, String reasonCode,
        String type, String title, String description, String risk, String status, int occurrences, int revision,
        Instant occurredAt, Instant latestAt, Instant handledAt, UUID handledBy, String resolution,
        UUID downloadActorId, Integer windowSeconds, Integer downloadCount) {}
