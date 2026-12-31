package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.Dashboard;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestNotice;
import com.miyu.backend.pojo.vo.InvitationNotice;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.FolderSegment;
import com.miyu.backend.service.WorkspaceService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/** 管理本人目录和个人收藏。区分未传 parentId 与显式传 null，后者表示移回根目录。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class WorkspaceController {
    private final WorkspaceService service;
    public WorkspaceController(WorkspaceService service) { this.service = service; }

    /** 授权提醒不接收目标账号。客户端打开面板时单独请求明细。 */
    @GetMapping("/dashboard")
    Dashboard dashboard(@RequestParam(defaultValue = "SUMMARY") String view, HttpServletRequest request) {
        return service.dashboard(LocalWebConfiguration.call(request), view);
    }

    @GetMapping("/workspace/invitations")
    Page<InvitationNotice> invitations(@RequestParam(defaultValue="1") int page,
                                        @RequestParam(defaultValue="5") int size, HttpServletRequest request) {
        return service.invitations(LocalWebConfiguration.call(request),page,size);
    }

    /** 仅本人可见的交接。调用方不提供申请人编号，不能通过改参数切换用户。 */
    @GetMapping("/workspace/request-notices")
    Page<RequestNotice> requestNotices(@RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "5") int size, HttpServletRequest request) {
        return service.requestNotices(LocalWebConfiguration.call(request), page, size);
    }

    /** 仅以会话中的身份做分组计数，禁止从查询参数指定统计对象。 */
    @GetMapping("/workspace/summary")
    WorkspaceService.Summary summary(@RequestParam String scope, HttpServletRequest request) {
        return service.summary(LocalWebConfiguration.call(request), scope);
    }

    public record FolderInput(String name, String securityLevel, UUID parentId) {}

    @PostMapping("/folders")
    ResponseEntity<FileView> create(@RequestBody FolderInput input, HttpServletRequest request) {
        return ResponseEntity.status(201).body(service.create(LocalWebConfiguration.call(request),
                input.parentId(), input.name(), input.securityLevel()));
    }

    @GetMapping("/folders/{folderId}/path")
    List<FolderSegment> path(@PathVariable UUID folderId, HttpServletRequest request) {
        return service.path(LocalWebConfiguration.call(request), folderId);
    }

    @PatchMapping("/files/{fileId}")
    FileView change(@PathVariable UUID fileId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (!input.isObject() || !Set.of("name","parentId","expectedUpdatedAt").containsAll(input.propertyNames())
                || (!input.has("name") && !input.has("parentId"))) throw invalid();
        return service.change(LocalWebConfiguration.call(request), fileId, string(input, "name"), input.has("parentId"),
                parent(input), instant(input, "expectedUpdatedAt"));
    }

    @PutMapping("/files/{fileId}/favorite")
    ResponseEntity<Void> favorite(@PathVariable UUID fileId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (!input.path("favorite").isBoolean()) throw invalid();
        service.favorite(LocalWebConfiguration.call(request), fileId, input.get("favorite").asBoolean());
        return ResponseEntity.noContent().build();
    }

    static String string(JsonNode input, String key) {
        if (!input.has(key)) return null;
        if (!input.get(key).isString()) throw invalid();
        return input.get(key).asString();
    }

    static UUID parent(JsonNode input) {
        if (!input.has("parentId") || input.get("parentId").isNull()) return null;
        String value = string(input,"parentId");
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw invalid();
            return id;
        } catch (IllegalArgumentException error) { throw invalid(); }
    }

    static Instant instant(JsonNode input, String key) {
        String value = string(input, key);
        try { return value == null ? null : Instant.parse(value); }
        catch (DateTimeParseException error) { throw invalid(); }
    }
    static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
