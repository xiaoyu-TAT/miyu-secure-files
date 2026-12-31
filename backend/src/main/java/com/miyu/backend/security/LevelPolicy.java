package com.miyu.backend.security;

import com.miyu.backend.ai.classification.ContentClassifier;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.FileReviewRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 上传、换版和历史恢复的共同分级边界。分级建议永远从本次已检查的真实字节重新计算。
 * 不信任浏览器的原因、分数或先前建议。一次写入不能降低原有等级，降级必须另行审批。
 */
@Component
@Profile("mysql")
public class LevelPolicy {
    private static final List<String> LEVELS=List.of("PUBLIC","INTERNAL","CONFIDENTIAL","RESTRICTED");
    private final FileReviewRepository records;
    private final FileAccessPolicy access;

    public LevelPolicy(FileReviewRepository records, FileAccessPolicy access) {
        this.records=records;
        this.access=access;
    }

    public record Decision(String level, boolean raised, ContentClassifier.Assessment advice) {}

    /**
     * 首传要求显式确认。旧客户端仅在换版且无需升密时可以继续沿用原等级。
     * 恢复不可分析的旧原件时，保留它入库时较高的保护等级，避免以恢复替代降级审批。
     */
    public Decision check(RequestContext call, String action, UUID file, String current, String confirmed,
                          String historical, String media, byte[] content) {
        if ((current==null && confirmed==null) || (confirmed!=null && !LEVELS.contains(confirmed))) {
            throw new FileWorkflowException(400,"INVALID_INPUT");
        }
        var advice=ContentClassifier.assess(media,content);
        int previous=rank(current);
        int minimum=Math.max(previous,Math.max(rank(historical),rank(advice.suggestedSecurityLevel())));
        String selected=confirmed==null ? current : confirmed;
        if (rank(selected)<minimum) {
            String code=current==null ? "CLASSIFICATION_REVIEW_REQUIRED" : "LEVEL_CONFIRMATION_REQUIRED";
            access.audit(call,action,"DENIED",file,call.actorId(),null,null,code);
            throw new FileWorkflowException(current==null?422:409,code,Map.of("suggestedSecurityLevel",LEVELS.get(minimum),
                    "reasonCodes",advice.reasonCodes()));
        }
        return new Decision(selected,current!=null && rank(selected)>previous,advice);
    }

    private static int rank(String level) { return level==null ? -1 : LEVELS.indexOf(level); }

    /** 版本、分级记录和后续授权终止均在同一写入事务。模型不可用不能伪造一个较低建议。 */
    public void record(UUID file, UUID version, Decision decision) {
        var a=decision.advice();
        records.recordLevel(file,version,decision.level(),a.suggestedSecurityLevel(),a.reasonCodes(),a.confidence(),a.modelVersion());
    }
}
