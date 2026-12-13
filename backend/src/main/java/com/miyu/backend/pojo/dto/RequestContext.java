package com.miyu.backend.pojo.dto;

import java.util.UUID;

/** 会话认证完成后由服务端生成的调用信息。操作者、请求编号和来源地址均不从请求正文读取。 */
public record RequestContext(
        UUID actorId,    // 当前操作人账号 ID，取自服务端确认的身份
        UUID requestId,  // 这一次调用的追踪号，用于串联响应、请求记录和业务审计
        String sourceIp  // 请求来源地址，HTTP 入口从连接信息取得
) {}
