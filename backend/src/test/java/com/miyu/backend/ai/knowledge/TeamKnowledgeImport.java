package com.miyu.backend.ai.knowledge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.FileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 显式本机入口（-Dtest=TeamKnowledgeImport）。核对两份清单、实际原件及数据库已确认版本。
 * 校园资料就地登记，新增企业原件走现有加密上传服务。在同一事务内完成文件和索引登记。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "MIYU_CAMPUS_MANIFEST", matches = ".+")
@EnabledIfEnvironmentVariable(named = "MIYU_ENTERPRISE_MANIFEST", matches = ".+")
class TeamKnowledgeImport {
    /** 供导入与复验使用的一组问答。 */
    record Question(
            String question, // 样例提问
            String answer    // 与这份材料对应的预期回答
    ) {}
    /** 团队资料清单同时描述文件身份、完整性和使用场景。 */
    record Item(
            String name,              // 目录展示的资料名
            String path,              // 清单中指向原件的路径
            String level,             // 允许登记的密级
            String owner,             // 所有者账号短名
            String applicant,         // 指定申请人账号短名
            String category,          // 资料所属业务类别
            String scenario,          // 业务场景名称
            String kind,              // 材料类型
            String sha256,            // 导入前比对的原件摘要
            long size,                // 原始文件字节数
            List<Question> questions  // 该材料对应的验收问答
    ) {}
    /** 校园和企业资料沿用相同的清单外层。 */
    record Manifest(
            List<Item> files  // 同一份清单内的全部材料
    ) {}
    /** 从数据库读回的版本信息，用于核对重复导入是否仍指向同一原件。 */
    record Version(
            String file,    // 文件 ID
            String version, // 当前版本 ID
            String level,   // 已确认的文件密级
            String hash,    // 已登记的文件摘要
            long size       // 该版本的原始字节数
    ) {}
    private static final String SCOPE = KnowledgeWorkflow.TEAM_SCOPE;
    static final Map<String, UUID> PEOPLE = Map.of("jw", id(11), "js", id(12), "sp", id(13), "gl", id(15));

    @Autowired JdbcClient db;
    @Autowired FileService files;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager manager;

    /** 将清单与原件、已存版本逐项核对，复用已有材料并仅为新增企业文件建立版本。 */
    @Test
    void registerVersionsAndImportNewEnterpriseFiles() throws IOException {
        Path campus = Path.of(System.getenv("MIYU_CAMPUS_MANIFEST")).toRealPath();
        Path enterprise = Path.of(System.getenv("MIYU_ENTERPRISE_MANIFEST")).toRealPath();
        var original = json.readValue(campus.toFile(), Manifest.class).files();
        var additions = json.readValue(enterprise.toFile(), Manifest.class).files();
        assertThat(original).isNotEmpty();
        assertThat(additions).isNotEmpty();
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(ignored -> {
            // 先锁定固定的校园演示账号。并发执行按相同顺序取得锁，再重新判断清单中的现有版本。
            for (String username : PEOPLE.keySet().stream().sorted().toList()) {
                db.sql("SELECT id FROM accounts WHERE id=? AND username=? AND email=? FOR UPDATE")
                        .params(PEOPLE.get(username).toString(),username,username+"@hutb.example").query(String.class).single();
            }
            int first = db.sql("INSERT IGNORE INTO knowledge_demo_scopes(id) VALUES (?)").param(SCOPE).update();
            if (first == 1) for (UUID member : PEOPLE.values()) {
                db.sql("INSERT INTO knowledge_demo_members(scope_id,account_id) VALUES (?,?)").params(SCOPE,member.toString()).update();
            }
            for (var item : original) register(campus.getParent(), item, false);
            for (var item : additions) register(enterprise.getParent(), item, true);
        });
        System.out.printf("团队知识库已核对 %d 份校园原件和 %d 份企业原件。%n",original.size(),additions.size());
    }

    private void register(Path root, Item item, boolean enterprise) {
        byte[] body;
        try {
            Path path = root.resolve(item.path()).toRealPath();
            assertThat(path.startsWith(root) && Files.isRegularFile(path)).isTrue();
            assertThat(Files.size(path)).isEqualTo(item.size()).isBetween(1L,262144L);
            body = Files.readAllBytes(path);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        assertThat(hash(body)).isEqualTo(item.sha256());
        var parsed = TeamKnowledgeDocuments.read(item.name(), body);
        assertThat(parsed).as(item.name()).isNotEmpty();
        String example;
        if (enterprise) {
            assertThat(parsed.stream().map(s -> new Question(s.prompt(),s.text())).toList()).containsExactlyElementsOf(item.questions());
            example = item.questions().getFirst().question();
        } else {
            example = item.scenario() + switch (item.kind()) {
                case "guide" -> "的操作指引列出了哪些办理步骤？";
                case "case" -> "的研判案例怎样解释异常原因？";
                case "handoff" -> "的交接底稿列出了哪些移交凭据？";
                case "ledger" -> "的核对台账中，各组差额是多少？";
                default -> throw new IllegalArgumentException("未识别的校园资料类型");
            };
        }
        UUID owner=PEOPLE.get(item.owner()), applicant=PEOPLE.get(item.applicant());
        assertThat(owner).isNotNull();
        assertThat(applicant).isNotNull().isNotEqualTo(owner);
        var file = db.sql("""
                SELECT f.id,f.current_version_id,f.security_level,LOWER(HEX(v.sha256)) AS sha,v.size_bytes
                FROM file_entries f JOIN file_versions v ON v.file_id=f.id AND v.id=f.current_version_id
                WHERE f.owner_id=? AND f.name=? AND f.kind='FILE' AND f.state='ACTIVE' AND v.integrity_status='VERIFIED'
                """).params(owner.toString(),item.name()).query((row,i) -> new Version(row.getString(1),
                row.getString(2),row.getString(3),row.getString(4),row.getLong(5))).optional();
        Version version;
        if (file.isPresent()) {
            version = file.orElseThrow();
            assertThat(version.hash()).as(item.name()).isEqualTo(item.sha256());
            assertThat(version.size()).as(item.name()).isEqualTo(item.size());
            assertThat(version.level()).as(item.name()).isEqualTo(item.level());
        } else {
            assertThat(enterprise).as("校园清单中的原件必须已在当前工作台").isTrue();
            var info = files.upload(new RequestContext(owner,UUID.randomUUID(),"127.0.0.1"),
                    item.name(),body,item.level(),applicant);
            version = new Version(info.id().toString(),info.versionId().toString(),info.securityLevel(),item.sha256(),body.length);
        }
        // 登记前从工作台配置的存储读回对应版本。重复导入也要核对密文和清单，
        // 避免目录配错时仅凭数据库中的文件名、摘要就将无法预览的版本登记为可用。
        var verified = files.verifyTeamSource(owner, UUID.fromString(version.file()),
                UUID.fromString(version.version()), version.level());
        assertThat(verified).as(item.name()).isPresent();
        String sourceCode = "T-" + hash(item.name().getBytes(StandardCharsets.UTF_8)).substring(0,22);
        var existing = db.sql("SELECT file_id,version_id,approved_level,topic_name,example_question FROM knowledge_demo_sources WHERE scope_id=? AND source_code=?")
                .params(SCOPE,sourceCode).query((row,i) -> List.of(row.getString(1),row.getString(2),row.getString(3),
                        row.getString(4),row.getString(5))).optional();
        if (existing.isPresent()) {
            assertThat(existing.orElseThrow()).as(item.name()).containsExactly(version.file(),version.version(),
                    version.level(),item.category(),example);
            return;
        }
        db.sql("""
                INSERT INTO knowledge_demo_sources(scope_id,source_code,file_id,version_id,approved_level,topic_name,example_question)
                VALUES (?,?,?,?,?,?,?)
                """).params(SCOPE,sourceCode,version.file(),version.version(),version.level(),item.category(),example).update();
    }

    static UUID id(int suffix) { return UUID.fromString("00000000-0000-4000-8000-0000000000"+suffix); }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
}
