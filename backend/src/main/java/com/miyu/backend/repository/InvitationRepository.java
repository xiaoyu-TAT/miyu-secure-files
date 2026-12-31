package com.miyu.backend.repository;

import com.miyu.backend.pojo.vo.InvitationNotice;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 收件人只看到仍能发起领取的站内邀请。总数与明细使用相同条件，既不读取口令摘要，也不提供文件名。
 * 为避免每条邀请重复检查权限，先单独取受托分享的最小授权线索，再由业务层批量排除中途失权记录。
 */
@Repository
@Profile("mysql")
public class InvitationRepository {
    private final JdbcClient db;
    public InvitationRepository(JdbcClient db) { this.db=db; }

    private static final String FROM = """
            FROM file_share_invitations i JOIN file_shares s ON s.id=i.share_id
            JOIN accounts a ON a.id=s.creator_id JOIN file_entries f ON f.id=s.file_id
            WHERE i.invitee_id=:actor AND i.revoked_at IS NULL AND s.inbox_enabled AND s.revoked_at IS NULL
                AND s.expires_at>:now AND (s.max_access_count IS NULL OR s.used_access_count<s.max_access_count)
                AND f.current_version_id=s.confirmed_version_id AND f.state='ACTIVE' AND f.security_level<>'RESTRICTED'
                AND (f.retention_until IS NULL OR f.retention_until>:now) AND a.status='ACTIVE'
                AND EXISTS(SELECT 1 FROM account_roles ar JOIN role_permissions rp ON rp.role_id=ar.role_id
                    WHERE ar.account_id=a.id AND rp.permission_code='MANAGE_FILES')
            """;

    public record Delegate(UUID share, UUID creator, UUID file, boolean download, LocalDateTime start) {}

    public List<Delegate> delegated(UUID actor, LocalDateTime now) {
        return db.sql("SELECT s.id,s.creator_id,s.file_id,s.permission,s.created_at " + FROM + " AND f.owner_id<>s.creator_id")
                .param("actor",text(actor)).param("now",now).query((r,n) -> new Delegate(id(r,"id"),id(r,"creator_id"),
                        id(r,"file_id"),"DOWNLOAD".equals(r.getString("permission")),r.getObject("created_at",LocalDateTime.class))).list();
    }

    /** 只有委托分享存在授权空档时才绑定排除集。单个 JSON 参数避免大批过期分享耗尽 SQL 的参数个数。 */
    public Page<InvitationNotice> list(UUID actor, LocalDateTime now, List<UUID> omitted, int page, int size, boolean countOnly) {
        String from=FROM;
        var args=new HashMap<String,Object>();
        args.put("actor",text(actor));
        args.put("now",now);
        if (!omitted.isEmpty()) {
            from+="""
                    AND s.id NOT IN (SELECT excluded.id FROM JSON_TABLE(:excluded,'$[*]'
                        COLUMNS(id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PATH '$')) excluded)
                    """;
            args.put("excluded",tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(omitted));
        }
        if (countOnly) {
            long total=db.sql("SELECT COUNT(*) "+from).params(args).query(Long.class).single();
            return new Page<>(List.of(),page,size,total);
        }
        // 收件人看到最晚仍可领取的时间。只在查询投影取早，所有者改期或取消时保留原分享期限。
        return paged(db,"""
                SELECT s.id,a.display_name,a.member_number,s.created_at,
                    CASE WHEN f.retention_until < s.expires_at THEN f.retention_until ELSE s.expires_at END AS expires_at,
                    s.permission,
                    s.password_hash IS NOT NULL AS password_required
                """,from,"s.created_at DESC,s.id",args,page,size,(r,n) ->
                new InvitationNotice(id(r,"id"),r.getString("display_name"),User.code(r.getLong("member_number")),
                        instant(r,"created_at"),instant(r,"expires_at"),r.getString("permission"),r.getBoolean("password_required")));
    }
}
