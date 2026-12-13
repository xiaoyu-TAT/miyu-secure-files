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

/** 仅提供合成样例和内置模型入口，禁止传入任意文件或额外字段。 */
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

    /** 演示接口仅接收固定场景或内置 TXT 编号，禁止额外字段和 multipart。 */
    @PostMapping(path = "/file-classification-suggestions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ClassificationSuggestion classify(@RequestBody JsonNode input, HttpServletRequest request) {
        if (!classificationDemoAvailable) throw new FileWorkflowException(404, "NOT_FOUND");
        if (input == null || !input.isObject() || input.size() != 1) throw invalid();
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

    @GetMapping("/file-classification-fixtures/{fixtureId}")
    LocalTextClassification.SampleFile classificationFixture(@PathVariable LocalTextClassification.Fixture fixtureId,
                                                            HttpServletRequest request) {
        requireLocalClassification();
        return classification.classificationFixture(LocalWebConfiguration.call(request), fixtureId);
    }

    private void requireLocalClassification() {
        if (!classificationDemoAvailable || !localClassification.enabled()) throw new FileWorkflowException(404, "NOT_FOUND");
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
