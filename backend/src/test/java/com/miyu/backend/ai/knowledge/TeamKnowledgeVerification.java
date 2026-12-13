package com.miyu.backend.ai.knowledge;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 已导入实例的本机验收。在自动回滚的测试事务内创建临时会话，保留原有业务与审计数据。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
@EnabledIfEnvironmentVariable(named = "MIYU_VERIFY_TEAM", matches = "true")
class TeamKnowledgeVerification {
    @Autowired KnowledgeWorkflow workflow;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;
    /** 命中判定同时检查回答和引用，避免碰巧答对却引用了错误资料。 */
    record Query(
            String actor,    // 发起提问的账号代号
            String question, // 待验证的自然语言问题
            String source,   // 预期引用的资料标题
            String expected  // 回答中应包含的关键文本
    ) {}

    /** 验证回答引用的确切版本，再撤权并复查是否停止交付原依据。 */
    @Test
    void asksActualRegisteredVersionsAndChecksRevocation() throws Exception {
        Map<String,KnowledgeWorkflow.Subject> subjects = new HashMap<>();
        TeamKnowledgeImport.PEOPLE.forEach((name,id) -> subjects.put(name,session(id)));
        var campus = json.readValue(Path.of(System.getenv("MIYU_CAMPUS_MANIFEST")).toFile(),TeamKnowledgeImport.Manifest.class);
        var enterprise = json.readValue(Path.of(System.getenv("MIYU_ENTERPRISE_MANIFEST")).toFile(),TeamKnowledgeImport.Manifest.class);
        int prompts=0;
        for (var dataset : java.util.List.of(campus,enterprise)) {
            for (var file : dataset.files()) {
                var subject=subjects.get(file.owner());
                var topic=workflow.topics(subject, KnowledgeWorkflow.TEAM_SCOPE).stream()
                        .filter(t->t.title().equals(file.name())).findFirst().orElseThrow();
                if (file.questions() == null || file.questions().isEmpty()) {
                    var result=ask(subject,topic.question());
                    assertThat(result.citations()).as(topic.question()).singleElement().satisfies(c -> {
                        assertThat(c.fileId()).isEqualTo(topic.fileId());
                        assertThat(c.versionId()).isEqualTo(topic.versionId());
                    });
                    assertThat(result.answer()).singleElement().satisfies(a -> assertThat(a).isNotBlank());
                    prompts++;
                } else for (var q : file.questions()) {
                    var result=ask(subject,q.question());
                    assertThat(result.citations()).as(q.question()).singleElement().satisfies(c ->
                            assertThat(c.versionId()).isEqualTo(topic.versionId()));
                    assertThat(result.answer()).containsExactly(q.answer());
                    prompts++;
                }
            }
        }
        assertThat(ask(subjects.get("jw"),"南极天气的降雪量是多少？").status()).isEqualTo("INSUFFICIENT_EVIDENCE");
        var auditor = session(TeamKnowledgeImport.id(14));
        assertThat(workflow.canEnter(auditor, KnowledgeWorkflow.TEAM_SCOPE)).isFalse();
        assertThatThrownBy(() -> workflow.topics(auditor, KnowledgeWorkflow.TEAM_SCOPE)).isInstanceOf(FileWorkflowException.class);
        // 企业原件初始没有直接授权，非所有者只获得申请资格；两者在知识目录与答案中必须区别。
        var item = enterprise.files().getFirst();
        var peer = subjects.get(item.applicant());
        assertThat(workflow.topics(peer, KnowledgeWorkflow.TEAM_SCOPE)).noneMatch(t -> t.title().equals(item.name()));
        assertThat(ask(peer,item.questions().getFirst().question()).citations()).noneMatch(c -> c.title().equals(item.name()));
        // 选择一条仍有效的校园跨账号授权，在同一事务撤销并复验目录与此前已缓存的文件来源。
        var grants = db.sql("""
                SELECT a.id,a.subject_id,a.file_id FROM file_acl a
                JOIN knowledge_demo_sources s ON s.file_id=a.file_id AND s.scope_id=?
                WHERE a.revoked_at IS NULL AND a.expires_at>UTC_TIMESTAMP(6)
                    AND JSON_CONTAINS(a.permissions,JSON_QUOTE('VIEW')) ORDER BY a.id LIMIT 1
                """).param(KnowledgeWorkflow.TEAM_SCOPE).query((r,i)->new String[]{r.getString(1),r.getString(2),r.getString(3)}).list();
        assertThat(grants).isNotEmpty();
        var grant=grants.getFirst();
        var reader=subjects.values().stream().filter(s->s.call().actorId().toString().equals(grant[1])).findFirst().orElseThrow();
        var topic=workflow.topics(reader, KnowledgeWorkflow.TEAM_SCOPE).stream().filter(t->t.fileId().toString().equals(grant[2])).findFirst().orElseThrow();
        assertThat(ask(reader,topic.question()).citations()).anyMatch(c->c.fileId().equals(topic.fileId()));
        db.sql("UPDATE file_acl SET revoked_at=UTC_TIMESTAMP(6) WHERE id=?").param(grant[0]).update();
        assertThat(workflow.topics(reader,KnowledgeWorkflow.TEAM_SCOPE)).noneMatch(t->t.fileId().equals(topic.fileId()));
        assertThat(ask(reader,topic.question()).citations()).noneMatch(c->c.fileId().equals(topic.fileId()));
        System.out.printf("团队资料全量通过：%d 笔问答；具体版本、无依据、目录隔离、缓存后撤权均已核验。%n",prompts);
    }

    /** 按提问账号逐条核对自然语言回答，需要同时命中预期出处和关键信息。 */
    @Test
    @EnabledIfEnvironmentVariable(named="MIYU_ENTERPRISE_HOLDOUT",matches=".+")
    void evaluatesNaturalQuestions() throws Exception {
        var queries = json.readValue(Path.of(System.getenv("MIYU_ENTERPRISE_HOLDOUT")).toFile(),Query[].class);
        Map<String,KnowledgeWorkflow.Subject> sessions = new HashMap<>();
        int correct=0;
        for (var q : queries) {
            var subject=sessions.computeIfAbsent(q.actor(), name -> session(TeamKnowledgeImport.PEOPLE.get(name)));
            var result=ask(subject,q.question());
            boolean hit=result.citations().stream().anyMatch(c->c.title().equals(q.source())) && result.answer().contains(q.expected());
            if (hit) correct++;
            else System.out.printf("改写问法未命中：%s （返回 %s）%n",q.question(),
                    result.citations().isEmpty() ? "依据不足" : result.citations().getFirst().title()+"/"+result.answer());
        }
        System.out.printf("自然问法准确引用及答案：%d/%d。%n",correct,queries.length);
        assertThat(correct).isEqualTo(queries.length);
    }

    private KnowledgeWorkflow.Answer ask(KnowledgeWorkflow.Subject s,String q) {
        var call=new RequestContext(s.call().actorId(),UUID.randomUUID(),"127.0.0.1");
        return workflow.ask(new KnowledgeWorkflow.Subject(call,s.sessionId()),KnowledgeWorkflow.TEAM_SCOPE,q);
    }

    private KnowledgeWorkflow.Subject session(UUID actor) {
        UUID id=UUID.randomUUID();var now=LocalDateTime.now(ZoneOffset.UTC);
        db.sql("""
                INSERT INTO account_sessions(id,account_id,refresh_token_hash,created_at,expires_at)
                VALUES (?,?,UNHEX(SHA2(?,256)),?,?)
                """).params(id.toString(),actor.toString(),UUID.randomUUID().toString(),now,now.plusMinutes(15)).update();
        return new KnowledgeWorkflow.Subject(new RequestContext(actor,UUID.randomUUID(),"127.0.0.1"),id);
    }
}
