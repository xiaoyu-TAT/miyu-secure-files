-- 未设置保留期的文件不参与归档。归档保留历史版本、密文及配额占用，不进入回收站。
ALTER TABLE file_entries
    MODIFY COLUMN state ENUM('ACTIVE','TRASHED','PURGED','ARCHIVED') NOT NULL DEFAULT 'ACTIVE' COMMENT '文件或目录生命周期',
    ADD COLUMN retention_until DATETIME(6) COMMENT '协作保留截止时间，UTC，到达即停止普通使用',
    ADD COLUMN retention_revision INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '保留计划的修订号，防止旧页面覆盖',
    ADD COLUMN archived_at DATETIME(6) COMMENT '完成归档的时间，UTC',
    ADD KEY ix_file_retention (state, retention_until, id),
    ADD KEY ix_owner_archive (owner_id, state, archived_at, id),
    ADD CONSTRAINT ck_archive_state CHECK ((state='ARCHIVED') = (archived_at IS NOT NULL)),
    ADD CONSTRAINT ck_archive_retention CHECK (state<>'ARCHIVED' OR (kind='FILE' AND retention_until IS NOT NULL));
