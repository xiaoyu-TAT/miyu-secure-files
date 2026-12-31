-- 级别判断只留类型和模型标识。原文件中的匹配内容禁止进入任务、审计和通知。
-- 旧版本没有可验证的模型结果，全部保持 NULL。降级仅改变文件当前密级，不改写入时的确认记录。
ALTER TABLE file_versions
    ADD COLUMN saved_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') COMMENT '保存这一版时确认的密级',
    ADD COLUMN suggested_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') COMMENT '本机分级建议，未分析时为空',
    ADD COLUMN level_reasons JSON COMMENT '依据或不可分析原因的固定代码',
    ADD COLUMN level_confidence TINYINT UNSIGNED COMMENT '模型相似度百分数，规则单独命中时为空',
    ADD COLUMN level_model VARCHAR(50) COMMENT '本机模型版本',
    ADD CONSTRAINT ck_level_confidence CHECK (level_confidence IS NULL OR level_confidence <= 100);

-- 旧分享继续使用原始入口，不因升级自动出现在站内。站内入口也要实时核验当前账号和有效资格。
ALTER TABLE file_shares
    ADD COLUMN inbox_enabled BOOLEAN NOT NULL DEFAULT FALSE COMMENT '本次分享允许指定成员在站内查到领取入口',
    MODIFY COLUMN revocation_reason ENUM('MANUAL','CREATOR_PERMISSION_LOST','VERSION_CHANGED','FILE_TRASHED',
        'LEVEL_RAISED','FILE_ARCHIVED') COMMENT '整体分享不可复活的终止原因';
ALTER TABLE file_share_invitations
    ADD KEY ix_member_invitations (invitee_id, revoked_at, share_id);

-- 申请中的分享参数不可编辑。只有审批通过事务才生成 file_shares 记录和正式邀请。
-- 口令只保存编码校验值，结束审批时清除待审表副本，结果记录仅保留是否需要口令。
CREATE TABLE file_reviews (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    kind ENUM('SHARE','DOWNGRADE') NOT NULL,
    status ENUM('PENDING','APPROVED','REJECTED','WITHDRAWN','CLOSED','EXPIRED') NOT NULL DEFAULT 'PENDING',
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    security_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') NOT NULL,
    target_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL') COMMENT '降级申请的目标密级',
    reason VARCHAR(500) NOT NULL COMMENT '办理用途，仅申请人和有资格的负责人可查看',
    permission ENUM('PREVIEW','DOWNLOAD'),
    expires_at DATETIME(6),
    max_access_count INT UNSIGNED,
    watermark BOOLEAN NOT NULL DEFAULT FALSE,
    password_required BOOLEAN NOT NULL DEFAULT FALSE,
    password_hash VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    decided_at DATETIME(6),
    decided_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    decision_comment VARCHAR(500),
    share_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    live_downgrade CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(kind='DOWNGRADE' AND status='PENDING',file_id,NULL)) STORED,
    UNIQUE KEY uq_review_operation (applicant_id, operation_id),
    UNIQUE KEY uq_review_share (share_id),
    UNIQUE KEY uq_review_downgrade (live_downgrade),
    KEY ix_review_file (file_id, status, applicant_id),
    KEY ix_expiring_reviews (status, expires_at, id),
    KEY ix_pending_reviews (status, created_at, id),
    KEY ix_my_reviews (applicant_id, created_at, id),
    KEY ix_review_updates (applicant_id, decided_at),
    FOREIGN KEY (file_id, version_id) REFERENCES file_versions(file_id, id),
    FOREIGN KEY (applicant_id) REFERENCES accounts(id),
    FOREIGN KEY (decided_by) REFERENCES accounts(id),
    FOREIGN KEY (share_id) REFERENCES file_shares(id),
    CHECK (kind='SHARE' AND security_level='CONFIDENTIAL' AND target_level IS NULL AND permission IS NOT NULL
            AND expires_at IS NOT NULL AND expires_at>created_at
        OR kind='DOWNGRADE' AND target_level IS NOT NULL AND permission IS NULL AND expires_at IS NULL),
    CHECK (status<>'EXPIRED' OR (kind='SHARE' AND decided_at=expires_at)),
    CHECK ((status='PENDING') = (decided_at IS NULL)),
    CHECK ((kind='SHARE' AND status='APPROVED') = (share_id IS NOT NULL)),
    CHECK (status NOT IN ('APPROVED','REJECTED') OR (decided_by IS NOT NULL AND decided_by<>applicant_id)),
    CHECK ((password_hash IS NOT NULL) = (password_required AND status='PENDING'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='机密分享及文件降级的不可变申请范围与批复';

CREATE TABLE file_review_invitees (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    invitee_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (review_id, invitee_id),
    FOREIGN KEY (review_id) REFERENCES file_reviews(id),
    FOREIGN KEY (invitee_id) REFERENCES accounts(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='待审批的指定成员清单，不具备领取能力';

ALTER TABLE audit_events
    ADD COLUMN file_review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '关联的分享或降级审批编号',
    ADD KEY ix_audit_file_review (file_review_id, occurred_at);
