package com.miyu.backend.pojo.vo;

import java.util.List;

/** 工作台分页结果。页码从 1 开始，total 按同一可见范围统计。 */
public record Page<T>(
        List<T> items, // 当前页的记录，T 表示具体业务类型，例如 FileView
        int page,      // 页码，第一页为 1
        int size,      // 请求的每页记录数，最后一页的实际数量可能更少
        long total     // 满足当前筛选和可见条件的总条数，用于计算总页数
) {}
