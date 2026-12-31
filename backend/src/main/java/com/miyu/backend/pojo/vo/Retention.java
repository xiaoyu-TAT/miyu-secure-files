package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 仅所有者可以看和设置计划。修订号独立于内容版本，两者都要和页面所见一致。 */
public record Retention(UUID fileId, UUID versionId, int revision, Instant retentionUntil) {}
