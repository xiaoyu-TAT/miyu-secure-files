package com.miyu.backend.service;

import com.miyu.backend.ai.classification.ClassificationSuggestion;
import com.miyu.backend.ai.classification.ContentClassifier;
import com.miyu.backend.ai.classification.LocalClassificationDemo;
import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.pojo.dto.RequestContext;

/** 为上传者提供本机文件与合成样例的分级建议，最终密级由用户确认。 */
public interface ClassificationService {
    /** 对待上传文件给出本机建议，未形成正式版本，不得授权或产生下载凭证。 */
    ContentClassifier.Assessment assess(RequestContext call, String name, byte[] bytes);

    /** 读取固定场景的演示结果并记录状态。 */
    ClassificationSuggestion suggestClassification(RequestContext call, LocalClassificationDemo.Sample sample);

    /** 获取指定合成样本，调用者须具备上传资格。 */
    LocalTextClassification.SampleFile classificationFixture(RequestContext call, LocalTextClassification.Fixture fixture);

    /**
     * 调用本机模型，等待期间不占用数据库事务。
     * 仅允许分析 fixture 指定的内置样本。模型没有给出结果时返回 UNAVAILABLE，上传者仍可手动确认密级。
     */
    ClassificationSuggestion suggestFromLocalModel(RequestContext call, LocalTextClassification.Fixture fixture);
}
