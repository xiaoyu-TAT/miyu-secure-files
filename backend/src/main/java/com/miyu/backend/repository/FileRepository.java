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

    public FileRepository(JdbcClient db) {
        this.db = db;
    }

    private static final String FILE_FROM = """
            FROM file_entries f JOIN accounts o ON o.id = f.owner_id JOIN departments d ON d.id = f.department_id
            LEFT JOIN file_versions v ON v.id = f.current_version_id
            LEFT JOIN (SELECT file_id,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('VIEW'))) AS may_view,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD'))) AS may_download,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('SHARE'))) AS may_share,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('MANAGE_ACL'))) AS may_manage
                FROM file_acl WHERE subject_id = :actor AND revoked_at IS NULL AND expires_at > UTC_TIMESTAMP(6)
                GROUP BY file_id) access ON access.file_id = f.id
            """;
    private static final String FILE_COLUMNS = """
            SELECT f.id, f.parent_id, f.name, f.kind, v.size_bytes, v.media_type, f.department_id, d.name AS department,
                f.owner_id, o.display_name AS owner_name, f.security_level, v.cipher_nonce IS NOT NULL AS encrypted,
                f.current_version_id, f.created_at, f.updated_at, LOWER(HEX(v.sha256)) AS sha256, v.integrity_status,
                CASE WHEN f.owner_id = :actor THEN f.request_applicant_id ELSE NULL END AS request_applicant_id,
                f.owner_id = :actor AS owned, access.may_view, access.may_download, access.may_manage, access.may_share
            """;

    public long usedBytes(UUID owner) {
        return db.sql("""
                SELECT COALESCE(SUM(v.size_bytes), 0) FROM file_versions v JOIN file_entries f ON f.id = v.file_id
                WHERE f.owner_id = ? AND f.state <> 'PURGED'
                """).param(owner.toString()).query(Long.class).single();
    }

    public boolean exists(UUID owner, String name) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM file_entries WHERE owner_id = ? AND parent_id IS NULL
                    AND state = 'ACTIVE' AND name = ?)
                """).params(owner.toString(), name).query(Boolean.class).single();
    }

    /** 登记首版并更新当前版本指针。加密正文在调用前已写好，数据库回滚时由服务清理。 */
    public void insert(UUID file, UUID version, Account owner, UUID applicantId, String name, String securityLevel,
                       String mediaType, PrivateFileStorage.Stored stored, LocalDateTime now) {
        db.sql("""
                INSERT INTO file_entries (id, owner_id, department_id, request_applicant_id, name, kind,
                    security_level, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'FILE', ?, ?, ?)
                """).params(file.toString(), owner.id().toString(), owner.department().toString(), text(applicantId),
                        name, securityLevel, now, now).update();
        db.sql("""
                INSERT INTO file_versions (id, file_id, uploaded_by, version_number, storage_key, media_type,
                    size_bytes, sha256, cipher_nonce, integrity_status, created_at)
                VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, 'VERIFIED', ?)
                """).params(version.toString(), file.toString(), owner.id().toString(), stored.key().toString(),
                        mediaType, stored.size(), stored.digest(), stored.nonce(), now).update();
        db.sql("UPDATE file_entries SET current_version_id = ? WHERE id = ?")
                .params(version.toString(), file.toString()).update();
    }

    public ContentVersion contentVersion(UUID file, UUID version) {
        return contentVersion(file, version, false);
    }

    public ContentVersion contentVersion(UUID file, UUID version, boolean lock) {
        return db.sql("""
                SELECT storage_key, cipher_nonce, sha256, media_type, size_bytes, integrity_status
                FROM file_versions WHERE id = ? AND file_id = ?
                """ + (lock ? " FOR SHARE" : "")).params(version.toString(), file.toString()).query((row, index) ->
                        new ContentVersion(new PrivateFileStorage.Stored(id(row, "storage_key"), row.getBytes("cipher_nonce"),
                                row.getBytes("sha256"), row.getLong("size_bytes")), row.getString("media_type"),
                                row.getString("integrity_status"))).single();
    }

    public Optional<FileRow> findLockedFile(UUID file) {
        return db.sql("""
                SELECT id, current_version_id, name, owner_id, security_level, request_applicant_id FROM file_entries
                WHERE id = ? AND state = 'ACTIVE' AND kind = 'FILE' FOR UPDATE
                """).param(file.toString()).query((row, index) -> new FileRow(new FileInfo(id(row, "id"),
                        id(row, "current_version_id"), row.getString("name"), id(row, "owner_id"),
                        row.getString("security_level")), id(row, "request_applicant_id"))).optional();
    }

    public FileView file(UUID actor, UUID file) {
        return db.sql(FILE_COLUMNS + FILE_FROM + " WHERE f.id = :file AND f.state = 'ACTIVE' "
                        + "AND (f.owner_id = :actor OR access.may_view = 1)")
                .param("actor", actor.toString()).param("file", file.toString()).query(FileRepository::fileRow)
                .optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    public Page<FileView> files(UUID actor, String search, String scope, UUID parent, UUID department, String kind,
                         String mediaType, String securityLevel, String sort, int page, int size) {
        String sortSql = switch (sort) {
            case "UPDATED_DESC", "ACCESSED_DESC" -> "f.updated_at DESC";
            case "NAME_ASC" -> "f.name";
            case "SIZE_DESC" -> "v.size_bytes DESC";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        String scopeSql = switch (scope) {
            case "ALL" -> "";
            case "MINE" -> " AND f.owner_id = :actor";
            case "SHARED" -> " AND f.owner_id <> :actor";
            case "DEPARTMENT" -> " AND f.department_id = (SELECT department_id FROM accounts WHERE id = :actor)";
            case "FAVORITES", "RECENT" -> " AND 1 = 0";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        String where = """
                WHERE f.state = 'ACTIVE' AND (f.owner_id = :actor OR access.may_view = 1)
                  AND (:search = '' OR LOCATE(:search, f.name) > 0 OR LOCATE(:search, o.display_name) > 0)
                  AND (:parent IS NULL OR f.parent_id = :parent) AND (:department IS NULL OR f.department_id = :department)
                  AND (:kind IS NULL OR f.kind = :kind) AND (:media IS NULL OR v.media_type = :media)
                  AND (:security IS NULL OR f.security_level = :security)
                """ + scopeSql;
        var args = new java.util.HashMap<String, Object>();
        args.put("actor", actor.toString());
        args.put("search", search);
        args.put("parent", parent == null ? null : parent.toString());
        args.put("department", department == null ? null : department.toString());
        args.put("kind", kind);
        args.put("media", mediaType);
        args.put("security", securityLevel);
        return paged(db, FILE_COLUMNS, FILE_FROM + where, sortSql + ", f.id", args, page, size, FileRepository::fileRow);
    }

    private static FileView fileRow(ResultSet r, int index) throws SQLException {
        var permissions = new ArrayList<String>();
        if (r.getBoolean("owned")) permissions.addAll(List.of("VIEW", "DOWNLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"));
        else {
            if (r.getBoolean("may_view")) permissions.add("VIEW");
            if (r.getBoolean("may_view") && r.getBoolean("may_download")) permissions.add("DOWNLOAD");
            if (r.getBoolean("may_view") && r.getBoolean("may_share")) permissions.add("SHARE");
            if (r.getBoolean("may_manage")) permissions.add("MANAGE_ACL");
        }
        String media = r.getString("media_type");
        return new FileView(id(r, "id"), id(r, "parent_id"), r.getString("name"), r.getString("kind"),
                r.getObject("size_bytes", Long.class), media, id(r, "department_id"), r.getString("department"),
                new User(id(r, "owner_id"), r.getString("owner_name")), r.getString("security_level"),
                r.getBoolean("encrypted"), id(r, "current_version_id"), false, permissions, instant(r, "created_at"),
                instant(r, "updated_at"), r.getString("sha256"), media == null ? "NOT_APPLICABLE" : r.getString("integrity_status"),
                UploadPolicy.canPreview(media), id(r, "request_applicant_id"));
    }
}
