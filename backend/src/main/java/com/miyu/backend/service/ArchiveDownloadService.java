package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.repository.DestructionRepository;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 归档专用只读通道。与普通取件共用原件认证、故障隔离、下载审计和批量告警，
 * 但只认仍有文件岗位的原所有者。不使用普通授权，不写最近浏览，也不建立新的索引来源。
 */
@Service
@Profile("mysql")
public class ArchiveDownloadService {
    private static final String ACTION = "FILE_ARCHIVE_DOWNLOAD";
    private final UserRepository users;
    private final DestructionRepository archives;
    private final FileRepository files;
    private final IntegrityService integrity;
    private final FileAccessPolicy access;

    public ArchiveDownloadService(UserRepository users, DestructionRepository archives, FileRepository files,
                                  IntegrityService integrity, FileAccessPolicy access) {
        this.users = users;
        this.archives = archives;
        this.files = files;
        this.integrity = integrity;
        this.access = access;
    }

    /** 与批准销毁串行。拒绝和原件故障要保留审计，数据库或审计本身出错则回滚且不能返回正文。 */
    @Transactional(isolation=Isolation.READ_COMMITTED, noRollbackFor=FileWorkflowException.class)
    public FilePayload download(RequestContext call, UUID file, UUID version) {
        var owner = new FileAccessPolicy.ReadAccess(null,null);
        try {
            if (!users.lockForAuthorization(call.actorId()).mayWorkWithFiles()) {
                throw new FileWorkflowException(403,"FORBIDDEN");
            }
            var archive = archives.lock(file,call.actorId())
                    .orElseThrow(() -> new FileWorkflowException(404,"NOT_FOUND"));
            if (!archive.version().equals(version)) throw new FileWorkflowException(409,"VERSION_CHANGED");
            // 待审期间保留原件。批准一经提交就阻断，清理失败或后台尚未运行也不能继续读取。
            if (archives.blocksReading(file)) {
                throw new FileWorkflowException(409,"DESTRUCTION_APPROVED");
            }
            var content = files.contentVersion(file,version);
            var body = integrity.read(file,version,content);
            access.auditRead(call,file,version,null,owner,ACTION);
            return new FilePayload(archive.name(),content.mediaType(),body,null,null);
        } catch (FileWorkflowException problem) {
            access.auditReadProblem(call,file,version,owner,ACTION,problem);
            throw problem;
        }
    }
}
