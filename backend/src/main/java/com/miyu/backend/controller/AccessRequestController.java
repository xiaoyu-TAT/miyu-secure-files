package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.enums.AccessScope;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.AccessInput;
import com.miyu.backend.pojo.dto.ReviewFilter;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestView;
import com.miyu.backend.service.AccessRequestService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 从请求中解析申请动作及筛选范围。申请资格和队列可见范围由服务校验。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
public class AccessRequestController {

    private final AccessRequestService requests;

    public AccessRequestController(AccessRequestService requests) {
        this.requests = requests;
    }

    /**
     * 为路径中的文件提交权限申请，成功后按申请人身份回读并返回 201。
     * 动作列表只允许 VIEW 和 DOWNLOAD，空列表、重复动作或其他动作均返回 400。
     */
    @PostMapping("/files/{fileId}/access-requests")
    ResponseEntity<RequestView> submit(@PathVariable UUID fileId, @RequestBody JsonNode body,
                                       HttpServletRequest request) {
        AccessInput input = AccessInput.parse(body);
        List<String> actions = input.permissions();
        if (actions == null || actions.isEmpty() || actions.stream().anyMatch(action -> !"VIEW".equals(action) && !"DOWNLOAD".equals(action))
                || actions.size() != new HashSet<>(actions).size()) throw invalid();
        RequestContext call = LocalWebConfiguration.call(request);
        // 一张申请可同时包含查看和下载，拆成两个标志供服务逐项检查已有授权和待审冲突。
        UUID submitted = requests.request(call, fileId, actions.contains("VIEW"), actions.contains("DOWNLOAD"),
                input.reason(), input.noticeVersionId());
        return ResponseEntity.status(201).body(requests.submitted(call, submitted));
    }

    /** 默认查本人，仅本人可按文件编号查申请。审批筛选由服务层在核验功能权限后按状态检查。 */
    @GetMapping("/access-requests")
    Page<RequestView> requests(@RequestParam(defaultValue = "MINE") String scope,
            @RequestParam(required = false) String status, @RequestParam(required = false) UUID fileId,
            @RequestParam(defaultValue = "") String q, @RequestParam(required = false) String action,
            @RequestParam(required = false) Integer waitingHours, @RequestParam(required = false) Integer expiresWithinDays,
            @RequestParam(defaultValue = "NEWEST") String sort, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        return requests.requests(LocalWebConfiguration.call(request), AccessScope.parse(scope), status, fileId,
                new ReviewFilter(q, action, waitingHours, expiresWithinDays, sort), page, size);
    }

    /** 撤回不会删除原始申请，也不触碰独立的直接授权。 */
    @PostMapping("/access-requests/{requestId}/withdrawal")
    RequestView withdraw(@PathVariable UUID requestId, HttpServletRequest request) {
        return requests.withdraw(LocalWebConfiguration.call(request), requestId);
    }

    /** 按申请单编号查详情。服务端同时核对申请人和审批权限，防止凭编号查看他人的申请。 */
    @GetMapping("/access-requests/{requestId}")
    RequestView accessRequest(@PathVariable UUID requestId, HttpServletRequest request) {
        return requests.detail(LocalWebConfiguration.call(request), requestId);
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
