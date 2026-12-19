package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 仅供所有者恢复原条目。sizeBytes 统计该条目的所有保留版本，没有清理计划时 purgeAt 为空。 */
public record TrashEntry(UUID fileId, String name, String kind, UUID parentId, String originalPath,
                         User deletedBy, Instant deletedAt, Instant purgeAt, long sizeBytes) {}
