-- 从成员出发计算提醒时，先按未撤销与截止时间缩小范围，再按文件合并有效动作。
-- 原有以文件为首列的索引继续用于打开具体文件时的鉴权。
CREATE INDEX ix_acl_subject_effective ON file_acl (subject_id, revoked_at, expires_at, file_id);
