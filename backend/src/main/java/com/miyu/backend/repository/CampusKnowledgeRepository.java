package com.miyu.backend.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.Optional;
import java.util.UUID;

import com.miyu.backend.pojo.dto.RequestContext;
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

    /** 文档当前版本与原始清单的对应关系。换版时保留文档编号，生成新的版本编号。 */
    public record Version(
            UUID id,         // 跨版本不变的文档编号
            UUID versionId,  // 本次快照独有的版本编号
            String key,      // 清单中用于匹配已有文档的来源键
            int revision,    // 文档内部递增的版本序号
            String status,   // 文档的发布状态，决定成员能否检索
            String digest,   // 用于识别来源内容变化的摘要
            String snapshot  // 当前版本的序列化内容，由业务层解析
    ) {}

    /** 管理页的候选成员。查询已排除停用账号，成员资格由关联表决定。 */
    public record MemberRow(
            UUID id,        // 候选人账号编号
            String name,    // 账号显示名称
            String memberCode, // 同名账号以成员号区分
            boolean active, // 是否已加入校园知识库
            boolean useEnabled, // 角色并集是否允许使用知识库
            boolean menuVisible // 角色并集是否配置校园知识库入口
    ) {}

    /** 管理目录包含草稿和已移出的资料，成员检索只能使用下面的已发布查询。 */
    public List<Version> catalog() {
        return db.sql(CURRENT + " ORDER BY d.source_key").query(this::version).list();
    }

    /** 仅查询传入的两个合成候选账号，保留尚未加入的候选人，便于管理员从同一列表添加或移除。 */
    public List<MemberRow> candidates(UUID owner, UUID applicant) {
        return db.sql("""
                SELECT a.id, a.display_name, a.member_number, m.account_id IS NOT NULL AS enrolled,
                  EXISTS(SELECT 1 FROM account_roles ar JOIN role_permissions rp ON rp.role_id=ar.role_id
                         WHERE ar.account_id=a.id AND rp.permission_code='USE_KNOWLEDGE') AS use_enabled,
                  EXISTS(SELECT 1 FROM account_roles ar JOIN role_menus rm ON rm.role_id=ar.role_id
                         WHERE ar.account_id=a.id AND rm.menu_code='CAMPUS_KNOWLEDGE') AS menu_visible
                FROM accounts a
                LEFT JOIN hutb_kb_members m ON m.account_id = a.id
                WHERE a.id IN (?, ?) AND a.status = 'ACTIVE' ORDER BY a.id
                """).params(owner.toString(), applicant.toString())
                .query((row, index) -> new MemberRow(id(row, "id"), row.getString("display_name"),
                        com.miyu.backend.pojo.vo.User.code(row.getLong("member_number")), row.getBoolean("enrolled"),
                        row.getBoolean("use_enabled"), row.getBoolean("menu_visible"))).list();
    }

    /** 按来源键返回已发布文档的当前版本，读取期间以共享锁保持资料状态稳定。 */
    public List<Version> published() {
        return db.sql(CURRENT + " WHERE d.status = 'PUBLISHED' ORDER BY d.source_key FOR SHARE").query(this::version).list();
    }

    /** 以同一条查询锁定文档当前已发布的指定版本，换版或下架都会得到空结果。 */
    public Optional<Version> currentPublished(UUID document, UUID version) {
        return db.sql(CURRENT + " WHERE d.id = ? AND d.status = 'PUBLISHED' AND v.id = ? FOR SHARE")
                .params(document.toString(), version.toString()).query(this::version).optional();
    }

    /** 管理员按文档编号查当前版本，可包含草稿和已移出状态，供核对待操作的版本。 */
    public Optional<Version> document(UUID document) {
        return db.sql(CURRENT + " WHERE d.id = ?")
                .param(document.toString()).query(this::version).optional();
    }

    /** 增量比较只需要当前编号、修订号和摘要，不读取每份资料的 JSON。 */
    public record Head(UUID id, String key, int revision, String digest) {}

    /** 调用方先锁定控制行，再一次读取当前版本，避免同步一千份资料发出一千次已有版本查询。 */
    public Map<String, Head> heads() {
        return db.sql("""
                SELECT d.id, d.source_key, d.current_revision, v.digest FROM hutb_kb_documents d
                JOIN hutb_kb_versions v ON v.document_id=d.id AND v.revision=d.current_revision
                """).query((row, index) -> new Head(id(row, "id"), row.getString("source_key"),
                row.getInt("current_revision"), row.getString("digest"))).list().stream()
                .collect(Collectors.toMap(Head::key, head -> head));
    }

    /** 将联表结果中的文档标识、版本标识和当前快照分开映射，供管理和阅读流程复用。 */
    private Version version(ResultSet row, int index) throws SQLException {
        return new Version(id(row, "document_id"), id(row, "version_id"), row.getString("source_key"),
                row.getInt("revision"), row.getString("status"), row.getString("digest"), row.getString("snapshot"));
    }

    /** 所有管理员变更和清单同步先取得同一把行锁，避免两个请求基于同一旧版本写入。 */
    public void lockUpdates() {
        db.sql("SELECT id FROM hutb_kb_control WHERE id = 1 FOR UPDATE").query(Integer.class).single();
    }

    /** 为首次出现的来源创建文档，指向第 1 版，初始为草稿，发布前成员不可检索。 */
    public void insertDraft(UUID document, String key) {
        db.sql("INSERT INTO hutb_kb_documents (id, source_key, current_revision, status) VALUES (?, ?, 1, 'DRAFT')")
                .params(document.toString(), key).update();
    }

    /** 为该文档追加带独立编号的快照，保留之前的版本和摘要供历史引用追溯。 */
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

    /** 由业务层核对预期版本后更新文档发布状态，发布或移出均无需重写版本正文。 */
    public void updateStatus(UUID document, String status) {
        db.sql("UPDATE hutb_kb_documents SET status = ? WHERE id = ?").params(status, document.toString()).update();
    }

    /** 只为启用中的账号新增成员关系。返回零行时可能是已加入，也可能是账号不可用，需要再查账号状态。 */
    public int addActiveMember(UUID account) {
        return db.sql("""
                INSERT IGNORE INTO hutb_kb_members (account_id)
                SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'
                """).param(account.toString()).update();
    }

    /** 判断指定账号是否存在且为启用状态，用于区分重复加入和非法成员。 */
    public boolean activeAccount(UUID account) {
        return db.sql("SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'")
                .param(account.toString()).query(String.class).optional().isPresent();
    }

    /** 按账号移除校园库成员关系，保留账号本身和文件授权。 */
    public int removeMember(UUID account) {
        return db.sql("DELETE FROM hutb_kb_members WHERE account_id = ?").param(account.toString()).update();
    }

    /** 检查账号的角色功能权限，成员资格和资料状态由校园资料服务另行核对。 */
    public boolean hasPermission(UUID account, String permission) {
        return RolePermissions.has(db, account, permission);
    }

    /** 查询并共享锁定校园成员关系。未加入时返回 false，已加入时并发移除须等待本事务结束。 */
    public boolean lockMember(UUID account) {
        return db.sql("SELECT account_id FROM hutb_kb_members WHERE account_id = ? FOR SHARE")
                .param(account.toString()).query(String.class).optional().isPresent();
    }

    /** 仅当账号启用且已完成必要的密码修改时取得共享锁，防止读取中途账号状态被改写。 */
    public boolean lockActiveAccount(UUID actor) {
        return db.sql("""
                SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password FOR SHARE
                """).param(actor.toString()).query(String.class).optional().isPresent();
    }

    /** 当前时间在取得账号锁之后传入，防止排队期间已经到期的会话继续使用。 */
    public boolean lockSession(UUID actor, UUID session, LocalDateTime now) {
        return db.sql("""
                SELECT id FROM account_sessions
                WHERE id = ? AND account_id = ? AND revoked_at IS NULL AND expires_at > ? FOR SHARE
                """).params(session.toString(), actor.toString(), now).query(String.class).optional().isPresent();
    }

    /** 审计只接收已核准的业务编号。没有可返回的来源时，数据库保存空数组。 */
    public void audit(RequestContext call, String scope, String action, String reason,
                      UUID document, UUID version, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, reason_code, source_ip,
                    permissions, occurred_at, knowledge_scope, knowledge_sources)
                VALUES (?, ?, 'KNOWLEDGE', ?, 'SUCCESS', ?, ?, ?, JSON_ARRAY(), ?, ?,
                    CASE WHEN ? IS NULL THEN JSON_ARRAY() ELSE JSON_ARRAY(JSON_OBJECT('fileId', ?, 'versionId', ?)) END)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), action, call.actorId().toString(),
                        reason, call.sourceIp(), now, scope, document == null ? null : document.toString(),
                        document == null ? null : document.toString(), version == null ? null : version.toString()).update();
    }

    /** 记录受影响的账号。关系变更不涉及某份资料，保持来源和文件权限为空。 */
    public void auditMembership(RequestContext call, String scope, UUID member, boolean enabled, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, subject_id, reason_code,
                    source_ip, permissions, occurred_at, knowledge_scope, knowledge_sources)
                VALUES (?, ?, 'KNOWLEDGE', 'HUTB_MEMBER_STATUS', 'SUCCESS', ?, ?, ?, ?, JSON_ARRAY(), ?, ?, JSON_ARRAY())
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), call.actorId().toString(),
                        member.toString(), enabled ? "HUTB_MEMBER_GRANTED" : "HUTB_MEMBER_REVOKED", call.sourceIp(),
                        now, scope).update();
    }

    private static UUID id(ResultSet row, String field) throws SQLException { return UUID.fromString(row.getString(field)); }
}
