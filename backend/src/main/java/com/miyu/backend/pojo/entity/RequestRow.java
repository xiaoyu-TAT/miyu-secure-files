package com.miyu.backend.pojo.entity;

import java.util.UUID;

/** 审批前后两次核对的申请记录，避免并发重复批复。 */
public record RequestRow(UUID file, UUID applicant, boolean view, boolean download, String status) {}
