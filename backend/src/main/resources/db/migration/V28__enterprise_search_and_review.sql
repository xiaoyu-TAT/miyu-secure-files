-- 本机只登记索引版本、处理进度和加密向量。原文、问题、回答、模型凭据均不进入这两张表。
-- 文件行是所有变更的首个业务锁。重建改变 generation，旧的响应和排队任务均无法写回。
CREATE TABLE file_search_state (
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    security_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') NOT NULL,
    policy VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state ENUM('QUEUED','READY','NO_TEXT','FAILED') NOT NULL DEFAULT 'QUEUED',
    part_count INT UNSIGNED NOT NULL DEFAULT 0,
    eligibility VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'NOT_READY',
    embedding ENUM('NONE','WAITING','RUNNING','READY','FAILED') NOT NULL DEFAULT 'NONE',
    vector_blob MEDIUMBLOB COMMENT '带随机数和认证标签的本机向量，不含正文',
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_search_generation (generation),
    KEY ix_index_jobs (state,updated_at),
    KEY ix_vector_jobs (embedding,updated_at),
    CONSTRAINT fk_search_file FOREIGN KEY (file_id) REFERENCES file_entries(id),
    CONSTRAINT fk_search_version FOREIGN KEY (version_id) REFERENCES file_versions(id),
    CONSTRAINT ck_vector_storage CHECK ((embedding='READY')=(vector_blob IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='企业文件当前正文检索批次';

-- 一次许可只覆盖一个确定版本、一次处理、一档密级及明确的提供商和处理规则。
-- 审批历史与可删的本机索引分离。结束时保留记录，不得再次激活。
CREATE TABLE file_ai_reviews (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sha256 BINARY(32) NOT NULL,
    security_level ENUM('PUBLIC','INTERNAL') NOT NULL,
    policy VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason VARCHAR(300) NOT NULL,
    status ENUM('PENDING','APPROVED','EXPIRED','REJECTED','WITHDRAWN','CLOSED') NOT NULL DEFAULT 'PENDING',
    requested_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    decided_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    decided_at DATETIME(6),
    rejection_reason VARCHAR(300),
    ended_at DATETIME(6),
    active_file CHAR(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS
        (CASE WHEN status IN ('PENDING','APPROVED') THEN file_id ELSE NULL END) STORED,
    UNIQUE KEY uq_ai_operation (applicant_id,operation_id),
    UNIQUE KEY uq_ai_active (active_file),
    KEY ix_ai_file (file_id,status),
    KEY ix_ai_queue (status,expires_at),
    KEY ix_ai_mine (applicant_id,requested_at),
    CONSTRAINT fk_ai_file FOREIGN KEY (file_id) REFERENCES file_entries(id),
    CONSTRAINT fk_ai_version FOREIGN KEY (version_id) REFERENCES file_versions(id),
    CONSTRAINT fk_ai_applicant FOREIGN KEY (applicant_id) REFERENCES accounts(id),
    CONSTRAINT fk_ai_decider FOREIGN KEY (decided_by) REFERENCES accounts(id),
    CONSTRAINT ck_ai_decider CHECK (decided_by IS NULL OR decided_by<>applicant_id),
    CONSTRAINT ck_ai_expiry CHECK (expires_at>requested_at AND expires_at<=DATE_ADD(requested_at,INTERVAL 30 DAY))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按文件版本独立审批的模型处理范围';

-- 一笔审批可能跨越数次调度，不可借用直接 ACL 的申请编号。
ALTER TABLE audit_events
    ADD COLUMN ai_review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '企业文件外发申请编号',
    ADD KEY ix_audit_ai_review (ai_review_id, occurred_at);
