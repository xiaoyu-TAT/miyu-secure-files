package com.miyu.backend.security;

import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.RolePolicyService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * 登录表单的验证码另测，不增加任何测试专用 HTTP 端点。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_ISOLATED_WORKSPACE", matches = "true")
@ActiveProfiles({"mysql", "https"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"miyu.https.demo=true", "miyu.https.enterprise-demo=true", "miyu.https.knowledge-demo=true"})
class WorkspaceBrowserDrill {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired Environment env;
    @Autowired LocalSessions sessions;
    @Autowired ObjectMapper json;
    @Autowired IntegrityService checks;
    @Autowired RolePolicyService roles;
    @Autowired com.miyu.backend.service.ShareService shares;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;

    private long count(String sql) { return db.sql(sql).query(Long.class).single(); }

    @Test
    void isolatedWorkspace() throws Exception {
        assertThat(count("SELECT COUNT(*) FROM file_entries")).isEqualTo(24);
        assertThat(count("SELECT COUNT(*) FROM knowledge_demo_sources")).isEqualTo(24);
        assertThat(count("SELECT COUNT(*) FROM role_menus WHERE menu_code='CAMPUS_KNOWLEDGE'")).isZero();
        var options = roles.catalog(UUID.fromString("00000000-0000-4000-8000-000000000015"));
        assertThat(options.permissions()).noneMatch(p -> p.code().equals("MANAGE_KNOWLEDGE"));
        assertThat(options.menus()).noneMatch(m -> m.code().equals("CAMPUS_KNOWLEDGE"));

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
        for (String key : List.of("OWNER","APPLICANT","ADMIN","AUDITOR","SUPERADMIN")) {
            if (rows > 0 && !"OWNER".equals(key)) continue;
            var name = key.toLowerCase(Locale.ROOT);
            var login = sessions.login(name, null, env.getRequiredProperty("MIYU_DEMO_" + key),
                    false, UUID.randomUUID(), "127.0.0.1");
            cookies.put(name, login.refreshToken());
        }
        // 仅功能演练在内存传递两份合成 PDF。分享规模测量不读取或创建任何验收附件。
        var samples = rows > 0 ? List.<byte[]>of() : List.of(chart(1), chart(2));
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
                stdin.write(json.writeValueAsBytes(Map.of("port", port, "roles", cookies, "rows", rows, "samples", samples)));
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
