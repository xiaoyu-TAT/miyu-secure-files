package com.miyu.backend.pojo.vo;

/** 已获准交付的文件正文或预览页。控制器据此设置媒体类型、文件名与页码。 */
public record FilePayload(String name, String mediaType, byte[] body, Integer previewPage, Integer previewPages) {}
