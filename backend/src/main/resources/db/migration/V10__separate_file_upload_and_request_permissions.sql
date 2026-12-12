-- MySQL 为 V9 的首个匿名 CHECK 生成 role_permissions_chk_1。为扩展后的代码清单显式命名；
-- 平台管理权限只属于 SUPER_ADMIN 的独立约束始终生效。
ALTER TABLE role_permissions
    DROP CHECK role_permissions_chk_1,
    ADD CONSTRAINT ck_role_permission_code CHECK (permission_code IN (
        'MANAGE_FILES','UPLOAD_FILES','REQUEST_ACCESS','APPROVE_ACCESS','VIEW_AUDIT',
        'USE_KNOWLEDGE','MANAGE_KNOWLEDGE','MANAGE_ROLES'
    ));

-- 升级前上传和提交申请是文件功能自带的操作。根据当时的实授权限迁移，保留自定义授权和已撤权状态。
-- 同一事务内更新版本，避免管理员在旧界面保存时意外清除新拆分的能力。
START TRANSACTION;
INSERT INTO role_permissions (role_id, permission_code)
    SELECT previous.role_id, actions.permission_code
    FROM role_permissions previous CROSS JOIN
        (SELECT 'UPLOAD_FILES' AS permission_code UNION ALL SELECT 'REQUEST_ACCESS') actions
    WHERE previous.permission_code = 'MANAGE_FILES';
UPDATE roles r JOIN role_permissions p ON p.role_id = r.id AND p.permission_code = 'MANAGE_FILES'
    SET r.policy_version = r.policy_version + 1;
COMMIT;
