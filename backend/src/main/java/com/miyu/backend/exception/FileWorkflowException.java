package com.miyu.backend.exception;

import java.util.Map;

/** 已知业务拒绝。错误码与契约对应，持久化审计后由上层转换为响应。 */
public class FileWorkflowException extends RuntimeException {

    private final int status;
    private final String code;
    private final Map<String, Object> details;

    public FileWorkflowException(int status, String code) {
        this(status, code, Map.of());
    }

    public FileWorkflowException(int status, String code, Map<String, Object> details) {
        super(code);
        this.status = status;
        this.code = code;
        this.details = Map.copyOf(details);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() { return details; }
}
