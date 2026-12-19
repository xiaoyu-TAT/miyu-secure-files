package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Audit;
import com.miyu.backend.pojo.dto.AuditFilter;
import com.miyu.backend.pojo.vo.AuditExport;
import com.miyu.backend.pojo.vo.AuditSummary;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.Page;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 核对审计权限后查询事件和汇总，不提供文件正文。 */
public interface AuditService {
    /** 按文件查询业务轨迹，按时间正序最多返回 100 条。 */
    List<Audit> auditTrail(RequestContext call, UUID fileId);

    /**
     * 按动作、对象、人员和时间范围检索审计记录。
     * 查询时间包含 start、不含 end，页码从 1 开始。缺少审计权限时拒绝查询。
     */
    Page<AuditView> audit(RequestContext call, String query, String category, String action, String outcome,
                                 String risk, String actor, Instant start, Instant end, int page, int size);

    /** 导出已授权的匹配结果。超限拒绝整次操作，事件在同一事务中提交。 */
    AuditExport export(RequestContext call, AuditFilter filter);

    /** 按上海自然日汇总最近七天的操作。 */
    AuditSummary auditSummary(RequestContext call);
}
