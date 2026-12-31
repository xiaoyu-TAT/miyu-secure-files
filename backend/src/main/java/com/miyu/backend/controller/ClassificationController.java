package com.miyu.backend.controller;

import com.miyu.backend.ai.classification.ClassificationSuggestion;
import com.miyu.backend.ai.classification.LocalClassificationDemo;
import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.service.ClassificationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import com.miyu.backend.ai.classification.ContentClassifier;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;

/** 本机分级与受控样例使用两条独立入口，待上传内容不发送给样例模型或外部服务。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
public class ClassificationController {

    private final ClassificationService classification;
    private final boolean classificationDemoAvailable;
    private final LocalTextClassification localClassification;

    public ClassificationController(ClassificationService classification, @Value("${miyu.https.demo:false}") boolean classificationDemoAvailable,
            LocalTextClassification localClassification) {
        this.classification = classification;
        this.classificationDemoAvailable = classificationDemoAvailable;
        this.localClassification = localClassification;
    }

    /** 先按正式上传策略检查实际输入，只返回建议和原因类别。 */
    @PostMapping(path="/file-level-advice", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ContentClassifier.Assessment assess(@RequestParam MultipartFile file, HttpServletRequest request) throws IOException {
        return classification.assess(LocalWebConfiguration.call(request),file.getOriginalFilename(),file.getBytes());
    }

    /** 演示接口仅接收固定场景或内置 TXT 编号，禁止额外字段和 multipart。 */
    @PostMapping(path = "/file-classification-suggestions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ClassificationSuggestion classify(@RequestBody JsonNode input, HttpServletRequest request) {
        if (!classificationDemoAvailable) throw new FileWorkflowException(404, "NOT_FOUND");
        if (input == null || !input.isObject() || input.size() != 1) throw invalid();
        // fixtureId 指定供模型分析的内置文件，sample 则直接选取预设场景。两者只能提交一个。
        if (input.path("fixtureId").isString()) {
            requireLocalClassification();
            LocalTextClassification.Fixture fixture;
            try { fixture = LocalTextClassification.Fixture.valueOf(input.path("fixtureId").asString()); }
            catch (IllegalArgumentException error) { throw invalid(); }
            return classification.suggestFromLocalModel(LocalWebConfiguration.call(request), fixture);
        }
        if (!input.path("sample").isString()) throw invalid();
        LocalClassificationDemo.Sample sample;
        try { sample = LocalClassificationDemo.Sample.valueOf(input.path("sample").asString()); }
        catch (IllegalArgumentException error) { throw invalid(); }
        return classification.suggestClassification(LocalWebConfiguration.call(request), sample);
    }

    /** 根据内置样本编号读取合成文件，供上传页展示和确认。取样本本身不触发模型推理。 */
    @GetMapping("/file-classification-fixtures/{fixtureId}")
    LocalTextClassification.SampleFile classificationFixture(@PathVariable LocalTextClassification.Fixture fixtureId,
                                                            HttpServletRequest request) {
        requireLocalClassification();
        return classification.classificationFixture(LocalWebConfiguration.call(request), fixtureId);
    }

    /** 本机模型与演示开关须同时启用，否则样本和模型入口统一返回 404。 */
    private void requireLocalClassification() {
        if (!classificationDemoAvailable || !localClassification.enabled()) throw new FileWorkflowException(404, "NOT_FOUND");
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
