package com.miyu.backend.pojo.entity;

import com.miyu.backend.pojo.vo.FileInfo;
import java.util.UUID;

/** 文件行锁内读取的当前版本和指定申请人。 */
public record FileRow(FileInfo info, UUID applicant) {}
