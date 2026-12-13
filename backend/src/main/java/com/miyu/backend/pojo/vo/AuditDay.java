package com.miyu.backend.pojo.vo;

import java.time.LocalDate;

/** 上海自然日内的成功、拒绝和失败次数。 */
public record AuditDay(LocalDate date, long success, long denied, long failure) {}
