package com.miyu.backend.service.impl;

import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.ClassificationAudit;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.KnowledgeText;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.AuditEventRepository;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.FileService;
import com.miyu.backend.repository.WorkspaceRepository;
import com.miyu.backend.security.WorkspacePolicy;
import com.miyu.backend.storage.PdfPreview;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.UploadPolicy;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.utils.SearchTerm;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 处理文件上传、预览、下载和知识库来源复核。业务拒绝保留审计，意外错误回滚。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class FileServiceImpl implements FileService {

    private final WorkspaceRepository workspace;
    private final WorkspacePolicy policy;
    private final FileRepository files;
    private final UserRepository users;
    private final ApprovalRepository approvals;
    private final FileAccessPolicy access;
    private final IntegrityService integrity;
    private final PrivateFileStorage storage;
    private final UploadPolicy uploadPolicy;
    private final AuditEventRepository events;
    private final BusinessTime time;
    private final boolean teamEnabled;

    public FileServiceImpl(FileRepository files, UserRepository users, ApprovalRepository approvals,
            FileAccessPolicy access, IntegrityService integrity, PrivateFileStorage storage, UploadPolicy uploadPolicy,
            AuditEventRepository events, BusinessTime time, WorkspaceRepository workspace, WorkspacePolicy policy,
            @Value("${miyu.https.demo:false}") boolean demo, @Value("${miyu.https.knowledge-demo:false}") boolean knowledge) {
        this.teamEnabled = demo && knowledge;
        this.workspace = workspace;
        this.policy = policy;
        this.files = files;
        this.users = users;
        this.approvals = approvals;
        this.access = access;
        this.integrity = integrity;
        this.storage = storage;
        this.uploadPolicy = uploadPolicy;
        this.events = events;
        this.time = time;
    }

    @Override
    public long usedBytes(RequestContext call) {
        return files.usedBytes(call.actorId());
    }

    /**
     * 登记个人根目录中的文件，写入加密正文、首版和上传审计。
     * 文件媒体类型从真实内容识别，配额按保留版本的明文长度计量。
     */
    @Override
    public FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId) {
        return upload(call, name, body, securityLevel, applicantId, null);
    }

    /**
     * 最终密级只取自本次明确提交的 securityLevel。可选建议编号用于关联审计，
     * 不参与上传授权、正文校验、配额分配或后续分享判定。
     */
    @Override
    public FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId, UUID suggestionRequest) {
        return upload(call, name, body, securityLevel, applicantId, suggestionRequest, null);
    }

    @Override
    public FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId,
                           UUID suggestionRequest, UUID parent) {
        Account owner = access.requireUploadActor(call, "FILE_UPLOAD");
        String mediaType = uploadPolicy.mediaType(name, body);
        if (securityLevel == null || !List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(securityLevel)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        // 指定账号仅获得发起申请的资格。排除上传者本人，并确认候选人同时具备文件和申请功能。
        if (applicantId != null && (applicantId.equals(owner.id()) || !users.permissions(applicantId).containsAll(List.of("MANAGE_FILES", "REQUEST_ACCESS")))) {
            throw new FileWorkflowException(422, "POLICY_BLOCKED");
        }

        // 所有者行锁覆盖额度查询、名称检查及新版本提交。并发上传会看见前一事务已登记的字节数。
        users.lockOwner(owner.id());
        long used = files.usedBytes(owner.id());
        if (used > uploadPolicy.quotaBytes() - body.length) {
            access.audit(call, "FILE_UPLOAD", "DENIED", null, owner.id(), null, null, "QUOTA_EXCEEDED");
            throw new FileWorkflowException(422, "QUOTA_EXCEEDED", Map.of(
                    "quotaBytes", uploadPolicy.quotaBytes(), "usedBytes", used));
        }
        policy.destination(owner.id(), parent, WorkspacePolicy.name(name), null);

        // 与上传登记共用账号锁。失败的上传不消耗建议的审计关联机会。
        LocalDateTime now = time.now();
        ClassificationAudit classification = classificationAudit(owner.id(), body, securityLevel, suggestionRequest, now);
        UUID file = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        PrivateFileStorage.Stored stored = storage.writeInTransaction(body);
        files.insert(file, version, owner, applicantId, name, securityLevel, mediaType, stored, now, parent);
        access.audit(call, "FILE_UPLOAD", "SUCCESS", file, applicantId, null, null, null, classification);
        return new FileInfo(file, version, name, owner.id(), securityLevel);
    }

    /**
     * 构造本次上传的分级审计信息。未使用建议时只记录用户选择的密级。
     * 建议必须来自同一上传者且未被其他成功上传使用。本机样本还须匹配有效期与正文，否则返回 422。
     */
    private ClassificationAudit classificationAudit(UUID owner, byte[] body, String level, UUID suggestionRequest,
                                                    LocalDateTime observedAt) {
        if (suggestionRequest == null) return new ClassificationAudit("NOT_REQUESTED", level, null, null, null);
        var prior = events.priorSuggestion(owner, suggestionRequest)
                .orElseThrow(() -> new FileWorkflowException(422, "CLASSIFICATION_REFERENCE_INVALID"));
        // 只比较项目内置样例字节。用户上传的普通文件不会被传给分类进程，上传策略仍独立执行。
        if (prior.fixture() != null && (prior.expiresAt() == null || !observedAt.isBefore(prior.expiresAt())
                || !Arrays.equals(body, LocalTextClassification.Fixture.valueOf(prior.fixture()).read()))) {
            throw new FileWorkflowException(422, "CLASSIFICATION_REFERENCE_INVALID");
        }
        return new ClassificationAudit(prior.status(), level, suggestionRequest, null, null);
    }

    /** 查看与下载共享权限判定。下载前重新读锁定的文件记录和有效授权，再访问私有内容。 */
    @Override
    public FileView view(RequestContext call, UUID fileId) {
        return view(call, fileId, ReadCondition.CURRENT);
    }

    @Override
    public FileView view(RequestContext call, UUID fileId, ReadCondition condition) {
        Account caller = users.actor(call.actorId());
        FileRow file = access.lockedFile(call, fileId, "FILE_DETAIL");
        LocalDateTime now = time.now();
        var rights = access.checkRead(call, caller, file, "FILE_DETAIL", false, now);
        requireCurrent(call, caller, file.info(), condition, "FILE_DETAIL", rights);
        FileView detail = files.file(caller.id(), fileId, now);
        access.auditRead(call, fileId, file.info().versionId(), null, rights, "FILE_DETAIL");
        return detail;
    }

    /** 返回可下载的原件字节。委托带权限检查和审计的正文读取流程，避免直接从磁盘取件。 */
    @Override
    public byte[] download(RequestContext call, UUID fileId) {
        return readContent(call, fileId, true).body();
    }

    /** 默认预览第一页。预览只读取允许预览的格式，附件原件须通过下载权限校验。 */
    @Override
    public FilePayload readContent(RequestContext call, UUID fileId, boolean download) {
        return readContent(call, fileId, download, 1);
    }

    /**
     * 在文件锁内按实际动作检查授权并读取当前版本。下载返回原件，PDF 预览返回指定页的 PNG。
     * 其他可预览格式只接受第一页。授权拒绝和原件读取失败分别记录，只有成功组装返回内容后才记成功。
     */
    @Override
    public FilePayload readContent(RequestContext call, UUID fileId, boolean download, int page) {
        return readContent(call, fileId, download, page, ReadCondition.CURRENT);
    }

    /** 先判定直接文件权限再比较版本，防止未获授权者利用冲突码探测文件状态。 */
    private void requireCurrent(RequestContext call, Account actor, FileInfo file, ReadCondition condition,
                                String action, FileAccessPolicy.ReadAccess rights) {
        UUID expected = condition.expectedVersionId();
        if (expected == null) {
            if (condition.fromKnowledge()) throw new FileWorkflowException(400, "INVALID_INPUT");
            return;
        }
        boolean stale = !expected.equals(file.versionId());
        if (condition.fromKnowledge()) {
            // 恢复同一份原件也不能复活旧引用。普通文件访问由当前文件权限独立判断。
            stale = stale || !teamEnabled || !actor.permissions().contains("USE_KNOWLEDGE")
                    || !files.activeTeamSource(actor.id(), file.id(), expected, file.securityLevel());
        }
        if (!stale) return;
        Grant source = rights.source();
        String reason = condition.fromKnowledge() ? "KNOWLEDGE_SOURCE_CHANGED" : "VERSION_CHANGED";
        events.append(call, action, "DENIED", file.id(), actor.id(), source == null ? null : source.request(),
                source == null ? null : source.id(), reason, null, time.now(), expected, null, rights.view());
        throw condition.fromKnowledge() ? new FileWorkflowException(404, "NOT_FOUND")
                : new FileWorkflowException(409, "VERSION_CHANGED");
    }

    @Override
    public FilePayload readContent(RequestContext call, UUID fileId, boolean download, int page, ReadCondition condition) {
        Account caller = users.actor(call.actorId());
        String action = download ? "FILE_DOWNLOAD" : "FILE_PREVIEW";
        FileRow file = access.lockedFile(call, fileId, action);
        var rights = access.checkRead(call, caller, file, action, download, time.now());
        requireCurrent(call, caller, file.info(), condition, action, rights);
        UUID versionId = file.info().versionId();
        ContentVersion version = files.contentVersion(fileId, versionId);
        FilePayload payload;
        try {
            // 先校验文件权限，再判格式。仅有查看权时也不得通过不支持的预览路径取得原件。
            if (!download && !UploadPolicy.canPreview(version.mediaType())) {
                throw new FileWorkflowException(415, "PREVIEW_UNSUPPORTED",
                        java.util.Map.of("reasonCode", "PREVIEW_UNSUPPORTED"));
            }
            byte[] content = integrity.read(fileId, versionId, version);
            if (!download && "application/pdf".equals(version.mediaType())) {
                PdfPreview.Page preview = PdfPreview.render(content, page);
                payload = new FilePayload(file.info().name() + "-" + preview.current() + ".png", "image/png",
                        preview.png(), preview.current(), preview.total());
            } else {
                if (page != 1) throw new FileWorkflowException(400, "INVALID_INPUT");
                payload = new FilePayload(file.info().name(), version.mediaType(), content, null, null);
            }
        } catch (FileWorkflowException problem) {
            // 原件缺失、校验失败等 5xx 不是授权拒绝。页码越界等 4xx 也必须可审计，但没有交付页码。
            access.auditReadProblem(call, fileId, versionId, rights, action, problem);
            throw problem;
        } catch (java.io.UncheckedIOException renderFailure) {
            // 生成预览失败与存储损坏分别处理。既不暴露渲染器细节，也不自动回退为原件下载。
            var problem = new FileWorkflowException(503, "PREVIEW_UNAVAILABLE");
            access.auditReadProblem(call, fileId, versionId, rights, action, problem);
            throw problem;
        }
        workspace.visited(caller.id(), fileId, time.now());
        access.auditRead(call, fileId, file.info().versionId(), payload.previewPage(), rights, action);
        return payload;
    }

    /**
     * 知识库事务先确认范围和会话，再读取单个登记版本。文件锁与 ACL 写入共用；
     * 直接 VIEW 或所有者权限通过后才读取正文。失权或换版的源不进入检索，也不写单文件拒绝审计。
     */
    @Override
    public Optional<KnowledgeText> knowledgeText(UUID actor, UUID id, UUID versionId, String approvedLevel, boolean read) {
        var selected = files.findLockedFile(id);
        if (selected.isEmpty()) return Optional.empty();
        FileInfo file = selected.orElseThrow().info();
        if (!versionId.equals(file.versionId()) || !approvedLevel.equals(file.securityLevel())) return Optional.empty();
        if (!file.owner().equals(actor) && FileAccessPolicy.activeView(approvals.grants(id, actor), time.now()).isEmpty()) return Optional.empty();
        var version = files.contentVersion(id, versionId, true);
        if (version.knowledgePaused() || !"text/plain".equals(version.mediaType()) || !"VERIFIED".equals(version.integrity())
                || version.metadata().size() < 1 || version.metadata().size() > 4096 || version.metadata().nonce() == null) return Optional.empty();
        // 发布前仅复核资格时 read 为 false，保留文件信息，避免再次把原文读入内存。
        return Optional.of(new KnowledgeText(file, read ? new String(storage.read(version.metadata()), StandardCharsets.UTF_8) : null));
    }

    /** 团队目录只登记已核验的具体版本。发布前按原文件行锁复核，并认证磁盘正文。 */
    @Override
    public Optional<FileInfo> verifyTeamSource(UUID actor, UUID id, UUID versionId, String approvedLevel) {
        var selected = files.findLockedFile(id);
        if (selected.isEmpty()) return Optional.empty();
        FileInfo file = selected.orElseThrow().info();
        if (!versionId.equals(file.versionId()) || !approvedLevel.equals(file.securityLevel())) return Optional.empty();
        if (!file.owner().equals(actor) && FileAccessPolicy.activeView(approvals.grants(id, actor), time.now()).isEmpty()) return Optional.empty();
        var version = files.contentVersion(id, versionId, true);
        if (version.knowledgePaused() || !"VERIFIED".equals(version.integrity()) || version.metadata().nonce() == null) return Optional.empty();
        // 即使数据库记录为已验证，也要确认当前磁盘对象仍能读取并通过完整性校验。
        storage.read(version.metadata());
        return Optional.of(file);
    }

    /** 上传完成后按可见范围回读响应。此处不重复产生 FILE_DETAIL 事件。 */
    @Override
    public FileView file(RequestContext call, UUID id) {
        return files.file(call.actorId(), id);
    }

    /** 要求文件工作台权限，规范化关键词后交给仓库分页。范围和部门只能进一步缩小本人可见的结果。 */
    @Override
    public Page<FileView> files(RequestContext call, String search, String scope, UUID parent, UUID department,
                                String kind, String mediaType, String securityLevel, String sort, int page, int size) {
        access.requirePermission(call, "MANAGE_FILES");
        if (parent != null) policy.path(call.actorId(), parent, null);
        return files.files(call.actorId(), SearchTerm.normalize(search), scope, parent, department,
                kind, mediaType, securityLevel, sort, page, size);
    }

    /** 按姓名或邮箱搜索候选账号。选择申请人属于上传流程，除文件功能外还需要上传权限。 */
    @Override
    public List<User> people(RequestContext call, String query, boolean applicants) {
        if (applicants) access.requirePermission(call, "MANAGE_FILES", "UPLOAD_FILES");
        else access.requirePermission(call, "MANAGE_FILES");
        return users.people(call.actorId(), SearchTerm.normalize(query), applicants);
    }
}
