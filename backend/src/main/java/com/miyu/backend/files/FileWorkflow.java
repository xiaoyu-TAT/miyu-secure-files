package com.miyu.backend.files;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 私有文件、个人直接授权和审计的服务入口。调用方应先完成会话认证；本服务再查询数据库中的
 * 当前账号及权限，授权判定与正文读取处于同一事务。预期业务拒绝保留审计，意外错误回滚业务写入。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class FileWorkflow {

    /** 批准时省略截止时间的有效天数，审批能力投影与写入事务共用这项规则。 */
    public static final int APPROVAL_DEFAULT_DAYS = 7;

    private final JdbcClient db;
    private final PrivateFileStorage storage;
    private final Clock clock;
    private final UploadPolicy uploadPolicy;
    private final ShareAuthority shareAuthority;
    private final LocalTextClassification localClassification;

    FileWorkflow(JdbcClient db, PrivateFileStorage storage, ObjectProvider<Clock> clocks, UploadPolicy uploadPolicy,
                 ShareAuthority shareAuthority, LocalTextClassification localClassification) {
        this.db = db;
        this.storage = storage;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
        this.uploadPolicy = uploadPolicy;
        this.shareAuthority = shareAuthority;
        this.localClassification = localClassification;
    }

    /** 由认证层或测试提供已识别的主体与一次请求的脱敏追踪字段。 */
    public record Call(UUID actorId, UUID requestId, String sourceIp) {}

    public record FileInfo(UUID id, UUID versionId, String name, UUID owner, String securityLevel) {}
    public record FilePayload(String name, String mediaType, byte[] body, Integer previewPage, Integer previewPages) {}
    private record ContentVersion(PrivateFileStorage.Stored metadata, String mediaType, String integrity) {}
    private record ClassificationAudit(String status, String confirmedLevel, UUID suggestionRequest,
                                       LocalTextClassification.Fixture fixture, LocalDateTime expiresAt) {}

    public record Decision(UUID requestId, String status, UUID grantId, Instant expiresAt) {}

    public record Audit(UUID requestId, String action, String outcome, String reasonCode, UUID accessRequestId, UUID grantId) {}

    private record Account(UUID id, UUID department, List<String> permissions) {
        boolean mayWorkWithFiles() {
            return permissions.contains("MANAGE_FILES");
        }
    }

    private record FileRow(FileInfo info, UUID applicant) {}

    private record RequestRow(UUID file, UUID applicant, boolean view, boolean download, String status) {}

    private record Grant(UUID id, UUID request, boolean view, boolean download, boolean manage,
                         LocalDateTime expiry, LocalDateTime revokedAt) {
        boolean activeAt(LocalDateTime now) {
            return revokedAt == null && expiry.isAfter(now);
        }

        String deniedReason() {
            return revokedAt == null ? "ACL_EXPIRED" : "ACL_REVOKED";
        }
    }

    /**
     * 登记个人根目录中的文件，写入加密正文、首版和上传审计。
     * 文件媒体类型从真实内容识别，配额按保留版本的明文长度计量。
     */
    public FileInfo upload(Call call, String name, byte[] body, String securityLevel, UUID applicantId) {
        return upload(call, name, body, securityLevel, applicantId, null);
    }

    /**
     * 最终密级只取自本次明确提交的 securityLevel。可选建议编号用于关联审计，
     * 不参与上传授权、正文校验、配额分配或后续分享判定。
     */
    public FileInfo upload(Call call, String name, byte[] body, String securityLevel, UUID applicantId, UUID suggestionRequest) {
        Account owner = requireUploadActor(call, "FILE_UPLOAD");
        String mediaType = uploadPolicy.mediaType(name, body);
        if (securityLevel == null || !List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(securityLevel)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        if (applicantId != null && (applicantId.equals(owner.id()) || !RolePermissions.permissions(db, applicantId).containsAll(List.of("MANAGE_FILES", "REQUEST_ACCESS")))) {
            throw new FileWorkflowException(422, "POLICY_BLOCKED");
        }

        // 所有者行锁覆盖额度查询、名称检查及新版本提交。并发上传会看见前一事务已登记的字节数。
        db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(owner.id().toString()).query(String.class).single();
        long used = db.sql("""
                SELECT COALESCE(SUM(v.size_bytes), 0) FROM file_versions v JOIN file_entries f ON f.id = v.file_id
                WHERE f.owner_id = ? AND f.state <> 'PURGED'
                """).param(owner.id().toString()).query(Long.class).single();
        if (used > uploadPolicy.quotaBytes() - body.length) {
            audit(call, "FILE_UPLOAD", "DENIED", null, owner.id(), null, null, "QUOTA_EXCEEDED");
            throw new FileWorkflowException(422, "QUOTA_EXCEEDED", Map.of(
                    "quotaBytes", uploadPolicy.quotaBytes(), "usedBytes", used));
        }
        boolean exists = db.sql("""
                SELECT EXISTS(SELECT 1 FROM file_entries WHERE owner_id = ? AND parent_id IS NULL
                    AND state = 'ACTIVE' AND name = ?)
                """).params(owner.id().toString(), name).query(Boolean.class).single();
        if (exists) {
            throw new FileWorkflowException(409, "NAME_CONFLICT");
        }

        // 与上传登记共用账号锁。失败的上传不消耗建议的审计关联机会。
        LocalDateTime now = now();
        ClassificationAudit classification = classificationAudit(owner.id(), body, securityLevel, suggestionRequest, now);
        UUID file = UUID.randomUUID();
        UUID version = UUID.randomUUID();
        PrivateFileStorage.Stored stored = storage.write(body);
        // 正文无法与 SQL 一起提交。数据库回滚时清理刚写入的私有文件。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) storage.delete(stored.key());
            }
        });

        db.sql("""
                INSERT INTO file_entries (id, owner_id, department_id, request_applicant_id, name, kind,
                    security_level, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'FILE', ?, ?, ?)
                """).params(file.toString(), owner.id().toString(), owner.department().toString(), text(applicantId),
                        name, securityLevel, now, now).update();
        db.sql("""
                INSERT INTO file_versions (id, file_id, uploaded_by, version_number, storage_key, media_type,
                    size_bytes, sha256, cipher_nonce, integrity_status, created_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, 'VERIFIED', ?)
                """).params(version.toString(), file.toString(), owner.id().toString(), stored.key().toString(),
                        mediaType, stored.size(), stored.digest(), stored.nonce(), now).update();
        db.sql("UPDATE file_entries SET current_version_id = ? WHERE id = ?")
                .params(version.toString(), file.toString()).update();
        audit(call, "FILE_UPLOAD", "SUCCESS", file, applicantId, null, null, null, classification);
        return new FileInfo(file, version, name, owner.id(), securityLevel);
    }

    /** 建议沿用个人根目录上传资格。演示结果不读取文件，也不消耗存储配额。 */
    public ClassificationSuggestion suggestClassification(Call call, LocalClassificationDemo.Sample sample) {
        requireUploadActor(call, "CLASSIFICATION_SUGGESTION");
        var suggestion = LocalClassificationDemo.advise(call.requestId(), sample);
        boolean available = "AVAILABLE".equals(suggestion.status());
        audit(call, "CLASSIFICATION_SUGGESTION", available ? "SUCCESS" : "FAILURE",
                null, null, null, null, available ? "CLASSIFICATION_DEMO_READY" : "CLASSIFICATION_DEMO_UNAVAILABLE",
                new ClassificationAudit(suggestion.status(), null, null, null, null));
        return suggestion;
    }

    /** 样例载入和模型推理都复用当前个人根目录的上传资格。载入本身不会启动模型。 */
    public LocalTextClassification.SampleFile classificationFixture(Call call, LocalTextClassification.Fixture fixture) {
        requireUploadActor(call, "CLASSIFICATION_FIXTURE");
        return fixture.description();
    }

    /** 等待本机子进程时不持有数据库事务。结束后只追加状态和固定合成编号。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ClassificationSuggestion suggestFromLocalModel(Call call, LocalTextClassification.Fixture fixture) {
        requireUploadActor(call, "CLASSIFICATION_SUGGESTION");
        var level = localClassification.infer(fixture);
        var expiresAt = now().plusSeconds(LocalTextClassification.REFERENCE_SECONDS);
        String status = level.isPresent() ? "AVAILABLE" : "UNAVAILABLE";
        audit(call, "CLASSIFICATION_SUGGESTION", level.isPresent() ? "SUCCESS" : "FAILURE",
                null, null, null, null, level.isPresent() ? "CLASSIFICATION_LOCAL_READY" : "CLASSIFICATION_LOCAL_UNAVAILABLE",
                new ClassificationAudit(status, null, null, fixture, expiresAt));
        String reason = level.isPresent() ? "本机中文文本分类模型已分析内置合成 TXT，请确认最终密级。"
                : "本地模型暂时无法给出建议，请手动选择文件密级。";
        return new ClassificationSuggestion(call.requestId(), "LOCAL_MODEL", status, level.orElse(null), reason,
                LocalTextClassification.MODEL_VERSION, expiresAt.toInstant(ZoneOffset.UTC));
    }

    private ClassificationAudit classificationAudit(UUID owner, byte[] body, String level, UUID suggestionRequest,
                                                    LocalDateTime observedAt) {
        if (suggestionRequest == null) return new ClassificationAudit("NOT_REQUESTED", level, null, null, null);
        record PriorSuggestion(String status, String fixture, LocalDateTime expiresAt) {}
        var prior = db.sql("""
                SELECT suggestion.classification_status, suggestion.classification_fixture, suggestion.expires_at
                FROM audit_events suggestion
                WHERE suggestion.actor_id = ? AND suggestion.request_id = ?
                  AND suggestion.action = 'CLASSIFICATION_SUGGESTION'
                  AND suggestion.classification_status IN ('AVAILABLE', 'UNAVAILABLE')
                  AND NOT EXISTS (SELECT 1 FROM audit_events accepted
                      WHERE accepted.classification_request_id = suggestion.request_id)
                """).params(owner.toString(), suggestionRequest.toString()).query((row, index) ->
                        new PriorSuggestion(row.getString("classification_status"), row.getString("classification_fixture"),
                                row.getObject("expires_at", LocalDateTime.class))).optional()
                .orElseThrow(() -> new FileWorkflowException(422, "CLASSIFICATION_REFERENCE_INVALID"));
        // 只比较项目内置样例字节。用户上传的普通文件不会被传给分类进程，上传策略仍独立执行。
        if (prior.fixture() != null && (prior.expiresAt() == null || !observedAt.isBefore(prior.expiresAt())
                || !Arrays.equals(body, LocalTextClassification.Fixture.valueOf(prior.fixture()).read()))) {
            throw new FileWorkflowException(422, "CLASSIFICATION_REFERENCE_INVALID");
        }
        return new ClassificationAudit(prior.status(), level, suggestionRequest, null, null);
    }

    private Account requireUploadActor(Call call, String action) {
        Account owner = actor(call);
        if (!owner.mayWorkWithFiles() || !owner.permissions().contains("UPLOAD_FILES")) {
            throw deny(call, action, null, owner.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        return owner;
    }

    /** 查看与下载共享权限判定。下载前重新读锁定的文件记录和有效授权，再访问私有内容。 */
    public FileInfo view(Call call, UUID fileId) {
        Account caller = actor(call);
        FileRow file = lockedFile(call, fileId, "FILE_VIEW");
        Grant source = checkRead(call, caller, file, false);
        auditRead(call, fileId, source, "FILE_VIEW");
        return file.info();
    }

    public byte[] download(Call call, UUID fileId) {
        return readContent(call, fileId, true).body();
    }

    /** 默认预览第一页。预览只读取允许预览的格式，附件原件须通过下载权限校验。 */
    public FilePayload readContent(Call call, UUID fileId, boolean download) {
        return readContent(call, fileId, download, 1);
    }

    public FilePayload readContent(Call call, UUID fileId, boolean download, int page) {
        Account caller = actor(call);
        String action = download ? "FILE_DOWNLOAD" : "FILE_VIEW";
        FileRow file = lockedFile(call, fileId, action);
        Grant source = checkRead(call, caller, file, download);
        ContentVersion version = contentVersion(fileId, file.info().versionId());
        if (!download && !UploadPolicy.canPreview(version.mediaType())) {
            // 文件权限先于格式判定。仅查看者能收到格式提示，原件不解密也不从预览路径返回。
            throw deny(call, action, fileId, caller.id(), source == null ? null : source.request(),
                    source == null ? null : source.id(), 415, "PREVIEW_UNSUPPORTED", "PREVIEW_UNSUPPORTED");
        }
        byte[] content;
        try {
            content = storage.read(version.metadata());
        } catch (PrivateFileStorage.ReadFailure failure) {
            // 文件和授权已核对，正文故障单列为失败；保留实际授权和申请关联，便于区分撤权与原件故障。
            audit(call, action, "FAILURE", fileId, caller.id(), source == null ? null : source.request(),
                    source == null ? null : source.id(), failure.code());
            throw failure;
        }
        FilePayload payload;
        if (!download && "application/pdf".equals(version.mediaType())) {
            PdfPreview.Page preview = PdfPreview.render(content, page);
            payload = new FilePayload(file.info().name() + "-" + preview.current() + ".png", "image/png", preview.png(),
                    preview.current(), preview.total());
        } else {
            if (page != 1) throw new FileWorkflowException(400, "INVALID_INPUT");
            payload = new FilePayload(file.info().name(), version.mediaType(), content, null, null);
        }
        auditRead(call, fileId, source, action);
        return payload;
    }

    /**
     * 由分享事务在文件锁内完成了收件人、有效期及动作判定后调用。
     * 复用私有正文的解密与完整性检查。预览只交付重新生成的 PNG。
     */
    FilePayload readSharedContent(FileInfo file, boolean download, int page, String watermark) {
        ContentVersion version = contentVersion(file.id(), file.versionId());
        if (!download && !UploadPolicy.canPreview(version.mediaType())) throw new FileWorkflowException(415, "PREVIEW_UNSUPPORTED");
        byte[] bytes = storage.read(version.metadata());
        if (download) return new FilePayload(file.name(), version.mediaType(), bytes, null, null);
        SharedPreview.Page preview = SharedPreview.render(bytes, version.mediaType(), page, watermark);
        return new FilePayload("preview-" + page + ".png", "image/png", preview.png(), page, preview.total());
    }

    private ContentVersion contentVersion(UUID file, UUID version) {
        return contentVersion(file, version, false);
    }

    private ContentVersion contentVersion(UUID file, UUID version, boolean lock) {
        return db.sql("""
                SELECT storage_key, cipher_nonce, sha256, media_type, size_bytes, integrity_status
                FROM file_versions WHERE id = ? AND file_id = ?
                """ + (lock ? " FOR SHARE" : "")).params(version.toString(), file.toString()).query((row, index) ->
                        new ContentVersion(new PrivateFileStorage.Stored(uuid(row, "storage_key"), row.getBytes("cipher_nonce"),
                                row.getBytes("sha256"), row.getLong("size_bytes")), row.getString("media_type"),
                                row.getString("integrity_status"))).single();
    }

    record KnowledgeText(FileInfo file, String text) {}

    /**
     * 知识库事务先确认范围和会话，再读取单个登记版本。文件锁与 ACL 写入共用；
     * 直接 VIEW 或所有者权限通过后才读取正文。失权或换版的源不进入检索，也不写单文件拒绝审计。
     */
    Optional<KnowledgeText> knowledgeText(UUID actor, UUID id, UUID versionId, String approvedLevel, boolean read) {
        var selected = findLockedFile(id);
        if (selected.isEmpty()) return Optional.empty();
        FileInfo file = selected.orElseThrow().info();
        if (!versionId.equals(file.versionId()) || !approvedLevel.equals(file.securityLevel())) return Optional.empty();
        if (!file.owner().equals(actor) && activeView(grants(id, actor), now()).isEmpty()) return Optional.empty();
        var version = contentVersion(id, versionId, true);
        if (!"text/plain".equals(version.mediaType()) || !"VERIFIED".equals(version.integrity())
                || version.metadata().size() < 1 || version.metadata().size() > 4096 || version.metadata().nonce() == null) return Optional.empty();
        return Optional.of(new KnowledgeText(file, read ? new String(storage.read(version.metadata()), StandardCharsets.UTF_8) : null));
    }

    /** 团队目录只登记已核验的具体版本。发布前按原文件行锁复核，并认证磁盘正文。 */
    Optional<FileInfo> verifyTeamSource(UUID actor, UUID id, UUID versionId, String approvedLevel) {
        var selected = findLockedFile(id);
        if (selected.isEmpty()) return Optional.empty();
        FileInfo file = selected.orElseThrow().info();
        if (!versionId.equals(file.versionId()) || !approvedLevel.equals(file.securityLevel())) return Optional.empty();
        if (!file.owner().equals(actor) && activeView(grants(id, actor), now()).isEmpty()) return Optional.empty();
        var version = contentVersion(id, versionId, true);
        if (!"VERIFIED".equals(version.integrity()) || version.metadata().nonce() == null) return Optional.empty();
        storage.read(version.metadata());
        return Optional.of(file);
    }

    /** 首次查看来自指定员工。已有查看权可另申请下载；唯一索引按单项权限处理并发待审。 */
    public UUID request(Call call, UUID fileId, boolean view, boolean download, String reason) {
        if (!view && !download) throw new FileWorkflowException(400, "INVALID_INPUT");
        Account caller = actor(call);
        if (!caller.mayWorkWithFiles()) throw deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(),
                null, null, 404, "NOT_FOUND", "NOT_FOUND");
        if (!caller.permissions().contains("REQUEST_ACCESS")) throw deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(),
                null, null, 403, "FORBIDDEN", "NO_GRANT");
        FileRow file = lockedFile(call, fileId, "ACCESS_REQUEST_SUBMITTED");
        LocalDateTime observedAt = now();
        List<Grant> current = grants(fileId, caller.id()).stream().filter(grant -> grant.activeAt(observedAt)).toList();
        boolean owns = file.info().owner().equals(caller.id());
        boolean hasView = owns || current.stream().anyMatch(Grant::view);
        boolean hasDownload = owns || current.stream().anyMatch(Grant::download);
        if (!hasView && !isDesignated(caller, file)) {
            throw deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }
        if (!view && !hasView) {
            throw deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 403, "ACCESS_REQUESTABLE", "NO_GRANT");
        }
        if ((view && hasView) || (download && hasDownload)) {
            throw deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 409, "ALREADY_AUTHORIZED", "ALREADY_AUTHORIZED");
        }
        Optional<String> pending = db.sql("""
                SELECT id FROM access_requests WHERE file_id = ? AND
                    ((? AND pending_applicant_id = ?) OR (? AND pending_download_applicant_id = ?))
                ORDER BY created_at, id LIMIT 1
                """).params(fileId.toString(), view, caller.id().toString(), download, caller.id().toString())
                .query(String.class).optional();
        if (pending.isPresent()) {
            throw deny(call, "ACCESS_REQUEST_DUPLICATE", fileId, caller.id(), UUID.fromString(pending.get()),
                    null, 409, "REQUEST_PENDING", "REQUEST_PENDING");
        }
        validateReason(reason, true);
        UUID request = UUID.randomUUID();
        db.sql("""
                INSERT INTO access_requests (id, file_id, applicant_id, requested_view, requested_download, reason, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(request.toString(), fileId.toString(), caller.id().toString(), view, download, reason, observedAt).update();
        audit(call, "ACCESS_REQUEST_SUBMITTED", "SUCCESS", fileId, caller.id(), request, null, null);
        return request;
    }

    /**
     * 批复和审批产生的 ACL 在同一事务提交。传入空截止时间表示调用方省略该字段，
     * 默认 7 天；显式 JSON null 应由 HTTP DTO 在进入本服务之前拒绝。
     */
    public Decision decide(Call call, UUID requestId, boolean approve, Instant expiresAt, String reason) {
        Account admin = actor(call);
        if (!admin.permissions().contains("APPROVE_ACCESS")) {
            throw deny(call, "ACCESS_DECISION", null, admin.id(), requestId, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        RequestRow initial = findRequest(call, requestId);
        FileRow file = lockedFile(call, initial.file(), "ACCESS_DECISION");
        RequestRow request = findRequest(call, requestId);
        if (admin.id().equals(request.applicant())) {
            throw deny(call, "ACCESS_SELF_APPROVAL_DENIED", request.file(), request.applicant(), requestId,
                    null, 403, "SELF_APPROVAL_FORBIDDEN", "SELF_APPROVAL_FORBIDDEN");
        }
        if (!"PENDING".equals(request.status())) {
            throw deny(call, "ACCESS_DECISION_DUPLICATE", request.file(), request.applicant(), requestId,
                    null, 409, "REQUEST_DECIDED", "REQUEST_DECIDED");
        }
        LocalDateTime now = now();
        // REQUEST_ACCESS 约束新的提交。待审申请已经登记，只在批准时复核在职、文件功能及对应文件范围。
        boolean eligible = request.view() ? request.applicant().equals(file.applicant()) && canReceiveGrant(request.applicant())
                : canReceiveGrant(request.applicant()) && active(request.applicant()) && grants(request.file(), request.applicant()).stream()
                        .anyMatch(grant -> grant.view() && grant.activeAt(now));
        if (approve && !eligible) {
            throw deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                    null, 409, "STATE_CONFLICT", null);
        }

        validateReason(reason, !approve);
        Instant decidedAt = now.toInstant(ZoneOffset.UTC);
        Instant expiry = approve ? calculateExpiry(expiresAt, decidedAt) : null;
        String status = approve ? "APPROVED" : "REJECTED";
        UUID grant = approve ? UUID.randomUUID() : null;
        db.sql("""
                UPDATE access_requests SET status = ?, decided_by = ?, decided_at = ?, decision_reason = ? WHERE id = ?
                """).params(status, admin.id().toString(), now, reason, requestId.toString()).update();
        if (approve) {
            shareAuthority.afterAuthorityChange(call, request.file(), file.info().owner(), request.applicant(), null, now);
            db.sql("""
                    INSERT INTO file_acl (id, file_id, subject_id, granted_by, source_access_request_id, permissions,
                        created_at, expires_at) VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?)
                    """).params(grant.toString(), request.file().toString(), request.applicant().toString(),
                            admin.id().toString(), requestId.toString(), permissions(request.view(), request.download()), now,
                            LocalDateTime.ofInstant(expiry, ZoneOffset.UTC)).update();
        }
        audit(call, approve ? "ACCESS_REQUEST_APPROVED" : "ACCESS_REQUEST_REJECTED", "SUCCESS", request.file(),
                request.applicant(), requestId, grant, null);
        return new Decision(requestId, status, grant, expiry);
    }

    /** 撤销只改变指定的直接 ACL 和首次撤销的审计。审批历史和其他授权来源保持独立。 */
    public void revoke(Call call, UUID fileId, UUID grantId) {
        Account caller = actor(call);
        FileRow file = lockedFile(call, fileId, "ACL_REVOKED");
        LocalDateTime observedAt = now();
        if (!caller.mayWorkWithFiles() || !canManage(caller, file, observedAt)) {
            throw deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        record Target(UUID subject, UUID request, LocalDateTime revokedAt) {}
        Target target = db.sql("""
                SELECT subject_id, source_access_request_id, revoked_at FROM file_acl WHERE id = ? AND file_id = ?
                """).params(grantId.toString(), fileId.toString()).query((row, index) ->
                        new Target(uuid(row, "subject_id"), uuid(row, "source_access_request_id"),
                                row.getObject("revoked_at", LocalDateTime.class))).optional()
                .orElseThrow(() -> deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND"));
        if (target.revokedAt() == null) {
            db.sql("UPDATE file_acl SET revoked_at = ? WHERE id = ?").params(observedAt, grantId.toString()).update();
            audit(call, "ACL_REVOKED", "SUCCESS", fileId, target.subject(), target.request(), grantId, null);
            shareAuthority.afterAuthorityChange(call, fileId, file.info().owner(), target.subject(), grantId, observedAt);
        }
    }

    /** ACL 管理权不附带查看正文。查询和撤权共用所有者或显式 MANAGE_ACL 判断。 */
    public void requireAclManagement(Call call, UUID fileId) {
        Account caller = actor(call);
        if (!caller.mayWorkWithFiles() || !canManage(caller, lockedFile(call, fileId, "ACL_VIEW"), now())) {
            throw deny(call, "ACL_VIEW", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
    }

    private boolean canManage(Account caller, FileRow file, LocalDateTime observedAt) {
        return file.info().owner().equals(caller.id()) || grants(file.info().id(), caller.id()).stream()
                .anyMatch(grant -> grant.manage() && grant.activeAt(observedAt));
    }

    /** 只向已授权的审计员或管理员返回同一文件的审计轨迹，不联查或交付文件内容。 */
    public List<Audit> auditTrail(Call call, UUID fileId) {
        Account caller = actor(call);
        if (!caller.permissions().contains("VIEW_AUDIT")) {
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
        return db.sql("""
                SELECT request_id, action, outcome, reason_code, access_request_id, acl_id FROM audit_events
                WHERE target_id = ? ORDER BY occurred_at, id LIMIT 100
                """).param(fileId.toString()).query((row, index) -> new Audit(uuid(row, "request_id"),
                        row.getString("action"), row.getString("outcome"), row.getString("reason_code"),
                        uuid(row, "access_request_id"), uuid(row, "acl_id"))).list();
    }

    private Grant checkRead(Call call, Account caller, FileRow file, boolean download) {
        // 角色失去文件功能后，旧所有权与 ACL 继续保存，但本次访问与原先无可见范围时同样返回 404。
        if (!caller.mayWorkWithFiles()) throw deny(call, download ? "FILE_DOWNLOAD" : "FILE_VIEW",
                file.info().id(), caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        if (file.info().owner().equals(caller.id())) return null;
        LocalDateTime now = now();
        UUID fileId = file.info().id();
        String action = download ? "FILE_DOWNLOAD" : "FILE_VIEW";
        List<Grant> grants = grants(fileId, caller.id());
        Optional<Grant> view = activeView(grants, now);
        Optional<Grant> downloadGrant = grants.stream().filter(grant -> grant.download() && grant.activeAt(now)).findFirst();
        if (view.isPresent() && (!download || downloadGrant.isPresent())) {
            return download ? downloadGrant.orElseThrow() : view.get();
        }
        // 可发现范围来自已获查看权或单人申请资格，审计员和管理员身份本身不扩大该范围。
        if (view.isEmpty() && !isDesignated(caller, file)) {
            throw deny(call, action, fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }
        boolean missingDownload = view.isPresent();
        Optional<Grant> historical = grants.stream().filter(grant -> !grant.activeAt(now)
                && (missingDownload ? grant.download() : grant.view())).findFirst();
        if (historical.isPresent()) {
            Grant grant = historical.get();
            String reason = grant.deniedReason();
            audit(call, action, "DENIED", fileId, caller.id(), grant.request(), grant.id(), reason);
            if (!caller.permissions().contains("REQUEST_ACCESS")) {
                throw new FileWorkflowException(403, reason, Map.of("reasonCode", reason));
            }
            throw new FileWorkflowException(403, reason, Map.of("reasonCode", reason, "requestablePermissions",
                    missingDownload ? List.of("DOWNLOAD") : List.of("VIEW", "DOWNLOAD")));
        }
        if (missingDownload && caller.permissions().contains("REQUEST_ACCESS")) {
            audit(call, action, "DENIED", fileId, caller.id(), null, null, "DOWNLOAD_NOT_GRANTED");
            throw new FileWorkflowException(403, "DOWNLOAD_NOT_GRANTED",
                    Map.of("reasonCode", "DOWNLOAD_NOT_GRANTED", "requestablePermissions", List.of("DOWNLOAD")));
        }
        throw deny(call, action, fileId, caller.id(), null, null, 403,
                missingDownload ? "DOWNLOAD_NOT_GRANTED" : "ACCESS_REQUESTABLE",
                missingDownload ? "DOWNLOAD_NOT_GRANTED" : "NO_GRANT");
    }

    private List<Grant> grants(UUID file, UUID subject) {
        return db.sql("""
                SELECT id, source_access_request_id, expires_at, revoked_at,
                    JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) AS may_view,
                    JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) AS may_download,
                    JSON_CONTAINS(permissions, JSON_QUOTE('MANAGE_ACL')) AS may_manage
                FROM file_acl WHERE file_id = ? AND subject_id = ? ORDER BY created_at DESC, id ASC
                """).params(file.toString(), subject.toString()).query((row, index) -> new Grant(uuid(row, "id"),
                        uuid(row, "source_access_request_id"), row.getBoolean("may_view"), row.getBoolean("may_download"),
                        row.getBoolean("may_manage"), row.getObject("expires_at", LocalDateTime.class),
                        row.getObject("revoked_at", LocalDateTime.class))).list();
    }

    private static Optional<Grant> activeView(List<Grant> grants, LocalDateTime observedAt) {
        return grants.stream().filter(grant -> grant.view() && grant.activeAt(observedAt)).findFirst();
    }

    private Account actor(Call call) {
        UUID department = db.sql("SELECT department_id FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password")
                .param(call.actorId().toString()).query(String.class).optional().map(UUID::fromString)
                .orElseThrow(() -> new FileWorkflowException(401, "UNAUTHENTICATED"));
        return new Account(call.actorId(), department, RolePermissions.permissions(db, call.actorId()));
    }

    private boolean canReceiveGrant(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_FILES");
    }

    private boolean active(UUID account) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password)")
                .param(account.toString()).query(Boolean.class).single();
    }

    private FileRow lockedFile(Call call, UUID file, String action) {
        return findLockedFile(file)
                .orElseThrow(() -> deny(call, action, file, call.actorId(), null, null, 404, "NOT_FOUND", "NOT_FOUND"));
    }

    private Optional<FileRow> findLockedFile(UUID file) {
        return db.sql("""
                SELECT id, current_version_id, name, owner_id, security_level, request_applicant_id FROM file_entries
                WHERE id = ? AND state = 'ACTIVE' AND kind = 'FILE' FOR UPDATE
                """).param(file.toString()).query((row, index) -> new FileRow(new FileInfo(uuid(row, "id"),
                        uuid(row, "current_version_id"), row.getString("name"), uuid(row, "owner_id"),
                        row.getString("security_level")), uuid(row, "request_applicant_id"))).optional();
    }

    private RequestRow findRequest(Call call, UUID request) {
        return db.sql("SELECT file_id, applicant_id, requested_view, requested_download, status FROM access_requests WHERE id = ?")
                .param(request.toString()).query((row, index) -> new RequestRow(uuid(row, "file_id"),
                        uuid(row, "applicant_id"), row.getBoolean("requested_view"), row.getBoolean("requested_download"),
                        row.getString("status"))).optional()
                .orElseThrow(() -> deny(call, "ACCESS_DECISION", null, null, request, null, 404, "NOT_FOUND", "NOT_FOUND"));
    }

    private void auditRead(Call call, UUID file, Grant grant, String action) {
        audit(call, action, "SUCCESS", file, call.actorId(), grant == null ? null : grant.request(),
                grant == null ? null : grant.id(), grant == null ? "BASE_ACCESS" : "ACL_ACTIVE");
    }

    private FileWorkflowException deny(Call call, String action, UUID file, UUID subject, UUID request, UUID grant,
                                       int status, String code, String reason) {
        audit(call, action, "DENIED", file, subject, request, grant, reason);
        if ("REQUEST_PENDING".equals(code)) return new FileWorkflowException(status, code,
                Map.of("accessRequestId", request, "requestStatus", "PENDING"));
        if ("ACCESS_REQUESTABLE".equals(code)) return new FileWorkflowException(status, code,
                Map.of("reasonCode", reason, "requestablePermissions", List.of("VIEW", "DOWNLOAD")));
        return new FileWorkflowException(status, code, reason == null || status == 404 ? Map.of() : Map.of("reasonCode", reason));
    }

    private void audit(Call call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason) {
        audit(call, action, outcome, file, subject, request, grant, reason, null);
    }

    private void audit(Call call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason,
                       ClassificationAudit classification) {
        // 审计只记录结构化业务关联。文件正文、自由文本和凭证永远不作为参数传入。
        String category = action.startsWith("FILE_") || action.startsWith("CLASSIFICATION_") ? "FILE" : "PERMISSION";
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, subject_id,
                    access_request_id, acl_id, reason_code, source_ip, permissions, expires_at, occurred_at,
                    classification_status, confirmed_security_level, classification_request_id, classification_fixture)
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, COALESCE(a.permissions,
                    CASE WHEN r.id IS NULL THEN JSON_ARRAY() WHEN r.requested_view AND r.requested_download THEN JSON_ARRAY('VIEW', 'DOWNLOAD')
                        WHEN r.requested_download THEN JSON_ARRAY('DOWNLOAD') ELSE JSON_ARRAY('VIEW') END),
                    COALESCE(?, a.expires_at), ?, ?, ?, ?, ?
                FROM (SELECT ? AS acl_id, ? AS access_request_id) related
                LEFT JOIN file_acl a ON a.id = related.acl_id
                LEFT JOIN access_requests r ON r.id = related.access_request_id
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), category, action, outcome,
                        call.actorId().toString(), text(file), text(subject), text(request), text(grant), reason,
                        call.sourceIp(), classification == null ? null : classification.expiresAt(),
                        now(), classification == null ? null : classification.status(),
                        classification == null ? null : classification.confirmedLevel(),
                        classification == null ? null : text(classification.suggestionRequest()),
                        classification == null || classification.fixture() == null ? null : classification.fixture().name(),
                        text(grant), text(request)).update();
    }

    private static boolean isDesignated(Account caller, FileRow file) {
        return caller.mayWorkWithFiles() && caller.permissions().contains("REQUEST_ACCESS") && caller.id().equals(file.applicant());
    }

    private static Instant calculateExpiry(Instant requested, Instant now) {
        if (requested == null) return now.plus(Duration.ofDays(APPROVAL_DEFAULT_DAYS));
        Instant expiry = requested.truncatedTo(ChronoUnit.MICROS);
        if (!expiry.isAfter(now) || expiry.isAfter(now.plus(Duration.ofDays(30)))) {
            throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
        }
        return expiry;
    }

    private static void validateReason(String reason, boolean required) {
        if ((required && reason == null) || (reason != null && (reason.isBlank() || reason.length() > 500))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
    }

    private static String permissions(boolean view, boolean download) {
        if (!view) return "[\"DOWNLOAD\"]";
        return download ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"VIEW\"]";
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private static String text(UUID value) {
        return value == null ? null : value.toString();
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null ? null : UUID.fromString(value);
    }
}
