package com.miyu.backend.controller;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import com.miyu.backend.ai.campus.HutbKnowledgeService;
import com.miyu.backend.ai.campus.HutbKnowledgeStore;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.exception.FileWorkflowException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 独立的校园知识库路由。管理员只能从预配置的本机清单导入；问答和引用由成员权限控制。 */
@RestController
@RequestMapping("/api/v1/knowledge-bases/hutb-public")
@Profile("mysql & https")
@ConditionalOnProperty(name = {"miyu.https.demo", "miyu.knowledge.hutb-enabled"}, havingValue = "true")
class HutbKnowledgeController {
    private final HutbKnowledgeStore store;
    private final HutbKnowledgeService service;

    HutbKnowledgeController(HutbKnowledgeStore store, HutbKnowledgeService service) {
        this.store = store;
        this.service = service;
    }

    @PostMapping("/questions")
    KnowledgeWorkflow.Answer ask(@RequestBody JsonNode input, @RequestParam(defaultValue = "false") boolean localOnly,
                                 HttpServletRequest request) {
        return service.ask(KnowledgeController.subject(request), question(input), localOnly);
    }

    /** 先返回已核验的网页，不等待摘要生成。 */
    @PostMapping("/web-results")
    KnowledgeWorkflow.WebAnswer webResults(@RequestBody JsonNode input, HttpServletRequest request) {
        return service.findWeb(KnowledgeController.subject(request), question(input));
    }

    /** 只整理服务器已核验的短期搜索结果，客户端不能提交替换的摘要和引用。 */
    @PostMapping("/web-summary")
    KnowledgeWorkflow.WebAnswer webSummary(@RequestBody JsonNode input, HttpServletRequest request) {
        return service.summarizeWeb(KnowledgeController.subject(request), question(input));
    }

    @GetMapping("/sources/{documentId}/versions/{versionId}")
    HutbKnowledgeStore.Detail detail(@PathVariable UUID documentId, @PathVariable UUID versionId, HttpServletRequest request) {
        return store.detail(KnowledgeController.subject(request), documentId, versionId);
    }

    @GetMapping("/management")
    HutbKnowledgeStore.Catalog catalog(HttpServletRequest request) {
        return store.catalog(KnowledgeController.subject(request));
    }

    @PostMapping("/management/import")
    HutbKnowledgeStore.Imported sync(HttpServletRequest request) {
        return store.importCorpus(KnowledgeController.subject(request));
    }

    @PutMapping("/management/sources/{documentId}/versions/{versionId}")
    HutbKnowledgeStore.CatalogItem status(@PathVariable UUID documentId, @PathVariable UUID versionId,
                                       @RequestBody JsonNode input, HttpServletRequest request) {
        return store.changeStatus(KnowledgeController.subject(request), documentId, versionId, flag(input, "published"));
    }

    @PutMapping("/management/members/{accountId}")
    Membership member(@PathVariable UUID accountId, @RequestBody JsonNode input, HttpServletRequest request) {
        boolean enabled = flag(input, "enabled");
        store.changeMember(KnowledgeController.subject(request), accountId, enabled);
        return new Membership(enabled);
    }

    record Membership(boolean enabled) {}

    private static String question(JsonNode input) {
        if (input == null || !input.isObject() || input.size() != 1 || !input.path("question").isString()) throw invalid();
        return input.path("question").asString();
    }

    private static boolean flag(JsonNode input, String property) {
        if (input == null || !input.isObject() || input.size() != 1 || !input.path(property).isBoolean()) throw invalid();
        return input.path(property).asBoolean();
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
