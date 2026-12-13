package com.miyu.backend.repository;

import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 合成演示账号的初始化操作。启动器仅在启用演示时用临时迁移连接创建本对象。
 * 不注册为常驻 Bean，避免将初始化权限和数据源带入日常请求的处理流程。
 */
public final class DemoAccountRepository {
    private final JdbcClient db;

    public DemoAccountRepository(DataSource dataSource) {
        this.db = JdbcClient.create(dataSource);
    }

    /** 识别已有的旧版演示账号，补建账号时沿用同一种命名方式。 */
    public boolean hasLegacyAccounts(String department) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM accounts WHERE department_id = ?
                  AND email IN ('owner@miyu.example','applicant@miyu.example','admin@miyu.example',
                                'auditor@miyu.example','superadmin@miyu.example'))
                """).param(department).query(Boolean.class).single();
    }

    /** 按固定编号初始化演示部门，重复启动时保留已有部门记录。 */
    public void ensureDepartment(String department, String name) {
        db.sql("INSERT IGNORE INTO departments (id, name) VALUES (?, ?)").params(department, name).update();
    }

    /** 仅替换迁移脚本中的默认角色名，保留用户后来设置的名称。 */
    public void renameDefaultRole(String role, String originalName, String newName) {
        db.sql("UPDATE roles SET name = ? WHERE id = ? AND name = ?").params(newName, role, originalName).update();
    }

    /** 按预设账号编号检查是否已初始化，避免重复创建或覆盖本机已有账号。 */
    public boolean exists(String id) {
        return db.sql("SELECT id FROM accounts WHERE id = ?").param(id).query(String.class).optional().isPresent();
    }

    /** 在同一个初始化事务内创建账号并赋予初始角色，避免留下缺少角色的账号。 */
    public void create(String id, String department, String user, String displayName, String email, String hash, String role) {
        db.sql("""
                INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')
                """).params(id, department, user, displayName, email, hash).update();
        db.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, role).update();
    }
}
