-- 归档与销毁明确分成两步。审批只登记清理意图，不在审批事务中删除任何不可回滚的对象。
-- 申请快照保留归档时间，完成清理后 file_entries 按既有约束置 PURGED 并清空 archived_at。
CREATE TABLE destruction_reviews (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '整份归档文件',
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '申请时的当前版',
    version_count INT NOT NULL COMMENT '清单中的版本总数',
    total_bytes BIGINT NOT NULL COMMENT '全部版本明文字节数，与配额口径一致',
    archived_at DATETIME(6) NOT NULL COMMENT '原始归档时间，UTC',
    applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '申请时的归档所有者',
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '申请人本次操作编号，只用于提交去重',
    reason VARCHAR(300) NOT NULL COMMENT '销毁申请理由，不复制到审计',
    status ENUM('PENDING','REJECTED','QUEUED','FAILED','COMPLETED') NOT NULL DEFAULT 'PENDING'
        COMMENT '申请、驳回、已批准待清理、清理失败或已核对完成',
    requested_at DATETIME(6) NOT NULL COMMENT '申请时间，UTC',
    decided_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '有审批权且非申请人的办理人',
    decided_at DATETIME(6) COMMENT '作出决定的时间，UTC',
    rejection_reason VARCHAR(300) COMMENT '驳回时必填，其他状态不保存',
    attempt INT NOT NULL DEFAULT 0 COMMENT '批准后从 1 开始，同一次失败不重复重试',
    completed_at DATETIME(6) COMMENT '所有版本和索引都已清理的时间，UTC',
    open_file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status IN ('PENDING','QUEUED','FAILED'),file_id,NULL)) STORED
        COMMENT '同一归档同时只允许一张在办单',
    UNIQUE KEY uq_destruction_open (open_file_id),
    UNIQUE KEY uq_destruction_operation (applicant_id,operation_id),
    UNIQUE KEY uq_destruction_file (id,file_id),
    KEY ix_destruction_mine (applicant_id,requested_at,id),
    KEY ix_destruction_queue (status,requested_at,id),
    FOREIGN KEY (file_id,version_id) REFERENCES file_versions(file_id,id),
    FOREIGN KEY (applicant_id) REFERENCES accounts(id),
    FOREIGN KEY (decided_by) REFERENCES accounts(id),
    CHECK (version_count > 0 AND total_bytes >= 0 AND CHAR_LENGTH(TRIM(reason)) > 0),
    CHECK ((status='PENDING')=(decided_at IS NULL) AND (status='PENDING')=(decided_by IS NULL)),
    CHECK (decided_by IS NULL OR decided_by<>applicant_id),
    CHECK ((status='REJECTED')=(rejection_reason IS NOT NULL)),
    CHECK (rejection_reason IS NULL OR CHAR_LENGTH(TRIM(rejection_reason)) > 0),
    CHECK ((status='COMPLETED')=(completed_at IS NOT NULL)),
    CHECK (attempt >= 0 AND (status IN ('PENDING','REJECTED'))=(attempt=0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='归档销毁申请、批复和清理进度';

-- 清单由服务端在文件锁内冻结，不接受浏览器指定对象。组合外键保证申请与版本属于同一文件。
-- 独立的开始、确认两次记录用于恢复“物理删除已生效，但确认进度尚未提交”的中断。
CREATE TABLE destruction_items (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属销毁申请',
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '归档文件编号',
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '清单中的版本',
    storage_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '精确对象编号，仅供服务端核对',
    storage_backend VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '该版写入时的存储位置',
    size_bytes BIGINT NOT NULL COMMENT '该版本明文字节数',
    started_at DATETIME(6) COMMENT '已确认对象存在并准备清理的时间，UTC',
    cleared_at DATETIME(6) COMMENT '确认该对象已不在受管存储的时间，UTC',
    PRIMARY KEY (review_id,version_id),
    KEY ix_destruction_remaining (review_id,cleared_at,version_id),
    FOREIGN KEY (review_id,file_id) REFERENCES destruction_reviews(id,file_id),
    FOREIGN KEY (file_id,version_id) REFERENCES file_versions(file_id,id),
    CHECK (storage_backend IN ('LOCAL','MINIO') AND size_bytes >= 0),
    CHECK (cleared_at IS NULL OR started_at IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按版本冻结的清理范围及实际进度';

ALTER TABLE audit_events
    ADD COLUMN destruction_review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '销毁申请编号，拒绝未知目标时可空',
    ADD KEY ix_audit_destruction (destruction_review_id,occurred_at);
