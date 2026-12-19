package com.miyu.backend.pojo.vo;

/** 内存中的 UTF-8 附件及不含表头的实际记录数。控制器只交付字节和计数，不序列化本对象。 */
public record AuditExport(byte[] content, int count) {}
