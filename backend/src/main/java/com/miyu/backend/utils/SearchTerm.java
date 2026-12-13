package com.miyu.backend.utils;

import com.miyu.backend.exception.FileWorkflowException;

/** 文件、人员和审计共用的检索输入限制。保留字面字符，仓库负责参数绑定。 */
public final class SearchTerm {
    private SearchTerm() {}

    /** 先按原始长度限制输入，超过 180 个字符返回 400，再去掉首尾空白，保留内部标点供字面检索。 */
    public static String normalize(String value) {
        if (value.length() > 180) throw new FileWorkflowException(400, "INVALID_INPUT");
        return value.strip();
    }
}
