package com.miyu.backend.exception;

import com.miyu.backend.config.LocalWebConfiguration;

import java.util.Map;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;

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
            Map.entry("INVALID_CAPTCHA", "验证码有误或已失效，请填写新图片中的字符"),
            Map.entry("INVALID_CREDENTIALS", "账号或密码有误"), Map.entry("ACCOUNT_LOCKED", "账号已锁定"),
            Map.entry("PASSWORD_CHANGE_REQUIRED", "请先修改密码"), Map.entry("FORBIDDEN", "当前账号无权执行此操作"),
            Map.entry("NOT_FOUND", "资源不可用"), Map.entry("ACCESS_REQUESTABLE", "当前没有查看权限，可提交申请"),
            Map.entry("DOWNLOAD_NOT_GRANTED", "当前只有查看权限。需要下载原件时，请联系文件所有者。"),
            Map.entry("ACL_REVOKED", "这项授权已撤销。"), Map.entry("ACL_EXPIRED", "这项授权已到期。"),
            Map.entry("FILE_THREAT_DETECTED", "文件未通过安全检测，已阻止保存。请联系平台管理员。"),
            Map.entry("FILE_SCAN_UNAVAILABLE", "文件安全检测暂不可用，未保存。请稍后重试。"),
            Map.entry("FILE_TOO_LARGE", "文件超过单件大小限制"),
            Map.entry("EXPORT_LIMIT_EXCEEDED", "匹配记录超过 10,000 条，请缩小筛选范围后导出"),
            Map.entry("QUOTA_EXCEEDED", "文件超过账号剩余存储配额"), Map.entry("FILE_TYPE_BLOCKED", "文件内容与允许类型不符"),
            Map.entry("REQUEST_PENDING", "相同权限已有待审申请"), Map.entry("ALREADY_AUTHORIZED", "已有该权限"),
            Map.entry("GRANT_SCOPE_CHANGED", "待新增的权限已变化，请核对最新动作后重新批准"),
            Map.entry("FILE_STORAGE_UNAVAILABLE", "暂时无法保存原件。请稍后重试，仍无法保存时请联系管理员。"),
            Map.entry("LEVEL_CONFIRMATION_REQUIRED", "新内容需要提高密级。请核对新密级和对同事的影响，再确认保存。"),
            Map.entry("CLASSIFICATION_REVIEW_REQUIRED", "请按建议密级或更高等级保存。需要调低时，可在文件详情中提交申请。"),
            Map.entry("SEARCH_SCOPE_CHANGED", "检索期间可读范围发生变化，请重新查找。"),
            Map.entry("SOURCE_CHANGED", "来源已经变化，请重新查找后再打开。"),
            Map.entry("AI_POLICY_CHANGED", "文件版本或处理条件已变化，请刷新后重新核对。"),
            Map.entry("DESTRUCTION_CHANGED", "归档或办理进度已变化，请刷新并重新核对版本范围。"),
            Map.entry("DESTRUCTION_APPROVED", "已批准销毁，不能再取回文件。"),
            Map.entry("SHARE_REVIEW_REQUIRED", "机密文件需要负责人批准。请填写用途后提交审批。"),
            Map.entry("FILE_REVIEW_EXISTS", "这次申请已提交，请在我的分享中查看处理进度。"),
            Map.entry("FILE_ARCHIVED", "这份文件已到保留期限，无法继续使用。"),
            Map.entry("RETENTION_CHANGED", "保留时间已变化，请刷新后重新设置。"),
            Map.entry("SHARE_ALREADY_CREATED", "这次分享已创建。链接只显示一次，请核对分享记录"),
            Map.entry("VERSION_CHANGED", "当前版本已更新，请核对最新版本后再继续"),
            Map.entry("FOLDER_NOT_EMPTY", "文件夹中还有内容，请先移动或回收其中的条目"),
            Map.entry("DESTINATION_UNAVAILABLE", "原目录已不可用，请选择其他位置"),
            Map.entry("FOLDER_CYCLE", "文件夹不能移入自己或下级目录"),
            Map.entry("EXTENSION_CHANGED", "请保留原文件的扩展名"),
            Map.entry("DELEGATION_LIMIT", "拟授予的动作或期限超出了你的授权范围"),
            Map.entry("DOWNLOAD_CONFIRMATION_REQUIRED", "查看权恢复后原下载授权将再次可用。请核对最新期限并确认。"),
            Map.entry("REQUEST_DECIDED", "此申请已处理"), Map.entry("STATE_CONFLICT", "申请条件已变化"),
            Map.entry("NAME_CONFLICT", "目录中已有同名文件"),
            Map.entry("PREVIEW_UNAVAILABLE", "暂时无法生成预览，请稍后重试。"),
            Map.entry("PREVIEW_UNSUPPORTED", "这份文件不支持在线预览。有下载权限时，可下载原件打开。"),
            Map.entry("FILE_CONTENT_MISSING", "工作台找不到这份文件的原件。请联系平台管理员恢复原件。"),
            Map.entry("FILE_CONTENT_UNREADABLE", "工作台读取文件原件失败。请联系平台管理员检查文件存储。"),
            Map.entry("FILE_INTEGRITY_FAILED", "文件原件未通过完整性校验。请联系平台管理员核对原件。"),
            Map.entry("INTERNAL_ERROR", "服务器处理请求时出错。请联系平台管理员排查。"),
            Map.entry("SELF_APPROVAL_FORBIDDEN", "不能审批自己的申请"), Map.entry("RATE_LIMITED", "请求过于频繁"),
            Map.entry("ACL_EXPIRY_INVALID", "截止时间须晚于当前并在 30 天内"),
            Map.entry("ROLE_IMPACT_CHANGED", "受影响的成员或分享已变化，请重新预览后再保存"),
            Map.entry("ROLE_POLICY_CHANGED", "角色配置已更新，请重新载入后再保存"),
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

    /** 所有业务接口共用的错误响应，避免暴露底层异常和存储细节。 */
    record ErrorBody(
            String code,                 // 稳定的业务错误码，前端据此选择处理分支
            String message,              // 适合向用户展示的错误说明
            UUID requestId,              // 本次请求追踪号，与响应头 X-Request-Id 一致
            Map<String, Object> details  // 允许返回的补充信息，例如可申请的动作列表
    ) {}

    /** 保留业务层选择的状态和错误码，服务端故障只记录可供排查的追踪号与代码。 */
    @ExceptionHandler(FileWorkflowException.class)
    ResponseEntity<ErrorBody> business(FileWorkflowException error, HttpServletRequest request) {
        // 用户可凭响应中的请求号报障。预期的服务故障只记录稳定代码，不输出文件路径、正文或异常消息。
        if (error.status() >= 500) {
            LOG.warn("密屿服务故障，追踪号 {}，错误码 {}", LocalWebConfiguration.trace(request), error.code());
        }
        return error(error.status(), error.code(), error.details(), request);
    }

    /** 容器在控制器执行前拒绝大文件时，也按上传接口的约定返回 413。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ErrorBody> size(HttpServletRequest request) { return error(413, "FILE_TOO_LARGE", Map.of(), request); }

    /** 请求体、绑定参数或表单无法解析时统一返回 400，不回显原始请求。 */
    @ExceptionHandler({HttpMessageNotReadableException.class, ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class, MultipartException.class})
    ResponseEntity<ErrorBody> invalid(HttpServletRequest request) { return error(400, "INVALID_INPUT", Map.of(), request); }

    /** 找不到请求的资源时使用统一的 404 错误体。 */
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorBody> missing(HttpServletRequest request) { return error(404, "NOT_FOUND", Map.of(), request); }

    /** 保留框架已判定的客户端错误状态，未识别的内部故障返回 500，避免泄露异常消息。 */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception exception, HttpServletRequest request) {
        if (exception instanceof ErrorResponse frameworkError && frameworkError.getStatusCode().is4xxClientError()) {
            return error(frameworkError.getStatusCode().value(), "INVALID_INPUT", Map.of(), request);
        }
        LOG.error("密屿请求处理失败，追踪号 {}，异常类型 {}", LocalWebConfiguration.trace(request), exception.getClass().getSimpleName());
        return error(500, "INTERNAL_ERROR", Map.of(), request);
    }

    /** 根据状态设置缓存、认证或重试响应头，结合可公开的业务详情生成用户可执行的提示。 */
    private ResponseEntity<ErrorBody> error(int status, String code, Map<String, Object> details, HttpServletRequest request) {
        UUID trace = LocalWebConfiguration.trace(request);
        var response = ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Request-Id", trace.toString());
        if (status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        if (status == 429) response.header(HttpHeaders.RETRY_AFTER, "60");
        String message = MESSAGES.getOrDefault(code, "工作台未能处理这次请求。请联系平台管理员排查。");
        // 分享和直接授权的错误可能同名。仅当文件工作流返回可申请动作时才引导申请。
        boolean requestable = details.containsKey("requestablePermissions");
        if ("DOWNLOAD_NOT_GRANTED".equals(code) && requestable) {
            message = "当前只有查看权限。可在文件详情申请下载权限。";
        }
        if ("ACL_EXPIRED".equals(code) || "ACL_REVOKED".equals(code)) {
            message += requestable ? "仍需访问时，可重新申请。" : "仍需访问时，请联系文件所有者。";
        }
        if (details.get("requestOptions") instanceof java.util.List<?> options && options.isEmpty()) {
            message = "相关权限已在审批中，可查看申请进度。";
        }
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
