package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.pojo.dto.AuditFilter;
import com.miyu.backend.pojo.vo.AuditSummary;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 审计明细和七日汇总入口，两处均由审计服务核对读取权限。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
public class AuditController {

    private final AuditService audits;

    public AuditController(AuditService audits) {
        this.audits = audits;
    }

    /**
     * 检索当前账号获准读取的审计事件。q 匹配业务编号、名称或动作，actor 另行限定操作人。
     * 时间范围包含 from、不含 to，按事件时间倒序返回一页。缺少 VIEW_AUDIT 权限时返回 403。
     */
    @GetMapping("/audit-events")
    Page<AuditView> audit(@RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) String category, @RequestParam(required = false) String action,
            @RequestParam(required = false) String outcome, @RequestParam(required = false) String risk,
            @RequestParam(required = false) String actor, @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        return audits.audit(LocalWebConfiguration.call(request), q, category, action, outcome, risk, actor, from, to, page, size);
    }

    /** 和明细页使用相同筛选值。附件统一使用固定文件名，不把用户输入带入响应头。 */
    @GetMapping("/audit-events/export")
    ResponseEntity<byte[]> export(@RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) String category, @RequestParam(required = false) String action,
            @RequestParam(required = false) String outcome, @RequestParam(required = false) String risk,
            @RequestParam(required = false) String actor, @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to, HttpServletRequest request) {
        var csv = audits.export(LocalWebConfiguration.call(request),
                new AuditFilter(q, category, action, outcome, risk, actor, from, to));
        return ResponseEntity.ok().header("Content-Type", "text/csv;charset=UTF-8")
                .header("Content-Disposition", "attachment; filename=\"miyu-audit.csv\"")
                .header("X-Export-Count", Integer.toString(csv.count())).header("Cache-Control", "private, no-store")
                .body(csv.content());
    }

    /** 汇总与明细共用审计功能权限；日期固定为上海工作日历，服务端一次读取整段数据。 */
    @GetMapping("/audit-summary")
    AuditSummary auditSummary(HttpServletRequest request) {
        return audits.auditSummary(LocalWebConfiguration.call(request));
    }
}
