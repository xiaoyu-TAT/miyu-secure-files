-- 保留已有账号、会话及所有权。将合成申请账号独立出来，其他已有普通员工沿用 EMPLOYEE。
ALTER TABLE roles ADD COLUMN policy_version BIGINT NOT NULL DEFAULT 1 COMMENT '角色授权与菜单配置的乐观锁版本';
UPDATE roles SET name = CASE id WHEN 'EMPLOYEE' THEN '资料专员' WHEN 'ADMIN' THEN '授权主管'
    WHEN 'AUDITOR' THEN '审计分析员' ELSE name END WHERE id IN ('EMPLOYEE','ADMIN','AUDITOR');
INSERT INTO roles (id,name) VALUES ('COLLABORATOR','协作成员'),('SUPER_ADMIN','平台管理员');
UPDATE account_roles ar JOIN accounts a ON a.id = ar.account_id SET ar.role_id = 'COLLABORATOR'
    WHERE a.id = '00000000-0000-4000-8000-000000000012' AND a.email = 'applicant@miyu.example' AND ar.role_id = 'EMPLOYEE';
-- 仅迁移系统生成的旧显示名，保留后来修改的名称、密码及账号状态。
UPDATE accounts SET display_name = '资料专员' WHERE id = '00000000-0000-4000-8000-000000000011'
    AND email = 'owner@miyu.example' AND display_name = '上传员工';
UPDATE accounts SET display_name = '协作成员' WHERE id = '00000000-0000-4000-8000-000000000012'
    AND email = 'applicant@miyu.example' AND display_name = '申请员工';
UPDATE accounts SET display_name = '授权主管' WHERE id = '00000000-0000-4000-8000-000000000013'
    AND email = 'admin@miyu.example' AND display_name = '审批管理员';
UPDATE accounts SET display_name = '审计分析员' WHERE id = '00000000-0000-4000-8000-000000000014'
    AND email = 'auditor@miyu.example' AND display_name = '安全审计员';

CREATE TABLE role_permissions (
    role_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '角色代码',
    permission_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端功能权限',
    PRIMARY KEY (role_id, permission_code),
    FOREIGN KEY (role_id) REFERENCES roles(id),
    CHECK (permission_code IN ('MANAGE_FILES','APPROVE_ACCESS','VIEW_AUDIT','USE_KNOWLEDGE','MANAGE_KNOWLEDGE','MANAGE_ROLES')),
    CHECK (permission_code <> 'MANAGE_ROLES' OR role_id = 'SUPER_ADMIN')
) ENGINE=InnoDB COMMENT='角色可以执行的业务功能，文件及知识库数据范围另行判断';

CREATE TABLE role_menus (
    role_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '角色代码',
    menu_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '工作台菜单入口',
    PRIMARY KEY (role_id, menu_code),
    FOREIGN KEY (role_id) REFERENCES roles(id),
    CHECK (menu_code IN ('FILES','SHARES','APPROVALS','AUDIT_OVERVIEW','AUDIT_EVENTS','AUDIT_DENIED','TEAM_KNOWLEDGE','CAMPUS_KNOWLEDGE','ROLE_SETTINGS')),
    CHECK (menu_code <> 'ROLE_SETTINGS' OR role_id = 'SUPER_ADMIN')
) ENGINE=InnoDB COMMENT='角色可见的导航菜单';

INSERT INTO role_permissions (role_id,permission_code)
    SELECT id,'MANAGE_FILES' FROM roles WHERE id IN ('EMPLOYEE','COLLABORATOR','ADMIN','SUPER_ADMIN')
    UNION ALL SELECT id,'USE_KNOWLEDGE' FROM roles WHERE id IN ('EMPLOYEE','COLLABORATOR','ADMIN','SUPER_ADMIN')
    UNION ALL SELECT id,'APPROVE_ACCESS' FROM roles WHERE id IN ('ADMIN','SUPER_ADMIN')
    UNION ALL SELECT id,'VIEW_AUDIT' FROM roles WHERE id IN ('ADMIN','AUDITOR','SUPER_ADMIN')
    UNION ALL SELECT id,'MANAGE_KNOWLEDGE' FROM roles WHERE id IN ('ADMIN','SUPER_ADMIN')
    UNION ALL SELECT 'SUPER_ADMIN','MANAGE_ROLES';

INSERT INTO role_menus (role_id,menu_code)
    SELECT role_id,'FILES' FROM role_permissions WHERE permission_code = 'MANAGE_FILES'
    UNION ALL SELECT role_id,'SHARES' FROM role_permissions WHERE permission_code = 'MANAGE_FILES'
    UNION ALL SELECT role_id,'APPROVALS' FROM role_permissions WHERE permission_code = 'APPROVE_ACCESS'
    UNION ALL SELECT role_id,'AUDIT_OVERVIEW' FROM role_permissions WHERE permission_code = 'VIEW_AUDIT'
    UNION ALL SELECT role_id,'AUDIT_EVENTS' FROM role_permissions WHERE permission_code = 'VIEW_AUDIT'
    UNION ALL SELECT role_id,'AUDIT_DENIED' FROM role_permissions WHERE permission_code = 'VIEW_AUDIT'
    UNION ALL SELECT role_id,'TEAM_KNOWLEDGE' FROM role_permissions WHERE permission_code = 'USE_KNOWLEDGE'
    UNION ALL SELECT role_id,'CAMPUS_KNOWLEDGE' FROM role_permissions WHERE permission_code = 'USE_KNOWLEDGE'
    UNION ALL SELECT 'SUPER_ADMIN','ROLE_SETTINGS';

ALTER TABLE audit_events
    ADD COLUMN policy_role_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin COMMENT '本次变更的角色代码',
    ADD COLUMN policy_version BIGINT COMMENT '已生效的角色配置版本',
    ADD COLUMN policy_menus JSON COMMENT '本次变更后授予角色的菜单，功能代码使用 permissions 列';
