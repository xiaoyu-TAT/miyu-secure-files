package com.miyu.backend.controller;

import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Capabilities;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.ShareService;
import com.miyu.backend.storage.UploadPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 文件能力、人员选择、上传、查询与正文交付。所有请求都从已认证会话取得操作者。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
public class FileController {

    private final FileService files;
    private final UploadPolicy policy;
    private final boolean classificationDemoAvailable;
    private final LocalTextClassification localClassification;

    public FileController(FileService files, UploadPolicy policy, @Value("${miyu.https.demo:false}") boolean classificationDemoAvailable,
            LocalTextClassification localClassification) {
        this.files = files;
        this.policy = policy;
        this.classificationDemoAvailable = classificationDemoAvailable;
        this.localClassification = localClassification;
    }

    /** 将服务端大小限制、文件类型、授权期限和分级开关提供给表单。提交时服务仍会重新检查。 */
    @GetMapping("/file-capabilities")
    Capabilities capabilities(HttpServletRequest request) {
        long used = files.usedBytes(LocalWebConfiguration.call(request));
        return new Capabilities(policy.maxFileBytes(), policy.quotaBytes(), used, Math.max(0, policy.quotaBytes() - used),
                UploadPolicy.EXTENSIONS,
                UploadPolicy.ATTACHMENT_EXTENSIONS, ShareService.MAX_DAYS, ApprovalService.APPROVAL_DEFAULT_DAYS, false, classificationDemoAvailable,
                classificationDemoAvailable && localClassification.enabled());
    }

    /** 按关键字和用途查找候选账号。上传时指定可申请人，分享时选择受邀人，未知用途返回 400。 */
    @GetMapping("/directory/users")
    List<User> people(@RequestParam(defaultValue = "") String q,
                                      @RequestParam(defaultValue = "SHARE_RECIPIENT") String purpose, HttpServletRequest request) {
        boolean applicants = switch (purpose) {
            case "REQUEST_APPLICANT" -> true;
            case "SHARE_RECIPIENT" -> false;
            default -> throw invalid();
        };
        return files.people(LocalWebConfiguration.call(request), q, applicants);
    }

    /** 先提交上传事务，再读取当前用户可见的文件投影。回读失败不能重复登记文件。 */
    @PostMapping(path = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<FileView> upload(@RequestParam MultipartFile file, @RequestParam String securityLevel,
            @RequestParam(required = false) UUID parentId, @RequestParam(required = false) UUID requestApplicantId,
            @RequestParam(required = false) UUID classificationRequestId,
            HttpServletRequest request) throws IOException {
        // 目录归属和同名检查与额度核对在同一所有者锁内完成。
        RequestContext call = LocalWebConfiguration.call(request);
        var saved = files.upload(call, file.getOriginalFilename(), file.getBytes(), securityLevel,
                requestApplicantId, classificationRequestId, parentId);
        return ResponseEntity.status(201).body(files.file(call, saved.id()));
    }

    /** 按范围、名称或所有者、目录、部门、类型及密级筛选可见文件，默认按更新时间倒序返回第一页。 */
    @GetMapping("/files")
    Page<FileView> files(@RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "ALL") String scope, @RequestParam(required = false) UUID parentId,
            @RequestParam(required = false) UUID departmentId, @RequestParam(required = false) String kind,
            @RequestParam(required = false) String mediaType, @RequestParam(required = false) String securityLevel,
            @RequestParam(defaultValue = "UPDATED_DESC") String sort, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        return files.files(LocalWebConfiguration.call(request), q, scope, parentId, departmentId, kind, mediaType, securityLevel, sort, page, size);
    }

    /** 在同一事务核验查看资格、获取详情并记一次审计。获得详情后下载仍需独立校验。 */
    @GetMapping("/files/{fileId}")
    FileView file(@PathVariable UUID fileId, @RequestParam(required = false) UUID expectedVersionId,
            @RequestParam(defaultValue = "false") boolean fromKnowledge, HttpServletRequest request) {
        return files.view(LocalWebConfiguration.call(request), fileId, new FileService.ReadCondition(expectedVersionId, fromKnowledge));
    }

    /** 按文件编号请求在线预览，页码从 1 开始。服务层核验查看权，格式不支持时返回 415。 */
    @GetMapping("/files/{fileId}/preview")
    ResponseEntity<byte[]> preview(@PathVariable UUID fileId, @RequestParam(defaultValue = "1") int page,
            @RequestParam(required = false) UUID expectedVersionId,
            @RequestParam(defaultValue = "false") boolean fromKnowledge, HttpServletRequest request) {
        if (page < 1) throw invalid();
        return content(files.readContent(LocalWebConfiguration.call(request), fileId, false, page,
                new FileService.ReadCondition(expectedVersionId, fromKnowledge)), false);
    }

    /** 要求服务层按下载动作读取原件，成功后作为附件交付。已有预览权限不代表可以下载。 */
    @GetMapping("/files/{fileId}/download")
    ResponseEntity<byte[]> download(@PathVariable UUID fileId, @RequestParam(required = false) UUID expectedVersionId,
            @RequestParam(defaultValue = "false") boolean fromKnowledge, HttpServletRequest request) {
        return content(files.readContent(LocalWebConfiguration.call(request), fileId, true, 1,
                new FileService.ReadCondition(expectedVersionId, fromKnowledge)), true);
    }

    /** 直接读取和受邀领取共用交付响应头。只有下载可以返回附件，预览页数由实际渲染结果提供。 */
    static ResponseEntity<byte[]> content(FilePayload payload, boolean download) {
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

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
