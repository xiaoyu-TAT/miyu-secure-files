package com.miyu.backend.exception;

import java.util.Map;

/** 服务层和请求校验共用的业务异常。需要追溯的操作由调用方写审计，再由 LocalResponses 转换为接口响应。 */
public class FileWorkflowException extends RuntimeException {

    private final int status;                  // 对应的 HTTP 响应状态，例如 409 表示状态冲突
    private final String code;                 // 供页面识别的业务码，比 HTTP 状态更具体
    private final Map<String, Object> details; // 可公开的结构化补充信息，例如已存在的申请编号

    /** 无需额外业务信息时返回空详情，前端仍能按统一结构读取。 */
    public FileWorkflowException(int status, String code) {
        this(status, code, Map.of());
    }

    /** 复制供响应使用的结构化详情，避免抛出后调用方继续修改。这里只接收可向当前用户展示的字段。 */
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
