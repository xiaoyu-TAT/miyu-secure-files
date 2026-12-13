package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 文件与当前版本的业务标识。供服务之间传递，不包含存储位置。 */
public record FileInfo(
        UUID id,              // 文件条目 ID，换版后仍用于标识同一文件
        UUID versionId,       // 当前内容版本 ID，尚无版本时可为空
        String name,          // 用于展示或下载的文件名
        UUID owner,           // 文件所有者的账号 ID
        String securityLevel  // 文件最终确认的安全等级，影响分享等操作
) {}
