package com.miyu.backend.search.engine;

import java.io.IOException;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;

/**
 * 用与索引相同的中文分析器拆词，用户输入只作为字面量。没有 Lucene 查询语法或字段选择入口。
 * 同义词只在查询时低权重展开，便于对照原文，并限制最多参与评分的词数。
 */
final class SearchTerms {
    private static final Pattern FORMAT = Pattern.compile("\\p{Cf}");
    private static final Pattern FILLERS = Pattern.compile(
            "请问|请帮我|帮我|查找|查询|搜索|找一下|找出|有哪些|哪些|什么|怎样|怎么|如何|是否|有没有|涉及|有关|关于|提到|包含|规定了|约定了|文件里");
    private static final List<List<String>> GROUPS = List.of(
            List.of("延期", "逾期", "延迟", "迟延", "超期"),
            List.of("赔偿", "赔付", "补偿", "违约金"),
            List.of("合同", "协议", "合约"),
            List.of("供应商", "供货商", "供方"),
            List.of("交付", "交货", "交期"),
            List.of("报销", "报账"),
            List.of("休假", "请假"),
            List.of("付款", "支付"));
    private final Map<String, Float> weights;
    private final String literal;

    private SearchTerms(Map<String, Float> weights, String literal) {
        this.weights = weights;
        this.literal = literal;
    }

    static String normalize(String text) {
        return FORMAT.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("").toLowerCase(Locale.ROOT);
    }

    /** 保留原问题的关键短语，易造成无关命中的口语问法仅在查询时去掉。 */
    static SearchTerms parse(String question) throws IOException {
        String original = normalize(question).strip();
        String literal = FILLERS.matcher(original).replaceAll(" ").strip();
        Map<String, Float> weights = new LinkedHashMap<>();
        try (var analyzer = new CJKAnalyzer()) {
            addTokens(analyzer, weights, literal, 1f);
            // “查询”也可能是“征信查询登记表”中的业务词。去掉一个引导词后连有效词项都没有时，
            // 用同一分析器按原文再拆一次，兼顾“搜索？”这类带标点的输入。多个引导词拼出的空泛
            // 问句仍不匹配。已有业务词时不补入引导词，以免改变正常问句的召回和排序。
            if (weights.isEmpty() && FILLERS.matcher(original).results().limit(2).count() == 1) {
                addTokens(analyzer, weights, original, 1f);
                return new SearchTerms(weights, original);
            }
            for (var words : GROUPS) {
                if (words.stream().anyMatch(literal::contains)) {
                    for (String word : words) addTokens(analyzer, weights, word, 0.5f);
                }
            }
        }
        return new SearchTerms(weights, literal);
    }

    private static void addTokens(CJKAnalyzer analyzer, Map<String, Float> weights, String text, float weight)
            throws IOException {
        try (var tokens = analyzer.tokenStream("body", text)) {
            var term = tokens.addAttribute(CharTermAttribute.class);
            tokens.reset();
            while (tokens.incrementToken() && weights.size() < 128) {
                String next = term.toString();
                if (next.length() > 1 || !("吗呢了是在的和与有及中或".contains(next))) {
                    weights.putIfAbsent(next, weight);
                }
            }
            tokens.end();
        }
    }

    boolean empty() { return weights.isEmpty(); }

    Query query() {
        var query = new BooleanQuery.Builder();
        weights.forEach((text, boost) -> query.add(new BoostQuery(new TermQuery(new Term("body", text)), boost),
                BooleanClause.Occur.SHOULD));
        return query.setMinimumNumberShouldMatch(1).build();
    }

    /** 两路召回完成后，按原词覆盖与连续原句略微提高证据更直接的段落。命中同义词不伪装成原句。 */
    double evidence(String content) {
        String text = normalize(content);
        int total = 0, found = 0;
        for (var term : weights.entrySet()) {
            if (term.getValue() == 1f) {
                total++;
                if (text.contains(term.getKey())) found++;
            }
        }
        double coverage = total == 0 ? 0 : (double) found / total;
        return 1 + 0.35 * coverage + (literal.length() >= 3 && text.contains(literal) ? 0.15 : 0);
    }
}
