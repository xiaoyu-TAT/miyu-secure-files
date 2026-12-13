package com.miyu.backend.security;

import java.util.UUID;

import com.miyu.backend.ai.campus.HutbKnowledgeService;
import com.miyu.backend.ai.campus.HutbKnowledgeStore;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 在校园资料准备库检查真实业务问答与引用。加载准备库环境并设置 MIYU_VERIFY_HUTB_CONTENT=true 后显式运行此检查类。
 * 通过本机密码服务取得普通会话；提问、移出、撤销阅读和生成的审计记录都在回滚事务内。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_VERIFY_HUTB_CONTENT", matches = "true")
@ActiveProfiles({"mysql", "https"})
@SpringBootTest(properties = {"miyu.https.demo=false", "server.ssl.enabled=false", "spring.flyway.enabled=false",
        "miyu.knowledge.hutb-ai=false", "miyu.knowledge.hutb-enabled=true", "miyu.knowledge.semantic=false"})
@Transactional
class HutbCampusContentCheck {
    @Autowired LocalSessions sessions;
    @Autowired Environment environment;
    @Autowired HutbKnowledgeStore store;
    @Autowired HutbKnowledgeService service;

    /** 对照已发布资料检查实际问题的引用，并核对访问范围。 */
    @Test
    void verifyPublishedQuestionsAndAccess() {
        var manager = login("gl", "SUPERADMIN");
        var reader = login("jw", "OWNER");
        var otherReader = login("js", "APPLICANT");
        var auditor = login("sj", "AUDITOR");
        assertThat(store.permissions(manager).manage()).isTrue();
        assertThat(store.permissions(manager).canRead()).isFalse();
        var items = store.catalog(manager).documents();
        assertThat(items).hasSize(15).allSatisfy(item -> assertThat(item.status()).isEqualTo("PUBLISHED"));
        assertThat(items.stream().map(HutbKnowledgeStore.CatalogItem::topic).distinct().count()).isEqualTo(8);

        int count = 0;
        for (var item : items) {
            var detail = store.detail(reader, item.id(), item.versionId());
            for (String question : detail.document().questions()) {
                // localOnly 使用已发布正文，防止联网结果掩盖本地语料缺口；检查引用能重新按成员身份打开。
                var answer = service.ask(reader, question, true);
                assertThat(answer.status()).as(item.key()).isEqualTo("ANSWERED");
                assertThat(answer.citations()).singleElement().satisfies(citation -> {
                    assertThat(citation.fileId()).as(item.key()).isEqualTo(item.id());
                    assertThat(citation.versionId()).isEqualTo(item.versionId());
                    var cited = store.detail(otherReader, citation.fileId(), citation.versionId());
                    assertThat(cited.document().sources()).isNotEmpty();
                    assertThat(cited.document().facts()).containsAll(answer.answer());
                });
                count++;
            }
        }
        var certificate = items.stream().filter(item -> item.key().equals("student-certificate")).findFirst().orElseThrow();
        assertThat(service.ask(otherReader, "我想开一份在校证明", true).citations()).singleElement()
                .satisfies(citation -> assertThat(citation.fileId()).isEqualTo(certificate.id()));
        assertThat(service.ask(reader, "图书馆今天几点闭馆", true).status()).isEqualTo("INSUFFICIENT_EVIDENCE");
        assertThat(service.ask(reader, "海王星为什么有行星环", true).citations()).isEmpty();

        store.changeStatus(manager, certificate.id(), certificate.versionId(), false);
        assertThat(store.importCorpus(manager).unchanged()).isEqualTo(items.size());
        assertThat(store.catalog(manager).documents()).anySatisfy(item -> {
            assertThat(item.id()).isEqualTo(certificate.id());
            assertThat(item.status()).isEqualTo("REMOVED");
        });
        assertThat(assertThrows(FileWorkflowException.class, () -> store.detail(reader, certificate.id(), certificate.versionId()))
                .status()).isEqualTo(404);
        store.changeMember(manager, reader.call().actorId(), false);
        assertThat(assertThrows(FileWorkflowException.class, () -> service.ask(reader, "成绩单在哪里打印", true))
                .status()).isEqualTo(404);
        assertThat(assertThrows(FileWorkflowException.class, () -> service.ask(auditor, "成绩单在哪里打印", true))
                .status()).isEqualTo(404);
        System.out.printf("校园库核验：%d 个登记问法均命中预期版本；改写、缺依据、引用、成员撤权及移出复导通过。%n", count);
    }

    private KnowledgeWorkflow.Subject login(String username, String key) {
        UUID trace = UUID.randomUUID();
        var issued = sessions.login(username, null, environment.getRequiredProperty("MIYU_DEMO_" + key),
                false, trace, "127.0.0.1");
        var identity = sessions.identity("Bearer " + issued.body().accessToken(), false);
        return new KnowledgeWorkflow.Subject(new RequestContext(identity.account(), trace, "127.0.0.1"), identity.session());
    }
}
