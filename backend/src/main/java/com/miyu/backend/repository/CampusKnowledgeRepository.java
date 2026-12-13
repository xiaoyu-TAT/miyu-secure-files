package com.miyu.backend.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 校园知识库的资料、版本和成员数据。所有写入都由业务服务在同一事务内取得控制行锁后执行。
 * 查询返回数据库中的快照字符串，内容解析和版本切换规则由校园资料服务负责。
 */
@Repository
@Profile("mysql")
public class CampusKnowledgeRepository {
    private static final String CURRENT = """
            SELECT d.id AS document_id, d.source_key, d.status, v.id AS version_id, v.revision, v.digest, v.snapshot
            FROM hutb_kb_documents d JOIN hutb_kb_versions v ON v.document_id = d.id AND v.revision = d.current_revision
            """;
    private final JdbcClient db;

    CampusKnowledgeRepository(JdbcClient db) { this.db = db; }

    public record Version(UUID id, UUID versionId, String key, int revision, String status, String digest, String snapshot) {}
    public record MemberRow(UUID id, String name, boolean active) {}

    /** 管理目录包含草稿和已移出的资料，成员检索只能使用下面的已发布查询。 */
    public List<Version> catalog() {
        return db.sql(CURRENT + " ORDER BY d.source_key").query(this::version).list();
    }

    public List<MemberRow> candidates(UUID owner, UUID applicant) {
        return db.sql("""
                SELECT a.id, a.display_name, m.account_id IS NOT NULL AS enrolled FROM accounts a
                LEFT JOIN hutb_kb_members m ON m.account_id = a.id
                WHERE a.id IN (?, ?) AND a.status = 'ACTIVE' ORDER BY a.id
                """).params(owner.toString(), applicant.toString())
                .query((row, index) -> new MemberRow(id(row, "id"), row.getString("display_name"), row.getBoolean("enrolled"))).list();
    }

    public List<Version> published() {
        return db.sql(CURRENT + " WHERE d.status = 'PUBLISHED' ORDER BY d.source_key FOR SHARE").query(this::version).list();
    }

    /** 以同一条查询锁定文档当前已发布的指定版本，换版或下架都会得到空结果。 */
    public Optional<Version> currentPublished(UUID document, UUID version) {
        return db.sql(CURRENT + " WHERE d.id = ? AND d.status = 'PUBLISHED' AND v.id = ? FOR SHARE")
                .params(document.toString(), version.toString()).query(this::version).optional();
    }

    public Optional<Version> document(UUID document) {
        return db.sql(CURRENT + " WHERE d.id = ?")
                .param(document.toString()).query(this::version).optional();
    }

    public Optional<Version> findByKey(String key) {
        return db.sql(CURRENT + " WHERE d.source_key = ?").param(key).query(this::version).optional();
    }

    private Version version(ResultSet row, int index) throws SQLException {
        return new Version(id(row, "document_id"), id(row, "version_id"), row.getString("source_key"),
                row.getInt("revision"), row.getString("status"), row.getString("digest"), row.getString("snapshot"));
    }

    /** 所有管理员变更和清单同步先取得同一把行锁，避免两个请求基于同一旧版本写入。 */
    public void lockUpdates() {
        db.sql("SELECT id FROM hutb_kb_control WHERE id = 1 FOR UPDATE").query(Integer.class).single();
    }

    public void insertDraft(UUID document, String key) {
        db.sql("INSERT INTO hutb_kb_documents (id, source_key, current_revision, status) VALUES (?, ?, 1, 'DRAFT')")
                .params(document.toString(), key).update();
    }

    public void insertVersion(UUID document, int revision, String digest, String snapshot) {
        db.sql("INSERT INTO hutb_kb_versions (id, document_id, revision, digest, snapshot) VALUES (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID().toString(), document.toString(), revision, digest, snapshot).update();
    }

    /** 更新版本时，已发布内容退回草稿，已移出内容保持移出状态。 */
    public void updateRevision(UUID document, int revision) {
        db.sql("""
                UPDATE hutb_kb_documents SET current_revision = ?, status = IF(status = 'PUBLISHED', 'DRAFT', status)
                WHERE id = ?
                """).params(revision, document.toString()).update();
    }

    public void updateStatus(UUID document, String status) {
        db.sql("UPDATE hutb_kb_documents SET status = ? WHERE id = ?").params(status, document.toString()).update();
    }

    public int addActiveMember(UUID account) {
        return db.sql("""
                INSERT IGNORE INTO hutb_kb_members (account_id)
                SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'
                """).param(account.toString()).update();
    }

    public boolean activeAccount(UUID account) {
        return db.sql("SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'")
                .param(account.toString()).query(String.class).optional().isPresent();
    }

    public void removeMember(UUID account) {
        db.sql("DELETE FROM hutb_kb_members WHERE account_id = ?").param(account.toString()).update();
    }

    public boolean hasPermission(UUID account, String permission) {
        return RolePermissions.has(db, account, permission);
    }

    public boolean lockMember(UUID account) {
        return db.sql("SELECT account_id FROM hutb_kb_members WHERE account_id = ? FOR SHARE")
                .param(account.toString()).query(String.class).optional().isPresent();
    }

    private static UUID id(ResultSet row, String field) throws SQLException { return UUID.fromString(row.getString(field)); }
}
