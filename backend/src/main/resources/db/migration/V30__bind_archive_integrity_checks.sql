-- 归档复检必须由所有者重新明确发起。同一版本在归档前可能已有普通校验任务，
-- 既有记录保持 NULL，不能仅凭当前文件状态或两个时间的先后推断用户复检意图。
ALTER TABLE integrity_checks
    ADD COLUMN archive_snapshot DATETIME(6) NULL COMMENT '发起归档复检时对应的 archived_at，UTC。普通任务为空',
    ADD CONSTRAINT ck_check_archive_current CHECK (archive_snapshot IS NULL OR NOT historical);
