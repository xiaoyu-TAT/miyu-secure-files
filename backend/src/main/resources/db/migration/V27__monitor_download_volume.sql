-- 同账号但不同文件的下载也要串行观察，同一事务内对同一行做短暂写锁。
-- 不反过来锁定账号或其他文件，避免打破角色、文件、分享的既有加锁顺序。
CREATE TABLE download_monitors (
    actor_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    observed_at DATETIME(6) NOT NULL COMMENT '最近一次准备完成的下载，UTC'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按下载者串行统计的观察行，每个账号最多一行';

-- 使用当时的密级，不能在日后降级时改变已经发生的下载性质。旧审计不反推密级。
ALTER TABLE audit_events
    ADD COLUMN download_level ENUM('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') COMMENT '成功下载时的密级，历史版取该版与当前两者较严值',
    ADD KEY ix_download_window (actor_id, occurred_at, download_level);

-- 文件完整性按版本和原因合并。下载告警跨文件按账号合并，不能把同一版本的不同领取人算到一起。
ALTER TABLE security_alerts
    ADD COLUMN download_actor_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '触发批量下载复核的账号',
    ADD COLUMN window_seconds INT UNSIGNED COMMENT '本次触发的滚动观察区间秒数',
    ADD COLUMN download_count INT UNSIGNED COMMENT '区间内成功下载次数',
    MODIFY COLUMN live_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status IN ('OPEN','IN_PROGRESS') AND download_actor_id IS NULL,version_id,NULL)) STORED,
    ADD COLUMN live_downloader CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status IN ('OPEN','IN_PROGRESS'),download_actor_id,NULL)) STORED,
    ADD UNIQUE KEY uq_download_alert (live_downloader),
    ADD CONSTRAINT ck_download_measure CHECK ((download_actor_id IS NULL AND window_seconds IS NULL AND download_count IS NULL)
        OR (download_actor_id IS NOT NULL AND window_seconds IS NOT NULL AND download_count IS NOT NULL));
