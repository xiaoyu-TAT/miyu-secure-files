package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Account;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 个人目录结构和每位成员的使用记录。修改结构前由业务层持有所有者锁。
 * 同一文件的正文交付与收藏分别更新自己的列，不能覆盖另一操作。
 */
@Repository
@Profile("mysql")
public class WorkspaceRepository {
    private final JdbcClient db;
    public WorkspaceRepository(JdbcClient db) { this.db = db; }

    /** 条目结构快照，无原文和文件存储位置。 */
    public record Entry(UUID id, UUID parent, String name, String kind, String level, UUID version, Instant updated) {
        public boolean folder() { return "FOLDER".equals(kind); }
    }

    /** 只在本人空间内查找。根目录由空编号表示，不能作为普通条目修改。 */
    public Optional<Entry> owned(UUID owner, UUID id, boolean trash, boolean lock) {
        return db.sql("""
                SELECT id,parent_id,name,kind,security_level,current_version_id,updated_at FROM file_entries
                WHERE id=? AND owner_id=? AND state=?
                """ + (lock ? " FOR UPDATE" : "")).params(text(id), text(owner), trash ? "TRASHED" : "ACTIVE")
                .query((r, n) -> new Entry(id(r, "id"), id(r, "parent_id"), r.getString("name"), r.getString("kind"),
                        r.getString("security_level"), id(r, "current_version_id"), instant(r, "updated_at"))).optional();
    }

    /** 新建目录不产生内容版本，也绝不复制相邻或上级对象的 ACL。 */
    public void folder(UUID id, Account owner, UUID parent, String name, String level, LocalDateTime now) {
        db.sql("""
                INSERT INTO file_entries(id,owner_id,department_id,parent_id,name,kind,security_level,created_at,updated_at)
                VALUES (?,?,?,?,?,'FOLDER',?,?,?)
                """).params(text(id), text(owner.id()), text(owner.department()), text(parent), name, level, now, now).update();
    }

    public void update(UUID id, UUID parent, String name, LocalDateTime now) {
        db.sql("UPDATE file_entries SET parent_id=?, name=?, updated_at=? WHERE id=?")
                .params(text(parent), name, now, text(id)).update();
    }

    /** 文件和目录均可收藏。重复设置同一值不会产生额外记录。 */
    public void favorite(UUID actor, UUID file, boolean value) {
        db.sql("""
                INSERT INTO personal_file_activity(account_id,file_id,favorite) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE favorite=?
                """).params(text(actor), text(file), value, value).update();
    }

    /** 只在实际交付成功后写入。详情、邀请、知识库和失败尝试不构成直接访问记录。 */
    public void visited(UUID actor, UUID file, LocalDateTime now) {
        db.sql("""
                INSERT INTO personal_file_activity(account_id,file_id,accessed_at) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE accessed_at=?
                """).params(text(actor), text(file), now, now).update();
    }
}
