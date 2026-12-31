-- 仅已完成的批次重载本机原件时退避。默认值保持旧批次原有状态，不改变既有外发许可。
-- 这里不能复用 updated_at，外发中断的超时时间由该字段独立判断。
ALTER TABLE file_search_state
    ADD COLUMN reload_failures TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '本批次重载遇到临时读取失败的连续次数，等待重试时为 1 至 3',
    ADD COLUMN reload_after DATETIME(6) NULL COMMENT '最早允许再次读取本机原件的时间，UTC。无重试计划时为空',
    ADD CONSTRAINT ck_search_reload_delay CHECK (
        (reload_failures=0 AND reload_after IS NULL)
        OR (state='READY' AND reload_failures BETWEEN 1 AND 3 AND reload_after IS NOT NULL)
    );
