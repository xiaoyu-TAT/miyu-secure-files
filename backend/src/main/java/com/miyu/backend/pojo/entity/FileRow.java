package com.miyu.backend.pojo.entity;

import com.miyu.backend.pojo.vo.FileInfo;
import java.util.UUID;

/** 文件行锁内读取的当前版本和指定申请人。 */
public record FileRow(
        FileInfo info,  // 文件标识、当前版本、所有者和密级
        UUID applicant  // 文件所有者指定的可申请人 ID，未指定时为空。被指定本身不授予查看权
) {}
