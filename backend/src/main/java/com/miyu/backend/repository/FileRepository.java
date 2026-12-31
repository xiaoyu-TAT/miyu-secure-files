package com.miyu.backend.repository;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.storage.UploadPolicy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.miyu.backend.utils.BusinessTime;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.paged;
import static com.miyu.backend.repository.QuerySupport.id;
import static com.miyu.backend.repository.QuerySupport.instant;
import static com.miyu.backend.repository.QuerySupport.text;

/** 文件、版本和列表投影。写操作加入业务层事务，文件行锁与审批、撤权使用同一条记录。 */
@Repository
@Profile("mysql")
public class FileRepository {

    private final JdbcClient db;

    private final BusinessTime time;

    public FileRepository(JdbcClient db, BusinessTime time) {
        this.time = time;
        this.db = db;
    }

    // 同一账号可分批获批查看和下载。按文件汇总各有效授权的动作，避免一份文件出现在列表多行。
    private static final String FILE_FROM = """
            FROM file_entries f JOIN accounts o ON o.id = f.owner_id JOIN departments d ON d.id = f.department_id
            LEFT JOIN file_versions v ON v.id = f.current_version_id
            LEFT JOIN personal_file_activity m ON m.account_id = :actor AND m.file_id = f.id
            LEFT JOIN (SELECT file_id,
                MAX(CASE WHEN JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) THEN expires_at END) AS view_until,
                MAX(CASE WHEN JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) THEN expires_at END) AS download_until,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('SHARE'))) AS may_share,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('MANAGE_ACL'))) AS may_manage
                FROM file_acl WHERE subject_id = :actor AND revoked_at IS NULL AND expires_at > :observedAt
                GROUP BY file_id) access ON access.file_id = f.id
            """;
    // 指定申请人编号只回传给所有者，其他读者不需要知道谁还能发起首次申请。
    // 列表和详情先取各动作最晚的授权，再按保留期截短查看。下载还须依赖查看，行映射会一并截短。
    // 无查看权时比较结果为 NULL，保留原空值，不能让保留期本身成为一份新增授权。
    private static final String FILE_COLUMNS = """
            SELECT f.id, CASE WHEN f.owner_id=:actor THEN f.parent_id END AS parent_id,
                f.name, f.kind, v.version_number, v.last_checked_at, m.favorite, m.accessed_at,
                (SELECT c.id FROM integrity_checks c WHERE c.version_id = v.id
                    ORDER BY (c.status='PENDING') DESC, c.created_at DESC, c.id LIMIT 1) AS latest_check,
                v.size_bytes, v.media_type, f.department_id, d.name AS department,
                f.owner_id, o.display_name AS owner_name, f.security_level, v.cipher_nonce IS NOT NULL AS encrypted,
                f.current_version_id, f.created_at, f.updated_at, LOWER(HEX(v.sha256)) AS sha256, v.integrity_status,
                CASE WHEN f.owner_id = :actor THEN f.request_applicant_id ELSE NULL END AS request_applicant_id,
                f.owner_id = :actor AS owned,
                CASE WHEN f.retention_until < access.view_until THEN f.retention_until ELSE access.view_until END AS view_until,
                access.download_until, access.may_manage, access.may_share
            """;

    // 仅查询单份文件的详情才关联申请人。按目录相同规则检查启用状态、文件和申请权限，
    // 两项能力可分别由不同角色提供。无关读者不能借详情推断其他申请人的身份。
    private static final String DESIGNATED = """
            LEFT JOIN accounts candidate ON f.owner_id=:actor AND candidate.id=f.request_applicant_id
                AND candidate.status='ACTIVE' AND (
                    SELECT COUNT(DISTINCT p.permission_code)
                    FROM account_roles r JOIN role_permissions p ON p.role_id=r.role_id
                    WHERE r.account_id=candidate.id AND p.permission_code IN ('MANAGE_FILES','REQUEST_ACCESS')
                )=2
            """;

    /** 按所有者累计所有未彻底清除文件的各版本明文字节数，没有历史记录时返回零。 */
    public long usedBytes(UUID owner) {
        return db.sql("""
                SELECT COALESCE(SUM(v.size_bytes), 0) FROM file_versions v JOIN file_entries f ON f.id = v.file_id
                WHERE f.owner_id = ? AND f.state <> 'PURGED'
                """).param(owner.toString()).query(Long.class).single();
    }

    /** 调用方先锁所有者。根目录以 NULL 表示，使用空安全比较，同时排除改名对象自身。 */
    public boolean exists(UUID owner, UUID parent, String name, UUID except) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM file_entries WHERE owner_id=? AND parent_id <=> ?
                    AND state='ACTIVE' AND name=? AND (? IS NULL OR id<>?))
                """).params(text(owner), text(parent), name, text(except), text(except)).query(Boolean.class).single();
    }

    /** 登记首版并更新当前版本指针。加密正文在调用前已写好，数据库回滚时由服务清理。 */
    public void insert(UUID file, UUID version, Account owner, UUID applicantId, String name, String securityLevel,
                       String mediaType, PrivateFileStorage.Stored stored, LocalDateTime now, UUID parent) {
        db.sql("""
                INSERT INTO file_entries (id, parent_id, owner_id, department_id, request_applicant_id, name, kind,
                    security_level, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'FILE', ?, ?, ?)
                """).params(file.toString(), text(parent), owner.id().toString(), owner.department().toString(), text(applicantId),
                        name, securityLevel, now, now).update();
        db.sql("""
                INSERT INTO file_versions (id, file_id, uploaded_by, version_number, storage_key, storage_backend, media_type,
                    size_bytes, sha256, cipher_nonce, integrity_status, created_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, 'VERIFIED', ?)
                """).params(version.toString(), file.toString(), owner.id().toString(), stored.key().toString(),
                        stored.backend().name(), mediaType, stored.size(), stored.digest(), stored.nonce(), now).update();
        // 首版和交接同时生效。仅本次上传明确选人的文件产生待办，普通入库、旧文件、空目录都不推送。
        db.sql("UPDATE file_entries SET current_version_id = ?, request_notice_pending = ? WHERE id = ?")
                .params(version.toString(), applicantId != null, file.toString()).update();
    }

    /** 已锁定文件后按两个编号取版本。来源跟随该版本，不能用服务重启后的写入配置推断。 */
    public ContentVersion contentVersion(UUID file, UUID version) {
        return db.sql("""
                SELECT storage_key, storage_backend, cipher_nonce, sha256, media_type, size_bytes, integrity_status
                FROM file_versions WHERE id = ? AND file_id = ?
                """).params(version.toString(), file.toString()).query((row, index) ->
                        new ContentVersion(new PrivateFileStorage.Stored(id(row, "storage_key"), row.getBytes("cipher_nonce"),
                                row.getBytes("sha256"), row.getLong("size_bytes"),
                                PrivateFileStorage.Backend.valueOf(row.getString("storage_backend"))), row.getString("media_type"),
                                row.getString("integrity_status"))).single();
    }

    /** 只锁定仍为有效状态的普通文件。未命中时返回空结果，具体错误和拒绝审计由调用方处理。 */
    public Optional<FileRow> findLockedFile(UUID file) {
        return db.sql("""
                SELECT id, current_version_id, name, owner_id, security_level, request_applicant_id, request_notice_pending, retention_until
                FROM file_entries
                WHERE id = ? AND state = 'ACTIVE' AND kind = 'FILE' FOR UPDATE
                """).param(file.toString()).query((row, index) -> {
                    // 在真正获得行锁后读取时钟，排队等待期间跨过保留截止也应立即拒绝。
                    var deadline=row.getObject("retention_until",LocalDateTime.class);
                    if (deadline!=null && !deadline.isAfter(time.now())) return null;
                    return new FileRow(new FileInfo(id(row, "id"),
                        id(row, "current_version_id"), row.getString("name"), id(row, "owner_id"),
                        row.getString("security_level")), id(row, "request_applicant_id"),
                        row.getBoolean("request_notice_pending"));
                }).optional();
    }

    /** 排队任务到期时区分回收和归档，避免留下误导性的任务原因。 */
    public String inactiveReason(UUID file, LocalDateTime now) {
        var archived=db.sql("SELECT EXISTS(SELECT 1 FROM file_entries WHERE id=? AND (state='ARCHIVED' OR retention_until<=?))")
                .params(text(file),now).query(Boolean.class).single();
        return archived ? "FILE_ARCHIVED" : "FILE_TRASHED";
    }

    /** 仅向所有者或有有效查看权的账号返回文件详情。不可见和不存在均返回 404。 */
    public FileView file(UUID actor, UUID file) {
        return file(actor, file, time.now());
    }

    /** 锁内核对权限并构造响应时复用同一时刻，避免跨过截止时间造成两次查询结果相反。 */
    public FileView file(UUID actor, UUID file, LocalDateTime observedAt) {
        return db.sql(FILE_COLUMNS + ",candidate.display_name AS applicant_name, candidate.member_number AS applicant_number "
                        + FILE_FROM + DESIGNATED + " WHERE f.id = :file AND f.state = 'ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:observedAt) "
                        + "AND (f.owner_id = :actor OR access.view_until IS NOT NULL)")
                .param("observedAt", observedAt).param("actor", actor.toString()).param("file", file.toString()).query(FileRepository::fileRow)
                .optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    /**
     * 查询所有者本人或已获查看权的文件，按范围和属性继续筛选。关键词匹配文件名或所有者姓名。
     * 排序和范围只允许内置值，未知值返回 400。分页时追加文件编号，保证排序值相同的记录顺序稳定。
     */
    public Page<FileView> files(UUID actor, String search, String scope, UUID parent, UUID department, String kind,
                         String mediaType, String securityLevel, String sort, int page, int size) {
        String sortSql = switch (sort) {
            case "UPDATED_DESC" -> "f.updated_at DESC";
            case "ACCESSED_DESC" -> "m.accessed_at DESC, f.updated_at DESC";
            case "NAME_ASC" -> "f.name";
            case "SIZE_DESC" -> "v.size_bytes DESC";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        // 个人目录只含本人条目。所有快捷列表均在基础查看权范围上进一步过滤，不根据历史授予权限。
        String scopeSql = switch (scope) {
            case "ALL" -> "";
            case "MINE" -> " AND f.owner_id = :actor";
            case "SHARED" -> " AND f.owner_id <> :actor";
            case "DEPARTMENT" -> " AND f.department_id = (SELECT department_id FROM accounts WHERE id = :actor)";
            case "FAVORITES" -> " AND m.favorite = TRUE";
            case "RECENT" -> " AND m.accessed_at IS NOT NULL";
            case "PERSONAL" -> " AND f.owner_id = :actor AND f.parent_id <=> :parent";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        String where = """
                WHERE f.state = 'ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:observedAt) AND (f.owner_id = :actor OR access.view_until IS NOT NULL)
                  AND (:search = '' OR LOCATE(:search, f.name) > 0 OR LOCATE(:search, o.display_name) > 0)
                  AND (:parent IS NULL OR f.parent_id = :parent) AND (:department IS NULL OR f.department_id = :department)
                  AND (:kind IS NULL OR f.kind = :kind) AND (:media IS NULL OR v.media_type = :media)
                  AND (:security IS NULL OR f.security_level = :security)
                """ + scopeSql;
        var args = new java.util.HashMap<String, Object>();
        args.put("actor", actor.toString());
        args.put("observedAt", time.now());
        args.put("search", search);
        args.put("parent", parent == null ? null : parent.toString());
        args.put("department", department == null ? null : department.toString());
        args.put("kind", kind);
        args.put("media", mediaType);
        args.put("security", securityLevel);
        if ("PERSONAL".equals(scope)) sortSql = "(f.kind='FOLDER') DESC, " + sortSql;
        return paged(db, FILE_COLUMNS + ", NULL AS applicant_name, NULL AS applicant_number ",
                FILE_FROM + where, sortSql + ", f.id", args, page, size, FileRepository::fileRow);
    }

    /**
     * 把所有者身份和授权聚合结果转换为页面动作。非所有者还须有查看权，才会显示下载或分享。
     * 预览支持取决于媒体类型，实际读取时仍由文件服务复查授权。
     */
    private static FileView fileRow(ResultSet r, int index) throws SQLException {
        var permissions = new ArrayList<String>();
        boolean folder = "FOLDER".equals(r.getString("kind"));
        boolean owner = r.getBoolean("owned");
        // 以和列表可见性相同的时点及聚合结果生成按钮与期限。不能用最新一笔授权覆盖更长的早期授权。
        var viewUntil = owner || folder ? null : instant(r, "view_until");
        var downloadUntil = viewUntil == null ? null : instant(r, "download_until");
        if (downloadUntil != null && downloadUntil.isAfter(viewUntil)) downloadUntil = viewUntil;
        if (folder) permissions.addAll(List.of("VIEW", "EDIT", "DELETE"));
        else if (owner) permissions.addAll(List.of("VIEW", "DOWNLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"));
        else {
            if (viewUntil != null) permissions.add("VIEW");
            if (downloadUntil != null) permissions.add("DOWNLOAD");
            if (viewUntil != null && r.getBoolean("may_share")) permissions.add("SHARE");
            if (r.getBoolean("may_manage")) permissions.add("MANAGE_ACL");
        }
        String media = r.getString("media_type");
        UUID applicant = id(r, "request_applicant_id");
        User recipient = applicant == null || r.getString("applicant_name") == null ? null
                : new User(applicant, r.getString("applicant_name"), User.code(r.getLong("applicant_number")));
        return new FileView(id(r, "id"), id(r, "parent_id"), r.getString("name"), r.getString("kind"),
                r.getObject("size_bytes", Long.class), media, id(r, "department_id"), r.getString("department"),
                new User(id(r, "owner_id"), r.getString("owner_name")), r.getString("security_level"),
                r.getBoolean("encrypted"), id(r, "current_version_id"), r.getObject("version_number", Integer.class),
                instant(r, "last_checked_at"), permissions.contains("MANAGE_ACL") ? id(r, "latest_check") : null,
                r.getBoolean("favorite"), instant(r, "accessed_at"), permissions, viewUntil, downloadUntil,
                instant(r, "created_at"),
                instant(r, "updated_at"), r.getString("sha256"), media == null ? "NOT_APPLICABLE" : r.getString("integrity_status"),
                UploadPolicy.canPreview(media), applicant, recipient);
    }
}
