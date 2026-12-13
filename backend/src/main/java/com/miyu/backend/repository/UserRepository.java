package com.miyu.backend.repository;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.vo.User;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.id;

/** 查询在职账号、部门、当前角色及人员候选列表。文件写入前锁定所有者，串行核算配额。 */
@Repository
@Profile("mysql")
public class UserRepository {

    private final JdbcClient db;

    public UserRepository(JdbcClient db) {
        this.db = db;
    }

    public void lockOwner(UUID owner) {
        db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(owner.toString()).query(String.class).single();
    }

    public List<String> permissions(UUID account) {
        return RolePermissions.permissions(db, account);
    }

    public Account actor(UUID account) {
        UUID department = db.sql("SELECT department_id FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password")
                .param(account.toString()).query(String.class).optional().map(UUID::fromString)
                .orElseThrow(() -> new FileWorkflowException(401, "UNAUTHENTICATED"));
        return new Account(account, department, RolePermissions.permissions(db, account));
    }

    public boolean canReceiveGrant(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_FILES");
    }

    public boolean active(UUID account) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password)")
                .param(account.toString()).query(Boolean.class).single();
    }

    public List<User> people(UUID actor, String search, boolean applicants) {
        return db.sql("""
                SELECT a.id, a.display_name FROM accounts a WHERE a.status = 'ACTIVE' AND a.id <> ?
                    AND EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'MANAGE_FILES')
                    AND (NOT ? OR EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'REQUEST_ACCESS'))
                    AND (LOCATE(?, a.display_name) > 0 OR LOCATE(?, a.email) > 0)
                ORDER BY a.display_name, a.id LIMIT 20
                """).params(actor.toString(), applicants, search, search).query((r, n) -> new User(id(r, "id"), r.getString("display_name"))).list();
    }
}
