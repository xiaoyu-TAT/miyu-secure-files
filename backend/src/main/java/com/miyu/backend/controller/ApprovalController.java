package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.AclView;
import com.miyu.backend.pojo.vo.RequestView;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.service.ApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 审批、查看授权和撤权。显式空截止日期无效，省略日期才使用默认期限。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
public class ApprovalController {

    private final ApprovalService approvals;
    private final AccessRequestService requests;

    public ApprovalController(ApprovalService approvals, AccessRequestService requests) {
        this.approvals = approvals;
        this.requests = requests;
    }

    /**
     * 将 APPROVE 或 REJECT 转换为审批决定，只有批准可指定截止时间。
     * requestId 指申请单编号，独立于本次 HTTP 请求的追踪编号。处理成功后返回更新后的申请详情。
     */
    @PostMapping("/access-requests/{requestId}/decisions")
    RequestView decide(@PathVariable UUID requestId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (input == null || !input.isObject() || !input.path("decision").isString()) throw invalid();
        boolean approve = switch (input.path("decision").asString()) {
            case "APPROVE" -> true;
            case "REJECT" -> false;
            default -> throw invalid();
        };
        if (!approve && input.has("expiresAt")) throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
        Instant expiry = optionalInstant(input, "expiresAt");
        JsonNode reason = input.get("reason");
        if (reason != null && !reason.isString()) throw invalid();
        RequestContext call = LocalWebConfiguration.call(request);
        if (!approve && input.has("confirmDownloadUntil")) throw invalid();
        Instant confirmed = optionalInstant(input, "confirmDownloadUntil");
        // 驳回不建立授权。批准缺少确认值时拒绝旧表单，不推断审批人的意图。
        if (!approve && input.has("expectedGrantPermissions")) throw invalid();
        var expected = approve ? selectedActions(input.get("expectedGrantPermissions")) : java.util.Set.<String>of();
        approvals.decide(call, requestId, approve, expiry, reason == null ? null : reason.asString(), confirmed, expected);
        return requests.detail(call, requestId);
    }

    /** 先校验每个原始元素再转成集合，避免重复动作被静默合并。补批时允许只增加下载。 */
    private static java.util.Set<String> selectedActions(JsonNode actions) {
        if (actions == null || !actions.isArray() || actions.isEmpty()) throw invalid();
        var selected = new java.util.HashSet<String>();
        for (JsonNode action : actions) {
            if (!action.isString() || !List.of("VIEW", "DOWNLOAD").contains(action.asString())
                    || !selected.add(action.asString())) throw invalid();
        }
        return java.util.Set.copyOf(selected);
    }

    /** 区分字段省略与显式空值。授权默认期限由服务端计算。 */
    private static Instant optionalInstant(JsonNode input, String name) {
        if (!input.has(name)) return null;
        try {
            if (input.get(name).isString()) return Instant.parse(input.get(name).asString());
        } catch (DateTimeParseException ignored) {
            // 解析错误和空值均使用业务错误码，避免原始输入进入错误响应。
        }
        if ("expiresAt".equals(name)) throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
        throw invalid();
    }

    /** 手工授予仅面向个人。下载必须和查看一起选择，服务端会自动省去已有的动作。 */
    @PostMapping("/files/{fileId}/acl")
    ResponseEntity<AclView> grant(@PathVariable UUID fileId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (input == null || !input.isObject() || !"USER".equals(input.path("subjectType").asString(""))
                || !input.path("subjectId").isString() || !input.path("permissions").isArray()
                || (input.has("inheritable") && (!input.get("inheritable").isBoolean() || input.get("inheritable").asBoolean()))) {
            throw invalid();
        }
        var selected = selectedActions(input.get("permissions"));
        if (!selected.contains("VIEW")) throw invalid();
        UUID subject;
        try {
            subject = UUID.fromString(input.get("subjectId").asString());
            if (!subject.toString().equalsIgnoreCase(input.get("subjectId").asString())) throw invalid();
        } catch (IllegalArgumentException error) { throw invalid(); }
        return ResponseEntity.status(201).body(approvals.grant(LocalWebConfiguration.call(request), fileId,
                subject, selected.contains("DOWNLOAD"), optionalInstant(input, "expiresAt"),
                optionalInstant(input, "confirmDownloadUntil")));
    }

    /** 按文件编号查询直接授权列表。调用者须拥有该文件的授权管理权。 */
    @GetMapping("/files/{fileId}/acl")
    List<AclView> acl(@PathVariable UUID fileId, HttpServletRequest request) {
        return approvals.acl(LocalWebConfiguration.call(request), fileId);
    }

    /** 按文件编号和授权编号撤销一条直接授权。重复撤销同一条也返回 204。 */
    @DeleteMapping("/files/{fileId}/acl/{aclId}")
    ResponseEntity<Void> revoke(@PathVariable UUID fileId, @PathVariable UUID aclId, HttpServletRequest request) {
        approvals.revoke(LocalWebConfiguration.call(request), fileId, aclId);
        return ResponseEntity.noContent().build();
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
