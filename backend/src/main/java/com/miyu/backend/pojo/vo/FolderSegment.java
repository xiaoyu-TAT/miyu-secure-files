package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 仅向目录所有者返回的路径片段。根目录为虚拟入口，无数据库编号。 */
public record FolderSegment(UUID id, String name) {}
