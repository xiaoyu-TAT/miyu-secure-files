-- 原始条目标识和父指针在回收期间保留。路径快照用于原位置失效或被改名后的人工核对。
ALTER TABLE file_entries
    ADD COLUMN deleted_at DATETIME(6) COMMENT '回收时间，UTC',
    ADD COLUMN deleted_by CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN original_path TEXT COMMENT '回收时的个人目录快照',
    ADD KEY ix_owner_trash(owner_id, state, deleted_at),
    ADD CONSTRAINT fk_trash_actor FOREIGN KEY(deleted_by) REFERENCES accounts(id);
ALTER TABLE file_versions
    ADD COLUMN note VARCHAR(500) NOT NULL DEFAULT '' COMMENT '版本说明',
    ADD COLUMN restore_from_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN knowledge_paused BOOLEAN NOT NULL DEFAULT FALSE COMMENT '回收后旧知识来源不可自动生效',
    ADD CONSTRAINT fk_restored_version FOREIGN KEY(file_id, restore_from_id) REFERENCES file_versions(file_id, id);
ALTER TABLE file_shares MODIFY COLUMN revocation_reason
    ENUM('MANUAL','CREATOR_PERMISSION_LOST','VERSION_CHANGED','FILE_TRASHED') COMMENT '分享终止原因';
ALTER TABLE audit_events ADD COLUMN source_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin;
