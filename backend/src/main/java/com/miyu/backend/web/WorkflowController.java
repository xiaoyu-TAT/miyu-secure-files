package com.miyu.backend.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;

import com.miyu.backend.files.FileWorkflow;
import com.miyu.backend.files.FileWorkflowException;
import com.miyu.backend.files.ClassificationSuggestion;
import com.miyu.backend.files.LocalClassificationDemo;
import com.miyu.backend.files.LocalTextClassification;
import com.miyu.backend.files.ShareWorkflow;
import com.miyu.backend.files.UploadPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

/** 首条真实业务闭环。浏览器不传入操作者和角色，所有操作从已认证的请求获取身份。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
class WorkflowController {

    private final FileWorkflow workflow;
    private final WorkflowQueries queries;
    private final LocalSessions sessions;
    private final UploadPolicy policy;
    private final boolean classificationDemoAvailable;
    private final LocalTextClassification localClassification;

    WorkflowController(FileWorkflow workflow, WorkflowQueries queries, LocalSessions sessions, UploadPolicy policy,
                       @Value("${miyu.https.demo:false}") boolean classificationDemoAvailable,
                       LocalTextClassification localClassification) {
        this.workflow = workflow;
        this.queries = queries;
        this.sessions = sessions;
        this.policy = policy;
        this.classificationDemoAvailable = classificationDemoAvailable;
        this.localClassification = localClassification;
    }

    record Capabilities(long maxUploadBytes, long quotaBytes, List<String> allowedExtensions,
                        List<String> attachmentOnlyExtensions,
                        int shareMaxDays, int approvalDefaultDays, boolean allowPublicLinkForPublicFiles, boolean classificationDemoAvailable,
                        boolean localClassificationEnabled) {}
    record AccessInput(List<String> permissions, String reason) {}

    @GetMapping("/file-capabilities")
    Capabilities capabilities() {
        return new Capabilities(policy.maxFileBytes(), policy.quotaBytes(), UploadPolicy.EXTENSIONS,
                UploadPolicy.ATTACHMENT_EXTENSIONS, ShareWorkflow.MAX_DAYS, FileWorkflow.APPROVAL_DEFAULT_DAYS, false, classificationDemoAvailable,
                classificationDemoAvailable && localClassification.enabled());
    }

    /** 演示接口仅接收固定场景或内置 TXT 编号，禁止额外字段和 multipart。 */
    @PostMapping(path = "/file-classification-suggestions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ClassificationSuggestion classify(@RequestBody JsonNode input, HttpServletRequest request) {
        if (!classificationDemoAvailable) throw new FileWorkflowException(404, "NOT_FOUND");
        if (input == null || !input.isObject() || input.size() != 1) throw invalid();
        if (input.path("fixtureId").isTextual()) {
            requireLocalClassification();
            LocalTextClassification.Fixture fixture;
            try { fixture = LocalTextClassification.Fixture.valueOf(input.path("fixtureId").asString()); }
            catch (IllegalArgumentException error) { throw invalid(); }
            return workflow.suggestFromLocalModel(call(request), fixture);
        }
        if (!input.path("sample").isTextual()) throw invalid();
        LocalClassificationDemo.Sample sample;
        try { sample = LocalClassificationDemo.Sample.valueOf(input.path("sample").asString()); }
        catch (IllegalArgumentException error) { throw invalid(); }
        return workflow.suggestClassification(call(request), sample);
    }

    @GetMapping("/file-classification-fixtures/{fixtureId}")
    LocalTextClassification.SampleFile classificationFixture(@PathVariable LocalTextClassification.Fixture fixtureId,
                                                            HttpServletRequest request) {
        requireLocalClassification();
        return workflow.classificationFixture(call(request), fixtureId);
    }

    private void requireLocalClassification() {
        if (!classificationDemoAvailable || !localClassification.enabled()) throw new FileWorkflowException(404, "NOT_FOUND");
    }

    @GetMapping("/directory/users")
    List<WorkflowQueries.User> people(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "SHARE_RECIPIENT") String purpose, HttpServletRequest request) {
        boolean applicants = switch (purpose) {
            case "REQUEST_APPLICANT" -> true;
            case "SHARE_RECIPIENT" -> false;
            default -> throw invalid();
        };
        if (applicants) requirePermission(request, "MANAGE_FILES", "UPLOAD_FILES");
        else requirePermission(request, "MANAGE_FILES");
        return queries.people(call(request).actorId(), search(q), applicants);
    }

    @PostMapping(path = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<WorkflowQueries.FileView> upload(@RequestParam MultipartFile file, @RequestParam String securityLevel,
            @RequestParam(required = false) UUID parentId, @RequestParam(required = false) UUID requestApplicantId,
            @RequestParam(required = false) UUID classificationRequestId,
            HttpServletRequest request) throws IOException {
        if (parentId != null) throw new FileWorkflowException(404, "NOT_FOUND");
        FileWorkflow.Call call = call(request);
        var saved = workflow.upload(call, file.getOriginalFilename(), file.getBytes(), securityLevel,
                requestApplicantId, classificationRequestId);
        return ResponseEntity.status(201).body(queries.file(call.actorId(), saved.id()));
    }

    @GetMapping("/files")
    WorkflowQueries.Page<WorkflowQueries.FileView> files(@RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "ALL") String scope, @RequestParam(required = false) UUID parentId,
            @RequestParam(required = false) UUID departmentId, @RequestParam(required = false) String kind,
            @RequestParam(required = false) String mediaType, @RequestParam(required = false) String securityLevel,
            @RequestParam(defaultValue = "UPDATED_DESC") String sort, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        requirePermission(request, "MANAGE_FILES");
        return queries.files(call(request).actorId(), search(q), scope, parentId, departmentId, kind, mediaType, securityLevel, sort, page, size);
    }

    @GetMapping("/files/{fileId}")
    WorkflowQueries.FileView file(@PathVariable UUID fileId, HttpServletRequest request) {
        FileWorkflow.Call call = call(request);
        workflow.view(call, fileId);
        return queries.file(call.actorId(), fileId);
    }

    @GetMapping("/files/{fileId}/preview")
    ResponseEntity<byte[]> preview(@PathVariable UUID fileId, @RequestParam(defaultValue = "1") int page,
                                   HttpServletRequest request) {
        if (page < 1) throw invalid();
        return content(workflow.readContent(call(request), fileId, false, page), false);
    }

    @GetMapping("/files/{fileId}/download")
    ResponseEntity<byte[]> download(@PathVariable UUID fileId, HttpServletRequest request) {
        return content(workflow.readContent(call(request), fileId, true), true);
    }

    @PostMapping("/files/{fileId}/access-requests")
    ResponseEntity<WorkflowQueries.RequestView> submit(@PathVariable UUID fileId, @RequestBody AccessInput input,
                                                       HttpServletRequest request) {
        List<String> actions = input.permissions();
        if (actions == null || actions.isEmpty() || actions.stream().anyMatch(action -> !"VIEW".equals(action) && !"DOWNLOAD".equals(action))
                || actions.size() != new HashSet<>(actions).size()) throw invalid();
        FileWorkflow.Call call = call(request);
        UUID submitted = workflow.request(call, fileId, actions.contains("VIEW"), actions.contains("DOWNLOAD"), input.reason());
        return ResponseEntity.status(201).body(queries.request(call.actorId(), submitted, false));
    }

    @GetMapping("/access-requests")
    WorkflowQueries.Page<WorkflowQueries.RequestView> requests(@RequestParam(defaultValue = "MINE") String scope,
            @RequestParam(required = false) String status, @RequestParam(required = false) UUID fileId, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        if (!List.of("MINE", "REVIEW").contains(scope) || (status != null && !List.of("PENDING", "APPROVED", "REJECTED").contains(status))) {
            throw invalid();
        }
        boolean review = "REVIEW".equals(scope);
        requirePermission(request, review ? "APPROVE_ACCESS" : "MANAGE_FILES");
        // 文件入口用于跟进本人申请；先检查队列权限，以免参数错误掩盖越权拒绝。
        if (review && fileId != null) throw invalid();
        return queries.requests(call(request).actorId(), review, status, fileId, page, size);
    }

    @GetMapping("/access-requests/{requestId}")
    WorkflowQueries.RequestView accessRequest(@PathVariable UUID requestId, HttpServletRequest request) {
        var permissions = sessions.profile(LocalWebConfiguration.identity(request)).permissions();
        boolean review = permissions.contains("APPROVE_ACCESS");
        if (!review && !permissions.contains("MANAGE_FILES")) throw new FileWorkflowException(403, "FORBIDDEN");
        return queries.request(call(request).actorId(), requestId, review);
    }

    @PostMapping("/access-requests/{requestId}/decisions")
    WorkflowQueries.RequestView decide(@PathVariable UUID requestId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (input == null || !input.isObject() || !input.path("decision").isTextual()) throw invalid();
        boolean approve = switch (input.path("decision").asString()) {
            case "APPROVE" -> true;
            case "REJECT" -> false;
            default -> throw invalid();
        };
        Instant expiry = null;
        JsonNode expiryNode = input.get("expiresAt");
        if (expiryNode != null) {
            if (!approve || !expiryNode.isTextual()) throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
            try {
                expiry = Instant.parse(expiryNode.asString());
            } catch (DateTimeParseException exception) {
                throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
            }
        }
        JsonNode reason = input.get("reason");
        if (reason != null && !reason.isTextual()) throw invalid();
        FileWorkflow.Call call = call(request);
        workflow.decide(call, requestId, approve, expiry, reason == null ? null : reason.asString());
        return queries.request(call.actorId(), requestId, true);
    }

    @GetMapping("/files/{fileId}/acl")
    List<WorkflowQueries.AclView> acl(@PathVariable UUID fileId, HttpServletRequest request) {
        workflow.requireAclManagement(call(request), fileId);
        return queries.acl(fileId);
    }

    @DeleteMapping("/files/{fileId}/acl/{aclId}")
    ResponseEntity<Void> revoke(@PathVariable UUID fileId, @PathVariable UUID aclId, HttpServletRequest request) {
        workflow.revoke(call(request), fileId, aclId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/audit-events")
    WorkflowQueries.Page<WorkflowQueries.AuditView> audit(@RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) String category, @RequestParam(required = false) String action,
            @RequestParam(required = false) String outcome, @RequestParam(required = false) String risk,
            @RequestParam(required = false) String actor, @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        requirePermission(request, "VIEW_AUDIT");
        return queries.audit(search(q), category, action, outcome, risk, actor == null ? null : search(actor), from, to, page, size);
    }

    /** 汇总与明细共用审计功能权限；日期固定为上海工作日历，服务端一次读取整段数据。 */
    @GetMapping("/audit-summary")
    WorkflowQueries.AuditSummary auditSummary(HttpServletRequest request) {
        requirePermission(request, "VIEW_AUDIT");
        return queries.auditSummary(LocalDate.now(WorkflowQueries.AUDIT_ZONE));
    }

    private void requirePermission(HttpServletRequest request, String... required) {
        if (!sessions.profile(LocalWebConfiguration.identity(request)).permissions().containsAll(List.of(required))) {
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
    }

    static ResponseEntity<byte[]> content(FileWorkflow.FilePayload payload, boolean download) {
        var disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(payload.name(), StandardCharsets.UTF_8).build();
        var response = ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .contentType(download ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(payload.mediaType()));
        if (payload.previewPage() != null) {
            response.header("X-Preview-Page", payload.previewPage().toString())
                    .header("X-Preview-Pages", payload.previewPages().toString());
        }
        return response.body(payload.body());
    }

    private static FileWorkflow.Call call(HttpServletRequest request) { return LocalWebConfiguration.call(request); }

    private static String search(String value) {
        if (value.length() > 180) throw invalid();
        return value.strip();
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
