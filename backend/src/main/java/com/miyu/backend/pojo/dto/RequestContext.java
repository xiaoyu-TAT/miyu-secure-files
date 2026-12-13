package com.miyu.backend.pojo.dto;

import java.util.UUID;

/** 会话认证完成后由服务端生成的调用信息。操作者、请求编号和来源地址均不从请求正文读取。 */
public record RequestContext(UUID actorId, UUID requestId, String sourceIp) {}
