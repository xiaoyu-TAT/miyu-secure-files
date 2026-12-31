package com.miyu.backend.search.engine;

/**
 * 同一轮正文处理中的一个片段。编号从 1 开始，位置只描述页、段、行等结构，
 * 不带文件名或工作表名。提取时含原文，只有本机内存检索可使用原词，展示和外发前须由 Redaction 脱敏。
 */
public record Part(int number, String location, String text) {
    public Part {
        if (number < 1 || location == null || location.isBlank() || text == null || text.isBlank()) {
            throw new IllegalArgumentException("片段缺少编号、位置或正文");
        }
    }

    /** 异常调试、集合打印不能顺带写出正文或从文件中读到的名称。 */
    @Override public String toString() {
        return "Part[number=" + number + "]";
    }
}
