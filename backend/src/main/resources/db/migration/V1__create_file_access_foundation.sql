-- 密屿首条文件授权链路的关系结构。业务主键使用不透明 UUID 字符串，时间以 UTC 写入。
CREATE TABLE departments (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    name VARCHAR(150) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE accounts (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    department_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    username VARCHAR(100) NOT NULL,
    display_name VARCHAR(150) NOT NULL,
    email VARCHAR(254) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    status ENUM('ACTIVE', 'DISABLED', 'LOCKED') NOT NULL,
    must_change_password BOOLEAN NOT NULL DEFAULT FALSE,
    last_login_at DATETIME(6),
    CONSTRAINT uq_account_email UNIQUE (email),
    CONSTRAINT uq_account_username UNIQUE (username),
    CONSTRAINT fk_account_department FOREIGN KEY (department_id) REFERENCES departments (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE roles (
    id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    name VARCHAR(100) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO roles (id, name) VALUES ('EMPLOYEE', '普通员工'), ('ADMIN', '系统管理员'), ('AUDITOR', '安全审计员');

CREATE TABLE account_roles (
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (account_id, role_id),
    CONSTRAINT fk_account_role_account FOREIGN KEY (account_id) REFERENCES accounts (id),
    CONSTRAINT fk_account_role_role FOREIGN KEY (role_id) REFERENCES roles (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 保留独立会话编号以便服务端撤销。只保存刷新凭证摘要，访问令牌本身不入库。
CREATE TABLE account_sessions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    refresh_token_hash BINARY(32) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6),
    CONSTRAINT uq_session_refresh_hash UNIQUE (refresh_token_hash),
    KEY ix_session_account (account_id, revoked_at),
    CONSTRAINT fk_session_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 文件登记保存所有者、部门和目录关系。指定申请人只形成申请资格，授权另存在 file_acl。
CREATE TABLE file_entries (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    parent_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    department_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    current_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    name VARCHAR(255) NOT NULL,
    kind ENUM('FILE', 'FOLDER') NOT NULL,
    security_level ENUM('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED') NOT NULL,
    state ENUM('ACTIVE', 'TRASHED', 'PURGED') NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY ix_files_owner_parent (owner_id, parent_id, state, name),
    KEY ix_files_parent (parent_id, state, name),
    CONSTRAINT fk_file_parent FOREIGN KEY (parent_id) REFERENCES file_entries (id),
    CONSTRAINT fk_file_owner FOREIGN KEY (owner_id) REFERENCES accounts (id),
    CONSTRAINT fk_file_department FOREIGN KEY (department_id) REFERENCES departments (id),
    CONSTRAINT fk_file_applicant FOREIGN KEY (request_applicant_id) REFERENCES accounts (id),
    CONSTRAINT ck_folder_without_content CHECK (kind = 'FILE' OR (current_version_id IS NULL AND request_applicant_id IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 正文放在私有存储，库中只有内部定位键、元数据和完整性摘要。唯一版本号由文件维度约束。
CREATE TABLE file_versions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    uploaded_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_number INT UNSIGNED NOT NULL,
    storage_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    media_type VARCHAR(127) NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 BINARY(32) NOT NULL,
    cipher_nonce VARBINARY(12),
    integrity_status ENUM('PENDING', 'VERIFIED', 'FAILED') NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT uq_file_version_id UNIQUE (file_id, id),
    CONSTRAINT uq_file_version_number UNIQUE (file_id, version_number),
    CONSTRAINT uq_file_storage_key UNIQUE (storage_key),
    CONSTRAINT fk_version_file FOREIGN KEY (file_id) REFERENCES file_entries (id),
    CONSTRAINT fk_version_uploader FOREIGN KEY (uploaded_by) REFERENCES accounts (id),
    CONSTRAINT ck_version_number CHECK (version_number > 0),
    CONSTRAINT ck_version_size CHECK (size_bytes >= 0),
    CONSTRAINT ck_version_nonce CHECK (cipher_nonce IS NULL OR OCTET_LENGTH(cipher_nonce) = 12)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 组合外键禁止把文件当前版本指向其他文件。上传事务先插入文件和首版，再更新指针。
ALTER TABLE file_entries ADD CONSTRAINT fk_file_current_version FOREIGN KEY (id, current_version_id)
    REFERENCES file_versions (file_id, id);

CREATE TABLE access_requests (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requested_download BOOLEAN NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status ENUM('PENDING', 'APPROVED', 'REJECTED') NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL,
    decided_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    decided_at DATETIME(6),
    decision_reason VARCHAR(500),
    -- MySQL 唯一索引允许多个 NULL。只为待审记录占用唯一位置，历史申请可以保留。
    pending_applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status = 'PENDING', applicant_id, NULL)) STORED,
    CONSTRAINT uq_access_request_pending UNIQUE (file_id, pending_applicant_id),
    CONSTRAINT uq_access_request_identity UNIQUE (file_id, applicant_id, id),
    KEY ix_access_request_applicant (applicant_id, created_at),
    KEY ix_access_request_queue (status, created_at),
    CONSTRAINT fk_request_file FOREIGN KEY (file_id) REFERENCES file_entries (id),
    CONSTRAINT fk_request_applicant FOREIGN KEY (applicant_id) REFERENCES accounts (id),
    CONSTRAINT fk_request_decider FOREIGN KEY (decided_by) REFERENCES accounts (id),
    CONSTRAINT ck_request_self_decision CHECK (decided_by IS NULL OR decided_by <> applicant_id),
    CONSTRAINT ck_request_decision CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_reason IS NULL)
        OR (status = 'APPROVED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)
        OR (status = 'REJECTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND decision_reason IS NOT NULL AND CHAR_LENGTH(TRIM(decision_reason)) > 0)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 第一条链路处理个人直接授权。审批来源可回溯，撤销保留原行，到期按读取时的服务端时间计算。
CREATE TABLE file_acl (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    granted_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_access_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    permissions JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6),
    CONSTRAINT uq_acl_request UNIQUE (source_access_request_id),
    KEY ix_acl_file_subject (file_id, subject_id, revoked_at, expires_at),
    CONSTRAINT fk_acl_file FOREIGN KEY (file_id) REFERENCES file_entries (id),
    CONSTRAINT fk_acl_subject FOREIGN KEY (subject_id) REFERENCES accounts (id),
    CONSTRAINT fk_acl_grantor FOREIGN KEY (granted_by) REFERENCES accounts (id),
    CONSTRAINT fk_acl_request_identity FOREIGN KEY (file_id, subject_id, source_access_request_id)
        REFERENCES access_requests (file_id, applicant_id, id),
    CONSTRAINT ck_acl_permissions CHECK (JSON_TYPE(permissions) = 'ARRAY' AND JSON_LENGTH(permissions) > 0),
    CONSTRAINT ck_acl_expiry CHECK (expires_at > created_at AND expires_at <= DATE_ADD(created_at, INTERVAL 30 DAY)),
    CONSTRAINT ck_acl_revocation CHECK (revoked_at IS NULL OR revoked_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 事件持久保留当时的关联编号，即使目标已清理或请求找不到目标也能追溯。避免依赖文件行的外键。
CREATE TABLE audit_events (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    category VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    outcome ENUM('SUCCESS', 'FAILURE', 'DENIED') NOT NULL,
    risk ENUM('LOW', 'MEDIUM', 'HIGH', 'CRITICAL') NOT NULL DEFAULT 'LOW',
    actor_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    subject_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    access_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    acl_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    reason_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    source_ip VARCHAR(45) CHARACTER SET ascii COLLATE ascii_bin,
    permissions JSON NOT NULL,
    expires_at DATETIME(6),
    occurred_at DATETIME(6) NOT NULL,
    KEY ix_audit_file (target_id, occurred_at),
    KEY ix_audit_access_request (access_request_id, occurred_at),
    KEY ix_audit_acl (acl_id, occurred_at),
    KEY ix_audit_request (request_id),
    KEY ix_audit_time (occurred_at, id),
    CONSTRAINT ck_audit_permissions CHECK (JSON_TYPE(permissions) = 'ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
