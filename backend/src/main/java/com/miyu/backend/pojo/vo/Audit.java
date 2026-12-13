package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 按单个文件追溯的审计摘要，只返回请求与授权的关联字段。 */
public record Audit(
        UUID requestId,       // 一次接口调用的追踪号，可关联请求记录
        String action,        // 对文件执行的动作，例如下载或撤权
        String outcome,       // 处理结果，SUCCESS 成功、DENIED 拒绝、FAILURE 失败
        String reasonCode,    // 判定原因代码，例如 ACL_EXPIRED 表示授权已过期
        UUID accessRequestId, // 与该事件关联的访问申请单 ID，没有关联申请时为空
        UUID grantId          // 与该事件关联的直接授权 ID，对应审计表的 acl_id
) {}
