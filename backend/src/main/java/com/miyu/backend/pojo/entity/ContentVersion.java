package com.miyu.backend.pojo.entity;

import com.miyu.backend.storage.PrivateFileStorage;

/** 版本查询所需的加密存储元数据、媒体类型及完整性状态，禁止直接返回客户端。 */
public record ContentVersion(PrivateFileStorage.Stored metadata, String mediaType, String integrity) {}
