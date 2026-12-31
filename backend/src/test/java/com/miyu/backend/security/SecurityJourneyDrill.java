package com.miyu.backend.security;

import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.security.JourneyExchange.Role;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static com.miyu.backend.security.JourneyExchange.Role.*;
import static com.miyu.backend.security.JourneyExchange.check;
import static com.miyu.backend.security.JourneyExchange.uuid;
import static org.mockito.Mockito.doAnswer;

/**
 * 同一个文件的 26 步本机验收。仅由 local/recovery/journey.py 显式调用，两次启动均走真实 HTTPS 和 MySQL。
 * 建议先读 runJourney，再按 upload、authorization、sharing、traceability、restored 顺序核对业务。
 * 测试只通过 API 写业务数据。数据库查询提供独立对照，恢复阶段禁止创建演示账号或重建样本。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_JOURNEY_PHASE", matches = "source|restored")
@ActiveProfiles({"mysql", "https"})
@Import(SecurityJourneyDrill.TestTime.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SecurityJourneyDrill {
    // 本演练覆盖普通文件的直发、口令、凭证与恢复。机密文件在独立企业流程中核对先审批后领取。
    private static final String LEVEL = "INTERNAL";
    private static final String PURPOSE = "合成文件协作验收";
    private static final List<String> BOTH = List.of("VIEW", "DOWNLOAD");
    private static final List<String> DIRECT = List.of("FILE_PREVIEW", "FILE_DOWNLOAD", "FILE_VERSION_DOWNLOAD");
    private static final List<String> SHARED = List.of("SHARE_PREVIEW", "SHARE_DOWNLOAD");
    private static final byte[] FIRST = LocalTextClassification.Fixture.PUBLIC_NOTICE.read();
    private static final byte[] SECOND = (new String(FIRST, StandardCharsets.UTF_8) + "\n合成第二版\n")
            .getBytes(StandardCharsets.UTF_8);

    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    @Autowired Environment env;
    @Autowired BoundaryClock clock;
    @MockitoSpyBean LoginCaptchas captchas;
    private final AtomicReference<String> nextAnswer = new AtomicReference<>();
    private final List<Map<String, Object>> steps = new ArrayList<>();
    private final List<Map<String, Object>> backgroundAudits = new ArrayList<>();
    private final Map<String, Object> summary = new LinkedHashMap<>();
    private JourneyExchange api;
    private String file, previous, current, suggestion, share, recipient;
    private String link, ticket; // 仅在源实例进程内使用，恢复时只查分享内部编号
    private Grant view, download, renewal;
    private Instant deadline;
    private int number;
    private int startCall;

    /** 每笔批复与授权单独存放。下载升级不包含查看权，成功下载需同时保存两条依据。 */
    private record Grant(String request, String acl, List<String> permissions, Instant expiresAt) {}

    /** 只有临界点请求使用指定时刻。登录、证书、JWT 与系统时钟不受影响，最终恢复仍读真实时钟。 */
    static final class BoundaryClock extends Clock {
        volatile Instant fixed;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() {
            var instant = fixed;
            return instant == null ? Instant.now() : instant;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestTime {
        @Bean BoundaryClock journeyTime() { return new BoundaryClock(); }
    }

    /** 测试只输出允许字段。失败时只记录断言所在源码行，避免把敏感响应或地址写入测试报告。 */
    @Test
    void runJourney() throws Exception {
        Path report = Path.of(env.getRequiredProperty("MIYU_JOURNEY_REPORT"));
        boolean source = "source".equals(env.getRequiredProperty("MIYU_JOURNEY_PHASE"));
        number = source ? 1 : 26;
        summary.put("steps", steps);
        try (var client = new JourneyExchange(port, Path.of(env.getRequiredProperty("MIYU_HTTPS_DIRECTORY"), "ca.pem"),
                db, json, clock, FIRST, SECOND)) {
            api = client;
            recipient = api.account(COLLABORATOR);
            // 观察真实随机生成结果，不使用固定答案，也不替换校验方法。答案仅供同一测试进程填表。
            doAnswer(call -> {
                String answer = (String) call.callRealMethod();
                nextAnswer.set(answer);
                return answer;
            }).when(captchas).newAnswer();
            if (source) {
                upload();
                authorization();
                sharing();
                traceability();
            } else {
                restored();
            }
            check(number == (source ? 26 : 27));
            summary.put("fileId", file);
            summary.put("versionIds", List.of(previous, current));
            summary.put("shareId", share);
            summary.put("auditChecked", api.events.size());
            summary.put("backgroundAuditChecked", backgroundAudits.size());
            summary.put("auditTotal", count("SELECT COUNT(*) FROM audit_events"));
            Files.write(report, json.writeValueAsBytes(summary));
        } catch (Exception | AssertionError failure) {
            var lines = Arrays.stream(failure.getStackTrace())
                    .filter(frame -> "SecurityJourneyDrill.java".equals(frame.getFileName())
                            || "JourneyExchange.java".equals(frame.getFileName()))
                    .map(frame -> frame.getFileName() + ":" + frame.getLineNumber()).limit(5).toList();
            Files.write(report, json.writeValueAsBytes(Map.of("failedStep", number, "lines", lines,
                    "failureClass", failure.getClass().getSimpleName(), "steps", steps)));
            throw new AssertionError("同一文件验收未通过，步骤 " + number);
        }
    }

    /** 源库和恢复库都经同源图片验证码及登录接口取得独立会话，再按本人资料核对账号及岗位。 */
    private void loginAll() throws Exception {
        login(EMPLOYEE, "jw", "OWNER");
        login(COLLABORATOR, "js", "APPLICANT");
        login(ADMIN, "sp", "ADMIN");
        login(AUDITOR, "sj", "AUDITOR");
        login(SUPER_ADMIN, "gl", "SUPERADMIN");
    }

    private void login(Role role, String login, String credential) throws Exception {
        var challenge = api.post(role, "CAPTCHA", "/auth/captcha", Map.of(), 200, null);
        check(challenge.path("expiresIn").asInt() == 120 && challenge.path("image").asString().startsWith("data:image/png;base64,")
                && !challenge.has("answer"));
        String answer = nextAnswer.getAndSet(null);
        check(answer != null && answer.length() == 4);
        var input = Map.of("loginName", login, "password", env.getRequiredProperty("MIYU_DEMO_" + credential),
                "captchaId", challenge.get("challengeId").asString(), "captchaAnswer", answer);
        var response = api.send(role, "LOGIN", "/auth/login", "POST", input, null, 200, null);
        api.remember(role, response);
        api.event("SUCCESS", null, null, null);
        var profile = api.get(role, "PROFILE", "/me");
        check(api.account(role).equals(profile.get("id").asString())
                && profile.get("roleCodes").equals(json.valueToTree(List.of(role.name()))));
    }

    /** 步骤 2 仅装入待上传样本，步骤 4 在客户端自动模拟确认，步骤 5 才真正提交 multipart。 */
    private void upload() throws Exception {
        check(count("SELECT COUNT(*) FROM file_entries") == 0 && count("SELECT COUNT(*) FROM audit_events") == 0);
        loginAll();
        done(1, "员工及协作岗位", "一次性账号已初始化", "分别取验证码、登录并读取本人角色", "五个独立身份登录成功",
                "五组真实验证码经服务端消费，角色与账号关系一致，刷新 Cookie 属性通过");

        var sample = api.get(EMPLOYEE, "LOAD_FIXTURE", "/file-classification-fixtures/PUBLIC_NOTICE");
        byte[] submitted = sample.get("text").asString().getBytes(StandardCharsets.UTF_8);
        check(Arrays.equals(submitted, FIRST) && sample.get("name").asString().endsWith(".txt"));
        check(count("SELECT COUNT(*) FROM file_entries") == 0);
        done(2, "文件所有者", "已获上传权限", "在上传流程载入待提交的内置合成 TXT", "字节与登记样本一致，暂不入库",
                "文件已载入，未触发推理和文件登记");

        var result = api.post(EMPLOYEE, "CLASSIFICATION_SUGGESTION", "/file-classification-suggestions",
                Map.of("fixtureId", "PUBLIC_NOTICE"), 200, null);
        suggestion = uuid(result.get("requestId").asString());
        check(suggestion.equals(api.last().get("requestId")) && "LOCAL_MODEL".equals(result.get("source").asString())
                && LocalTextClassification.MODEL_VERSION.equals(result.get("modelVersion").asString()));
        boolean available = "AVAILABLE".equals(result.get("status").asString());
        check(available || "UNAVAILABLE".equals(result.get("status").asString()));
        String advised = available ? result.get("suggestedSecurityLevel").asString() : null;
        check(available ? Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(advised)
                : result.get("suggestedSecurityLevel").isNull());
        var suggestionAudit = api.event(available ? "SUCCESS" : "FAILURE",
                available ? "CLASSIFICATION_LOCAL_READY" : "CLASSIFICATION_LOCAL_UNAVAILABLE", null, null);
        check(result.path("status").asString().equals(suggestionAudit.get("classificationStatus"))
                && Instant.parse(result.get("expiresAt").asString()).equals(Instant.parse((String) suggestionAudit.get("expiresAt"))));
        check(count("SELECT COUNT(*) FROM file_acl") + count("SELECT COUNT(*) FROM file_shares")
                + count("SELECT COUNT(*) FROM access_requests") + count("SELECT COUNT(*) FROM file_entries") == 0);
        var model = new LinkedHashMap<String, Object>();
        model.put("source", "LOCAL_MODEL");
        model.put("modelVersion", LocalTextClassification.MODEL_VERSION);
        model.put("fixtureId", "PUBLIC_NOTICE");
        model.put("suggestionRequestId", suggestion);
        model.put("httpElapsedMs", api.last().get("elapsedMs"));
        model.put("status", available ? "AVAILABLE" : "UNAVAILABLE");
        model.put("suggestedSecurityLevel", advised);
        summary.put("classification", model);
        done(3, "文件所有者", "仅已载入内置样例", "按样例编号主动请求本机推理", "给出建议且不创建文件、审批、授权或分享",
                available ? "本机建议 " + advised + "，未改变业务权限" : "本机未返回有效建议，继续手动分级");
        if (!available) steps.getLast().put("passed", false);

        model.put("choice", LEVEL);
        model.put("confirmationMode", "AUTOMATED_CLIENT_SELECTION");
        check(count("SELECT COUNT(*) FROM file_entries") == 0);
        done(4, "文件所有者（自动化）", "建议请求已完成", "在测试客户端明确选定 INTERNAL", "仅改变待提交选项",
                "自动化模拟确认内部文件，无独立 HTTP 请求，未计作本人手工操作");

        var created = api.upload("FILE_UPLOAD", "/files", submitted, Map.of("securityLevel", LEVEL,
                "requestApplicantId", recipient, "classificationRequestId", suggestion));
        file = uuid(created.get("id").asString());
        previous = uuid(created.get("currentVersionId").asString());
        check(created.get("encrypted").asBoolean() && LEVEL.equals(created.get("securityLevel").asString())
                && recipient.equals(created.get("requestApplicantId").asString()) && !created.has("storageKey")
                && !created.has("cipherNonce") && !created.has("storagePath"));
        var upload = api.event("SUCCESS", null, file, recipient);
        check(suggestion.equals(upload.get("classificationRequestId")) && LEVEL.equals(upload.get("confirmedSecurityLevel"))
                && Objects.equals(model.get("status"), upload.get("classificationStatus")));
        model.put("serverSecurityLevel", LEVEL);
        api.last().put("business", LEVEL);
        // 必须等首版的真实异步任务完成后才换版。否则允许取消的旧任务可能来不及执行，
        // 导致这次验收实际覆盖的版本数和应有审计条数随机器速度变化。
        var first = indexForUpload(previous, upload);
        var changed = api.upload("FILE_VERSION_UPLOADED", base() + "/versions", SECOND, Map.of("expectedCurrentVersionId", previous));
        current = uuid(changed.get("id").asString());
        check(!current.equals(previous) && changed.get("number").asInt() == 2 && changed.get("current").asBoolean());
        var update = api.event("SUCCESS", null, file, null);
        check(current.equals(update.get("versionId")) && previous.equals(update.get("sourceVersionId")));
        var second = indexForUpload(current, update);
        check(!first.generation().equals(second.generation()));
        // 这两个字段只供恢复阶段在临时目录内核对，最终报告不带内部索引批次。
        summary.put("currentGeneration", second.generation());
        summary.put("indexUpdatedAt", second.updatedAt().toString());
        verifyStorage();
        check(count("SELECT COUNT(*) FROM file_acl") == 0);
        done(5, "文件所有者", "已确认密级和指定申请人", "正式上传并为同一文件提交字节不同的第二版", "两版均为密文且认证解密一致",
                "同一条目保留两个独立版本，分别建成本机索引并留痕，仅当前版本仍可检索，指定申请人无初始授权");
        steps.getLast().put("backgroundAudits", List.copyOf(backgroundAudits));
    }

    private record IndexState(String generation, String reason, Instant updatedAt) {}

    /**
     * 等生产调度器从真实密文加载本机索引，不通过测试代码直接写入 READY。
     * 恢复后数据库里已有 READY，需要等同一批次的发布时间严格晚于快照，避免把旧状态误当作重建成功。
     * 仅允许当前版本有一条本地索引记录。演练未申请云端处理，因此不能发出向量任务。
     */
    private IndexState awaitLocalIndex(String version, Instant after) throws InterruptedException {
        long start = System.nanoTime();
        while (System.nanoTime() - start < Duration.ofSeconds(20).toNanos()) {
            var ready = db.sql("""
                    SELECT s.generation, s.eligibility, s.updated_at
                    FROM file_search_state s JOIN file_entries f ON s.file_id=f.id AND s.version_id=f.current_version_id
                    WHERE s.file_id=? AND s.version_id=? AND s.security_level=? AND s.state='READY'
                      AND s.part_count>0 AND s.embedding='NONE' AND s.vector_blob IS NULL
                    """).params(file, version, LEVEL).query((r, i) -> new IndexState(uuid(r.getString(1)), r.getString(2),
                    r.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC))).optional();
            if (ready.isPresent() && ready.get().updatedAt().isAfter(after)) {
                check(count("SELECT COUNT(*) FROM file_search_state") == 1 && count("SELECT COUNT(*) FROM file_ai_reviews") == 0);
                return ready.get();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("未在限定时间内完成当前版本的本机索引");
    }

    /** 每个确定版本都应只产生一笔系统审计，时间从对应上传业务事件开始计算。 */
    private IndexState indexForUpload(String version, Map<String, Object> upload) throws InterruptedException {
        var state = awaitLocalIndex(version, Instant.EPOCH);
        backgroundAudits.add(api.indexEvent(file, version, state.reason(), Instant.parse((String) upload.get("occurredAt"))));
        check(count("SELECT COUNT(*) FROM audit_events WHERE action='FILE_INDEX_LOCAL'") == backgroundAudits.size());
        return state;
    }

    /** 在临时私有目录核对原件、元数据及 AES-GCM 认证解密，不将存储键、密钥、摘要或原文写入证据。 */
    private void verifyStorage() throws Exception {
        check(count("""
                SELECT COUNT(*) FROM file_entries WHERE id=? AND owner_id=? AND request_applicant_id=?
                AND current_version_id=? AND security_level=? AND state='ACTIVE'
                """, file, api.account(EMPLOYEE), recipient, current, LEVEL) == 1);
        var directory = Path.of(env.getRequiredProperty("miyu.storage.directory"));
        check(Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------")));
        int checked = 0;
        for (String version : List.of(previous, current)) {
            byte[] bytes = version.equals(previous) ? FIRST : SECOND;
            var row = db.sql("""
                    SELECT storage_key, cipher_nonce, size_bytes, sha256 FROM file_versions
                    WHERE id=? AND file_id=? AND uploaded_by=? AND version_number=? AND integrity_status='VERIFIED'
                    """).params(version, file, api.account(EMPLOYEE), ++checked).query().singleRow();
            String key = uuid((String) row.get("storage_key"));
            var object = directory.resolve(key);
            check(Files.getPosixFilePermissions(object).equals(PosixFilePermissions.fromString("rw-------")));
            var ciphertext = Files.readAllBytes(object);
            byte[] nonce = (byte[]) row.get("cipher_nonce");
            check(nonce.length == 12 && ciphertext.length == bytes.length + 16 && !Arrays.equals(ciphertext, bytes)
                    && ((Number) row.get("size_bytes")).longValue() == bytes.length
                    && Arrays.equals((byte[]) row.get("sha256"), MessageDigest.getInstance("SHA-256").digest(bytes)));
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            var material = Base64.getDecoder().decode(env.getRequiredProperty("MIYU_FILE_STORAGE_KEY"));
            check(material.length == 32);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(material, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(key.getBytes(StandardCharsets.US_ASCII));
            check(Arrays.equals(cipher.doFinal(ciphertext), bytes));
        }
        check(count("SELECT COUNT(DISTINCT cipher_nonce) FROM file_versions") == checked);
        summary.put("encryptedVersions", checked);
    }

    /** 通过审批得到两条互补的短期 ACL，全部失效后再申请一条可独立撤销的授权。 */
    private void authorization() throws Exception {
        var hidden = api.get(COLLABORATOR, "LIST", "/files?scope=ALL");
        check(hidden.get("total").asInt() == 0);
        var restricted = api.send(COLLABORATOR, "FILE_DETAIL", base(), "GET", null, null, 403, "ACCESS_REQUESTABLE");
        check("NO_GRANT".equals(json.readTree(restricted.body()).path("details").path("reasonCode").asString()));
        api.event("DENIED", "NO_GRANT", file, recipient);
        done(6, "申请员工", "有申请资格，无直接授权", "查询文件列表，再尝试打开文件详情", "列表无该文件，详情仅提示可申请",
                "列表为空，详情返回 403 ACCESS_REQUESTABLE");

        for (String action : DIRECT) {
            direct(ANONYMOUS, action, 401, "UNAUTHENTICATED", null, null);
            direct(COLLABORATOR, action, 403, "ACCESS_REQUESTABLE", null, null);
            api.plain(action, directPath(action).replace(file, UUID.randomUUID().toString())
                    .replace(previous, UUID.randomUUID().toString()));
        }
        for (Role role : List.of(ADMIN, AUDITOR, SUPER_ADMIN)) direct(role, "FILE_DOWNLOAD", 404, "NOT_FOUND", null, null);
        done(7, "申请员工、三类管理岗位及匿名客户端", "无正文授权", "经三个直接入口请求正文，另发无凭证的明文占位请求",
                "未登录、无授权及仅有岗位权限者均无法取得正文", "匿名 401，可申请员工 403，管理岗位 404，明文 400，均无正文");

        String first = request(List.of("VIEW"));
        done(8, "申请员工", "仅有申请资格", "提交查看申请", "申请待审且未授权", "创建 PENDING 查看申请");

        deadline = Instant.now().plusSeconds(30).truncatedTo(ChronoUnit.MICROS);
        view = approve(first, List.of("VIEW"), deadline);
        done(9, "审批员", "他人查看申请待审", "批准查看并设置演示截止时间", "批准和查看 ACL 同时生效", "审批记录与独立 VIEW 授权已关联");

        var detail = api.get(COLLABORATOR, "FILE_DETAIL", base());
        check(detail.get("permissions").equals(json.valueToTree(List.of("VIEW"))) && detail.get("downloadUntil").isNull()
                && deadline.equals(Instant.parse(detail.get("viewUntil").asString())));
        checkGrant(api.event("SUCCESS", "ACL_ACTIVE", file, recipient), view, view);
        done(10, "申请员工", "查看已获批", "重新读取详情与有效截止时间", "只具备查看权", "详情 200，仅 VIEW 生效");

        direct(COLLABORATOR, "FILE_PREVIEW", 200, null, view, view);
        done(11, "申请员工", "仅查看有效", "请求普通预览", "预览当前版本", "文本预览与第二版逐字节一致");

        for (String action : DIRECT.subList(1, 3)) direct(COLLABORATOR, action, 403, "DOWNLOAD_NOT_GRANTED", null, view);
        done(12, "申请员工", "仅查看有效", "分别请求当前和真实历史原件", "两个下载入口拒绝", "两次 403 DOWNLOAD_NOT_GRANTED，均未交付原件");

        String upgrade = request(List.of("DOWNLOAD"));
        direct(COLLABORATOR, "FILE_DOWNLOAD", 403, "DOWNLOAD_NOT_GRANTED", null, view);
        done(13, "申请员工", "查看有效且未获下载", "单独申请下载，批复前再试下载", "仅补申请下载，待审期间仍拒绝",
                "下载申请 PENDING，下载仍为 403");

        download = approve(upgrade, List.of("DOWNLOAD"), deadline);
        check(!download.acl.equals(view.acl));
        done(14, "审批员", "已有查看权且下载升级待审", "批准下载至相同截止时刻", "保留原查看 ACL，另增下载 ACL",
                "两项独立批准均有效，新增权限仅为 DOWNLOAD");

        for (String action : DIRECT.subList(1, 3)) direct(COLLABORATOR, action, 200, null, download, view);
        done(15, "申请员工", "查看与下载分别有效", "分别下载第二版与首版", "返回各自版本并保留双重授权依据",
                "两份内容不同且分别与对应原件逐字节相同");

        // 等待真实 30 秒短授权截止，随后仅将业务时钟固定到相邻的两个数据库微秒，避免用调度延迟推断临界点。
        check(Instant.now().isBefore(deadline));
        while (Instant.now().isBefore(deadline)) Thread.sleep(Duration.between(Instant.now(), deadline));
        try {
            clock.fixed = deadline.minus(1, ChronoUnit.MICROS);
            direct(COLLABORATOR, "FILE_DOWNLOAD", 200, null, download, view);
            api.last().put("boundary", "ONE_MICROSECOND_BEFORE");
            clock.fixed = deadline;
            for (String action : DIRECT) {
                direct(COLLABORATOR, action, 403, "ACL_EXPIRED", view, null);
                api.last().put("boundary", "AT_EXPIRY");
            }
        } finally {
            clock.fixed = null;
        }
        status(view, "EXPIRED");
        status(download, "EXPIRED");
        check(active() == 0);
        summary.put("expiresAt", deadline.toString());
        done(16, "申请员工", "仅有两条同一截止时刻的短期授权", "等待到期，固定业务时钟复查截止前一微秒和截止瞬间",
                "前一微秒仍可下载，截止瞬间三个入口均拒绝", "前一微秒 200，截止瞬间三次 403 ACL_EXPIRED，恢复实时后两项均已到期");

        renewal = approve(request(BOTH), BOTH, Instant.now().plusSeconds(1800).truncatedTo(ChronoUnit.MICROS));
        check(active() == 1 && !Set.of(view.acl, download.acl).contains(renewal.acl));
        for (String action : DIRECT) direct(COLLABORATOR, action, 200, null, renewal, renewal);
        done(17, "申请员工、审批员", "两条早期授权均到期", "重新提交查看及下载申请并由他人批准", "新授权独立生效",
                "新建一条 VIEW 与 DOWNLOAD 授权，预览与新旧版本下载均成功");

        api.delete(EMPLOYEE, "ACL_REVOKED", base() + "/acl/" + renewal.acl);
        checkGrant(api.event("SUCCESS", null, file, recipient), renewal, null);
        status(renewal, "REVOKED");
        check(active() == 0);
        for (String action : DIRECT) direct(COLLABORATOR, action, 403, "ACL_REVOKED", renewal, null);
        done(18, "文件所有者、申请员工", "唯一有效的直接授权仍未到期", "撤销新授权后请求预览和两版下载", "三个入口均拒绝",
                "撤权 204，三次 403 ACL_REVOKED，原批复仍为 APPROVED");
    }

    /** 申请记录、审批回执和 ACL 分开检查。请求追踪号仅用于单次审计，不作为业务申请编号。 */
    private String request(List<String> actions) throws Exception {
        var reply = api.post(COLLABORATOR, "ACCESS_REQUEST_SUBMITTED", base() + "/access-requests",
                Map.of("permissions", actions, "reason", PURPOSE), 201, null);
        String request = uuid(reply.get("id").asString());
        check(file.equals(reply.path("fileId").asString()) && "PENDING".equals(reply.path("status").asString())
                && reply.get("aclId").isNull() && reply.get("permissions").equals(json.valueToTree(actions)));
        var event = api.event("SUCCESS", null, file, recipient);
        check(request.equals(event.get("accessRequestId")) && !event.containsKey("aclId") && actions.equals(event.get("permissions")));
        check(count("SELECT COUNT(*) FROM file_acl WHERE source_access_request_id=?", request) == 0);
        return request;
    }

    private Grant approve(String request, List<String> actions, Instant until) throws Exception {
        var reply = api.post(ADMIN, "ACCESS_REQUEST_APPROVED", "/access-requests/" + request + "/decisions",
                Map.of("decision", "APPROVE", "expectedGrantPermissions", actions, "expiresAt", until.toString()), 200, null);
        check("APPROVED".equals(reply.path("status").asString()) && "ACTIVE".equals(reply.path("grantStatus").asString())
                && request.equals(reply.path("id").asString()) && until.equals(Instant.parse(reply.path("expiresAt").asString()))
                && api.account(ADMIN).equals(reply.path("decidedBy").path("id").asString()));
        check(reply.path("grantedPermissions").size() == actions.size()
                && actions.stream().allMatch(action -> reply.path("grantedPermissions").toString().contains("\"" + action + "\"")));
        var grant = new Grant(request, uuid(reply.get("aclId").asString()), actions, until);
        checkGrant(api.event("SUCCESS", null, file, recipient), grant, null);
        check(count("""
                SELECT COUNT(*) FROM file_acl a JOIN access_requests r ON r.id=a.source_access_request_id
                WHERE a.id=? AND a.file_id=? AND a.subject_id=? AND a.granted_by=? AND r.id=?
                  AND r.decided_by=a.granted_by AND r.applicant_id=a.subject_id AND r.status='APPROVED'
                  AND r.applicant_id<>r.decided_by AND r.decided_at=a.created_at AND a.revoked_at IS NULL
                  AND a.permissions = CAST(? AS JSON)
                """, grant.acl, file, recipient, api.account(ADMIN), request, json.writeValueAsString(actions)) == 1);
        return grant;
    }

    private void status(Grant grant, String expected) throws Exception {
        var state = api.get(COLLABORATOR, "REQUEST_STATUS", "/access-requests/" + grant.request);
        check("APPROVED".equals(state.path("status").asString()) && grant.acl.equals(state.path("aclId").asString())
                && expected.equals(state.path("grantStatus").asString()));
        api.last().put("business", expected);
    }

    private static void checkGrant(Map<String, Object> event, Grant primary, Grant alsoView) {
        check(Objects.equals(primary == null ? null : primary.acl, event.get("aclId"))
                && Objects.equals(primary == null ? null : primary.request, event.get("accessRequestId"))
                && Objects.equals(alsoView == null ? null : alsoView.acl, event.get("viewAclId"))
                && Objects.equals(alsoView == null ? null : alsoView.request, event.get("viewAccessRequestId"))
                && Objects.equals(primary == null ? null : primary.expiresAt.toString(), event.get("expiresAt"))
                && Objects.equals(primary == null ? List.of() : primary.permissions, event.get("permissions")));
    }

    private String base() { return "/files/" + file; }
    private String directPath(String action) {
        return switch (action) {
            case "FILE_PREVIEW" -> base() + "/preview";
            case "FILE_DOWNLOAD" -> base() + "/download";
            case "FILE_VERSION_DOWNLOAD" -> base() + "/versions/" + previous + "/download";
            default -> throw new IllegalArgumentException();
        };
    }

    /** 当前正文、历史正文和预览使用相同的会话判定，历史入口必须命中首版。匿名只进入请求过滤器。 */
    private void direct(Role role, String action, int http, String code, Grant primary, Grant alsoView) throws Exception {
        boolean history = action.equals("FILE_VERSION_DOWNLOAD");
        api.content(role, action, directPath(action), null, http, code, history ? FIRST : SECOND);
        if (role == ANONYMOUS) return;
        String reason = http == 200 ? (role == EMPLOYEE ? "BASE_ACCESS" : "ACL_ACTIVE")
                : "ACCESS_REQUESTABLE".equals(code) ? "NO_GRANT" : code;
        var event = api.event(http == 200 ? "SUCCESS" : "DENIED", reason, file, api.account(role));
        if (http != 404) check((history ? previous : current).equals(event.get("versionId")));
        checkGrant(event, primary, alsoView);
        check(!event.containsKey("shareId"));
    }

    /** 仅向指定员工发一次邀请。凭证只在当前 JVM 流转，领取次数不等同于正文读取次数。 */
    private void sharing() throws Exception {
        String phrase = UUID.randomUUID().toString();
        var created = api.post(EMPLOYEE, "SHARE_CREATED", "/shares", Map.of(
                "expectedCurrentVersionId", current, "operationId", UUID.randomUUID().toString(),
                "fileId", file, "audience", "INVITED", "inviteeIds", List.of(recipient),
                "permission", "DOWNLOAD", "password", phrase, "maxAccessCount", 1, "watermark", true,
                "expiresAt", Instant.now().plusSeconds(1800).toString()), 201, null);
        share = uuid(created.get("id").asString());
        link = URI.create(created.get("url").asString()).getFragment();
        check(link.matches("[A-Za-z0-9_-]{43}") && file.equals(created.get("fileId").asString())
                && created.get("passwordRequired").asBoolean() && created.get("usedAccessCount").asInt() == 0
                && created.get("invitations").size() == 1 && recipient.equals(created.at("/invitations/0/inviteeId").asString()));
        shareEvent("SUCCESS", null, recipient);
        for (String action : SHARED) {
            String suffix = action.endsWith("PREVIEW") ? "/preview" : "/download";
            api.plain(action, "/public/shares/synthetic-placeholder" + suffix);
            api.content(ANONYMOUS, action, received() + suffix, null, 401, "UNAUTHENTICATED", null);
        }
        done(19, "文件所有者", "文件为内部级且所有者有分享权", "向指定员工创建含口令、水印和一次领取上限的下载邀请",
                "分享创建时不授 ACL，匿名和明文请求仍被拒绝", "201，单一邀请已创建，匿名 401，明文 400，直接授权仍为零");

        var plan = api.get(COLLABORATOR, "SHARE_INSPECT", received());
        check(plan.get("remainingClaims").asInt() == 1 && plan.get("passwordRequired").asBoolean());
        api.post(EMPLOYEE, "SHARE_REDEEM", received() + "/sessions", Map.of(), 403, "SHARE_AUDIENCE_DENIED");
        shareEvent("DENIED", "SHARE_AUDIENCE_DENIED", api.account(EMPLOYEE));
        api.post(COLLABORATOR, "SHARE_REDEEM", received() + "/sessions", Map.of("password", UUID.randomUUID().toString()),
                403, "SHARE_PASSWORD_INVALID");
        shareEvent("DENIED", "SHARE_PASSWORD_INVALID", recipient);
        check(count("SELECT COUNT(*) FROM file_shares WHERE id=? AND used_access_count=0", share) == 1);
        var redeemed = api.post(COLLABORATOR, "SHARE_REDEEM", received() + "/sessions", Map.of("password", phrase), 201, null);
        ticket = redeemed.get("accessTicket").asString();
        check(ticket.matches("[A-Za-z0-9_-]{43}") && redeemed.get("remainingClaims").asInt() == 0
                && redeemed.get("expiresIn").asInt() > 0 && redeemed.get("expiresIn").asInt() <= 300);
        shareEvent("SUCCESS", null, recipient);
        for (String action : SHARED) shared(action, 200);
        done(20, "指定收件人及未受邀账号", "邀请未领取", "核对收件人和口令，领取后预览并下载", "拒绝不扣次数，正确领取后可访问",
                "两项错误领取均为 403，正确领取 201，预览 PNG 可解码且水印与收件人匹配，下载与第二版一致");

        var exhausted = api.post(COLLABORATOR, "SHARE_REDEEM", received() + "/sessions",
                Map.of("password", phrase), 410, "SHARE_UNAVAILABLE");
        check("EXHAUSTED".equals(exhausted.at("/details/status").asString()));
        shareEvent("DENIED", "SHARE_EXHAUSTED", recipient);
        check(active() == 0 && count("SELECT COUNT(*) FROM file_acl") == 3);
        for (String action : DIRECT) direct(COLLABORATOR, action, 403, "ACL_REVOKED", renewal, null);
        for (String action : SHARED) shared(action, 200);
        done(21, "指定收件人", "直接授权已撤，领取额度用完，已领凭证有效", "对比同一身份的普通入口、再次领取和已领凭证",
                "再次领取失败，普通入口拒绝，独立分享仍可用", "领取 410 EXHAUSTED，普通三入口 403，分享两入口 200，ACL 无新增");

        api.delete(EMPLOYEE, "SHARE_REVOKED", "/shares/" + share);
        shareEvent("SUCCESS", "SHARE_REVOKED", null);
        checkRevokedShare();
        done(22, "文件所有者", "已领凭证仍有效", "撤销整条分享并回查状态", "分享终止，清理已发凭证",
                "撤销 204，管理详情 REVOKED，数据库无可用凭证");

        for (String action : SHARED) shared(action, 410);
        var old = api.post(COLLABORATOR, "SHARE_REDEEM", received() + "/sessions", Map.of("password", phrase),
                410, "SHARE_UNAVAILABLE");
        check("REVOKED".equals(old.at("/details/status").asString()));
        shareEvent("DENIED", "SHARE_REVOKED", recipient);
        done(23, "原指定收件人", "分享已撤销", "用原凭证请求预览、下载，并尝试重新领取", "旧凭证及新领取均应失败",
                "三次 410 SHARE_UNAVAILABLE，状态 REVOKED，两入口无正文");
    }

    private String received() { return "/public/shares/" + link; }

    private void checkRevokedShare() throws Exception {
        var state = api.get(EMPLOYEE, "SHARE_STATUS", "/shares/" + share);
        check("REVOKED".equals(state.get("status").asString()) && "MANUAL".equals(state.get("revocationReason").asString())
                && state.get("usedAccessCount").asInt() == 1 && !state.has("url"));
        check(count("SELECT COUNT(*) FROM file_share_sessions") == 0
                && count("SELECT COUNT(*) FROM file_shares WHERE id=? AND file_id=? AND revoked_at IS NOT NULL", share, file) == 1);
        api.last().put("business", "REVOKED");
    }

    private Map<String, Object> shareEvent(String outcome, String reason, String subject) {
        var event = api.event(outcome, reason, file, subject);
        check(share.equals(event.get("shareId")) && !event.containsKey("aclId") && BOTH.equals(event.get("permissions")));
        return event;
    }

    private void shared(String action, int http) throws Exception {
        boolean preview = "SHARE_PREVIEW".equals(action);
        api.content(COLLABORATOR, action, received() + (preview ? "/preview" : "/download"), ticket,
                http, http == 200 ? null : "SHARE_UNAVAILABLE", SECOND);
        var event = shareEvent(http == 200 ? "SUCCESS" : "DENIED", http == 200 ? null : "SHARE_REVOKED", recipient);
        check(Objects.equals(http == 200 ? current : null, event.get("versionId"))
                && Objects.equals(http == 200 && preview ? 1 : null, event.get("previewPage")));
    }

    // 独立列出契约约定的标题、顺序及数据。不能调用生产编码器生成“预期”值，否则错位会同时发生在两端。
    private static final String CSV_HEADER = "事件编号,发生时间（上海）,类别,动作,结果,风险,原因码,操作人编号,关联账号编号,目标编号,"
            + "请求追踪号,申请编号,授权编号,查看申请编号,查看授权编号,原件版本,来源版本,预览页码,分享编号,校验编号,告警编号,"
            + "权限代码,授权截止（上海）,策略角色,策略版本,分级请求编号,导出行数";
    private static final List<String> CSV_FIELDS = List.of("id", "occurredAt", "category", "action", "outcome",
            "risk", "reasonCode", "actorId", "subjectId", "targetId", "requestId", "accessRequestId", "aclId",
            "viewAccessRequestId", "viewAclId", "versionId", "sourceVersionId", "previewPage", "shareId", "checkId",
            "alertId", "permissions", "expiresAt", "policyRoleId", "policyVersion", "classificationRequestId", "exportRows");
    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS")
            .withZone(ZoneId.of("Asia/Shanghai"));

    /** 只使用已经逐项验证过的事件字段。无来源的字段必须留空，尤其不能将文件所有者填为系统任务的操作人。 */
    private static void verifyCsvRow(String[] columns, Map<String, Object> event) {
        check(event != null && columns.length == CSV_FIELDS.size());
        for (int i = 0; i < columns.length; i++) {
            String key = CSV_FIELDS.get(i);
            Object value = event.get(key);
            String expected = Objects.toString(value, "");
            if (value != null && key.endsWith("At")) expected = CSV_TIME.format(Instant.parse(expected));
            if (value instanceof List<?> permissions) {
                expected = permissions.stream().map(Object::toString).collect(Collectors.joining("|"));
            }
            check(expected.equals(columns[i]));
        }
    }

    /**
     * CSV 只在内存比对每行的 27 列和筛选范围。先核对无导出权的审批员被拒，再以审计员查询完整事件。
     * 两类预期记录分别来自前面验证过的 HTTP 请求与两个确切版本的后台任务，不按实际导出条数反推分母。
     */
    private void traceability() throws Exception {
        check(backgroundAudits.size() == 2);
        var relevant = new ArrayList<>(api.events.stream().filter(e -> file.equals(e.get("targetId"))).toList());
        relevant.addAll(backgroundAudits);
        var byId = relevant.stream().collect(Collectors.toMap(e -> (String) e.get("id"), e -> e));
        String export = "/audit-events/export?q=" + file;
        api.send(ADMIN, "AUDIT_EXPORT", export, "GET", null, null, 403, "FORBIDDEN");
        api.event("DENIED", "FORBIDDEN", null, null);
        var response = api.send(AUDITOR, "AUDIT_EXPORT", export, "GET", null, null, 200, null);
        String csv = new String(response.body(), StandardCharsets.UTF_8);
        check(response.headers().firstValue("X-Export-Count").orElseThrow().equals(String.valueOf(relevant.size()))
                && csv.startsWith("\uFEFF" + CSV_HEADER + "\r\n") && csv.endsWith("\r\n") && !csv.contains(PURPOSE)
                && !csv.contains(link) && !csv.contains(ticket) && !csv.contains("sample.txt") && !csv.contains("@"));
        var ids = new HashSet<String>();
        for (String line : csv.lines().skip(1).toList()) {
            var columns = line.split(",", -1);
            check(columns.length == 27 && file.equals(columns[9]) && ids.add(uuid(columns[0])));
            verifyCsvRow(columns, byId.get(columns[0]));
        }
        check(ids.equals(relevant.stream().map(e -> (String) e.get("id")).collect(Collectors.toSet())));
        var exported = api.event("SUCCESS", null, null, null);
        check(Objects.equals(relevant.size(), exported.get("exportRows")));
        summary.put("exportedFileEvents", relevant.size());
        var all = new ArrayList<>(api.events);
        all.addAll(backgroundAudits);
        check(count("SELECT COUNT(*) FROM audit_events") == all.size());
        verifyQuery(null, all);
        done(24, "审批员、审计员", "业务链路已完成", "核对受控导出并查询完整审计", "无导出权时拒绝，有权结果与实际事件一致",
                "审批员导出 403，审计员导出 " + relevant.size() + " 条文件事件，完整查询含 " + api.events.size()
                        + " 条请求审计和 " + backgroundAudits.size() + " 条后台索引审计");

        // 关键词按主授权、同时依赖的查看权、申请、版本和建议引用映射。逐组验证所有命中项，防止漏记。
        for (String key : List.of(file, previous, current, view.request, view.acl, download.request, download.acl,
                renewal.request, renewal.acl, share, suggestion)) {
            var expected = all.stream().filter(row -> row.containsValue(key)).toList();
            check(!expected.isEmpty());
            verifyQuery(key, expected);
        }
        done(25, "审计员", "登录事件与全部业务事件已逐项核对", "按文件、版本、申请、授权、分享和分级请求编号逐组联查",
                "11 组编号命中完整且无额外事件", "11 次查询的事件编号、操作者、时间、关联与原因逐项一致");
    }

    private void verifyQuery(String key, List<Map<String, Object>> expected) throws Exception {
        var page = api.get(AUDITOR, "AUDIT_QUERY", "/audit-events?size=100" + (key == null ? "" : "&q=" + key));
        check(page.get("total").asInt() == expected.size() && page.get("items").size() == expected.size());
        var indexed = page.get("items").valueStream().collect(Collectors.toMap(e -> e.get("id").asString(), e -> e));
        for (var event : expected) {
            var item = indexed.get(event.get("id"));
            check(item != null && item.get("detail").asString().isEmpty() && !item.toString().contains(PURPOSE));
            if ("FILE_INDEX_LOCAL".equals(event.get("action"))) {
                check(item.get("actorId").isNull() && item.get("sourceIp").isNull());
            }
            for (var field : event.entrySet()) {
                JsonNode value = item.get(field.getKey());
                check(value != null);
                if (field.getKey().endsWith("At")) {
                    check(Instant.parse(value.asString()).equals(Instant.parse((String) field.getValue())));
                } else {
                    check(value.equals(json.valueToTree(field.getValue())));
                }
            }
        }
        api.last().put("matches", indexed.size());
        if (key != null) api.last().put("businessId", uuid(key));
    }

    /** 恢复库不重放写操作。依据原有记录核对全部历史 ID、登录后读取、失效条目以及新增审计。 */
    private void restored() throws Exception {
        check(!env.getProperty("miyu.https.demo", Boolean.class, true));
        int oldCount = count("SELECT COUNT(*) FROM audit_events");
        check(oldCount > 0 && count("SELECT COUNT(*) FROM file_entries") == 1);
        file = uuid(db.sql("SELECT id FROM file_entries").query(String.class).single());
        share = uuid(db.sql("SELECT id FROM file_shares").query(String.class).single());
        var versions = db.sql("SELECT id FROM file_versions WHERE file_id=? ORDER BY version_number")
                .param(file).query(String.class).list();
        check(versions.size() == 2);
        previous = uuid(versions.getFirst());
        current = uuid(versions.getLast());
        var grants = db.sql("""
                SELECT source_access_request_id, id, permissions, expires_at FROM file_acl
                WHERE file_id=? AND subject_id=? ORDER BY created_at
                """).params(file, recipient).query((row, i) -> new Grant(uuid(row.getString(1)), uuid(row.getString(2)),
                    json.readTree(row.getString(3)).valueStream().map(JsonNode::asString).toList(),
                    row.getObject(4, java.time.LocalDateTime.class).toInstant(ZoneOffset.UTC))).list();
        check(grants.size() == 3 && active() == 0);
        view = grants.getFirst();
        download = grants.get(1);
        renewal = grants.getLast();
        check(view.permissions.equals(List.of("VIEW")) && download.permissions.equals(List.of("DOWNLOAD"))
                && renewal.permissions.equals(BOTH) && renewal.expiresAt.isAfter(Instant.now()));
        verifyStorage();
        loginAll();
        status(view, "EXPIRED");
        status(download, "EXPIRED");
        status(renewal, "REVOKED");
        checkRevokedShare();
        for (String action : DIRECT) {
            direct(EMPLOYEE, action, 200, null, null, null);
            direct(COLLABORATOR, action, 403, "ACL_REVOKED", renewal, null);
        }
        // 原库的白名单证据独立于 SQL 快照，用于防止仅凭恢复后的事件计数判为通过。
        var origin = json.readTree(Files.readAllBytes(Path.of(env.getRequiredProperty("MIYU_JOURNEY_SOURCE"))));
        check(file.equals(origin.get("fileId").asString()) && share.equals(origin.get("shareId").asString())
                && origin.get("versionIds").equals(json.valueToTree(versions)));
        var loaded = awaitLocalIndex(current, Instant.parse(origin.get("indexUpdatedAt").asString()));
        check(loaded.generation().equals(origin.get("currentGeneration").asString()));
        summary.put("indexUpdatedAt", loaded.updatedAt().toString());
        summary.put("currentGeneration", loaded.generation());
        var all = new ArrayList<Map<String, Object>>();
        for (var step : origin.get("steps")) {
            for (var call : step.get("calls")) {
                if (call.has("audit")) {
                    all.add(json.convertValue(call.get("audit"),
                            new tools.jackson.core.type.TypeReference<Map<String, Object>>() {}));
                }
            }
            if (step.has("backgroundAudits")) {
                check(step.get("number").asInt() == 5 && step.get("backgroundAudits").size() == 2);
                for (var event : step.get("backgroundAudits")) {
                    all.add(json.convertValue(event, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {}));
                }
            }
        }
        // 必须保留两笔原有记录及原追踪号。重新从当前密文加载内存索引不能新增建索引审计。
        int actual = count("SELECT COUNT(*) FROM audit_events WHERE action='FILE_INDEX_LOCAL'");
        check(actual == versions.size() && all.size() == oldCount);
        summary.put("indexEventCount", actual);
        all.addAll(api.events);
        verifyQuery(null, all);
        check(count("SELECT COUNT(*) FROM audit_events") == all.size() && active() == 0);
        done(26, "文件所有者、申请员工、审批员、审计员、平台管理员", "原库已释放，完整快照与两份密文已恢复到新库和新目录",
                "用原账号重新登录，复核两版内容、五个角色、授权历史、分享状态及审计追加",
                "两版内容一致，直接权限和邀请均不复活，历史事件不丢失",
                "所有者三入口 200，申请人三次 403 ACL_REVOKED，分享已撤，保留 " + oldCount + " 条历史事件，新增 "
                        + api.events.size() + " 条请求审计，当前版本的本机索引已重载，未重复记账");
    }

    private int count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Integer.class).single();
    }

    private int active() {
        return count("SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NULL AND expires_at > UTC_TIMESTAMP(6)");
    }

    /** 每步只保存已核验的请求与真实数据库汇总。无请求的客户端选择独立列出，不制造审计或 HTTP 状态。 */
    private void done(int step, String role, String prerequisite, String operation, String expected, String actual) {
        check(number == step);
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("number", step);
        evidence.put("testId", "E2E-%02d".formatted(step));
        evidence.put("role", role);
        evidence.put("precondition", prerequisite);
        evidence.put("operation", operation);
        evidence.put("expected", expected);
        evidence.put("actual", actual);
        evidence.put("calls", List.copyOf(api.calls.subList(startCall, api.calls.size())));
        evidence.put("database", db.sql("""
                SELECT (SELECT COUNT(*) FROM file_entries) AS files, (SELECT COUNT(*) FROM file_versions) AS versions,
                       (SELECT COUNT(*) FROM access_requests WHERE status='PENDING') AS pending,
                       (SELECT COUNT(*) FROM access_requests WHERE status='APPROVED') AS approved,
                       (SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NULL AND expires_at>UTC_TIMESTAMP(6)) AS activeAcl,
                       (SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NULL AND expires_at<=UTC_TIMESTAMP(6)) AS expiredAcl,
                       (SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NOT NULL) AS revokedAcl,
                       (SELECT COUNT(*) FROM file_shares) AS shares, (SELECT COUNT(*) FROM file_share_sessions) AS receipts,
                       (SELECT COUNT(*) FROM audit_events) AS auditEvents
                """).query().singleRow());
        evidence.put("passed", true);
        steps.add(evidence);
        startCall = api.calls.size();
        number++;
    }
}
