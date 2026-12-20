package com.miyu.backend.ai.campus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

/** 用合成的已发布版本区分成员浏览的目录与主动提问时的检索范围。 */
class HutbKnowledgeStoreTests {
    private final CampusKnowledgeRepository repository = mock(CampusKnowledgeRepository.class);
    private final HutbCorpus corpus = mock(HutbCorpus.class);
    private final BusinessTime time = mock(BusinessTime.class);
    private final HutbKnowledgeStore store = new HutbKnowledgeStore(repository, time, corpus);
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 20, 10, 0);

    /** 每次读取和写入都需要有效账号与会话。测试时固定时钟，核对写审计也采用同一时刻。 */
    private HutbKnowledge.Subject login(UUID actor) {
        var subject = new HutbKnowledge.Subject(new RequestContext(actor, UUID.randomUUID(), "127.0.0.1"), UUID.randomUUID());
        when(time.now()).thenReturn(now);
        when(repository.lockActiveAccount(actor)).thenReturn(true);
        when(repository.lockSession(actor, subject.sessionId(), now)).thenReturn(true);
        return subject;
    }

    /** 同名成员有不同角色。隐藏菜单不剥夺阅读权，单独加入范围也不增加功能。 */
    @Test
    void membershipIsIndependentOfMenusAndAuditTracksOnlyChanges() {
        var actor = UUID.randomUUID();
        var subject = login(actor);
        when(repository.hasPermission(actor, "MANAGE_KNOWLEDGE")).thenReturn(true);
        UUID one = HutbKnowledgeService.OWNER;
        UUID two = HutbKnowledgeService.APPLICANT;
        when(repository.candidates(one, two)).thenReturn(List.of(
                new CampusKnowledgeRepository.MemberRow(one, "合成成员", "M000001", true, false, true),
                new CampusKnowledgeRepository.MemberRow(two, "合成成员", "M000002", true, true, false)));
        assertThat(store.catalog(subject).members()).containsExactly(
                new HutbKnowledgeStore.Member(one, "合成成员", "M000001", true, false, true, false),
                new HutbKnowledgeStore.Member(two, "合成成员", "M000002", true, true, false, true));
        when(repository.activeAccount(one)).thenReturn(true);
        when(repository.addActiveMember(one)).thenReturn(1, 0);
        when(repository.removeMember(one)).thenReturn(1, 0);
        for (boolean enabled : List.of(true, true, false, false)) store.changeMember(subject, one, enabled);
        verify(repository).auditMembership(subject.call(), "hutb-public", one, true, now);
        verify(repository).auditMembership(subject.call(), "hutb-public", one, false, now);
    }

    /** 多份个人档案都不生成目录项或示例。通用教师服务仍展示，主动提问仍可匹配已发布资料。 */
    @Test
    void topicsExcludeIndividualProfilesButKeepGeneralServices() {
        var actor = UUID.randomUUID();
        var subject = login(actor);
        when(repository.hasPermission(actor, "USE_KNOWLEDGE")).thenReturn(true);
        when(repository.lockMember(actor)).thenReturn(true);
        var first = published("first", "公开师资", "示例甲（公开师资）", "示例甲老师属于哪个学院？");
        var service = published("network", "智慧校园", "教师校园网服务", "教师如何连接校园网？");
        var second = published("second", "公开师资", "示例乙（公开师资）", "示例乙老师属于哪个学院？");
        when(repository.published()).thenReturn(List.of(first, service, second));

        assertThat(store.topics(subject)).containsExactly(new HutbKnowledge.Topic(
                "智慧校园", "教师校园网服务", "教师如何连接校园网？", service.id(), service.versionId()));
        assertThat(store.readable(subject)).extracting(HutbKnowledgeStore.Snapshot::id)
                .containsExactly(first.id(), service.id(), second.id());

        when(repository.published()).thenReturn(List.of(first, second));
        assertThat(store.topics(subject)).isEmpty();
    }

    /** 用来源键代替序列化快照，模拟资料仓库与语料解析器返回的同一版本。 */
    private CampusKnowledgeRepository.Version published(String key, String topic, String title, String question) {
        when(corpus.snapshot(key)).thenReturn(new HutbCorpus.Document(title, topic, List.of(question), List.of(), List.of()));
        return new CampusKnowledgeRepository.Version(UUID.randomUUID(), UUID.randomUUID(), key, 1, "PUBLISHED", "test", key);
    }
}
