package com.miyu.backend.service.impl;

import com.miyu.backend.ai.classification.ClassificationSuggestion;
import com.miyu.backend.ai.classification.FileLevelAdvice;
import com.miyu.backend.ai.classification.LocalClassificationDemo;
import com.miyu.backend.ai.classification.LocalQwenAdvice;
import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.ClassificationAudit;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.ClassificationService;
import com.miyu.backend.storage.UploadInspection;
import com.miyu.backend.utils.BusinessTime;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 为上传者提供实际正文建议和独立的合成样例演示。两者都不能代替入库时的校验和本人确认。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class ClassificationServiceImpl implements ClassificationService {

    private final LocalTextClassification localClassification;
    private final LocalQwenAdvice qwen;
    private final FileAccessPolicy access;
    private final BusinessTime time;

    private final UploadInspection uploads;
    private final FileRepository files;

    public ClassificationServiceImpl(LocalTextClassification localClassification, FileAccessPolicy access,
            BusinessTime time, UploadInspection uploads, FileRepository files, LocalQwenAdvice qwen) {
        this.qwen = qwen;
        this.uploads=uploads;
        this.files=files;
        this.localClassification = localClassification;
        this.access = access;
        this.time = time;
    }

    /**
     * 与正式入库复用文件检查。这里只检查当时的剩余容量，不预占空间，也不保留文件或内容片段。
     * 此处不写文件且审计只追加一行。等候可选回环服务时释放数据库连接，交付前重新核对上传资格。
     * 仅在明确请求建议时使用千问。入库、恢复与检索依然独立执行原有规则和本机分类器。
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public FileLevelAdvice assess(RequestContext call, String name, byte[] bytes) {
        var owner=access.requireUploadActor(call,"FILE_LEVEL_ADVICE");
        String media=uploads.check(call,"FILE_LEVEL_ADVICE",null,name,bytes);
        long used=files.usedBytes(owner.id());
        if (used>uploads.quotaBytes()-bytes.length) {
            access.audit(call,"FILE_LEVEL_ADVICE","DENIED",null,owner.id(),null,null,"QUOTA_EXCEEDED");
            throw new FileWorkflowException(422,"QUOTA_EXCEEDED",java.util.Map.of("quotaBytes",uploads.quotaBytes(),"usedBytes",used));
        }
        var result=qwen.advise(media,bytes);
        access.requireUploadActor(call,"FILE_LEVEL_ADVICE");
        // 试用建议仅在本次响应中展示，审计仍只记录主判断的状态，不保存试用档位与依据。
        access.audit(call,"FILE_LEVEL_ADVICE","SUCCESS",null,owner.id(),null,null,result.status(),
                new ClassificationAudit(result.status(),null,null,null,null));
        return result;
    }

    /** 建议沿用个人根目录上传资格。演示结果不读取文件，也不消耗存储配额。 */
    @Override
    public ClassificationSuggestion suggestClassification(RequestContext call, LocalClassificationDemo.Sample sample) {
        access.requireUploadActor(call, "CLASSIFICATION_SUGGESTION");
        var suggestion = LocalClassificationDemo.advise(call.requestId(), sample);
        boolean available = "AVAILABLE".equals(suggestion.status());
        access.audit(call, "CLASSIFICATION_SUGGESTION", available ? "SUCCESS" : "FAILURE",
                null, null, null, null, available ? "CLASSIFICATION_DEMO_READY" : "CLASSIFICATION_DEMO_UNAVAILABLE",
                new ClassificationAudit(suggestion.status(), null, null, null, null));
        return suggestion;
    }

    /** 样例载入和模型推理都复用当前个人根目录的上传资格。载入本身不会启动模型。 */
    @Override
    public LocalTextClassification.SampleFile classificationFixture(RequestContext call, LocalTextClassification.Fixture fixture) {
        access.requireUploadActor(call, "CLASSIFICATION_FIXTURE");
        return fixture.description();
    }

    /** 等待本机子进程时不持有数据库事务。结束后只追加状态和固定合成编号。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public ClassificationSuggestion suggestFromLocalModel(RequestContext call, LocalTextClassification.Fixture fixture) {
        access.requireUploadActor(call, "CLASSIFICATION_SUGGESTION");
        var level = localClassification.infer(fixture);
        // 本机推理结束后才开始计算可关联上传的期限，避免模型等待时间消耗用户的确认时间。
        var expiresAt = time.now().plusSeconds(LocalTextClassification.REFERENCE_SECONDS);
        // 未得到密级时仍保留请求编号和不可用状态，便于追溯用户后续手工确认的密级。
        String status = level.isPresent() ? "AVAILABLE" : "UNAVAILABLE";
        access.audit(call, "CLASSIFICATION_SUGGESTION", level.isPresent() ? "SUCCESS" : "FAILURE",
                null, null, null, null, level.isPresent() ? "CLASSIFICATION_LOCAL_READY" : "CLASSIFICATION_LOCAL_UNAVAILABLE",
                new ClassificationAudit(status, null, null, fixture, expiresAt));
        String reason = level.isPresent() ? "本机中文文本分类模型已分析内置合成 TXT，请确认最终密级。"
                : "本地模型暂时无法给出建议，请手动选择文件密级。";
        return new ClassificationSuggestion(call.requestId(), "LOCAL_MODEL", status, level.orElse(null), reason,
                LocalTextClassification.MODEL_VERSION, expiresAt.toInstant(ZoneOffset.UTC));
    }
}
