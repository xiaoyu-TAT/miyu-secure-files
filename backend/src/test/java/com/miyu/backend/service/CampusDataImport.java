package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.storage.UploadPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 校园样本的一次性本机导入入口。显式选择 -Dtest=CampusDataImport 并提供清单后才运行。
 * 读取 generate_materials.py 的产物，用真实业务服务写入文件、授权、分享及操作审计。
 * 仅存在于测试类路径。目标实例应先完成迁移及校园账号初始化。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_CAMPUS_MANIFEST", matches = ".+")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"miyu.https.demo=false", "spring.flyway.enabled=false"})
@Import(CampusDataImport.TimeConfig.class)
class CampusDataImport {
    private static final Map<String, UUID> ACCOUNTS = Map.of(
            "jw", campusId(11), "js", campusId(12), "sp", campusId(13), "sj", campusId(14), "gl", campusId(15));
    private static final Set<String> KINDS = Set.of("guide", "case", "handoff", "ledger");

    /** 一份校园演示材料的清单项。先校验原件，再按指定身份上传。 */
    record Item(
            String name,      // 导入后的文件名
            String path,      // 清单中的原件相对路径
            String level,     // 上传确认的文件密级
            String owner,     // 所有者账号短名
            String category,  // 演示材料所属业务类别
            String scenario,  // 演示的具体办理场景
            String kind,      // 材料类型，例如指南或台账
            String applicant, // 预设的申请人账号短名
            String sha256     // 用于核对磁盘原件的 SHA-256 摘要
    ) {}
    /** 导入文件的顶层结构。 */
    record Manifest(
            List<Item> files  // 本批次准备登记的所有合成材料
    ) {}
    /** 记录模拟办理环节涉及的文件和申请人。 */
    record Access(
            UUID file,      // 模拟申请访问的文件 ID
            UUID applicant  // 执行申请的账号 ID
    ) {}

    @Autowired JdbcClient db;
    @Autowired FileService files;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private ApprovalService approvalService;
    @Autowired ShareService shares;
    @Autowired UploadPolicy uploadPolicy;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired SampleClock clock;

    /** 检查目标库和清单，按模拟时间准备上传、申请、审批和分享场景。 */
    @Test
    void importIntoEmptyCampusWorkspace() throws IOException {
        Path manifest = Path.of(System.getenv("MIYU_CAMPUS_MANIFEST")).toRealPath();
        var items = new ObjectMapper().readValue(manifest.toFile(), Manifest.class).files();
        assertThat(items).isNotEmpty();

        // 工作流参与同一事务。任何摘要、权限或状态验证失败都回滚全部记录，上传服务也会清除密文。
        var tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
    /** 预先确认校园账号和目标库初始状态，避免覆盖既有业务数据。 */
            ensureEmptyCampus();
            importItems(manifest.getParent(), items);
        });
        System.out.printf("校园演示导入完成：%d 份资料全部通过原件回读摘要核验。%n", items.size());
    }

    private void ensureEmptyCampus() {
        // 与上传共享账号行锁。并行导入等待本次提交后重新读取文件数，不会混写第二套样本。
        assertThat(db.sql("SELECT id FROM accounts ORDER BY id FOR UPDATE").query(String.class).list())
                .containsExactlyInAnyOrderElementsOf(ACCOUNTS.values().stream().map(UUID::toString).toList());
        ACCOUNTS.forEach((name, id) -> assertThat(db.sql(
                        "SELECT username FROM accounts WHERE id = ? AND status = 'ACTIVE'")
                .param(id.toString()).query(String.class).single()).isEqualTo(name));
        assertThat(db.sql("SELECT COUNT(*) FROM file_entries").query(Integer.class).single())
                .as("请使用已初始化校园账号且无文件的数据库").isZero();
    }

    private void importItems(Path root, List<Item> items) {
        Instant end = Instant.now().minus(Duration.ofMinutes(30));
        Duration span = Duration.ofDays(6);
        Instant start = end.minus(span);
        var verifiedKinds = new HashSet<String>();
        var expired = new ArrayList<Access>();
        var eligibleSharesByOwner = new HashMap<UUID, Integer>();

        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            Instant uploaded = start.plusMillis(span.toMillis() * i / Math.max(items.size() - 1, 1));
            clock.at(uploaded);
            UUID owner = ACCOUNTS.get(item.owner());
            UUID applicant = ACCOUNTS.get(item.applicant());
            assertThat(owner).isNotNull().isNotEqualTo(ACCOUNTS.get("sj"));
            assertThat(applicant).isNotNull().isNotEqualTo(owner);
            byte[] body = readMaterial(root, item);
            UUID file = files.upload(call(owner), item.name(), body, item.level(), applicant).id();
            assertThat(sha256(files.download(call(owner), file))).isEqualTo(item.sha256());
            if (verifiedKinds.add(item.kind())) verifyPreview(owner, file, item);

            clock.at(uploaded.plus(Duration.ofMinutes(2)));
            exerciseRequest(i, item, file, owner, applicant, uploaded, expired);
            if (!item.level().equals("RESTRICTED")) {
                int index = eligibleSharesByOwner.merge(owner, 1, Integer::sum) - 1;
                if (index % 4 == 0) exerciseShare(index / 4, item, file, owner, applicant, uploaded);
            }
        }
        assertThat(verifiedKinds).containsExactlyInAnyOrderElementsOf(KINDS);
        clock.at(Instant.now());
        for (Access access : expired) {
            expectDenial(() -> files.download(call(access.applicant()), access.file()), 403, "ACL_EXPIRED");
        }
        assertThat(db.sql("SELECT COUNT(*) FROM file_entries").query(Integer.class).single()).isEqualTo(items.size());
    }

    /** 相对路径、实际文件大小及生成时摘要均校验，防止导入错误目录或修改过的样本。 */
    private byte[] readMaterial(Path root, Item item) {
        try {
            Path file = root.resolve(item.path()).toRealPath();
            assertThat(file.startsWith(root) && Files.isRegularFile(file)).isTrue();
            assertThat(Files.size(file)).isBetween(1L, uploadPolicy.maxFileBytes());
            byte[] bytes = Files.readAllBytes(file);
            assertThat(sha256(bytes)).as(item.name()).isEqualTo(item.sha256());
            return bytes;
        } catch (IOException exception) {
            throw new UncheckedIOException("无法读取校园资料", exception);
        }
    }

    /** 抽查演示原件的预览交付，避免只登记元数据却无法读取内容。 */
    private void verifyPreview(UUID owner, UUID file, Item item) {
        switch (item.kind()) {
            case "guide" -> {
                var result = files.readContent(call(owner), file, false);
                assertThat(result.mediaType()).isEqualTo("text/plain");
                assertThat(sha256(result.body())).isEqualTo(item.sha256());
            }
            case "case" -> {
                var result = files.readContent(call(owner), file, false, 1);
                assertThat(result.mediaType()).isEqualTo("image/png");
                assertThat(result.previewPages()).isPositive();
                assertThat(HexFormat.of().formatHex(result.body(), 0, 8)).isEqualTo("89504e470d0a1a0a");
            }
            case "handoff", "ledger" ->
                    expectDenial(() -> files.readContent(call(owner), file, false), 415, "PREVIEW_UNSUPPORTED");
            default -> throw new IllegalStateException("未知的校园资料类型");
        }
    }

    /** 轮换待审、退回、短期授权、到期、撤销及未申请的文件，让不同账号能接续操作。 */
    private void exerciseRequest(int index, Item item, UUID file, UUID owner, UUID applicant, Instant uploaded,
                                 List<Access> expired) {
        int scenario = index % 11;
        if (scenario > 7) return;
        boolean previewOnly = scenario == 4 && (item.kind().equals("guide") || item.kind().equals("case"));
        String purpose = switch (item.kind()) {
            case "guide" -> "请授权查阅操作说明，供本次材料核对使用。";
            case "case" -> "请授权查阅案例，以便讨论处理步骤。";
            case "handoff" -> "需下载交接记录，核对交付事项和责任分工。";
            default -> "需下载工作台账，逐项复核进度和登记口径。";
        };
        if (scenario == 0 || scenario == 3) {
            expectDenial(() -> files.download(call(applicant), file), 403, "ACCESS_REQUESTABLE");
        }
        UUID request = accessRequests.request(call(applicant), file, true, !previewOnly, item.scenario() + "：" + purpose);
        if (scenario == 0 || scenario == 5) return;
        UUID reviewer = applicant.equals(ACCOUNTS.get("sp")) ? ACCOUNTS.get("gl") : ACCOUNTS.get("sp");
        clock.at(uploaded.plus(Duration.ofMinutes(9)));
        if (scenario == 1) {
            approvalService.decide(call(reviewer), request, false, null, "请补充使用范围和归档日期后重新提交。", null, Set.of());
            return;
        }
        Instant expiry = uploaded.plus(scenario == 3 ? Duration.ofMinutes(24) : Duration.ofDays(14));
        var decision = approvalService.decide(call(reviewer), request, true, expiry, "用途与本次工作相符，已按申请范围授权。", null, previewOnly ? Set.of("VIEW") : Set.of("VIEW", "DOWNLOAD"));
        clock.at(uploaded.plus(Duration.ofMinutes(12)));
        if (previewOnly) {
            files.view(call(applicant), file);
            expectDenial(() -> files.download(call(applicant), file), 403, "DOWNLOAD_NOT_GRANTED");
        } else {
            assertThat(sha256(files.download(call(applicant), file))).isEqualTo(item.sha256());
        }
        if (scenario == 2) {
            clock.at(uploaded.plus(Duration.ofMinutes(18)));
            approvalService.revoke(call(owner), file, decision.grantId());
            expectDenial(() -> files.download(call(applicant), file), 403, "ACL_REVOKED");
        }
        if (scenario == 3) expired.add(new Access(file, applicant));
    }

    /** 各所有者可看到在用、撤销及到期的收件人分享。原始凭证只在此方法中用于收件人校验。 */
    private void exerciseShare(int index, Item item, UUID file, UUID owner, UUID applicant, Instant uploaded) {
        clock.at(uploaded.plus(Duration.ofMinutes(20)));
        int scenario = index % 4;
        UUID second = List.of(ACCOUNTS.get("jw"), ACCOUNTS.get("js"), ACCOUNTS.get("sp")).stream()
                .filter(id -> !id.equals(owner) && !id.equals(applicant)).findFirst().orElseThrow();
        boolean preview = item.kind().equals("guide") || item.kind().equals("case");
        var input = new ShareService.Input(file, "INVITED", scenario == 3 ? List.of(applicant, second) : List.of(applicant),
                preview ? "PREVIEW" : "DOWNLOAD", uploaded.plus(scenario == 2 ? Duration.ofMinutes(26) : Duration.ofDays(7)),
                10, true, null, files.file(call(owner), file).currentVersionId(), UUID.randomUUID());
        var created = shares.create(call(owner), input);
        assertThat(shares.inspect(call(applicant), created.linkToken()).status()).isEqualTo("ACTIVE");
        clock.at(uploaded.plus(Duration.ofMinutes(23)));
        if (scenario == 1) {
            shares.revoke(call(owner), created.share().id());
            expectDenial(() -> shares.inspect(call(applicant), created.linkToken()), 410, "SHARE_UNAVAILABLE");
        } else if (scenario == 3) {
            shares.revokeInvitation(call(owner), created.share().id(), second);
            expectDenial(() -> shares.inspect(call(second), created.linkToken()), 403, "SHARE_INVITATION_REVOKED");
        }
    }

    private static void expectDenial(Runnable action, int status, String code) {
        var rejection = assertThrows(FileWorkflowException.class, action::run);
        assertThat(rejection.status()).isEqualTo(status);
        assertThat(rejection.code()).isEqualTo(code);
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    private static UUID campusId(int suffix) {
        return UUID.fromString("00000000-0000-4000-8000-0000000000" + suffix);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    /** 演示资料使用最近七天的模拟办理时间，业务服务据此计算过期、撤销及审计图表。 */
    @TestConfiguration
    static class TimeConfig {
        @Bean SampleClock sampleClock() { return new SampleClock(); }
    }

    static class SampleClock extends Clock {
        private Instant current = Instant.now();
        void at(Instant time) { current = time; }
        @Override public Instant instant() { return current; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(current, zone); }
    }
}
