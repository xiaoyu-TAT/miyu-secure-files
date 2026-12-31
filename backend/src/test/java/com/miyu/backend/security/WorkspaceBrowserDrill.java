package com.miyu.backend.security;

import com.miyu.backend.ai.campus.HutbCorpus;
import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.FileService;
import com.miyu.backend.search.IsolatedWorkflow;
import com.miyu.backend.search.EnterpriseSearch;
import com.miyu.backend.service.ApprovalService;
import org.springframework.context.annotation.Import;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.RolePolicyService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仅由 workspace_check.py 在一次性数据库中运行。第一进程留下排队校验任务，
 * 第二进程复用同一私有存储，浏览器通过真实 Cookie 轮换建立五个互相独立的工作台。
 * 校园目录专项使用独立的合成资料和账号。登录表单的验证码另测，不增加测试专用 HTTP 端点。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_ISOLATED_WORKSPACE", matches = "true")
@ActiveProfiles({"mysql", "https"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "miyu.https.demo=true")
@Import(IsolatedWorkflow.class)
class WorkspaceBrowserDrill {
    @Autowired EnterpriseSearch enterpriseSearch;
    @Autowired ApprovalService approvalService;
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired CampusKnowledgeRepository campus;
    @Autowired Environment env;
    @Autowired LocalSessions sessions;
    @Autowired ObjectMapper json;
    @Autowired IntegrityService checks;
    @Autowired FileService files;
    @Autowired RolePolicyService roles;
    @Autowired com.miyu.backend.service.ShareService shares;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;

    private long count(String sql) { return db.sql(sql).query(Long.class).single(); }

    @Test
    void isolatedWorkspace() throws Exception {
        String phase=env.getRequiredProperty("MIYU_BROWSER_PHASE");
        if (List.of("hybrid","hybrid_restart").contains(phase)) {
            boolean restart="hybrid_restart".equals(phase);
            assertThat(count("SELECT COUNT(*) FROM file_entries")).isEqualTo(restart?1:0);
            assertThat(drive(0)).isEqualTo(phase+"_passed");
            IsolatedWorkflow.verify(restart,db,enterpriseSearch,approvalService);
            System.out.println("HYBRID_DB_VERIFIED "+phase);
            return;
        }
        if ("enterprise".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"))) {
            // 从空库开始，由工作台真实上传首版和新版。浏览器完成后用独立连接复核持久状态。
            assertThat(count("SELECT COUNT(*) FROM file_entries")).isZero();
            assertThat(drive(0)).isEqualTo("enterprise_passed");
            verifyEnterprise();
            System.out.println("ENTERPRISE_DB_VERIFIED");
            return;
        }
        if ("catalog".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"))) {
            seedCatalog();
            assertThat(drive(0)).isEqualTo("passed");
            return;
        }
        // 准备与规模测量都从空库开始，复验阶段只读上次进程已登记的样例，不重复上传。
        if (!"verify".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"))) {
            assertThat(count("SELECT COUNT(*) FROM file_entries")).isZero();
            var owner = UUID.fromString(LocalDemoAccounts.UPLOAD_EMPLOYEE);
            for (int i = 1; i <= 8; i++) {
                files.upload(new RequestContext(owner, UUID.randomUUID(), "127.0.0.1"), "合成教学记录 " + i + ".txt",
                        ("教学演练 " + i).getBytes(StandardCharsets.UTF_8), "INTERNAL", null);
            }
        }
        assertThat(count("SELECT COUNT(*) FROM file_entries")).isEqualTo(8);
        var options = roles.catalog(UUID.fromString("00000000-0000-4000-8000-000000000015"));
        assertThat(options.permissions()).anyMatch(p -> p.code().equals("MANAGE_KNOWLEDGE"));
        assertThat(options.menus().stream().filter(m -> m.permission().equals("USE_KNOWLEDGE"))
                .map(RolePolicyService.Menu::code).toList()).containsExactly("CAMPUS_KNOWLEDGE");

        if ("scale".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"))) {
            var workload = new ShareScaleFixture(db, transactions, shares);
            for (int size : List.of(100, 1000, 10000)) {
                long queries = workload.populateAndCount(size);
                var report = drive(size);
                assertThat(report).matches("[0-9]+ [0-9]+ [0-9]+");
                System.out.println("SCALE " + size + " " + queries + " " + report);
            }
            return;
        }
        if ("prepare".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"))) {
            var file = db.sql("SELECT id FROM file_entries WHERE owner_id=? ORDER BY id LIMIT 1")
                    .param(LocalDemoAccounts.UPLOAD_EMPLOYEE).query(String.class).single();
            var actor = UUID.fromString(LocalDemoAccounts.UPLOAD_EMPLOYEE);
            var task = checks.submit(new RequestContext(actor, UUID.randomUUID(), "127.0.0.1"), UUID.fromString(file));
            assertThat(task.status()).isEqualTo("PENDING");
            assertThat(count("SELECT COUNT(*) FROM integrity_checks WHERE status='PENDING'")).isOne();
            return;
        }
        assertThat(env.getRequiredProperty("MIYU_BROWSER_PHASE")).isEqualTo("verify");
        var limit = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (count("SELECT COUNT(*) FROM integrity_checks WHERE status='PENDING'") != 0 && System.nanoTime() < limit) {
            Thread.sleep(100);
        }
        assertThat(count("SELECT COUNT(*) FROM integrity_checks WHERE status='VERIFIED'")).isOne();

        assertThat(drive(0)).isEqualTo("passed");
    }

    /**
     * 同一份文件从内部升至机密，随后批准降低演示密级。只校验事务已提交的业务关系，
     * 不打印授权、链接、令牌、申请理由和文件内容。用状态与时间双重证明旧入口是在有效期内被终止。
     */
    private void verifyEnterprise() {
        assertThat(count("SELECT COUNT(*) FROM file_entries")).isOne();
        assertThat(count("SELECT COUNT(*) FROM file_versions")).isEqualTo(2);
        // 不以页面隐藏代替服务端核验。两名有权者各看到了第一版，升密后协作者搜索范围为空。
        assertThat(count("""
                SELECT COUNT(DISTINCT e.actor_id) FROM audit_events e
                JOIN file_versions v ON e.version_id=v.id AND e.target_id=v.file_id
                JOIN accounts a ON e.actor_id=a.id AND a.username IN ('owner','applicant')
                WHERE v.version_number=1 AND e.action='FILE_SEARCH_SOURCE' AND e.outcome='SUCCESS'
                """)).as("交接双方分别检索到第一版").isEqualTo(2);
        assertThat(count("""
                SELECT COUNT(*) FROM audit_events e JOIN accounts a ON e.actor_id=a.id AND a.username='applicant'
                WHERE e.action='FILE_SEARCH' AND e.outcome='SUCCESS' AND e.reason_code='EMPTY_SCOPE'
                """)).as("升密后同一账号查询为空").isOne();
        assertThat(count("SELECT COUNT(*) FROM audit_events WHERE action IN ('FILE_SEARCH_QUESTION','FILE_SEARCH_CONTEXT')"))
                .as("本机查询没有发起外部请求").isZero();
        assertThat(count("""
                SELECT COUNT(*) FROM file_entries f
                JOIN file_versions a ON a.file_id=f.id AND a.version_number=1 AND a.saved_level='INTERNAL'
                JOIN file_versions b ON b.file_id=f.id AND b.version_number=2 AND b.saved_level='CONFIDENTIAL'
                WHERE f.current_version_id=b.id AND f.security_level='INTERNAL' AND f.state='ACTIVE'
                AND f.retention_until IS NULL AND f.retention_revision=2
                AND b.suggested_level='CONFIDENTIAL' AND JSON_CONTAINS(b.level_reasons,JSON_QUOTE('MOBILE_PATTERN'))
                """)).as("新旧版本及降密前后的记录").isOne();
        assertThat(count("""
                SELECT COUNT(*) FROM file_acl WHERE source_access_request_id IS NOT NULL AND revoked_at < expires_at
                AND JSON_CONTAINS(permissions,JSON_QUOTE('VIEW')) AND JSON_CONTAINS(permissions,JSON_QUOTE('DOWNLOAD'))
                """)).as("原申请授权确已提前结束").isOne();
        assertThat(count("""
                SELECT COUNT(*) FROM audit_events e JOIN file_versions v ON v.id=e.version_id
                WHERE e.target_id=v.file_id AND e.outcome='SUCCESS'
                AND ((e.action='FILE_RETENTION_SET' AND v.version_number=1)
                  OR (e.action='FILE_RETENTION_CANCELLED' AND v.version_number=2))
                """)).as("保留期设置和取消分别对应当时生效的版本").isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM file_shares")).isEqualTo(2);
        assertThat(count("""
                SELECT COUNT(*) FROM file_shares s JOIN file_versions v ON s.confirmed_version_id=v.id
                WHERE v.version_number=1 AND s.permission='DOWNLOAD' AND s.revocation_reason='LEVEL_RAISED'
                AND s.revoked_at<s.expires_at AND s.used_access_count=1 AND s.max_access_count=2
                AND NOT EXISTS (SELECT 1 FROM file_share_sessions t WHERE t.share_id=s.id)
                """)).as("旧下载邀请未耗尽也应失效").isOne();
        assertThat(count("SELECT COUNT(*) FROM file_reviews")).isEqualTo(2);
        assertThat(count("""
                SELECT COUNT(*) FROM file_reviews r JOIN file_shares s ON r.share_id=s.id
                JOIN file_versions v ON v.id=r.version_id AND v.id=s.confirmed_version_id
                JOIN file_share_invitations i ON i.share_id=s.id
                JOIN file_review_invitees m ON m.review_id=r.id AND m.invitee_id=i.invitee_id
                WHERE v.version_number=2 AND r.kind='SHARE' AND r.status='APPROVED'
                AND r.decided_by<>r.applicant_id AND r.decided_by<>i.invitee_id AND r.decided_at=s.created_at
                AND r.permission=s.permission AND s.permission='PREVIEW' AND s.expires_at=r.expires_at
                AND s.creator_id=r.applicant_id AND s.used_access_count=1 AND s.inbox_enabled
                """)).as("批准时才向申请指定的人发出同范围邀请").isOne();
        assertThat(count("""
                SELECT COUNT(*) FROM file_reviews WHERE kind='DOWNGRADE' AND status='APPROVED'
                AND decided_by<>applicant_id AND security_level='CONFIDENTIAL' AND target_level='INTERNAL'
                AND share_id IS NULL
                """)).as("降密独立审批，不额外发出邀请").isOne();
        assertThat(count("""
                SELECT COUNT(DISTINCT e.action) FROM audit_events e JOIN file_entries f ON f.id=e.target_id
                WHERE e.outcome='SUCCESS' AND e.reason_code='LEVEL_RAISED'
                AND e.action IN ('ACL_REVOKED','SHARE_REVOKED')
                """)).as("升密同时结束两条旧路径且各有审计").isEqualTo(2);
        assertThat(count("""
                SELECT COUNT(*) FROM audit_events e JOIN file_reviews r ON r.id=e.file_review_id
                JOIN file_shares s ON s.id=e.share_id AND s.id=r.share_id
                WHERE e.action='SHARE_REVIEW_APPROVED' AND e.outcome='SUCCESS' AND e.actor_id=r.decided_by
                AND e.version_id=r.version_id AND e.target_id=r.file_id
                """)).as("机密审批可按本次编号回查").isOne();
        assertThat(count("""
                SELECT COUNT(*) FROM audit_events e JOIN file_shares s ON s.id=e.share_id
                WHERE s.permission='PREVIEW' AND e.action='SHARE_DOWNLOAD' AND e.outcome='DENIED'
                """)).as("仅预览时下载由服务端拒绝").isOne();
    }

    /**
     * 在独立空库中混排两份个人档案和七个主题的通用资料，资料标题及出处均为测试值。
     * 直接写入仓库层模拟已发布快照，不读用户资料目录，也不发起任何问答或联网请求。
     */
    private void seedCatalog() throws Exception {
        assertThat(count("SELECT COUNT(*) FROM hutb_kb_documents")).isZero();
        var member = db.sql("SELECT id FROM accounts WHERE username='js'").query(String.class).single();
        assertThat(campus.addActiveMember(UUID.fromString(member))).isOne();
        var topics = List.of("智慧校园", "图书服务", "教务学籍", "招生就业", "校情与校区", "后勤保障", "场馆服务");
        int general = 0;
        for (int i = 0; i < 16; i++) {
            boolean personal = i == 4 || i == 10;
            String person = i == 4 ? "示例甲" : "示例乙";
            String topic = personal ? "公开师资" : topics.get(general++ % topics.size());
            String title = personal ? person + "（公开师资）" : i == 0 ? "教师校园网服务" : topic + "办事指南 " + i;
            String question = personal ? person + "老师属于哪个学院？" : i == 0 ? "教师如何连接校园网？" : title + "如何办理？";
            var source = new HutbCorpus.Source(title, "https://example.hutb.edu.cn/szdw/content_" + (100 + i) + ".html",
                    "2026-12-01", "仅合成演练", "2026-12-20", "目录检查", "仅供测试");
            var doc = new HutbCorpus.Document(title, topic, List.of(question), List.of("合成资料"), List.of(source));
            var snapshot = json.writeValueAsString(doc);
            var id = UUID.randomUUID();
            var digest = MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(StandardCharsets.UTF_8));
            campus.insertDraft(id, "catalog-" + (100 + i));
            campus.insertVersion(id, 1, HexFormat.of().formatHex(digest), snapshot);
            campus.updateStatus(id, "PUBLISHED");
        }
        assertThat(campus.published()).hasSize(16);
    }

    /**
     * 生成两页清晰可区分的合成图表。每版、每页都有不同的柱长，浏览器可以直接对照
     * 预览产物的差异。使用 PDF 矢量矩形，不依赖宿主机字体或仓库中的样例附件。
     */
    private static byte[] chart(int revision) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            for (int page = 1; page <= 2; page++) {
                var sheet = new PDPage(PDRectangle.A4);
                doc.addPage(sheet);
                try (var pen = new PDPageContentStream(doc, sheet)) {
                    for (int row = 0; row < 5; row++) {
                        pen.addRect(60, 680 - row * 110, 50 + row * 35 + page * 75 + revision * 25, 36);
                        pen.fill();
                    }
                }
            }
            doc.save(bytes);
        }
        return bytes.toByteArray();
    }

    /** 普通演练与可选的分享测量共用一次性浏览器身份。测量只使用文件所有者。 */
    private String drive(int rows) throws Exception {
        // 口令不离开 JVM。每一份刷新凭据仅在子进程标准输入中传递一次，不使用命令行、文件或日志。
        var cookies = new LinkedHashMap<String,String>();
        String phase=env.getRequiredProperty("MIYU_BROWSER_PHASE");
        boolean hybrid=List.of("hybrid","hybrid_restart").contains(phase);
        boolean catalog = "catalog".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"));
        boolean enterprise = "enterprise".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"));
        // 浏览器只传参与本轮的岗位凭据，沿用隔离新库初始化的合成账号。
        var accounts = enterprise || hybrid
                ? Map.of("OWNER", "owner", "APPLICANT", "applicant", "ADMIN", "admin", "AUDITOR", "auditor", "SUPERADMIN", "superadmin")
                : Map.of("OWNER", "jw", "APPLICANT", "js", "ADMIN", "sp", "AUDITOR", "sj", "SUPERADMIN", "gl");
        if (enterprise || hybrid) {
            // 通过实际账号与角色关系确认场景，避免把校园演示截屏当作企业岗位的证据。
            assertThat(count("SELECT COUNT(*) FROM accounts")).isEqualTo(5);
            assertThat(count("""
                    SELECT COUNT(*) FROM accounts a JOIN departments d ON a.department_id=d.id
                    JOIN account_roles ar ON ar.account_id=a.id JOIN roles r ON r.id=ar.role_id
                    WHERE d.name='密屿示例企业' AND a.display_name=r.name
                    AND (a.username, r.id) IN (('owner','EMPLOYEE'), ('applicant','COLLABORATOR'),
                        ('admin','ADMIN'), ('auditor','AUDITOR'), ('superadmin','SUPER_ADMIN'))
                    """)).isEqualTo(5);
        }
        for (String key : accounts.keySet()) {
            if ((rows > 0 && !"OWNER".equals(key)) || (catalog && !"APPLICANT".equals(key))
                    || (enterprise && "SUPERADMIN".equals(key))
                    || (hybrid && !List.of("OWNER","APPLICANT","ADMIN").contains(key))) continue;
            var name = key.toLowerCase(Locale.ROOT);
            var login = sessions.login(accounts.get(key), null, env.getRequiredProperty("MIYU_DEMO_" + key),
                    false, UUID.randomUUID(), "127.0.0.1");
            cookies.put(name, login.refreshToken());
        }
        // 企业演练由 Node 在内存中准备两版 TXT。只有原工作台专项需要合成 PDF。
        var samples = rows > 0 || catalog || enterprise || hybrid ? List.<byte[]>of() : List.of(chart(1), chart(2));
        var driver = new ProcessBuilder("node", env.getRequiredProperty("MIYU_WORKSPACE_SCRIPT"));
        driver.environment().clear();
        for (String key : List.of("PATH", "HOME", "LANG", "MIYU_PLAYWRIGHT_DIR",
                "MIYU_BROWSER_ENGINE", "MIYU_BROWSER_EVIDENCE_DIRECTORY")) {
            if (System.getenv(key) != null) driver.environment().put(key, System.getenv(key));
        }
        driver.redirectError(ProcessBuilder.Redirect.DISCARD);
        var browser = driver.start();
        try {
            try (var stdin = browser.getOutputStream()) {
                stdin.write(json.writeValueAsBytes(Map.of("port", port, "roles", cookies, "rows", rows, "samples", samples, "catalog", catalog, "phase", phase)));
            }
            assertThat(browser.waitFor(rows > 0 ? 900 : 180, TimeUnit.SECONDS)).isTrue();
            var result = new String(browser.getInputStream().readNBytes(256), StandardCharsets.US_ASCII).strip();
            // 只转发固定步骤代码，浏览器异常可能包含地址、身份和表单内容。
            if (result.matches("[a-z0-9_ -]{1,100}")) System.out.println("WORKSPACE_STATUS " + result);
            assertThat(browser.exitValue()).isZero();
            return result.matches("[a-z0-9_ -]{1,100}") ? result : "invalid";
        } finally { if (browser.isAlive()) browser.destroyForcibly(); }
    }
}
