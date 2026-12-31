-- 本机应用账号只访问业务表，无法读写 Flyway 历史或修改表结构。
GRANT SELECT ON miyu.departments TO 'miyu_app'@'%';
GRANT SELECT, UPDATE ON miyu.accounts TO 'miyu_app'@'%';
GRANT SELECT ON miyu.roles TO 'miyu_app'@'%';
GRANT SELECT ON miyu.account_roles TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.account_sessions TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.file_entries TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.file_versions TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.access_requests TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.file_acl TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.file_shares TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.file_share_invitations TO 'miyu_app'@'%';
GRANT SELECT, INSERT, DELETE ON miyu.file_share_sessions TO 'miyu_app'@'%';
GRANT SELECT, UPDATE ON miyu.hutb_kb_control TO 'miyu_app'@'%';
GRANT SELECT, INSERT, DELETE ON miyu.hutb_kb_members TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.hutb_kb_documents TO 'miyu_app'@'%';
GRANT SELECT, INSERT ON miyu.hutb_kb_versions TO 'miyu_app'@'%';

-- 审计在数据库授权层保持追加。业务账号无法 UPDATE 或 DELETE 审计事件。
GRANT SELECT, INSERT ON miyu.audit_events TO 'miyu_app'@'%';

-- 平台策略接口只维护角色配置，不能经业务账号修改账号角色归属或角色身份。
GRANT UPDATE (policy_version) ON miyu.roles TO 'miyu_app'@'%';
GRANT SELECT, INSERT, DELETE ON miyu.role_permissions TO 'miyu_app'@'%';
GRANT SELECT, INSERT, DELETE ON miyu.role_menus TO 'miyu_app'@'%';

-- 持久任务及告警保留处理历史，业务账号不能删除。
GRANT SELECT, INSERT, UPDATE ON miyu.integrity_checks TO 'miyu_app'@'%';
GRANT SELECT, INSERT, UPDATE ON miyu.security_alerts TO 'miyu_app'@'%';

GRANT SELECT, INSERT, UPDATE ON miyu.personal_file_activity TO 'miyu_app'@'%';

-- 回放旧版本时，高版本的新表尚未创建。只从固定授权和空操作中选择，不拼接任何用户输入。
-- 保持迁移和恢复后均重新授予所需的最小权限。已提交的审批收件人不允许修改或删除。
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='file_reviews'),
    'GRANT SELECT, INSERT, UPDATE ON miyu.file_reviews TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='file_review_invitees'),
    'GRANT SELECT, INSERT ON miyu.file_review_invitees TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='download_monitors'),
    'GRANT SELECT, INSERT, UPDATE ON miyu.download_monitors TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='file_search_state'),
    'GRANT SELECT, INSERT, UPDATE, DELETE ON miyu.file_search_state TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='file_ai_reviews'),
    'GRANT SELECT, INSERT, UPDATE ON miyu.file_ai_reviews TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='destruction_reviews'),
    'GRANT SELECT, INSERT, UPDATE ON miyu.destruction_reviews TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
SET @miyu_grant = IF(EXISTS(SELECT 1 FROM information_schema.tables
    WHERE table_schema='miyu' AND table_name='destruction_items'),
    'GRANT SELECT, INSERT, UPDATE (started_at,cleared_at) ON miyu.destruction_items TO ''miyu_app''@''%''', 'SELECT 1');
PREPARE miyu_grant_statement FROM @miyu_grant;
EXECUTE miyu_grant_statement;
DEALLOCATE PREPARE miyu_grant_statement;
