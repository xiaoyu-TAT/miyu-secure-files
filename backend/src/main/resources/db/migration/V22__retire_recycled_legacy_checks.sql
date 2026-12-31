-- 旧版可能在调度前已完成回收和原地恢复。当前文件仍为 ACTIVE 且指向原版本，
-- 只能依据任务创建之后、同一文件同一版本成功回收的事件判断，不能按当前状态猜测。
-- 只用事务内 DML，不增加迁移账号权限。先锁定并更新符合条件的任务，重复回收只命中一次。
START TRANSACTION;
SET @retirement_batch = CONCAT('MIGRATION_', HEX(RANDOM_BYTES(16)));

-- 事务内用一次性标记区分本批记录，避免按时间戳反查时混入过去的终止任务。
-- 原尝试次数、调度时间、请求人及版本的完整性结论都保留，不读取原件或补填实测摘要。
UPDATE integrity_checks c
SET status='SUPERSEDED', reason_code=@retirement_batch, finished_at=UTC_TIMESTAMP(6)
WHERE c.status='PENDING' AND NOT c.historical
  AND EXISTS (
      SELECT 1 FROM audit_events e
      WHERE e.target_id=c.file_id AND e.version_id=c.version_id
        AND e.category='FILE' AND e.action='FILE_TRASHED' AND e.outcome='SUCCESS'
        AND e.occurred_at>c.created_at
  );

-- 每项任务使用独立的随机事件和请求编号。迁移没有用户会话，不冒用旧发起人或回收人的身份、
-- 来源地址、请求号或时间。先写审计，最后把批次标记换成业务原因，一并提交。
INSERT INTO audit_events(id,request_id,category,action,outcome,risk,actor_id,target_id,version_id,
                         check_id,reason_code,source_ip,permissions,occurred_at)
SELECT BIN_TO_UUID(UNHEX(INSERT(INSERT(HEX(RANDOM_BYTES(16)),13,1,'4'),17,1,
           HEX(8 | (ORD(RANDOM_BYTES(1)) & 3))))),
       BIN_TO_UUID(UNHEX(INSERT(INSERT(HEX(RANDOM_BYTES(16)),13,1,'4'),17,1,
           HEX(8 | (ORD(RANDOM_BYTES(1)) & 3))))),
       'FILE','FILE_CHECK_COMPLETED','SUCCESS','LOW',NULL,c.file_id,c.version_id,
       c.id,'FILE_TRASHED',NULL,JSON_ARRAY(),c.finished_at
FROM integrity_checks c
WHERE c.status='SUPERSEDED' AND c.reason_code=@retirement_batch;

UPDATE integrity_checks
SET reason_code='FILE_TRASHED'
WHERE status='SUPERSEDED' AND reason_code=@retirement_batch;
COMMIT;
