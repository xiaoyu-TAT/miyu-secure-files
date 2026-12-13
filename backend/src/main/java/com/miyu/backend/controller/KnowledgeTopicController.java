package com.miyu.backend.controller;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import com.miyu.backend.ai.campus.HutbKnowledgeStore;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.exception.FileWorkflowException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 向已登录成员提供资料目录。使用与问答相同的阅读策略，仅返回获准来源的标题和示例。 */
@RestController
@Profile("mysql & https")
@ConditionalOnProperty(name = "miyu.https.demo", havingValue = "true")
@RequestMapping("/api/v1/knowledge-bases")
class KnowledgeTopicController {
    private final KnowledgeWorkflow team;
    private final HutbKnowledgeStore campus;
    private final boolean teamEnabled;
    private final boolean campusEnabled;

    KnowledgeTopicController(KnowledgeWorkflow team, HutbKnowledgeStore campus,
            @Value("${miyu.https.knowledge-demo:false}") boolean teamEnabled,
            @Value("${miyu.knowledge.hutb-enabled:false}") boolean campusEnabled) {
        this.team = team;
        this.campus = campus;
        this.teamEnabled = teamEnabled;
        this.campusEnabled = campusEnabled;
    }

    /** 按 scopeId 分发到校园或团队资料服务。范围未知或对应功能未开启时返回 404。 */
    @GetMapping("/{scopeId}/topics")
    List<KnowledgeWorkflow.Topic> topics(@PathVariable String scopeId, HttpServletRequest request) {
        var subject = KnowledgeController.subject(request);
        if (campusEnabled && HutbKnowledgeStore.SCOPE.equals(scopeId)) return campus.topics(subject);
        if (teamEnabled && KnowledgeWorkflow.TEAM_SCOPE.equals(scopeId)) return team.topics(subject, scopeId);
        throw new FileWorkflowException(404, "NOT_FOUND");
    }
}
