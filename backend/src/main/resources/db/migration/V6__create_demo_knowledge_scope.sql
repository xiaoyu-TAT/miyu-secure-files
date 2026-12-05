-- 知识库的成员与文件授权分离。只能从登记的文件、版本和密级读取，换版须重新确认纳入范围。
CREATE TABLE knowledge_demo_scopes (
    id VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE knowledge_demo_members (
    scope_id VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (scope_id, account_id),
    FOREIGN KEY (account_id) REFERENCES accounts (id),
    FOREIGN KEY (scope_id) REFERENCES knowledge_demo_scopes (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE knowledge_demo_sources (
    scope_id VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_code VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approved_level ENUM('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED') NOT NULL,
    PRIMARY KEY (scope_id, source_code),
    UNIQUE KEY uk_knowledge_source_file (scope_id, file_id),
    FOREIGN KEY (file_id, version_id) REFERENCES file_versions (file_id, id),
    FOREIGN KEY (scope_id) REFERENCES knowledge_demo_scopes (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE audit_events
    ADD COLUMN knowledge_scope VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN knowledge_sources JSON,
    ADD CONSTRAINT ck_knowledge_audit_sources CHECK (knowledge_sources IS NULL OR JSON_TYPE(knowledge_sources) = 'ARRAY');
