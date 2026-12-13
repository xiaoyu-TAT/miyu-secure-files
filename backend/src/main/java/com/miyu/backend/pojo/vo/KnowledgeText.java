package com.miyu.backend.pojo.vo;

/** 知识库获准访问的版本与可选正文。仅复核引用时正文为空。 */
public record KnowledgeText(
        FileInfo file, // 通过访问校验的文件及版本信息
        String text    // 按需读取的 UTF-8 正文，只复核引用资格时为 null
) {}
