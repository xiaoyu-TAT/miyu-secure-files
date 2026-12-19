-- 每个版本独立保留最近的确切结论。发起复检不会抹掉已验证或损坏状态。
ALTER TABLE file_versions ADD COLUMN last_checked_at DATETIME(6) COMMENT '最近完成校验的 UTC 时间';
ALTER TABLE audit_events
    ADD COLUMN check_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN alert_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD INDEX ix_audit_check (check_id), ADD INDEX ix_audit_alert (alert_id);

-- 每个版本只允许一项待执行操作。执行中数据库事务中断会回滚，任务可由后续进程继续处理。
CREATE TABLE integrity_checks (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requested_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status ENUM('PENDING','VERIFIED','FAILED','UNAVAILABLE','SUPERSEDED') NOT NULL DEFAULT 'PENDING',
    attempts TINYINT UNSIGNED NOT NULL DEFAULT 0,
    reason_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    alert_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    created_at DATETIME(6) NOT NULL,
    run_after DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    waiting_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status='PENDING', version_id, NULL)) STORED,
    UNIQUE KEY uq_waiting_version (waiting_version),
    KEY ix_due_checks (status, run_after),
    KEY ix_last_check (version_id, created_at),
    CONSTRAINT fk_check_version FOREIGN KEY(file_id, version_id) REFERENCES file_versions(file_id, id),
    CONSTRAINT fk_check_actor FOREIGN KEY(requested_by) REFERENCES accounts(id),
    CHECK ((status='PENDING') = (finished_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按指定版本排队的文件完整性校验';

CREATE TABLE security_alerts (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    check_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    reason_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    risk ENUM('MEDIUM','HIGH','CRITICAL') NOT NULL,
    status ENUM('OPEN','IN_PROGRESS','RESOLVED','IGNORED') NOT NULL DEFAULT 'OPEN',
    occurrences INT UNSIGNED NOT NULL DEFAULT 1,
    revision INT UNSIGNED NOT NULL DEFAULT 1,
    occurred_at DATETIME(6) NOT NULL,
    latest_at DATETIME(6) NOT NULL,
    handled_at DATETIME(6),
    handled_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    resolution VARCHAR(500),
    live_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status IN ('OPEN','IN_PROGRESS'), version_id, NULL)) STORED,
    UNIQUE KEY uq_live_alert (live_version, reason_code),
    KEY ix_alert_status (status, latest_at),
    CONSTRAINT fk_alert_version FOREIGN KEY(file_id, version_id) REFERENCES file_versions(file_id, id),
    CONSTRAINT fk_alert_check FOREIGN KEY(check_id) REFERENCES integrity_checks(id),
    CONSTRAINT fk_alert_handler FOREIGN KEY(handled_by) REFERENCES accounts(id),
    CHECK (status='OPEN' OR (handled_at IS NOT NULL AND handled_by IS NOT NULL AND resolution IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='版本告警及最新人工处置';
