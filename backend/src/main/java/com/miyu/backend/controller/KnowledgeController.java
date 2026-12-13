package com.miyu.backend.controller;

import java.util.ArrayList;
import java.util.List;
import jakarta.servlet.http.HttpServletRequest;

import com.miyu.backend.ai.campus.HutbKnowledgeStore;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 同源工作台只列出当前身份可进入或管理的范围。问答身份来自服务器拦截器。 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
@Profile("mysql & https")
class KnowledgeController {
    private final KnowledgeWorkflow workflow;
    private final boolean enabled;
    private final boolean hutbEnabled;
    private final HutbKnowledgeStore hutb;

    KnowledgeController(KnowledgeWorkflow workflow, HutbKnowledgeStore hutb,
            @Value("${miyu.https.demo:false}") boolean demo,
            @Value("${miyu.https.knowledge-demo:false}") boolean knowledgeDemo,
            @Value("${miyu.knowledge.hutb-enabled:false}") boolean hutbEnabled) {
        this.workflow = workflow;
        this.hutb = hutb;
        this.enabled = demo && knowledgeDemo;
        this.hutbEnabled = demo && hutbEnabled;
    }

    record Scope(String id, String name, String mode, boolean canRead, boolean manage) {}

    @GetMapping
    List<Scope> list(HttpServletRequest request) {
        var available = new ArrayList<Scope>();
        var subject = subject(request);
        if (hutbEnabled) {
            var rights = hutb.permissions(subject);
            if (rights.canRead() || rights.manage()) {
                available.add(new Scope(HutbKnowledgeStore.SCOPE, HutbKnowledgeStore.NAME, "EXTRACTIVE",
                        rights.canRead(), rights.manage()));
            }
        }
        if (enabled && workflow.canEnter(subject, KnowledgeWorkflow.TEAM_SCOPE)) {
            available.add(new Scope(KnowledgeWorkflow.TEAM_SCOPE, KnowledgeWorkflow.TEAM_NAME, "EXTRACTIVE", true, false));
        }
        if (enabled && workflow.canEnter(subject, KnowledgeWorkflow.DEMO_SCOPE)) {
            available.add(new Scope(KnowledgeWorkflow.DEMO_SCOPE, KnowledgeWorkflow.DEMO_NAME, "EXTRACTIVE", true, false));
        }
        return available;
    }

    /** 此通用入口只处理团队和合成资料。校园资料有独立的成员与发布规则，由专用控制器处理。 */
    @PostMapping("/{scopeId}/questions")
    KnowledgeWorkflow.Answer ask(@PathVariable String scopeId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (!enabled || !(KnowledgeWorkflow.DEMO_SCOPE.equals(scopeId) || KnowledgeWorkflow.TEAM_SCOPE.equals(scopeId))) {
            throw new FileWorkflowException(404, "NOT_FOUND");
        }
        if (input == null || !input.isObject() || input.size() != 1 || !input.path("question").isString()) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        return workflow.ask(subject(request), scopeId, input.path("question").asString());
    }

    static KnowledgeWorkflow.Subject subject(HttpServletRequest request) {
        return new KnowledgeWorkflow.Subject(LocalWebConfiguration.call(request), LocalWebConfiguration.identity(request).session());
    }
}
