package com.miyu.backend.ai.campus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 合成响应分别验证搜索、摘要和两阶段缓存，测试不使用真实凭据或网络。 */
class CampusDeepSeekSearchTests {
    private static final URI SEARCH = URI.create("https://api.deepseek.com/v1/tools/search");
    private static final URI CHAT = URI.create("https://api.deepseek.com/chat/completions");
    private static final String GUIDE = "https://example.org/test/guide";
    private static final String ANSWER = "合成示例：参照公开测试指南办理。";
    private final JsonMapper json = JsonMapper.builder().build();

    /** 检查实际发出的检索词，确认清洗后仍保留公共问题且未强加站点限制。 */
    @Test
    void sendsTheCleanedPublicQuestionWithoutAddingADomainRestriction() {
        var query = CampusSearchTerms.from("土星有几个光环？密码=合成占位信息", null).orElseThrow();
        var payload = CampusDeepSeekSearch.searchPayload(query);

        assertThat(payload.keySet()).containsExactlyInAnyOrder("query", "count", "need_content");
        assertThat(payload).containsEntry("need_content", false).containsEntry("query", query.text());
        assertThat(payload.get("query").toString()).contains("土星").doesNotContain("合成占位信息", "site:", "hutb.edu.cn");
    }

    /** 同一网页的不同锚点只算一个来源，不同站点仍按检索顺序保留。 */
    @Test
    void preservesRankedSourcesFromDifferentPublicDomainsAndDeduplicatesPageFragments() {
        String oldPdf = "http://guides.example.com/test/guide.pdf";
        var results = CampusDeepSeekSearch.decodeSearch(searchOutput(
                page(GUIDE),
                page(oldPdf + "#1#2"),
                page(oldPdf + "#3"),
                page("http://guides.example.com:80/test/guide.pdf#3")));

        assertThat(results.status()).isEqualTo("FOUND");
        assertThat(results.answer()).isEmpty();
        assertThat(results.citations()).containsExactly(
                new KnowledgeWorkflow.WebCitation("合成公开测试指南", GUIDE, "2026-12-06T00:00:00Z", "合成公开测试摘要。"),
                new KnowledgeWorkflow.WebCitation("合成公开测试指南", oldPdf, "2026-12-06T00:00:00Z", "合成公开测试摘要。"));
    }

    /** 来源可访问但没有可用摘要时，仍允许用户查看原始链接。 */
    @Test
    void preservesAValidLinkEvenIfNoPublicExcerptIsAvailable() {
        var result = CampusDeepSeekSearch.decodeSearch(searchOutput(Map.of("url", GUIDE, "title", "合成公开测试指南")));

        assertThat(result.status()).isEqualTo("FOUND");
        assertThat(result.citations()).containsExactly(new KnowledgeWorkflow.WebCitation("合成公开测试指南", GUIDE));
    }

    /** 摘要换用近义词时不自行打乱服务返回的顺序。 */
    @Test
    void preservesProviderOrderEvenWhenProviderSnippetsUseDifferentTerms() {
        var response = json.valueToTree(Map.of("results", List.of(
                Map.of("url", GUIDE, "title", "合成食堂指南", "rerank_score", 1.1),
                Map.of("url", GUIDE + "/opening-hours", "title", "合成开门时间", "rerank_score", 1.01))));
        var found = CampusDeepSeekSearch.decodeSearch(response);

        assertThat(found.citations()).extracting(KnowledgeWorkflow.WebCitation::url)
                .containsExactly(GUIDE, GUIDE + "/opening-hours");
    }

    /** 公开地址可以使用非默认端口和国际化域名。 */
    @Test
    void acceptsPublicCustomPortsAndInternationalizedHosts() {
        var found = CampusDeepSeekSearch.decodeSearch(searchOutput(
                page("https://public.example.org:8080/guide"), page("https://例子.中国/网址"),
                page("https://8.8.8.8/guide"), page("https://[2606:4700:4700::1111]/guide")));

        assertThat(found.citations()).extracting(KnowledgeWorkflow.WebCitation::url).containsExactly(
                "https://public.example.org:8080/guide", "https://xn--fsqu00a.xn--fiqs8s/%E7%BD%91%E5%9D%80",
                "https://8.8.8.8/guide", "https://[2606:4700:4700::1111]/guide");
    }

    /** 区分有效的空结果与格式错误，避免把服务故障解释为查无资料。 */
    @Test
    void distinguishesNoResultsFromAMalformedSearchResponse() {
        assertThat(CampusDeepSeekSearch.decodeSearch(searchOutput()).status()).isEqualTo("NO_OFFICIAL_SOURCE");
        assertThat(CampusDeepSeekSearch.decodeSearch(json.createObjectNode()).status()).isEqualTo("UNAVAILABLE");
    }

    /** 确认不适合公开展示的链接被排除，保留通过检查的来源。 */
    @ParameterizedTest
    @ValueSource(strings = {"https://example.invalid/", "https://user@example.org/", "javascript:alert(1)",
            "https://example.org:65536/", "//example.org/guide", "http://localhost/", "http://loop.localhost./",
            "http://server.lan/", "http://127.0.0.1/", "http://10.12.34.56/", "http://169.254.169.254/",
            "http://172.31.1.2/", "http://192.168.0.1/", "http://[::1]/", "http://[fc00::1]/",
            "http://[::ffff:127.0.0.1]/", "http://2130706433/", "http://0x7f.0x0.0x0.0x1/"})
    void filtersNonPublicAndUnsafeUrls(String url) {
        var found = CampusDeepSeekSearch.decodeSearch(searchOutput(page(url)));

        assertThat(found.status()).isEqualTo("NO_OFFICIAL_SOURCE");
        assertThat(found.citations()).isEmpty();
    }

    /** 检查摘要输入，只把允许提炼的内容交给模型。 */
    @Test
    void doesNotOfferLinksOrContactsInTheSummaryPrompt() throws Exception {
        var found = CampusDeepSeekSearch.decodeSearch(searchOutput(Map.of("url", GUIDE, "title", "<b>合成公开指南</b>",
                "snippet", "合成公开规则。演示邮箱 demo@example.invalid，密码=synthetic-test https://invalid.example/test")));
        var payload = json.valueToTree(CampusDeepSeekSearch.summaryPayload(webQuestion(), found.citations(), json));
        var evidence = json.readTree(payload.path("messages").path(1).path("content").asString());
        var item = evidence.path("references").path(0);
        String outgoing = item.path("snippet").asString();

        assertThat(payload.path("tools").isMissingNode()).isTrue();
        assertThat(payload.path("messages").path(0).path("content").asString()).doesNotContain("湖南工商大学");
        assertThat(evidence.path("question").asString()).isEqualTo(webQuestion().text());
        assertThat(item.path("id").asInt()).isEqualTo(1);
        assertThat(item.path("title").asString()).isEqualTo("合成公开指南");
        assertThat(item.path("url").isMissingNode()).isTrue();
        assertThat(outgoing).contains("合成公开规则").doesNotContain("demo@example.invalid", "synthetic-test", "invalid.example");
    }

    /** 模型返回的序号必须能还原到已复核的原始来源。 */
    @Test
    void mapsAValidSummaryIndexToTheOriginalVerifiedResult() {
        var found = CampusDeepSeekSearch.decodeSearch(searchOutput(page(GUIDE), page(GUIDE + "/second")));
        var model = completion("stop", json.writeValueAsString(Map.of("answer", ANSWER, "citations", List.of(2))));
        var summary = CampusDeepSeekSearch.decodeSummary(model, found, found.citations(), json);

        assertThat(summary.status()).isEqualTo("ANSWERED");
        assertThat(summary.answer()).isEqualTo(ANSWER);
        assertThat(summary.citations()).containsExactly(found.citations().get(1));
    }

    /** 摘要缺少可核验的依据时，继续展示已验证的检索结果。 */
    @ParameterizedTest
    @ValueSource(strings = {"{\"answer\":\"合成摘要\",\"citations\":[0]}",
            "{\"answer\":\"合成摘要\",\"citations\":[3]}", "{\"answer\":\"合成摘要\",\"citations\":[1,1]}",
            "{\"answer\":\"合成摘要\",\"citations\":[1.5]}", "{\"answer\":\"合成摘要\",\"citations\":[]}",
            "{\"answer\":\"访问 https://example.invalid/\",\"citations\":[1]}",
            "{\"answer\":\"发送到 demo@example.invalid\",\"citations\":[1]}",
            "{\"answer\":\"合成摘要\",\"citations\":[1]}{}", "非 JSON 摘要"})
    void preservesSearchResultsWhenTheModelCannotProvideAVerifiableSummary(String content) {
        var found = CampusDeepSeekSearch.decodeSearch(searchOutput(page(GUIDE), page(GUIDE + "/second")));

        assertThat(CampusDeepSeekSearch.decodeSummary(completion("stop", content), found, found.citations(), json)).isSameAs(found);
    }

    /** 摘要阶段找不到本轮来源时结束处理，避免隐式重发搜索。 */
    @Test
    void summaryDoesNotCauseASearchWhenNoVerifiedResultsAreCached() {
        var client = spy(client());

        assertThat(client.summarize(webQuestion()).status()).isEqualTo("UNAVAILABLE");
        verify(client, times(0)).post(eq(SEARCH), anyMap());
        verify(client, times(0)).post(eq(CHAT), anyMap());
    }

    /** 先返回来源，重复读取失败的摘要时不重复消耗模型调用。 */
    @Test
    void showsSourcesBeforeCallingTheModelAndReusesASummaryFailure() {
        var client = spy(client());
        doReturn(searchOutput(page(GUIDE))).when(client).post(eq(SEARCH), anyMap());
        doReturn(null).when(client).post(eq(CHAT), anyMap());

        var found = client.find(webQuestion());
        assertThat(found.status()).isEqualTo("FOUND");
        verify(client, times(0)).post(eq(CHAT), anyMap());
        assertThat(client.summarize(webQuestion())).isSameAs(found);
        assertThat(client.search(webQuestion())).isSameAs(found);
        verify(client, times(1)).post(eq(SEARCH), anyMap());
        verify(client, times(1)).post(eq(CHAT), anyMap());
    }

    /** 相同查询同时到达时合并上游请求，并让等待者取得同一结果。 */
    @Test
    void concurrentSearchesShareOneUpstreamRequest() throws Exception {
        var client = spy(client());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return searchOutput(page(GUIDE));
        }).when(client).post(eq(SEARCH), anyMap());

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> client.find(webQuestion()));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var second = workers.submit(() -> client.find(webQuestion()));
                release.countDown();
                assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(second.get(2, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
        }
        verify(client, times(1)).post(eq(SEARCH), anyMap());
    }

    private CampusDeepSeekSearch client() { return new CampusDeepSeekSearch(json, "", 2_000); }

    private static CampusSearchTerms.Query webQuestion() {
        return CampusSearchTerms.from("土星有几个光环", null).orElseThrow();
    }

    private static Map<String, String> page(String url) {
        return Map.of("url", url, "title", "合成公开测试指南", "snippet", "合成公开测试摘要。",
                "date", "2026-12-06T08:00:00+08:00");
    }

    @SafeVarargs
    private final JsonNode searchOutput(Map<String, String>... pages) {
        return json.valueToTree(Map.of("results", List.of(pages)));
    }

    private JsonNode completion(String reason, String content) {
        return json.valueToTree(Map.of("choices", List.of(Map.of("finish_reason", reason,
                "message", Map.of("role", "assistant", "content", content)))));
    }
}
