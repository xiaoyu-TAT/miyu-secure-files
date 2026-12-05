-- 业务编号用于管理和审计。链接与短期凭证仅持久化摘要，分享口令仅保存密码哈希。
CREATE TABLE file_shares (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    creator_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    link_hash BINARY(32) NOT NULL,
    permission ENUM('PREVIEW', 'DOWNLOAD') NOT NULL,
    password_hash VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin,
    watermark BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    max_access_count INT UNSIGNED,
    used_access_count BIGINT UNSIGNED NOT NULL DEFAULT 0,
    revoked_at DATETIME(6),
    revocation_reason ENUM('MANUAL', 'CREATOR_PERMISSION_LOST'),
    UNIQUE KEY uk_file_share_link (link_hash),
    KEY ix_file_share_creator (creator_id, created_at, id),
    KEY ix_file_share_authority (file_id, creator_id, revoked_at),
    FOREIGN KEY (file_id) REFERENCES file_entries (id),
    FOREIGN KEY (creator_id) REFERENCES accounts (id),
    CHECK (expires_at > created_at AND expires_at <= DATE_ADD(created_at, INTERVAL 7 DAY)),
    CHECK (max_access_count IS NULL OR (max_access_count BETWEEN 1 AND 10000 AND used_access_count <= max_access_count)),
    CHECK ((revoked_at IS NULL) = (revocation_reason IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE file_share_invitations (
    share_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    invitee_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revoked_at DATETIME(6),
    PRIMARY KEY (share_id, invitee_id),
    FOREIGN KEY (share_id) REFERENCES file_shares (id),
    FOREIGN KEY (invitee_id) REFERENCES accounts (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE file_share_sessions (
    ticket_hash BINARY(32) PRIMARY KEY,
    share_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    invitee_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_session_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    KEY ix_share_session_expiry (expires_at),
    FOREIGN KEY (share_id, invitee_id) REFERENCES file_share_invitations (share_id, invitee_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE audit_events
    ADD COLUMN share_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin AFTER acl_id,
    ADD KEY ix_audit_share (share_id, occurred_at);
