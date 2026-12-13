package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.vo.Audit;
import com.miyu.backend.pojo.vo.AuditSummary;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.repository.AuditRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.AuditService;
import com.miyu.backend.utils.SearchTerm;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 核对审计权限后查询事件和汇总，不提供文件正文。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class AuditServiceImpl implements AuditService {

    private final AuditRepository audits;
    private final UserRepository users;
    private final FileAccessPolicy access;

    public AuditServiceImpl(AuditRepository audits, UserRepository users, FileAccessPolicy access) {
        this.audits = audits;
        this.users = users;
        this.access = access;
    }

    /** 只向已授权的审计员或管理员返回同一文件的审计轨迹，不联查或交付文件内容。 */
    @Override
    public List<Audit> auditTrail(RequestContext call, UUID fileId) {
        Account caller = users.actor(call.actorId());
        if (!caller.permissions().contains("VIEW_AUDIT")) {
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
        return audits.auditTrail(fileId);
    }

    /** 先核对 VIEW_AUDIT，再规范化关键词和操作人，连同事件类别、结果、风险和时间范围交给仓库分页查询。 */
    @Override
    public Page<AuditView> audit(RequestContext call, String query, String category, String action, String outcome,
                                 String risk, String actor, Instant start, Instant end, int page, int size) {
        access.requirePermission(call, "VIEW_AUDIT");
        return audits.audit(SearchTerm.normalize(query), category, action, outcome, risk,
                actor == null ? null : SearchTerm.normalize(actor), start, end, page, size);
    }

    /** 以审计工作台采用的上海日期为统计终点，取得当天指标及包含今天在内的七天趋势。 */
    @Override
    public AuditSummary auditSummary(RequestContext call) {
        access.requirePermission(call, "VIEW_AUDIT");
        return audits.auditSummary(LocalDate.now(AuditRepository.AUDIT_ZONE));
    }
}
