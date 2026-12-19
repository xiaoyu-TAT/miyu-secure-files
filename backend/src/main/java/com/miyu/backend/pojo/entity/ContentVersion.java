package com.miyu.backend.pojo.entity;

import com.miyu.backend.storage.PrivateFileStorage;

/** 版本查询所需的加密存储元数据、媒体类型及完整性状态，禁止直接返回客户端。 */
public record ContentVersion(
        PrivateFileStorage.Stored metadata, // 读取加密原件并核验内容所需的存储信息
        String mediaType,                   // 该版本的媒体类型，决定可用的预览方式
        boolean knowledgePaused,           // 回收后旧知识来源保持停用
        String integrity                    // 数据库记录的完整性状态，读取时还会校验实际内容
) {}
