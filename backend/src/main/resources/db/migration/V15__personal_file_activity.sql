-- 收藏和访问仅表现个人习惯。展示时始终重新关联文件和当前授权，审计记录不承担个人快捷入口的职责。
CREATE TABLE personal_file_activity (
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    favorite BOOLEAN NOT NULL DEFAULT FALSE,
    accessed_at DATETIME(6),
    PRIMARY KEY(account_id, file_id),
    KEY ix_personal_recent(account_id, accessed_at),
    KEY ix_personal_favorite(account_id, favorite),
    CONSTRAINT fk_activity_member FOREIGN KEY(account_id) REFERENCES accounts(id),
    CONSTRAINT fk_activity_file FOREIGN KEY(file_id) REFERENCES file_entries(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='成员个人收藏与最后成功正文访问';
