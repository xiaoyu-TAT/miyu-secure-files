package com.miyu.backend.pojo.vo;

import java.util.List;

/** 工作台分页结果。页码从 1 开始，total 按同一可见范围统计。 */
public record Page<T>(List<T> items, int page, int size, long total) {}
