package com.miyu.backend.pojo.vo;

/** 已获准交付的文件正文或预览页。控制器据此设置媒体类型、文件名与页码。 */
public record FilePayload(
        String name,          // 本次交付的文件名，分页预览时可为生成的图片名
        String mediaType,     // 载荷的媒体类型，下载时控制器统一按二进制附件交付
        byte[] body,          // 本次允许交付的字节，可能是原件，也可能是渲染后的一页
        Integer previewPage,  // 当前预览页码，未分页时为空
        Integer previewPages  // 可预览的总页数，未分页时为空
) {}
