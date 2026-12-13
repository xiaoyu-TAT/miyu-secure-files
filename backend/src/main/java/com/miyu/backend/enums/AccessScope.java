package com.miyu.backend.enums;

import com.miyu.backend.exception.FileWorkflowException;

/** 申请队列的两个合法范围。范围来自请求参数，是否可用仍取决于服务端角色。 */
public enum AccessScope {
    MINE, REVIEW;

    public static AccessScope parse(String scope) {
        return switch (scope) {
            case "MINE" -> MINE;
            case "REVIEW" -> REVIEW;
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
    }
}
