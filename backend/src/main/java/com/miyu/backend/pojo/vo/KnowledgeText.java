package com.miyu.backend.pojo.vo;

/** 知识库获准访问的版本与可选正文。仅复核引用时正文为空。 */
public record KnowledgeText(FileInfo file, String text) {}
