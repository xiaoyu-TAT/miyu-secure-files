package com.miyu.backend.security;

import com.miyu.backend.ai.campus.HutbCorpus;
import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.FileService;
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
class WorkspaceBrowserDrill {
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
        boolean catalog = "catalog".equals(env.getRequiredProperty("MIYU_BROWSER_PHASE"));
        // 浏览器继续使用岗位代号选择会话，登录一律使用湖南工商大学演示账号。
        var accounts = Map.of("OWNER", "jw", "APPLICANT", "js", "ADMIN", "sp", "AUDITOR", "sj", "SUPERADMIN", "gl");
        for (String key : accounts.keySet()) {
            if ((rows > 0 && !"OWNER".equals(key)) || (catalog && !"APPLICANT".equals(key))) continue;
            var name = key.toLowerCase(Locale.ROOT);
            var login = sessions.login(accounts.get(key), null, env.getRequiredProperty("MIYU_DEMO_" + key),
                    false, UUID.randomUUID(), "127.0.0.1");
            cookies.put(name, login.refreshToken());
        }
        // 仅功能演练在内存传递两份合成 PDF。分享规模测量不读取或创建任何验收附件。
        var samples = rows > 0 || catalog ? List.<byte[]>of() : List.of(chart(1), chart(2));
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
                stdin.write(json.writeValueAsBytes(Map.of("port", port, "roles", cookies, "rows", rows, "samples", samples, "catalog", catalog)));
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
