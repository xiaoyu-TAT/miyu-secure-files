package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.miyu.backend.ai.knowledge.AppleKnowledgeEmbedding;
import com.miyu.backend.ai.knowledge.KnowledgeRetrieval;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.ai.knowledge.LocalKnowledgeAnswer;
import com.miyu.backend.pojo.dto.RequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 使用合成的已发布资料快照验证候选选择，实际发布状态与会话的复核仍由存储层负责。 */
class HutbKnowledgeServiceTests {
    private static final KnowledgeWorkflow.Subject SUBJECT = new KnowledgeWorkflow.Subject(
            new RequestContext(id("测试账号"), id("测试请求"), "127.0.0.1"), id("测试会话"));
    private static final String EXAMPLE_COLLEGE = "https://example.hutb.edu.cn/";

    private static final HutbKnowledgeStore.Snapshot CERTIFICATE = snapshot("student-certificate",
            "在读证明与学籍证明打印", "学生服务",
            List.of("在读证明在哪里打印", "怎么打印学籍证明"),
            "自助设备可以打印在读证明和学籍证明。", "在读证明、学籍证明");
    private static final HutbKnowledgeStore.Snapshot TRANSCRIPT = snapshot("student-transcript",
            "成绩单打印和毕业生成绩单", "学生服务",
            List.of("在校生成绩单在哪里打印", "毕业生怎么申请成绩单"),
            "在校生可在自助设备打印成绩单，毕业生通过档案服务申请成绩单。", "在校生与毕业生的公开办事指引");
    private static final HutbKnowledgeStore.Snapshot CAMPUS = snapshot("campus-addresses",
            "南校区、北校区与月亮岛校区", "校情与校区",
            List.of("南校区北校区月亮岛校区在哪", "月亮岛校区的地址在哪里"),
            "招生章程列出了南校区、北校区和月亮岛校区的地址。合成验收地址为示例路27号。", "各校区地址");
    private static final HutbKnowledgeStore.Snapshot SCHOOL = snapshot("school-profile",
            "学校沿革与办学性质", "校情与校区",
            List.of("湖南工商大学什么时候成立和更名", "湖工商是什么性质的学校"),
            "合成演示资料中的学校于1990年创立，2020年更名。", "学校概况与沿革");
    private static final HutbKnowledgeStore.Snapshot ENROLLMENT = snapshot("enrollment-change",
            "本科生学籍信息变更", "教务学籍",
            List.of("本科生如何申请变更学籍信息", "入学以后更名如何修改学籍"),
            "合成教务说明要求户籍信息变更提交书面申请。", "学籍信息变更");
    private static final HutbKnowledgeStore.Snapshot LIBRARY = snapshot("library-search",
            "图书馆馆藏书目检索", "图书馆",
            List.of("怎么查图书馆的馆藏图书", "图书馆能按分馆查询馆藏吗", "怎么查图书在不在馆"),
            "具体图书是否可借须查看实时馆藏状态。", "图书、期刊等馆藏书目");
    private static final HutbKnowledgeStore.Snapshot LIBRARY_SPACES = snapshot("library-spaces",
            "图书馆场所与书院", "图书馆",
            List.of("学校图书馆有哪些书院", "楚枫书院在哪里查"),
            "校方场所介绍列出了书院与校区图书馆。", "书院与校区场所名称");
    private static final HutbKnowledgeStore.Snapshot ADMISSIONS = snapshot("undergrad-admissions",
            "2026年普通本科招生章程", "招生就业",
            List.of("2026年普通本科招生章程在哪里看", "学校招生计划按什么公布"),
            "校方招生信息网发布了2026年普通本科招生章程。", "2026年招生");

    private final HutbKnowledgeStore store = mock(HutbKnowledgeStore.class);
    private final AppleKnowledgeEmbedding embedding = mock(AppleKnowledgeEmbedding.class);
    private final CampusKnowledgeModel campusModel = mock(CampusKnowledgeModel.class);
    private final CampusDeepSeekSearch webSearch = mock(CampusDeepSeekSearch.class);
    @TempDir Path temporary;
    private HutbKnowledgeService service;

    /** 为每个场景准备已发布的合成资料，限定本轮允许选择的来源。 */
    @BeforeEach
    void providePublishedSources() throws IOException {
        var organizationIndex = temporary.resolve("organizations.tsv");
        Files.writeString(organizationIndex, "计算机学院\t" + EXAMPLE_COLLEGE + "\n"
                + "示例管理学院\thttps://sample.hutb.edu.cn/\n");
        service = new HutbKnowledgeService(store, new LocalKnowledgeAnswer(), embedding, campusModel, webSearch,
                new HutbOrganizationDirectory(organizationIndex));
        when(store.readable(SUBJECT)).thenReturn(List.of(
                CERTIFICATE, TRANSCRIPT, CAMPUS, SCHOOL, ENROLLMENT, LIBRARY, LIBRARY_SPACES, ADMISSIONS));
        // 即使本机句向量不可用，常见的同义表达也要从现有资料中找到依据。
        when(embedding.vectors(anyList())).thenReturn(Optional.empty());
    }

    @ParameterizedTest
    @CsvSource({
            "怎么打印学籍证明, student-certificate",
            "我想开一份在校证明, student-certificate",
            "学生证明能到哪打印, student-certificate",
            "如何查询某本书是否可借, library-search",
            "月亮岛校区的地址在哪里, campus-addresses",
            "示例路27号是哪个校区, campus-addresses",
            "学校哪一年改名, school-profile",
            "2026年普通本科招生章程在哪里看, undergrad-admissions"
    })
    /** 用一组已知问题逐一核对实际引用的资料。 */
    void routesKnownQuestionsToTheCorrectSource(String question, String expectedKey) {
        service.ask(SUBJECT, question, true);

        var match = ArgumentCaptor.forClass(HutbKnowledgeService.Match.class);
        verify(store).answer(eq(SUBJECT), match.capture(), isNull(), isNull());
        assertThat(match.getValue()).isNotNull();
        assertThat(match.getValue().snapshot().key()).isEqualTo(expectedKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "休学复学怎么申请",
            "湖南大学什么时候成立和更名",
            "2027年普通本科招生章程在哪里看",
            "月亮岛校区坐几路公交",
            "学籍证明收费多少",
            "在读证明可以网上申请吗",
            "2026年",
            "湖南工商大学为什么有土星环"
    })
    /** 问题和正文出现相同词语，仍需有能支持答案的内容。 */
    void sharedWordsDoNotSubstituteForEvidence(String question) {
        service.ask(SUBJECT, question, true);

        verify(store).answer(SUBJECT, null, null, null);
    }

    /** 最终引用必须来自本轮账号可读的资料快照。 */
    @Test
    void cannotReturnASourceOutsideTheReadableSnapshots() {
        // 模拟证明资料尚未发布。其他已发布的学生服务资料仍可参与本轮检索。
        when(campusModel.enabled()).thenReturn(true);
        when(store.readable(SUBJECT)).thenReturn(List.of(TRANSCRIPT, CAMPUS));

        service.ask(SUBJECT, "怎么打印学籍证明", true);

        verify(store).answer(SUBJECT, null, null, null);
        verify(campusModel, never()).select(anyString(), anyString(), anyList());
    }

    /** 关闭模型后仍可按本机材料提取原文片段。 */
    @Test
    void disabledModelKeepsTheNormalExcerptPath() {
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);

        service.ask(SUBJECT, "怎么打印学籍证明", true);

        verify(store, never()).generationEvidence(SUBJECT, match);
        verify(campusModel, never()).select(anyString(), anyString(), anyList());
        verify(store).answer(SUBJECT, match, null, null);
    }

    /** 若候选资料已变化，停止使用该批事实并避免发起模型调用。 */
    @Test
    void changedSourceStopsTheModelBeforePublicationRecheck() {
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);
        when(campusModel.enabled()).thenReturn(true);
        when(store.generationEvidence(SUBJECT, match)).thenReturn(Optional.empty());

        service.ask(SUBJECT, "怎么打印学籍证明", true);

        verify(store).generationEvidence(SUBJECT, match);
        verify(campusModel, never()).select(anyString(), anyString(), anyList());
        verify(store).answer(SUBJECT, match, null, null);
    }

    /** 核对模型输入经过复查，所选事实在发布前能映射回原资料。 */
    @Test
    void modelReceivesRecheckedFactsAndPassesSelectionToPublication() {
        String question = "怎么打印学籍证明";
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);
        var latestFacts = List.of("合成验收资料中的打印步骤。", "合成验收资料中的办理地点。");
        var verified = new HutbCorpus.Document("合成学籍证明资料", "学生服务", List.of(question), latestFacts, List.of());
        var selection = new CampusKnowledgeModel.Selection("LOCAL_MODEL", List.of(2, 1));
        when(campusModel.enabled()).thenReturn(true);
        when(store.generationEvidence(SUBJECT, match)).thenReturn(Optional.of(verified));
        when(campusModel.select(question, verified.title(), latestFacts)).thenReturn(selection);

        service.ask(SUBJECT, question, true);

        var ordered = inOrder(store, campusModel);
        ordered.verify(store).generationEvidence(SUBJECT, match);
        ordered.verify(campusModel).select(question, verified.title(), latestFacts);
        ordered.verify(store).answer(SUBJECT, match, selection, null);
    }

    /** 本机未命中时，允许符合条件的校园公开问题继续搜索。 */
    @Test
    void aPublicCampusTopicCanUseWebSearchAfterNoLocalHit() {
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);
        var supplement = new KnowledgeWorkflow.WebAnswer("ANSWERED", "合成校园网指南。",
                List.of(new KnowledgeWorkflow.WebCitation("合成资料", "https://nic.hutb.edu.cn/")));
        when(webSearch.search(any())).thenReturn(supplement);

        service.ask(SUBJECT, "校园网");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        var ordered = inOrder(store, webSearch);
        ordered.verify(store).readable(SUBJECT);
        ordered.verify(store).canSearchWeb(SUBJECT, null);
        ordered.verify(webSearch).search(query.capture());
        ordered.verify(store).answer(SUBJECT, null, null, supplement);
        assertThat(query.getValue().text()).contains("湖南工商大学", "校园网");
    }

    /** 同一问题既有本地资料又有公开补充时，核对两类来源。 */
    @Test
    void aLocalMatchAndWebSupplementArePublishedTogether() {
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);
        var external = new KnowledgeWorkflow.WebCitation("合成联网资料", "https://example.org/student-service");
        var supplement = new KnowledgeWorkflow.WebAnswer("ANSWERED", "合成联网说明。", List.of(external));
        when(store.canSearchWeb(SUBJECT, match)).thenReturn(true);
        when(webSearch.search(any())).thenReturn(supplement);

        service.ask(SUBJECT, "怎么打印学籍证明");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        var ordered = inOrder(store, webSearch);
        ordered.verify(store).readable(SUBJECT);
        ordered.verify(store).canSearchWeb(SUBJECT, match);
        ordered.verify(webSearch).search(query.capture());
        ordered.verify(store).answer(SUBJECT, match, null, supplement);
        assertThat(query.getValue().text()).containsAnyOf("学籍证明", "在读证明")
                .doesNotContain(CERTIFICATE.key(), CERTIFICATE.document().facts().getFirst());
    }

    /** 即使没有本地依据，符合条件的公开问题也能进入搜索阶段。 */
    @Test
    void arbitraryPublicQuestionCanReachWebSearchWithoutLocalEvidence() {
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);
        var internet = new KnowledgeWorkflow.WebAnswer("FOUND", "", List.of(
                new KnowledgeWorkflow.WebCitation("合成外部资料", "https://example.org/astronomy")));
        when(webSearch.find(any())).thenReturn(internet);
        when(store.publishWeb(SUBJECT, null, internet)).thenReturn(internet);

        assertThat(service.findWeb(SUBJECT, "土星环为什么出现？")).isEqualTo(internet);

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        var ordered = inOrder(store, webSearch);
        ordered.verify(store).canSearchWeb(SUBJECT, null);
        ordered.verify(webSearch).find(query.capture());
        ordered.verify(store).publishWeb(SUBJECT, null, internet);
        assertThat(query.getValue().text()).contains("土星环").doesNotContain("湖南工商大学");
    }

    /** 本地依据已失效时停止处理，防止借外部查询绕过资料复核。 */
    @Test
    void outdatedLocalSourcePreventsWebSearch() {
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);
        when(store.canSearchWeb(SUBJECT, match)).thenReturn(false);

        service.ask(SUBJECT, "怎么打印学籍证明");

        verify(webSearch, never()).search(any());
        verify(store).answer(SUBJECT, match, null, null);
    }

    /** 已发布师资资料只用于本机回答，另行检查公开查询实际包含的内容。 */
    @Test
    void aPublishedFacultyProfileStaysSeparateFromTheWebQuery() {
        String question = "例文甲老师是什么学院的？";
        String sourceUrl = "https://cee.hutb.edu.cn/szdw/yjsds/content_999999";
        var officialSource = new HutbCorpus.Source("校方合成师资页 · 例文甲", sourceUrl,
                "合成日期", "合成验收", "2026-12-06", "公开院系", "合成资料仅用于测试");
        var document = new HutbCorpus.Document("例文甲（公开师资）", "公开师资", List.of(question),
                List.of("例文甲任职于合成示例学院。"), List.of(officialSource));
        var profile = new HutbKnowledgeStore.Snapshot(id("test-faculty"), id("test-faculty-v1"), "test-faculty",
                1, "PUBLISHED", "test-digest", document);
        var match = new HutbKnowledgeService.Match(profile, KnowledgeRetrieval.Method.LEXICAL);
        when(store.readable(SUBJECT)).thenReturn(List.of(profile));
        when(store.canSearchWeb(SUBJECT, match)).thenReturn(true);
        var supplement = new KnowledgeWorkflow.WebAnswer("ANSWERED", "合成任职信息。", List.of());
        when(webSearch.search(any())).thenReturn(supplement);

        service.ask(SUBJECT, question);

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        var ordered = inOrder(store, webSearch);
        ordered.verify(store).canSearchWeb(SUBJECT, match);
        ordered.verify(webSearch).search(query.capture());
        ordered.verify(store).answer(SUBJECT, match, null, supplement);
        assertThat(query.getValue().text()).contains("例文甲", "学院")
                .doesNotContain(sourceUrl, document.facts().getFirst(), document.title());
    }

    /** 已发布师资档案未覆盖的问题仍可按公开检索规则处理。 */
    @Test
    void aSearchableQuestionOutsideThePublishedFacultyProfilesCanUseTheOpenWeb() {
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);

        service.ask(SUBJECT, "示例大学的例文乙老师是什么学院的？");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        verify(webSearch).search(query.capture());
        assertThat(query.getValue().text()).contains("示例大学", "学院").doesNotContain("湖南工商大学");
    }

    /** 验证本机回答可先交付，不会被联网阶段阻塞。 */
    @Test
    void localAnswerDoesNotWaitForTheWebSearch() {
        var match = new HutbKnowledgeService.Match(CERTIFICATE, KnowledgeRetrieval.Method.LEXICAL);

        service.ask(SUBJECT, "怎么打印学籍证明", true);

        verify(webSearch, never()).search(any());
        verify(webSearch, never()).find(any());
        verify(store).answer(SUBJECT, match, null, null);
    }

    /** 分别核对检索与摘要的访问资格，前一步成功不代表后一步自动放行。 */
    @Test
    void searchingAndSummarizingAreSeparateAuthorizedStages() {
        var result = new KnowledgeWorkflow.WebAnswer("FOUND", "", List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);
        when(webSearch.summarize(any())).thenReturn(result);
        when(store.publishWeb(SUBJECT, null, result)).thenReturn(result);

        assertThat(service.summarizeWeb(SUBJECT, "校园网")).isEqualTo(result);

        var ordered = inOrder(store, webSearch);
        ordered.verify(store).readable(SUBJECT);
        ordered.verify(store).canSearchWeb(SUBJECT, null);
        ordered.verify(webSearch).summarize(any());
        ordered.verify(store).publishWeb(SUBJECT, null, result);
        verify(webSearch, never()).find(any());
    }

    @ParameterizedTest
    @CsvSource({
            "计算机学院, 计算机学院",
            "计院, 计算机学院",
            "示例管理学院, 示例管理学院"
    })
    /** 目录确认的机构没有对应本地文档时仍可查询公开材料。 */
    void verifiedOrganizationsCanSearchWithoutMatchingLocalDocuments(String question, String canonicalName) {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);
        var result = new KnowledgeWorkflow.WebAnswer("FOUND", "", List.of(
                new KnowledgeWorkflow.WebCitation(canonicalName, EXAMPLE_COLLEGE)));
        when(webSearch.find(any())).thenReturn(result);
        when(store.publishWeb(SUBJECT, null, result)).thenReturn(result);

        assertThat(service.findWeb(SUBJECT, question)).isEqualTo(result);

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        var ordered = inOrder(store, webSearch);
        ordered.verify(store).readable(SUBJECT);
        ordered.verify(store).canSearchWeb(SUBJECT, null);
        ordered.verify(webSearch).find(query.capture());
        ordered.verify(store).publishWeb(SUBJECT, null, result);
        assertThat(query.getValue().text()).isEqualTo("湖南工商大学 " + canonicalName);
    }

    /** 验证机构名称和公开意图得以保留，同时去除不宜发送的内容。 */
    @Test
    void organizationQueryKeepsVerifiedPublicIntentAndDropsPrivateValues() {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);

        service.findWeb(SUBJECT, "计算机学院招生专业？邮箱：demo@example.invalid 学号：0000099999");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        verify(webSearch).find(query.capture());
        assertThat(query.getValue().text()).contains("湖南工商大学", "计算机学院", "招生专业")
                .doesNotContain("demo@example.invalid", "0000099999", "邮箱", "学号");
    }

    /** 问题明确指向其他学校时不套用本校机构目录。 */
    @Test
    void campusDirectoryDoesNotOverrideAnOrganizationFromAnotherUniversity() {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);

        service.findWeb(SUBJECT, "示例大学计算机学院招生专业");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        verify(webSearch).find(query.capture());
        assertThat(query.getValue().text()).contains("示例大学", "计算机学院", "招生专业")
                .doesNotContain("湖南工商大学");
    }

    /** 询问学院概况时允许不指定单个学院。 */
    @Test
    void anOverviewOfCollegesCanSearchWithoutNamingOneCollege() {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);

        service.findWeb(SUBJECT, "学校有哪些学院");

        var query = ArgumentCaptor.forClass(CampusSearchTerms.Query.class);
        verify(webSearch).find(query.capture());
        assertThat(query.getValue().text()).contains("学院");
    }

    /** 仅包含私有信息时不向检索服务发送任何请求。 */
    @Test
    void noSearchIsSentIfTheQuestionOnlyContainsPrivateValues() {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(true);

        service.findWeb(SUBJECT, "密码：计算机学院 https://example.invalid/计算机学院");

        verify(webSearch, never()).find(any());
        verify(store).publishWeb(SUBJECT, null, new KnowledgeWorkflow.WebAnswer("SKIPPED", "", List.of()));
    }

    /** 机构已被识别也要单独检查发起检索的资格。 */
    @Test
    void aVerifiedOrganizationStillRequiresPermissionToSearch() {
        when(store.readable(SUBJECT)).thenReturn(List.of());
        when(store.canSearchWeb(SUBJECT, null)).thenReturn(false);

        service.findWeb(SUBJECT, "计算机学院");

        verify(store).canSearchWeb(SUBJECT, null);
        verify(webSearch, never()).find(any());
        verify(store).publishWeb(SUBJECT, null, null);
    }

    private static HutbKnowledgeStore.Snapshot snapshot(String key, String title, String topic, List<String> questions,
                                                        String fact, String scope) {
        var source = new HutbCorpus.Source("合成校方公开资料", "https://hutb.edu.cn/", "合成日期",
                scope, "2026-12-05", scope, "合成资料仅用于检索测试");
        var document = new HutbCorpus.Document(title, topic, questions, List.of(fact), List.of(source));
        return new HutbKnowledgeStore.Snapshot(id(key), id(key + "-v1"), key, 1, "PUBLISHED", "test-digest", document);
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
