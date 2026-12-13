package com.miyu.backend.ai.campus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.miyu.backend.repository.RolePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本机校园演示库的显式资料部署命令。仅进入测试类路径，以已配置的数据库身份执行，不签发用户会话。
 * 运行前核对清单快照指纹，并显式选择 -Dtest=HutbCampusImport。数据库已存在的草稿、移出决定及
 * 成员撤销记录优先；本批新资料首次发布，已有资料有改动时交给网页管理员复审。
 */
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "MIYU_HUTB_REVIEWED_SHA256", matches = "[0-9a-f]{64}")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "miyu.knowledge.hutb-root=${MIYU_HUTB_CORPUS_ROOT:${user.home}/Desktop/hutb}"})
class HutbCampusImport {
    @Autowired JdbcClient db;
    @Autowired HutbCorpus corpus;
    @Autowired HutbKnowledgeStore store;
    @Autowired PlatformTransactionManager transactions;

    /** 发布资料时按资料和版本共同定位。 */
    record Version(
            String id,      // 校园资料 ID
            String version  // 该资料的版本 ID
    ) {}
    /** 汇总部署数量，便于校验重复执行的效果。 */
    record Result(
            HutbKnowledgeStore.Imported imported, // 语料导入结果
            int published,                        // 本次发布的版本数
            int enrolled                          // 本次登记的成员数
    ) {}

    /** 显式执行导入并核对发布和成员登记结果，区分已存在与本次新增的资料。 */
    @Test
    void installReviewedPublicDocuments() throws NoSuchAlgorithmException {
        var entries = corpus.read();
        // 签收的是通过 HutbCorpus 校验的规范化内容。源文件空白变化不影响指纹，事实或参考链接变化会中止。
        var digest = MessageDigest.getInstance("SHA-256");
        entries.stream().sorted(Comparator.comparing(HutbCorpus.ImportItem::key)).forEach(item ->
                digest.update((item.key() + " " + item.digest() + "\n").getBytes(StandardCharsets.UTF_8)));
        assertThat(HexFormat.of().formatHex(digest.digest())).as("请核对整批校园资料快照")
                .isEqualTo(System.getenv("MIYU_HUTB_REVIEWED_SHA256"));

        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Result result = tx.execute(status -> install(entries));
        System.out.printf("校园公开资料同步完成：新增 %d，变更 %d，未变 %d；本批首次发布 %d 份，新增阅读成员 %d 名。%n",
                result.imported().added(), result.imported().changed(), result.imported().unchanged(),
                result.published(), result.enrolled());
    }

    private Result install(List<HutbCorpus.ImportItem> entries) {
        // 与网页版管理员共用同一把写锁。在锁内识别“本次新建”，并连同成员、审计一次提交。
        db.sql("SELECT id FROM hutb_kb_control WHERE id = 1 FOR UPDATE").query(Integer.class).single();
        var readers = List.of(HutbKnowledgeService.OWNER, HutbKnowledgeService.APPLICANT);
        assertThat(db.sql("""
                SELECT username FROM accounts WHERE status = 'ACTIVE'
                AND ((id = ? AND username = 'jw') OR (id = ? AND username = 'js')) FOR SHARE
                """).params(readers.get(0).toString(), readers.get(1).toString()).query(String.class).list())
                .as("请使用湖南工商大学主题校园实例").containsExactlyInAnyOrder("jw", "js");
        Set<String> existing = new HashSet<>(db.sql("SELECT source_key FROM hutb_kb_documents").query(String.class).list());
        boolean initialReaders = existing.isEmpty()
                && db.sql("SELECT COUNT(*) FROM hutb_kb_members").query(Integer.class).single() == 0;
        var imported = store.synchronize(entries);
        var trace = UUID.randomUUID();
        if (imported.added() + imported.changed() > 0) {
            audit(trace, "HUTB_CORPUS_IMPORT", "HUTB_CORPUS_SYNCED", null, null);
        }
        int published = 0;
        for (var entry : entries) {
            if (existing.contains(entry.key())) continue;
            var registered = db.sql("""
                    SELECT d.id, v.id AS version FROM hutb_kb_documents d JOIN hutb_kb_versions v
                    ON v.document_id = d.id AND v.revision = d.current_revision
                    WHERE d.source_key = ? AND d.current_revision = 1 AND d.status='DRAFT' AND v.digest = ?
                    """).params(entry.key(), entry.digest())
                    .query((row, index) -> new Version(row.getString("id"), row.getString("version"))).single();
            assertThat(db.sql("UPDATE hutb_kb_documents SET status='PUBLISHED' WHERE id=? AND status='DRAFT'")
                    .param(registered.id()).update()).isOne();
            audit(trace, "HUTB_SOURCE_STATUS", "HUTB_PUBLISHED", registered, null);
            published++;
        }
        int enrolled = 0;
        if (initialReaders) {
            // 空库按岗位开通已有知识库功能的两个阅读账号。再次运行时不恢复管理员手动撤销的成员。
            for (UUID reader : readers) {
                if (!RolePermissions.has(db, reader, "USE_KNOWLEDGE")) continue;
                db.sql("INSERT INTO hutb_kb_members (account_id) VALUES (?)").param(reader.toString()).update();
                audit(trace, "HUTB_MEMBER_STATUS", "HUTB_MEMBER_GRANTED", null, reader);
                enrolled++;
            }
        }
        return new Result(imported, published, enrolled);
    }

    /** 运维部署与交互用户区分记录，不冒用登录身份。保存批次编号与内部引用，不保存问题或网页地址。 */
    private void audit(UUID trace, String action, String reason, Version version, UUID member) {
        String document = version == null ? null : version.id();
        db.sql("""
                INSERT INTO audit_events(id, request_id, category, action, outcome, reason_code, source_ip,
                    subject_id, permissions, occurred_at, knowledge_scope, knowledge_sources)
                VALUES (?, ?, 'KNOWLEDGE', ?, 'SUCCESS', ?, '127.0.0.1', ?, JSON_ARRAY(), UTC_TIMESTAMP(6), ?,
                    CASE WHEN ? IS NULL THEN JSON_ARRAY() ELSE JSON_ARRAY(JSON_OBJECT('fileId', ?, 'versionId', ?)) END)
                """).params(UUID.randomUUID().toString(), trace.toString(), action, reason,
                        member == null ? null : member.toString(), HutbKnowledgeStore.SCOPE,
                        document, document, version == null ? null : version.version()).update();
    }
}
