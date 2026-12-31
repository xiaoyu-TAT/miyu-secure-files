package com.miyu.backend.search;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 企业检索与独立外发审批的边界类型。问题只在本次调用内使用，不能出现在 URL、异常详情或访问日志。
 * 处理策略包含分段、脱敏、供应商和模型。任何一项变化时应更换标识，旧许可不得覆盖新规则。
 */
public final class EnterpriseModels {
    private EnterpriseModels() {}
    public static final String POLICY = "text-v1.mask-v1.siliconflow-bge-m3.dify-deepseek-flash.v1";

    /** targetId 仅 FILE、FOLDER 可填。只有明确传 true 才表示愿意在本次查询使用获准的外部服务。 */
    public record Question(String question, String scope, UUID targetId, String level, String format, Boolean cloud) {
        @Override public String toString() { return "Question[内容省略]"; }
    }
    public record Reference(UUID fileId, UUID versionId, UUID generation, Integer number) {}
    public record Source(UUID fileId, UUID versionId, UUID generation, int number, String name,
                         String securityLevel, int versionNumber, String location, String excerpt) {
        @Override public String toString() { return "Source[fileId=" + fileId + ", number=" + number + "]"; }
    }
    /** citations 是本次 sources 列表的序号，正文摘录与回答只能来自复核过的片段。 */
    public record Result(String route, String reason, String attempt, int scopeCount, int searchableCount,
                         List<Source> sources, String answer, List<Integer> citations) {
        @Override public String toString() { return "Result[route=" + route + ", count=" + sources.size() + "]"; }
    }
    public record State(UUID fileId, UUID versionId, String securityLevel, UUID generation, String policy,
                        String state, int count, String cloudState, String reason, boolean canRequest,
                        boolean canRebuild, UUID reviewId, Instant expiresAt) {}
    public record Rebuild(UUID expectedCurrentVersionId, UUID expectedGeneration) {}
    public record Proposal(UUID expectedCurrentVersionId, UUID expectedGeneration, String expectedSecurityLevel,
                           String expectedPolicy, UUID operationId, String reason, Instant expiresAt) {
        @Override public String toString() { return "Proposal[operationId=" + operationId + "]"; }
    }
    public record Decision(UUID expectedCurrentVersionId, UUID expectedGeneration, String expectedSecurityLevel,
                           String expectedPolicy, String decision, String reason) {
        @Override public String toString() { return "Decision[decision=" + decision + "]"; }
    }
    public record Review(UUID id, UUID fileId, UUID versionId, UUID generation, String policy, String securityLevel,
                         String name, int versionNumber, UUID applicantId, String applicantName, String reason,
                         String status, Instant requestedAt, Instant expiresAt, Instant decidedAt, String rejectionReason) {
        @Override public String toString() { return "Review[id=" + id + ", status=" + status + "]"; }
    }
}
