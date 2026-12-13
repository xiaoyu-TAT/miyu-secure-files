package com.miyu.backend.pojo.vo;

import java.time.LocalDate;
import java.util.List;

/** 审计首页的七日统计，包含没有事件的日期。 */
public record AuditSummary(long todayOperations, long activeActors, long blockedOperations,
                    String timeZone, LocalDate from, LocalDate through, List<AuditDay> days) {}
