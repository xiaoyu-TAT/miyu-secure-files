package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.TrashEntry;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.pojo.vo.VersionView;
import com.miyu.backend.storage.PrivateFileStorage;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 版本和回收状态的存取。调用服务在变更前已锁定本人账号与文件，保证指针、用量和版本序号一致。
 * 所有历史查询按文件编号和版本编号同时限定，不接受单独版本编号跨文件取件。
 */
@Repository
@Profile("mysql")
public class LifecycleRepository {
    private final JdbcClient db;

    public LifecycleRepository(JdbcClient db) { this.db = db; }

    public List<VersionView> versions(UUID file) {
        return db.sql("""
                SELECT v.id, v.version_number, v.uploaded_by, a.display_name, a.member_number, v.created_at,
                    v.size_bytes, v.note, LOWER(HEX(v.sha256)) digest, v.integrity_status, v.restore_from_id,
                    (v.id=f.current_version_id) AS selected
                FROM file_versions v JOIN file_entries f ON f.id=v.file_id JOIN accounts a ON a.id=v.uploaded_by
                WHERE v.file_id=? ORDER BY v.version_number DESC
                """).param(text(file)).query((r, n) -> new VersionView(id(r,"id"), r.getInt("version_number"),
                        new User(id(r, "uploaded_by"), r.getString("display_name"), User.code(r.getLong("member_number"))),
                        instant(r,"created_at"), r.getLong("size_bytes"), r.getString("note"), r.getString("digest"),
                        r.getBoolean("selected"), id(r,"restore_from_id"), r.getString("integrity_status"))).list();
    }

    public boolean belongs(UUID file, UUID version) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM file_versions WHERE file_id=? AND id=?)")
                .params(text(file), text(version)).query(Boolean.class).single();
    }

    /** 历史恢复和换版都按本次实际写入登记来源。旧版本保留原来源和原编号。 */
    public UUID append(UUID file, UUID actor, UUID source, PrivateFileStorage.Stored stored, String media,
                       String note, LocalDateTime now) {
        var next = db.sql("SELECT MAX(version_number)+1 FROM file_versions WHERE file_id=?")
                .param(text(file)).query(Integer.class).single();
        var version = UUID.randomUUID();
        db.sql("""
                INSERT INTO file_versions(id,file_id,uploaded_by,version_number,storage_key,storage_backend,media_type,size_bytes,
                    sha256,cipher_nonce,integrity_status,created_at,note,restore_from_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,'VERIFIED',?,?,?)
                """).params(text(version), text(file), text(actor), next, text(stored.key()), stored.backend().name(), media, stored.size(),
                        stored.digest(), stored.nonce(), now, note, text(source)).update();
        // 首次交接只针对上传时的版本。换版结束旧待办，指定成员仍可经普通入口重新申请。
        db.sql("UPDATE file_entries SET current_version_id=?, request_notice_pending=FALSE, updated_at=? WHERE id=?")
                .params(text(version), now, text(file)).update();
        return version;
    }

    // 共享同一时刻和谓词。领取额度耗尽仍可能持有有效凭证，不能按剩余次数排除。
    private static final String OPEN_SHARES = " WHERE s.file_id=? AND s.revoked_at IS NULL AND s.expires_at>?";

    /**
     * 换版和回收事务已持有文件行锁。创建、领取和撤销也先锁文件，因此三条语句看到同一批分享。
     * 先按原记录逐份追加事件、删除凭证，最后改终止状态，避免用时间戳反查时误选历史撤销。
     * 调用方传入 VERSION_CHANGED 或 FILE_TRASHED。任何 SQL 异常和计数不一致都须回滚整个事务。
     */
    public void retireShares(RequestContext call, UUID file, String code, LocalDateTime now) {
        // 与 ShareAuthorityRepository.audit 保持相同的事件字段。每行独立随机编号，设置 UUID 的版本和变体位，
        // 不使用会在事件编号中携带主机信息的 MySQL UUID()。
        int recorded = db.sql("""
                INSERT INTO audit_events (id,request_id,category,action,outcome,actor_id,target_id,subject_id,
                    share_id,reason_code,source_ip,permissions,expires_at,occurred_at)
                SELECT BIN_TO_UUID(UNHEX(INSERT(INSERT(HEX(RANDOM_BYTES(16)),13,1,'4'),17,1,
                           HEX(8 | (ORD(RANDOM_BYTES(1)) & 3))))),
                    ?,'SHARE','SHARE_REVOKED','SUCCESS',?,s.file_id,s.creator_id,s.id,?,?,
                    IF(s.permission='DOWNLOAD',JSON_ARRAY('VIEW','DOWNLOAD'),JSON_ARRAY('VIEW')),s.expires_at,?
                FROM file_shares s
                """ + OPEN_SHARES)
                .params(text(call.requestId()), text(call.actorId()), code, call.sourceIp(), now, text(file), now).update();
        if (recorded == 0) return;
        db.sql("DELETE t FROM file_share_sessions t JOIN file_shares s ON s.id=t.share_id" + OPEN_SHARES)
                .params(text(file), now).update();
        int retired = db.sql("UPDATE file_shares s SET revoked_at=?, revocation_reason=?" + OPEN_SHARES)
                .params(now, code, text(file), now).update();
        if (retired != recorded) throw new IllegalStateException("分享终止条数与本次审计不一致");
    }

    public boolean hasChildren(UUID id) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM file_entries WHERE parent_id=? AND state='ACTIVE')")
                .param(text(id)).query(Boolean.class).single();
    }

    /** 保留原件和版本，清除指定申请人、收藏及最近记录，恢复时不重新启用。 */
    public void trash(UUID id, UUID actor, String path, LocalDateTime now) {
        db.sql("""
                UPDATE file_entries SET state='TRASHED',request_applicant_id=NULL,request_notice_pending=FALSE,original_path=?,
                    deleted_by=?,deleted_at=?,updated_at=? WHERE id=?
                """).params(path, text(actor), now, now, text(id)).update();
        db.sql("UPDATE personal_file_activity SET favorite=FALSE,accessed_at=NULL WHERE file_id=?").param(text(id)).update();
    }

    /** 只根据已验证的所有者和已锁定的回收记录读取时间，用于避免重复恢复过时的快照。 */
    public Instant deletedAt(UUID id) {
        return db.sql("SELECT deleted_at FROM file_entries WHERE id=?").param(text(id))
                .query((r,n) -> instant(r,"deleted_at")).single();
    }

    public void restore(UUID id, String name, UUID parent, LocalDateTime now) {
        db.sql("""
                UPDATE file_entries SET state='ACTIVE', name=?, parent_id=?, original_path=NULL,deleted_by=NULL,
                    deleted_at=NULL, updated_at=? WHERE id=? AND state='TRASHED'
                """).params(name, text(parent), now, text(id)).update();
    }

    public Page<TrashEntry> trash(UUID actor, String q, int page, int size) {
        return paged(db, """
                SELECT f.id,f.name,f.kind,f.parent_id,f.original_path,f.deleted_by,f.deleted_at,
                    a.display_name,a.member_number,
                    (SELECT COALESCE(SUM(v.size_bytes),0) FROM file_versions v WHERE v.file_id=f.id) AS bytes
                """, """
                FROM file_entries f JOIN accounts a ON a.id=f.deleted_by
                WHERE f.owner_id=:actor AND f.state='TRASHED' AND (:q='' OR LOCATE(:q,f.name)>0)
                """, "f.deleted_at DESC, f.id", Map.of("actor",text(actor),"q",q), page, size,
                (r,n) -> new TrashEntry(id(r,"id"), r.getString("name"), r.getString("kind"), id(r,"parent_id"),
                        r.getString("original_path"), new User(id(r,"deleted_by"), r.getString("display_name"),
                        User.code(r.getLong("member_number"))), instant(r,"deleted_at"), null, r.getLong("bytes")));
    }

    /** 审计只存来源、目标和原因代码，不复制版本说明或存储键。 */
    public void record(RequestContext call, String action, UUID file, UUID version, UUID source, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,actor_id,target_id,version_id,
                    source_version_id,source_ip,permissions,occurred_at)
                VALUES (?,?,'FILE',?,'SUCCESS',?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()), text(call.requestId()), action, text(call.actorId()), text(file),
                        text(version), text(source), call.sourceIp(), now).update();
    }
}
