package com.miyu.backend.pojo.vo;

import java.time.LocalDate;

/** 上海自然日内的成功、拒绝和失败次数。 */
public record AuditDay(
        LocalDate date, // 按上海时区划分的统计日期
        long success,   // 当天执行成功的事件数
        long denied,    // 当天被服务端拒绝的事件数
        long failure    // 当天因执行失败而未完成的事件数
) {}
