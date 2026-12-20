-- 与新建工作台使用同一机构名称，只修正内置账号所在部门的旧默认名称。
UPDATE departments SET name = '湖南工商大学'
    WHERE id = '00000000-0000-4000-8000-000000000010' AND name = '湖南工商大学（校园演示）';

-- 只撤下旧入口。既有湖南工商大学菜单、功能权限和阅读成员均保持原状。
-- 使迁移前打开的角色编辑页失效，避免旧配置覆盖更新后的菜单。
UPDATE roles r JOIN role_menus m ON m.role_id = r.id AND m.menu_code = 'TEAM_KNOWLEDGE'
    SET r.policy_version = r.policy_version + 1;
DELETE FROM role_menus WHERE menu_code = 'TEAM_KNOWLEDGE';
ALTER TABLE role_menus
    DROP CHECK role_menus_chk_1,
    ADD CONSTRAINT ck_role_menu_code CHECK (menu_code IN (
        'FILES','SHARES','APPROVALS','AUDIT_OVERVIEW','AUDIT_EVENTS','AUDIT_DENIED',
        'CAMPUS_KNOWLEDGE','ROLE_SETTINGS'));

-- 旧资料登记只是指向文件版本的索引。按外键顺序清理索引，不动原件、授权、校方资料和审计。
-- 专用迁移账号没有 DROP TABLE 权限，保留空表并撤回应用授权，不扩大迁移权限。
DELETE FROM knowledge_demo_sources;
DELETE FROM knowledge_demo_members;
DELETE FROM knowledge_demo_scopes;
ALTER TABLE file_versions DROP COLUMN knowledge_paused;

-- 新库在首次 afterMigrate 前还没有旧授权，已有库则需要显式回收。
REVOKE IF EXISTS SELECT, INSERT ON miyu.knowledge_demo_sources FROM 'miyu_app'@'%';
REVOKE IF EXISTS SELECT, INSERT ON miyu.knowledge_demo_members FROM 'miyu_app'@'%';
REVOKE IF EXISTS SELECT, INSERT ON miyu.knowledge_demo_scopes FROM 'miyu_app'@'%';
