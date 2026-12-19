package com.miyu.backend.pojo.vo;

import java.util.List;

/** 工作台读取的上传、分享、审批和本机分级能力，数值取自各服务的实际配置。 */
public record Capabilities(
        long maxUploadBytes,                   // 单个上传文件的大小上限，单位为字节
        long quotaBytes,                       // 每个账号的总存储配额，单位为字节
        long usedBytes,                        // 已用容量，包含所有保留版本与回收站
        long remainingBytes,                   // 可用容量，下限为零
        List<String> allowedExtensions,        // 允许上传的扩展名，仍需通过服务端内容检查
        List<String> attachmentOnlyExtensions, // 只能作为附件交付的扩展名，不提供在线预览
        int shareMaxDays,                      // 分享最多可保持有效的天数
        int approvalDefaultDays,               // 审批通过时省略截止时间所采用的默认有效天数
        boolean allowPublicLinkForPublicFiles, // 公开级文件是否允许匿名链接分享，当前为 false
        boolean classificationDemoAvailable,   // 是否提供演示用的文件分级建议功能
        boolean localClassificationEnabled     // 是否同时开启演示入口和本机样例分类器
) {}
