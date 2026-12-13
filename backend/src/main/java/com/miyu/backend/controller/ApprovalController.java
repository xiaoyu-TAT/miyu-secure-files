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
        Instant expiry = null;
        // 字段缺失时 get 返回 Java 的 null，沿用默认期限。显式提交 JSON null 会进入下方校验并返回 422。
        JsonNode expiryNode = input.get("expiresAt");
        if (expiryNode != null) {
            if (!approve || !expiryNode.isString()) throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
            try {
                expiry = Instant.parse(expiryNode.asString());
            } catch (DateTimeParseException exception) {
                throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
            }
        }
        JsonNode reason = input.get("reason");
        if (reason != null && !reason.isString()) throw invalid();
        RequestContext call = LocalWebConfiguration.call(request);
        approvals.decide(call, requestId, approve, expiry, reason == null ? null : reason.asString());
        return requests.detail(call, requestId);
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
