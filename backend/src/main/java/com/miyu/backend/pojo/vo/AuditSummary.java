package com.miyu.backend.pojo.vo;

import java.time.LocalDate;
import java.util.List;

/** 审计首页的七日统计，包含没有事件的日期。 */
public record AuditSummary(
        long todayOperations,   // 统计截止日的事件总数，包含成功、拒绝和失败
        long activeActors,      // 截止日有审计事件的去重账号数，不计未识别身份的事件
        long blockedOperations, // 截止日被拒绝的事件数，只统计 DENIED
        String timeZone,        // 自然日统计采用的时区，当前为 Asia/Shanghai
        LocalDate from,         // 七日窗口首日，包含当天
        LocalDate through,      // 七日窗口末日，也是首页今日数据的统计日期
        List<AuditDay> days     // 按日期从早到晚排列的七天明细，无事件的日期各项为零
) {}
