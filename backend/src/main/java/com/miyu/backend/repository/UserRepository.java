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

    /** 按账号锁定文件所有者，直到上传事务结束，防止并发上传按相同剩余额度重复分配。 */
    public void lockOwner(UUID owner) {
        db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(owner.toString()).query(String.class).single();
    }

    /** 读取当前账号从各角色获得的功能权限并集。文件级授权由文件策略单独查询。 */
    public List<String> permissions(UUID account) {
        return RolePermissions.permissions(db, account);
    }

    /** 菜单只决定工作台展示范围。 */
    public List<String> menus(UUID account) {
        return RolePermissions.menus(db, account);
    }

    /** 按会话账号取得部门和当前权限。账号不存在、未启用或须先改密时返回 401。 */
    public Account actor(UUID account) {
        UUID department = db.sql("SELECT department_id FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password")
                .param(account.toString()).query(String.class).optional().map(UUID::fromString)
                .orElseThrow(() -> new FileWorkflowException(401, "UNAUTHENTICATED"));
        return new Account(account, department, RolePermissions.permissions(db, account));
    }

    /**
     * 角色调整会先排他锁住角色成员。审批与交接申请先取得同一账号的共享锁，再核对权限和菜单，
     * 避免等待文件锁时沿用已撤销的资格。不同文件上的操作可以共享同一账号锁。
     */
    public Account lockForAuthorization(UUID account) {
        db.sql("SELECT id FROM accounts WHERE id=? FOR SHARE").param(account.toString())
                .query(String.class).optional().orElseThrow(() -> new FileWorkflowException(401, "UNAUTHENTICATED"));
        return actor(account);
    }

    /** 检查被授权账号能否使用文件功能。审批时还需按申请动作复核文件范围。 */
    public boolean canReceiveGrant(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_FILES");
    }

    /** 检查账号已启用且无强制改密要求，供审批下载等动作时复核。 */
    public boolean active(UUID account) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password)")
                .param(account.toString()).query(Boolean.class).single();
    }

    /**
     * 按姓名、成员号或邮箱查找最多 20 个启用的文件用户，排除操作者本人，仅返回编号、姓名和公开成员号。
     * 选择申请人时额外要求具备申请功能，选择分享收件人时不作此要求。
     */
    public List<User> people(UUID actor, String search, boolean applicants) {
        return db.sql("""
                SELECT a.id, a.display_name, a.member_number FROM accounts a WHERE a.status = 'ACTIVE' AND a.id <> ?
                    AND EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'MANAGE_FILES')
                    AND (NOT ? OR EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'REQUEST_ACCESS'))
                    AND (LOCATE(?, a.display_name) > 0 OR LOCATE(?, a.email) > 0 OR a.member_number = ?)
                ORDER BY a.display_name, a.id LIMIT 20
                """).params(actor.toString(), applicants, search, search,
                    search.matches("[mM][0-9]{1,18}") ? Long.parseLong(search.substring(1)) : 0L)
                .query((r, n) -> new User(id(r, "id"), r.getString("display_name"), User.code(r.getLong("member_number")))).list();
    }
}
