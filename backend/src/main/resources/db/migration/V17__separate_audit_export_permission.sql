-- 审计导出独立于在线查阅。旧事件字段留空，无需改写历史事件。
ALTER TABLE audit_events
    ADD COLUMN export_rows INT UNSIGNED NULL COMMENT '成功导出的数据行数，不含表头',
    ADD COLUMN export_filters JSON NULL COMMENT '导出时选用的条件维度，不存实际输入',
    ADD CONSTRAINT ck_audit_export_rows CHECK (export_rows IS NULL OR
        (action='AUDIT_EXPORT' AND outcome='SUCCESS' AND export_rows<=10000)),
    ADD CONSTRAINT ck_audit_export_filters CHECK (export_filters IS NULL OR
        (action='AUDIT_EXPORT' AND JSON_TYPE(export_filters)='ARRAY'));

ALTER TABLE role_permissions
    DROP CHECK ck_role_permission_code,
    ADD CONSTRAINT ck_role_permission_code CHECK (permission_code IN (
        'MANAGE_FILES','UPLOAD_FILES','REQUEST_ACCESS','APPROVE_ACCESS','VIEW_AUDIT','EXPORT_AUDIT',
        'USE_KNOWLEDGE','MANAGE_KNOWLEDGE','MANAGE_ROLES'
    ));

-- 仅给仍具有审计查阅能力的两个专职角色开启导出，不恢复已撤掉的查阅权。
-- 提升版本，让升级前打开的旧配置页面不能覆盖新选项。
START TRANSACTION;
INSERT INTO role_permissions (role_id, permission_code)
    SELECT role_id, 'EXPORT_AUDIT' FROM role_permissions
    WHERE role_id IN ('AUDITOR','SUPER_ADMIN') AND permission_code='VIEW_AUDIT';
UPDATE roles r JOIN role_permissions p ON p.role_id=r.id AND p.permission_code='EXPORT_AUDIT'
    SET r.policy_version=r.policy_version+1;
COMMIT;
