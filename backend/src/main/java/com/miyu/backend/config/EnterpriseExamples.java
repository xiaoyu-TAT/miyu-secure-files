package com.miyu.backend.config;

import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.KnowledgeRepository;
import com.miyu.backend.service.FileService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 首次启动企业示例时在 LocalKnowledgeBootstrap 的事务内登记合成资料。
 * 输入只取应用内置清单。每行映射到标准上传接口，版本核对通过后才加入团队范围。
 * 固定账号编号是演示配置，业务请求的身份仍由当前会话确定。
 */
final class EnterpriseExamples {
    private static final String SCOPE = KnowledgeWorkflow.TEAM_SCOPE;
    private static final Map<String, UUID> MEMBERS = Map.of(
            "jw", UUID.fromString(LocalDemoAccounts.UPLOAD_EMPLOYEE),
            "js", UUID.fromString(LocalDemoAccounts.APPLICANT_EMPLOYEE),
            "sp", UUID.fromString("00000000-0000-4000-8000-000000000013"),
            "gl", UUID.fromString("00000000-0000-4000-8000-000000000015"));
    private final KnowledgeRepository repository;
    private final FileService files;

    EnterpriseExamples(KnowledgeRepository repository, FileService files) {
        this.repository = repository;
        this.files = files;
    }

    /** 固定加锁顺序，避免重复启动写出第二批文件。初始化标记和上传一并提交，失败由存储事务清理。 */
    void initialize() throws IOException {
        for (var id : MEMBERS.values().stream().sorted().toList()) repository.lockDemoAccount(id.toString());
        if (!repository.createScope(SCOPE)) return;
        if (repository.hasEntries()) throw new IllegalStateException("只允许在空企业示例库中初始化");
        for (var id : MEMBERS.values()) repository.addMember(SCOPE, id.toString());
        var source = getClass().getResourceAsStream("/knowledge/enterprise-playbooks.tsv");
        if (source == null) throw new IOException("缺少企业示例清单");
        try (var input = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
            var rows = input.lines().toList();
            if (rows.size() != 25 || !rows.getFirst().startsWith("主题\t场景\t所有者\t指定申请人\t密级\t")) {
                throw new IOException("企业示例清单不完整");
            }
            for (int i = 1; i < rows.size(); i++) seed(rows.get(i).split("\t", -1), i);
        }
    }

    /** 与命令行资料生成器共用一份原始清单。问题、标题、主题与上传正文严格对应。 */
    private void seed(String[] row, int index) throws IOException {
        if (row.length != 17 || Arrays.stream(row).anyMatch(String::isBlank)
                || !MEMBERS.keySet().containsAll(List.of(row[2],row[3])) || row[2].equals(row[3])) {
            throw new IOException("企业演示条目校验未通过");
        }
        UUID owner = MEMBERS.get(row[2]);
        String title = row[0] + " · " + row[1];
        var file = files.upload(new RequestContext(owner, UUID.randomUUID(), "127.0.0.1"),
                title + ".txt", render(title, row), row[4], MEMBERS.get(row[3]));
        if (files.verifyTeamSource(owner, file.id(), file.versionId(), row[4]).isEmpty()) {
            throw new IOException("企业示例版本校验未通过");
        }
        repository.registerExample(SCOPE, "SME-" + index, file.id(), file.versionId(), row[4], row[0], row[9]);
    }

    /** 原件使用 UTF-8 和固定换行，变更段落时同步核对离线生成器的内容一致性。 */
    static byte[] render(String title, String[] row) {
        var body = new StringBuilder("# ").append(title).append("\n\n中小企业协作演练资料\n")
                .append("本文采用虚构企业的流程与算例，实际办理以所在组织批准的流程及适用要求为准。\n\n使用场景\n")
                .append(row[7]).append("\n\n岗位与记录\n经办岗位：").append(row[5])
                .append("\n复核岗位：").append(row[6]).append("\n办理记录字段：").append(row[8])
                .append("\n\n办理步骤与复核问题\n");
        for (int i = 9; i < row.length; i += 2) {
            body.append("\n问：").append(row[i]).append("\n答：").append(row[i + 1]).append('\n');
        }
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }
}
