package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.vo.Audit;
import com.miyu.backend.pojo.dto.AuditFilter;
import com.miyu.backend.pojo.vo.AuditExport;
import com.miyu.backend.pojo.vo.AuditSummary;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.repository.AuditRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.AuditService;
import com.miyu.backend.repository.AuditEventRepository;
import com.miyu.backend.utils.AuditCsv;
import com.miyu.backend.utils.BusinessTime;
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

    private final AuditEventRepository events;
    private final BusinessTime time;

    public AuditServiceImpl(AuditRepository audits, UserRepository users, FileAccessPolicy access,
                            AuditEventRepository events, BusinessTime time) {
        this.events = events;
        this.time = time;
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
        var filter = new AuditFilter(query, category, action, outcome, risk, actor, start, end).checked();
        return audits.audit(filter.query(), category, action, outcome, risk, filter.actor(), start, end, page, size);
    }

    /**
     * 导出只在内存中编码，查询一次取得完整快照，再写本次事件。
     * 编码大批数据可能耗时，交付前按 READ_COMMITTED 再查权限。拒绝保留审计，写入失败不能发出附件。
     */
    @Override
    public AuditExport export(RequestContext call, AuditFilter filter) {
        try {
            access.requirePermission(call, "VIEW_AUDIT", "EXPORT_AUDIT");
            var checked = filter.checked();
            var csv = AuditCsv.encode(audits.exportRows(checked));
            access.requirePermission(call, "VIEW_AUDIT", "EXPORT_AUDIT");
            events.appendExport(call, csv.count(), checked.dimensions(), null, time.now());
            return csv;
        } catch (FileWorkflowException failure) {
            events.appendExport(call, null, filter.dimensions(), failure.code(), time.now());
            throw failure;
        }
    }

    /** 以审计工作台采用的上海日期为统计终点，取得当天指标及包含今天在内的七天趋势。 */
    @Override
    public AuditSummary auditSummary(RequestContext call) {
        access.requirePermission(call, "VIEW_AUDIT");
        return audits.auditSummary(LocalDate.now(AuditRepository.AUDIT_ZONE));
    }
}
