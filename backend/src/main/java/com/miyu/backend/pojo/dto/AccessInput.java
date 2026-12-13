package com.miyu.backend.pojo.dto;

import com.miyu.backend.exception.FileWorkflowException;
import java.util.List;

/** 提交申请的权限列表和用途。申请用途和审批意见共用文本限制，驳回必须填写理由。 */
public record AccessInput(List<String> permissions, String reason) {
    public static void validateReason(String reason, boolean required) {
        if ((required && reason == null) || (reason != null && (reason.isBlank() || reason.length() > 500))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
    }
}
