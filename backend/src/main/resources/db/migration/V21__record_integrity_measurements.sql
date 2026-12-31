-- 升级前只能创建当前版本校验。旧任务保留这种语义，不用登记摘要追填过去未记录的实测值。
ALTER TABLE integrity_checks
    ADD COLUMN historical BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否明确指定历史版本复检，换版不使此任务失效',
    ADD COLUMN expected_sha256 BINARY(32) NULL COMMENT '执行任务时的登记摘要，未执行或旧任务从版本登记值读取',
    ADD COLUMN actual_sha256 BINARY(32) NULL COMMENT '对本次通过认证的明文计算的摘要，未测得或旧任务为空',
    ADD INDEX ix_file_pending_checks (file_id, status, id);
