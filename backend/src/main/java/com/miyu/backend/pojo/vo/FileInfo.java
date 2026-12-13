package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 文件与当前版本的业务标识。供服务之间传递，不包含存储位置。 */
public record FileInfo(UUID id, UUID versionId, String name, UUID owner, String securityLevel) {}
