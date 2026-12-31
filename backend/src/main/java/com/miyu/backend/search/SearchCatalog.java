package com.miyu.backend.search;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.search.EnterpriseModels.Question;
import com.miyu.backend.storage.PrivateFileStorage.Backend;
import com.miyu.backend.utils.BusinessTime;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.search.EnterpriseModels.POLICY;
import static com.miyu.backend.search.SearchLifecycle.text;

/**
 * 读取边界。先从业务表确定本次允许的版本，再把批次交给本机检索引擎。
 * 未就绪、禁止外发的可读文件仍属于检索范围，不能在分流前剔除，否则混合问题会被送出。
 * 站内分享凭证不是持续的直接授权。Office 附件需同时有查看、下载资格才允许从正文中取段。
 */
@Repository
@Profile("mysql")
class SearchCatalog {
    private final JdbcClient db;
    private final BusinessTime time;

    SearchCatalog(JdbcClient db, BusinessTime time) {
        this.db=db;
        this.time=time;
    }

    /**
     * 原件、索引和当前许可均由同一条查询读取。权限编号用于捕捉中途撤回后再另授的情形。
     * 来源只供后台调度在锁内确认。当前进程未配置该来源时，版本仍在用户有权读取的范围内，
     * 不能从范围查询排除，否则本应只在本机处理的不完整范围可能被误判成可以外发。
     */
    record Row(UUID id, UUID version, UUID owner, String name, String level, int number, String media,
               Backend backend, String saved, String suggested, LocalDateTime retention, UUID generation, String state,
               int count, String eligibility, String embedding, UUID review, String approval,
               LocalDateTime expires, UUID view, UUID download, boolean ownerActive) {
        boolean approved() {
            return "APPROVED".equals(approval) && ownerActive && eligible()
                    && expires!=null && (retention==null || !expires.isAfter(retention));
        }
        boolean eligible() { return "READY".equals(state) && "ELIGIBLE".equals(eligibility) &&
                ordinary(level) && ordinary(saved) && ordinary(suggested); }
        /** 同一文件如在查询期间只有索引准备进度变化，允许交付仍属原授权的本地结果。 */
        Boundary boundary() { return new Boundary(id,version,owner,level,view,download); }
    }

    record Boundary(UUID id, UUID version, UUID owner, String level, UUID view, UUID download) {}
    static boolean ordinary(String level) { return "PUBLIC".equals(level)||"INTERNAL".equals(level); }

    private static final String ACTIVE = """
            f.kind='FILE' AND f.state='ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:now)
            AND v.integrity_status<>'FAILED'
            """;

    // 独立查询两种授权，不能要求二者来自同一份申请。按明确顺序选择有效依据，防止重复授权造成重复命中。
    private static final String COLUMNS = """
            SELECT f.id,f.owner_id,f.name,f.security_level,f.retention_until,v.id AS version_id,v.version_number,
                   v.media_type,v.storage_backend,v.saved_level,v.suggested_level,
                   s.generation,s.state,s.part_count,s.eligibility,s.embedding,
                   r.id AS review_id,r.status AS approval,r.expires_at,
                   EXISTS(SELECT 1 FROM accounts o JOIN account_roles ar ON ar.account_id=o.id
                           JOIN role_permissions rp ON rp.role_id=ar.role_id
                           WHERE o.id=f.owner_id AND o.status='ACTIVE' AND NOT o.must_change_password
                             AND rp.permission_code='MANAGE_FILES') AS owner_active,
                   CASE WHEN f.owner_id<>:actor THEN (
                       SELECT a.id FROM file_acl a WHERE a.subject_id=:actor AND a.file_id=f.id
                       AND a.revoked_at IS NULL AND a.expires_at>:now AND JSON_CONTAINS(a.permissions,JSON_QUOTE('VIEW'))
                       ORDER BY expires_at DESC,id LIMIT 1) END AS source_view,
                   CASE WHEN f.owner_id<>:actor AND v.media_type NOT IN ('text/plain','application/pdf','image/png','image/jpeg')
                        THEN (SELECT a.id FROM file_acl a WHERE a.subject_id=:actor AND a.file_id=f.id
                       AND a.revoked_at IS NULL AND a.expires_at>:now AND JSON_CONTAINS(a.permissions,JSON_QUOTE('DOWNLOAD'))
                       ORDER BY expires_at DESC,id LIMIT 1) END AS source_download
            FROM file_entries f JOIN file_versions v ON v.id=f.current_version_id AND v.file_id=f.id
            LEFT JOIN file_search_state s ON s.file_id=f.id AND s.version_id=v.id
                 AND s.security_level=f.security_level AND s.policy=:policy
            LEFT JOIN file_ai_reviews r ON r.active_file=f.id AND r.applicant_id=f.owner_id
                 AND r.version_id=v.id AND r.sha256=v.sha256 AND r.generation=s.generation
                 AND r.security_level=f.security_level AND r.policy=:policy AND r.expires_at>:now
            WHERE
            """+ACTIVE;

    private static final String VISIBLE = """
            HAVING owner_id=:actor OR (source_view IS NOT NULL AND
               (media_type IN ('text/plain','application/pdf','image/png','image/jpeg') OR source_download IS NOT NULL))
            ORDER BY f.id
            """;

    /** 只对本人目录开放目录范围，过滤条件均参数化。全部范围和本人范围不可夹带目标编号。 */
    List<Row> scope(UUID actor, Question input) {
        Map<String,Object> args=new HashMap<>();
        args.put("actor",text(actor));
        args.put("now",time.now());
        args.put("policy",POLICY);
        StringBuilder where=new StringBuilder(COLUMNS);
        if ("FILE".equals(input.scope())) {
            args.put("target",text(input.targetId()));
            where.append(" AND f.id=:target ");
        } else if ("FOLDER".equals(input.scope())) {
            boolean found=db.sql("SELECT EXISTS(SELECT 1 FROM file_entries WHERE id=? AND owner_id=? AND kind='FOLDER' AND state='ACTIVE')")
                    .params(text(input.targetId()),text(actor)).query(Boolean.class).single();
            if (!found) throw missing();
            args.put("target",text(input.targetId()));
            where.append(" AND f.owner_id=:actor AND f.parent_id=:target ");
        } else if ("MINE".equals(input.scope())) where.append(" AND f.owner_id=:actor ");
        else if (!"READABLE".equals(input.scope())) throw invalid();
        if (input.level()!=null) {
            args.put("level",input.level());
            where.append(" AND f.security_level=:level ");
        }
        if (input.format()!=null) {
            args.put("format",input.format());
            where.append(" AND LOWER(SUBSTRING_INDEX(f.name,'.',-1))=:format ");
        }
        var rows=db.sql(where+VISIBLE).params(args).query(SearchCatalog::read).list();
        if ("FILE".equals(input.scope()) && rows.isEmpty()) throw missing();
        return rows;
    }

    Row one(UUID actor, UUID id) {
        return scope(actor,new Question("","FILE",id,null,null,false)).getFirst();
    }

    /** 调度专用，直接按文件编号查当前状态。不能用于任何用户检索或直接通过控制器返回。 */
    Optional<Row> current(UUID file) {
        return db.sql(COLUMNS+" AND f.id=:id").param("id",text(file)).param("actor",null)
                .param("policy",POLICY).param("now",time.now()).query(SearchCatalog::read).optional();
    }

    private static Row read(ResultSet r,int ignored) throws SQLException {
        return new Row(id(r,"id"),id(r,"version_id"),id(r,"owner_id"),r.getString("name"),r.getString("security_level"),
                r.getInt("version_number"),r.getString("media_type"),Backend.valueOf(r.getString("storage_backend")),
                r.getString("saved_level"),r.getString("suggested_level"),
                r.getObject("retention_until",LocalDateTime.class),id(r,"generation"),r.getString("state"),r.getInt("part_count"),
                r.getString("eligibility"),r.getString("embedding"),id(r,"review_id"),r.getString("approval"),
                r.getObject("expires_at",LocalDateTime.class),id(r,"source_view"),id(r,"source_download"),r.getBoolean("owner_active"));
    }

    static UUID id(ResultSet r,String field) throws SQLException {
        String value=r.getString(field);
        return value==null ? null : UUID.fromString(value);
    }
    static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
    static FileWorkflowException missing() { return new FileWorkflowException(404,"NOT_FOUND"); }
    static FileWorkflowException conflict(String reason) { return new FileWorkflowException(409,reason); }
}
