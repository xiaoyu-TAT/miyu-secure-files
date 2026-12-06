package com.miyu.backend.web;

import java.util.Map;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;

import com.miyu.backend.files.FileWorkflowException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** 错误体统一返回稳定代码和服务端请求号，不把 SQL、文件正文或凭证带进错误响应。 */
@RestControllerAdvice
@Profile("mysql & https")
class LocalResponses {

    private static final Logger LOG = LoggerFactory.getLogger(LocalResponses.class);
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("INVALID_INPUT", "请核对输入"), Map.entry("UNAUTHENTICATED", "请重新登录"),
            Map.entry("INVALID_CREDENTIALS", "邮箱或密码有误"), Map.entry("ACCOUNT_LOCKED", "账号已锁定"),
            Map.entry("PASSWORD_CHANGE_REQUIRED", "请先修改密码"), Map.entry("FORBIDDEN", "当前账号无权执行此操作"),
            Map.entry("NOT_FOUND", "资源不可用"), Map.entry("ACCESS_REQUESTABLE", "当前没有查看权限，可提交申请"),
            Map.entry("DOWNLOAD_NOT_GRANTED", "当前只有查看权限"), Map.entry("ACL_REVOKED", "授权已撤销"),
            Map.entry("ACL_EXPIRED", "授权已到期"), Map.entry("FILE_TOO_LARGE", "文件超过单件大小限制"),
            Map.entry("QUOTA_EXCEEDED", "文件超过账号剩余存储配额"), Map.entry("FILE_TYPE_BLOCKED", "文件内容与允许类型不符"),
            Map.entry("REQUEST_PENDING", "相同权限已有待审申请"), Map.entry("ALREADY_AUTHORIZED", "已有该权限"),
            Map.entry("REQUEST_DECIDED", "此申请已处理"), Map.entry("STATE_CONFLICT", "申请条件已变化"),
            Map.entry("NAME_CONFLICT", "目录中已有同名文件"), Map.entry("PREVIEW_UNSUPPORTED", "该类型暂不提供预览"),
            Map.entry("SELF_APPROVAL_FORBIDDEN", "不能审批自己的申请"), Map.entry("RATE_LIMITED", "请求过于频繁"),
            Map.entry("ACL_EXPIRY_INVALID", "截止时间须晚于当前并在 30 天内"),
            Map.entry("POLICY_BLOCKED", "当前条件不符合文件策略"),
            Map.entry("CLASSIFICATION_REFERENCE_INVALID", "此建议已不可关联，可手动确认密级后上传"),
            Map.entry("SHARE_EXPIRY_INVALID", "分享截止时间须晚于当前并在 7 天内"),
            Map.entry("SHARE_AUDIENCE_DENIED", "当前账号未受邀"),
            Map.entry("SHARE_PASSWORD_INVALID", "分享口令有误"),
            Map.entry("SHARE_INVITATION_REVOKED", "此账号的分享邀请已撤销"),
            Map.entry("INVALID_SHARE_TICKET", "访问凭证已失效，请重新领取"),
            Map.entry("SHARE_UNAVAILABLE", "分享当前不可用"),
            Map.entry("KNOWLEDGE_UNAVAILABLE", "暂时无法确认知识库依据，请稍后重试"),
            Map.entry("HUTB_CORPUS_INVALID", "校园语料目录、清单或条目格式有误，原版本已保留"),
            Map.entry("HUTB_VERSION_CHANGED", "资料已换版，请刷新后确认当前版本"));

    record ErrorBody(String code, String message, UUID requestId, Map<String, Object> details) {}

    @ExceptionHandler(FileWorkflowException.class)
    ResponseEntity<ErrorBody> business(FileWorkflowException error, HttpServletRequest request) {
        return error(error.status(), error.code(), error.details(), request);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ErrorBody> size(HttpServletRequest request) { return error(413, "FILE_TOO_LARGE", Map.of(), request); }

    @ExceptionHandler({HttpMessageNotReadableException.class, ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class, MultipartException.class})
    ResponseEntity<ErrorBody> invalid(HttpServletRequest request) { return error(400, "INVALID_INPUT", Map.of(), request); }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorBody> missing(HttpServletRequest request) { return error(404, "NOT_FOUND", Map.of(), request); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception exception, HttpServletRequest request) {
        if (exception instanceof ErrorResponse frameworkError && frameworkError.getStatusCode().is4xxClientError()) {
            return error(frameworkError.getStatusCode().value(), "INVALID_INPUT", Map.of(), request);
        }
        LOG.error("密屿请求处理失败，追踪号 {}，异常类型 {}", LocalWebConfiguration.trace(request), exception.getClass().getSimpleName());
        return error(500, "INTERNAL_ERROR", Map.of(), request);
    }

    private ResponseEntity<ErrorBody> error(int status, String code, Map<String, Object> details, HttpServletRequest request) {
        UUID trace = LocalWebConfiguration.trace(request);
        var response = ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Request-Id", trace.toString());
        if (status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        if (status == 429) response.header(HttpHeaders.RETRY_AFTER, "60");
        String message = MESSAGES.getOrDefault(code, "操作暂时无法完成");
        if ("SHARE_UNAVAILABLE".equals(code)) {
            message = switch (String.valueOf(details.get("status"))) {
                case "EXPIRED" -> "分享已到期";
                case "REVOKED" -> "CREATOR_PERMISSION_LOST".equals(details.get("reasonCode"))
                        ? "创建者已失去分享所需权限" : "分享已撤销";
                case "EXHAUSTED" -> "分享领取次数已用尽";
                default -> message;
            };
        }
        return response.body(new ErrorBody(code, message, trace, details));
    }
}
