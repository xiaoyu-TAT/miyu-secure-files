package com.miyu.backend.pojo.vo;

import java.util.List;

/** 工作台读取的上传、分享、审批和本机分级能力，数值取自各服务的实际配置。 */
public record Capabilities(long maxUploadBytes, long quotaBytes, List<String> allowedExtensions,
                    List<String> attachmentOnlyExtensions,
                    int shareMaxDays, int approvalDefaultDays, boolean allowPublicLinkForPublicFiles, boolean classificationDemoAvailable,
                    boolean localClassificationEnabled) {}
