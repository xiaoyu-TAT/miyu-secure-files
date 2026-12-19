package com.miyu.backend.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.storage.PrivateFileStorage;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 团队资料和合成报销资料的数据访问入口。查询、锁定和写审计都沿用调用方事务。
 * 阅读时先看账号及会话锁，再看成员和来源查询。是否向用户发布结果由知识库服务再次决定。
 */
@Repository
@Profile("mysql")
public class KnowledgeRepository {
    private final JdbcClient db;

    KnowledgeRepository(JdbcClient db) { this.db = db; }

    /** 核准的文件版本和密级。来源登记只代表候选资格，实际阅读仍须核验文件授权。 */
    public record Source(
            UUID fileId,          // 资料原文件编号
            UUID versionId,       // 审核登记时文件的版本编号
            String approvedLevel  // 该版本获准进入知识库时的密级
    ) {}

    /** 检索所需的内部数据，带有私有存储元信息。控制器只展示经筛选的标题和示例。 */
    public record Entry(
            Source source,                    // 供发布前复核的文件、版本和密级
            String title,                     // 目录展示的资料标题
            String category,                  // 资料所属分类
            String example,                   // 引导提问的示例
            PrivateFileStorage.Stored object  // 读取并校验私有原件所需的存储元数据
    ) {}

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

    /** 读取账号所有角色授予的当前功能权限，供知识库服务判断是否允许使用问答。 */
    public List<String> permissions(UUID actor) {
        return RolePermissions.permissions(db, actor);
    }

    /** 按账号和知识库范围复查并锁定成员关系，其他库的成员资格不能用于当前范围。 */
    public boolean lockMembership(UUID actor, String scope) {
        return db.sql("""
                SELECT account_id FROM knowledge_demo_members WHERE scope_id = ? AND account_id = ? FOR SHARE
                """).params(scope, actor.toString()).query(String.class).optional().isPresent();
    }

    /** 按文件编号顺序锁定该范围内已登记的来源，后续仍须逐项按文件授权过滤。 */
    public List<Source> lockSources(String scope) {
        return db.sql("""
                SELECT file_id, version_id, approved_level FROM knowledge_demo_sources
                WHERE scope_id = ? ORDER BY file_id FOR SHARE
                """).param(scope).query((row, index) -> new Source(UUID.fromString(row.getString("file_id")),
                        UUID.fromString(row.getString("version_id")), row.getString("approved_level"))).list();
    }

    /** 最终发布前按完整版本及核准密级复查来源，防止同一文件替换内容后继续引用旧版。 */
    public boolean lockSource(String scope, Source source) {
        return db.sql("""
                SELECT file_id FROM knowledge_demo_sources
                WHERE scope_id = ? AND file_id = ? AND version_id = ? AND approved_level = ? FOR SHARE
                """).params(scope, source.fileId().toString(), source.versionId().toString(), source.approvedLevel())
                .query(String.class).optional().isPresent();
    }

    /** 目录与问答共用此过滤查询，未获准文件的元信息也不能离开数据库。 */
    public List<Entry> teamEntries(UUID account, String scope, LocalDateTime now) {
        // 只读取仍在用、未换版、密级未变且有加密信息的文件。还要求是所有者或有未失效的直接查看授权。
        String actor = account.toString();
        return db.sql("""
                SELECT f.id, f.name, v.id AS version_id, s.approved_level, s.topic_name, s.example_question,
                       v.storage_key, v.cipher_nonce, v.sha256, v.size_bytes
                FROM knowledge_demo_sources s
                JOIN file_entries f ON f.id=s.file_id AND f.current_version_id=s.version_id
                                   AND f.security_level=s.approved_level AND f.state='ACTIVE' AND f.kind='FILE'
                JOIN file_versions v ON v.id=s.version_id AND v.file_id=f.id AND v.integrity_status='VERIFIED'
                WHERE s.scope_id=? AND NOT v.knowledge_paused AND v.cipher_nonce IS NOT NULL
                  AND (f.owner_id=? OR EXISTS (
                      SELECT 1 FROM file_acl a WHERE a.file_id=f.id AND a.subject_id=?
                        AND a.revoked_at IS NULL AND a.expires_at>?
                        AND JSON_CONTAINS(a.permissions, JSON_QUOTE('VIEW'))))
                ORDER BY s.topic_name,f.name,f.id
                """).params(scope, actor, actor, now).query((row, i) -> {
                    var source = new Source(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("version_id")),
                            row.getString("approved_level"));
                    var object = new PrivateFileStorage.Stored(UUID.fromString(row.getString("storage_key")),
                            row.getBytes("cipher_nonce"), row.getBytes("sha256"), row.getLong("size_bytes"));
                    return new Entry(source, row.getString("name"), row.getString("topic_name"),
                            row.getString("example_question"), object);
                }).list();
    }

    /** 审计只接收已核准的业务编号。没有可返回的来源时，数据库保存空数组。 */
    public void audit(RequestContext call, String scope, String action, String outcome, String reason,
                      UUID document, UUID version, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, reason_code, source_ip,
                    permissions, occurred_at, knowledge_scope, knowledge_sources)
                VALUES (?, ?, 'KNOWLEDGE', ?, ?, ?, ?, ?, JSON_ARRAY(), ?, ?,
                    CASE WHEN ? IS NULL THEN JSON_ARRAY() ELSE JSON_ARRAY(JSON_OBJECT('fileId', ?, 'versionId', ?)) END)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), action, outcome, call.actorId().toString(),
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

    /** 合成报销演示的启动检查。校园工作台已由独立清单管理，不自动补充报销资料。 */
    public boolean isCampusWorkspace(String owner) {
        return db.sql("SELECT COUNT(*) FROM accounts WHERE id = ? AND username = 'jw' AND email = 'jw@hutb.example'")
                .param(owner).query(Integer.class).single() > 0;
    }

    /** 初始化时先锁定演示成员账号，使同一账号的并发初始化按顺序执行。 */
    public void lockDemoAccount(String member) {
        db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(member).query(String.class).single();
    }

    /** 只在首次插入时返回成功。调用方据此保证既有成员和资料不会被覆盖。 */
    public boolean createScope(String scope) {
        return db.sql("INSERT IGNORE INTO knowledge_demo_scopes (id) VALUES (?)")
                .param(scope).update() > 0;
    }

    /** 将指定账号加入演示知识库。重复执行保留已有关系。 */
    public void addMember(String scope, String member) {
        db.sql("INSERT IGNORE INTO knowledge_demo_members (scope_id, account_id) VALUES (?, ?)")
                .params(scope, member).update();
    }

    /** 企业示例首次初始化时登记版本，主题和问题来自库内相同的合成清单。 */
    public void registerExample(String scope, String code, UUID file, UUID version,
                                String level, String topic, String question) {
        db.sql("""
                INSERT INTO knowledge_demo_sources(scope_id,source_code,file_id,version_id,
                    approved_level,topic_name,example_question) VALUES (?,?,?,?,?,?,?)
                """).params(scope,code,file.toString(),version.toString(),level,topic,question).update();
    }

    /** 防止将内置清单写到已有用户原件的实例。已有初始化标记时不会再次执行。 */
    public boolean hasEntries() {
        return db.sql("SELECT EXISTS(SELECT 1 FROM file_entries)").query(Boolean.class).single();
    }

    /** 把来源代码绑定到明确的文件版本及获准密级，供检索和发布前对照当前文件状态。 */
    public void registerSource(String scope, String code, UUID file, UUID version, String level) {
        db.sql("""
                INSERT INTO knowledge_demo_sources (scope_id, source_code, file_id, version_id, approved_level)
                VALUES (?, ?, ?, ?, ?)
                """).params(scope, code, file.toString(), version.toString(), level).update();
    }
}
