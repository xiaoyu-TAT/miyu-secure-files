package com.miyu.backend.pojo.dto;

import com.miyu.backend.exception.FileWorkflowException;
import java.util.List;

/** 提交申请的权限列表和用途。申请用途和审批意见共用文本限制，驳回必须填写理由。 */
public record AccessInput(
        List<String> permissions, // 申请的动作，至少包含 VIEW（查看）或 DOWNLOAD（下载）之一，不能重复
        String reason             // 申请用途，提交时必填，不能全为空白，最长 500 个字符
) {
    /** 申请和驳回时 required 为 true。批准可省略意见，但只要提交了文字，就会检查空白和长度，违规返回 400。 */
    public static void validateReason(String reason, boolean required) {
        if ((required && reason == null) || (reason != null && (reason.isBlank() || reason.length() > 500))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
    }
}
