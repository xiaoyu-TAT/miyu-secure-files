package com.miyu.backend.enums;

import com.miyu.backend.exception.FileWorkflowException;

/** 申请队列的两个合法范围。范围来自请求参数，是否可用仍取决于服务端角色。 */
public enum AccessScope {
    MINE,  // 仅查看本人提交的申请
    REVIEW; // 查看审批队列，服务层会另行核对审批权限

    /** 将列表请求中的范围转换成枚举。未知值返回 400，避免误用审批范围扩大可见数据。 */
    public static AccessScope parse(String scope) {
        return switch (scope) {
            case "MINE" -> MINE;
            case "REVIEW" -> REVIEW;
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
    }
}
