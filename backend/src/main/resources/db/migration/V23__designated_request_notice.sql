-- 只给升级后由上传者明确指定的首次交接设置待办。旧文件即使留有指定申请人，也不补发通知。
-- 待办只用于工作台导航。申请资格仍以 request_applicant_id 和当前角色为准，正文访问仍查直接授权。
-- 布尔标记与文件共用一把行锁，避免另建消息副本后在换版、回收或回滚时出现两套状态。
ALTER TABLE file_entries
    ADD COLUMN request_notice_pending BOOLEAN NOT NULL DEFAULT FALSE COMMENT '仍待指定成员首次申请的站内交接，结束后不随撤权或恢复重发',
    ADD INDEX ix_file_request_notice (request_applicant_id, request_notice_pending, created_at DESC, id ASC);
