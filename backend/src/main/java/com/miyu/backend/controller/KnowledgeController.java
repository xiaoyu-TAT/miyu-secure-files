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

    /** 工作台可列出的一个知识库。阅读和管理是两个独立判断。 */
    record Scope(
            String id,       // 路由使用的知识库代码，如团队库或校园库的标识
            String name,     // 展示给用户的知识库名称
            String mode,     // 问答模式，当前目录返回 EXTRACTIVE（抽取式）
            boolean canRead, // 是否可以查阅资料并提问
            boolean manage   // 是否可以维护资料和成员
    ) {}

    /** 结合部署开关与当前账号权限组装知识库目录。只有管理权时也可看到校园资料维护入口。 */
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

    /** 提取服务端已确认的请求上下文和会话编号，供检索前及发布答复前重新核验。 */
    static KnowledgeWorkflow.Subject subject(HttpServletRequest request) {
        return new KnowledgeWorkflow.Subject(LocalWebConfiguration.call(request), LocalWebConfiguration.identity(request).session());
    }
}
