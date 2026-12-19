package com.miyu.backend.pojo.entity;

import java.util.UUID;

/** 审批时在获取文件锁前后两次核对的申请记录，避免并发重复批复。 */
public record RequestRow(
        UUID file,        // 申请访问的文件 ID
        UUID applicant,   // 提交申请的账号 ID，审批时据此检查是否本人自批
        boolean view,     // 申请单是否包含查看动作
        boolean download, // 申请单是否包含下载动作
        String status     // 审批进度，PENDING 待审、APPROVED 已批准、REJECTED 已驳回、WITHDRAWN 已撤回、CLOSED 已关闭
) {}
