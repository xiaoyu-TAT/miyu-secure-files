package com.miyu.backend.ai.campus;

import java.text.Normalizer;
import java.time.Year;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 校园问答的本地词法召回。只有已发布资料的标题、示例问法和事实可以提供检索证据。 */
final class HutbQuestionMatcher {
    private static final ZoneId CAMPUS_TIME = ZoneId.of("Asia/Shanghai");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])20[0-9]{2}(?![0-9])");
    private static final Pattern CAMPUS = Pattern.compile("湖南工商大学|湖工商|本校|这所大学|这个大学");
    private static final Pattern OTHER_UNIVERSITY = Pattern.compile("[\\p{IsHan}]{2,12}大学(?=的|什么时候|何时|怎么|如何|有|成[立绩]|建校|在哪|是|什么|$)");
    private static final Pattern QUESTION_WORDS = Pattern.compile(
            "请问|我想(?:知道|问|开)?|一份|一张|在哪里|去哪里|能到哪(?:里)?|到哪(?:里)?|去哪儿|去哪|在哪儿|在哪|"
            + "有没有|是不是|可不可以|可以|能不能|怎么|怎样|如何|什么时候|什么|哪些|哪个|哪儿|哪里|"
            + "学校|一下|能否|由谁|找谁|负责|帮我|想(?=打印|补打|办理|申请)|的|吗|呢");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");

    private record Rewrite(Pattern spoken, String canonical) {
        Rewrite(String spoken, String canonical) { this(Pattern.compile(spoken), canonical); }
    }

    // 只统一已经有校园资料支持的称呼。词表提供检索线索，不参与生成事实或引用。
    private static final List<Rewrite> REWRITES = List.of(
            new Rewrite("证明.{0,12}(?:在校读书|在学|读书|还没毕业)|在校(?:就读|学生)?的?证明|就读证明|学籍证明|学生证明", "在读证明"),
            new Rewrite("(?:改了|更改)(?:户口|身份证)(?:上的?)?姓名|户口改名|身份证改名", "户籍信息变更"),
            new Rewrite("(?:哪一年|哪年|何时)(?:改名|更名)|(?:改名|更名)(?:的)?时间", "更名时间"),
            new Rewrite("改名|更名(?:时间)?", "更名时间"),
            new Rewrite("位于(?:什么地方|哪里|哪儿)|在什么地方", "地址"),
            new Rewrite("成绩证明|分数记录|成绩记录", "成绩单"),
            new Rewrite("离校后|已经毕业了?|毕业之后|毕业生", "毕业"),
            new Rewrite("补打", "打印"),
            new Rewrite("查.{0,10}(?:有没有|是否有|有没).{0,7}(?:图书|书)|(?:某本|这本|一本)书.{0,10}(?:可借|能借|在不在馆)|图书(?:是否)?可借", "馆藏检索"),
            new Rewrite("办公软件", "wps"),
            new Rewrite("数字校园(?:系统|平台)?|智能校园", "智慧校园"),
            new Rewrite("是做什么用|有什么功能", "功能"),
            new Rewrite("(?:校内|学校)?统一账号", "统一身份认证"),
            new Rewrite("补助|补贴", "资助类型"),
            new Rewrite("交不起学费|无力缴纳学费", "经济困难 学费"),
            new Rewrite("晚(?:点|些)(?:交|缴)(?:纳)?学费", "缓交学费"),
            new Rewrite("(?:学费)?(?:缓缴|延期缴纳|延期缴费|延迟交费)|延期", "缓交"),
            new Rewrite("大一|刚入学", "新生"),
            new Rewrite("考试成绩", "成绩"),
            new Rewrite("更新(?:学校)?档案|更新学籍信息", "学籍信息变更"));

    private record Facet(Pattern request, Pattern evidence) {
        Facet(String request, String evidence) { this(Pattern.compile(request), Pattern.compile(evidence)); }

        boolean allows(String question, String source) {
            return !request.matcher(question).find() || evidence.matcher(source).find();
        }
    }

    // 相关主题不等于能回答具体细节。限定条件要求事实条目中有同类依据。
    private static final List<Facet> FACETS = List.of(
            new Facet("哪一年|哪年|(?:什么时候|何时)(?:改名|更名)|更名时间|建校时间|成立时间", "(?:19|20)[0-9]{2}年"),
            new Facet("校车|班车|公交|地铁|坐几路|怎么走|如何前往", "校车|班车|公交|地铁|交通路线"),
            new Facet("几点|开馆时间|闭馆|开放时(?:间|段)|营业时(?:间|段)", "(?:[01]?[0-9]|2[0-3])(?::[0-5][0-9]|[点时])"),
            new Facet("多少钱|价格|收费|费用|学费标准", "[0-9]+(?:\\.[0-9]+)?元|免费|不收费"),
            new Facet("忘记?密码|密码忘了|重置密码|找回密码|密码重置", "重置密码|找回密码|密码重置"),
            new Facet("(?:在哪(?:里)?|哪里|怎么|如何)(?:交|缴纳)学费|学费怎么交|缴费入口", "学费缴纳|缴费入口|缴费平台"),
            new Facet("网上申请|线上申请|在线申请", "网上申请|线上申请|在线申请|远程利用"),
            new Facet("休学|复学", "休学|复学"));

    record Query(String raw, String normalized, Set<String> years, Set<String> pairs, Set<String> triples) {
        boolean searchable() {
            return !OTHER_UNIVERSITY.matcher(raw).find() && !pairs.isEmpty()
                    && normalized.codePoints().anyMatch(cp -> cp != '年' && Character.isLetter(cp));
        }
    }

    private HutbQuestionMatcher() {}

    static Query query(String question) {
        String raw = CAMPUS.matcher(fold(question)).replaceAll("");
        int currentYear = Year.now(CAMPUS_TIME).getValue();
        raw = raw.replace("今年", Integer.toString(currentYear) + "年")
                .replace("明年", Integer.toString(currentYear + 1) + "年")
                .replace("去年", Integer.toString(currentYear - 1) + "年");
        String normalized = normalize(raw);
        return new Query(raw, normalized, years(raw), grams(normalized, 2), grams(normalized, 3));
    }

    /** 返回 0 表示证据不足。标准问法优先，其余问法需共享主题线索且覆盖足够多的查询词。 */
    static double score(Query query, HutbCorpus.Document document) {
        // 师资资料只在姓名和公开院系意图都精确命中时参与排序，避免相近姓名或个人问题命中。
        if (HutbFacultyProfile.isProfile(document)) return HutbFacultyProfile.matchedName(query.raw(), document).isPresent() ? 1 : 0;
        var fields = new ArrayList<>(List.of(document.title()));
        fields.addAll(document.questions());
        fields.addAll(document.facts());
        String evidence = fold(String.join("。", fields));
        String facts = fold(String.join("。", document.facts()));
        if (!years(evidence).containsAll(query.years())
                || FACETS.stream().anyMatch(facet -> !facet.allows(query.raw(), facts))) return 0;
        if (document.questions().stream().map(HutbQuestionMatcher::normalize).anyMatch(query.normalized()::equals)) return 1;

        var normalized = normalize(evidence);
        var sharedPairs = grams(normalized, 2);
        sharedPairs.retainAll(query.pairs());
        double coverage = (double) sharedPairs.size() / query.pairs().size();
        if (sharedPairs.size() < 2 || coverage < 0.48
                || sharedPairs.size() < 3 && query.triples().stream().noneMatch(grams(normalized, 3)::contains)) return 0;
        // 同一份资料中的匹配越完整越靠前，近似词的满分略低于完整示例问法。
        return coverage * 0.95;
    }

    private static String normalize(String text) {
        String value = CAMPUS.matcher(fold(text)).replaceAll(" ");
        for (var rewrite : REWRITES) value = rewrite.spoken().matcher(value).replaceAll(rewrite.canonical());
        return SEPARATORS.matcher(QUESTION_WORDS.matcher(value).replaceAll(" ")).replaceAll(" ").strip();
    }

    private static String fold(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static Set<String> years(String text) {
        var years = new HashSet<String>();
        YEAR.matcher(text).results().forEach(match -> years.add(match.group()));
        return years;
    }

    private static Set<String> grams(String text, int length) {
        var grams = new HashSet<String>();
        for (var word : text.split(" ")) {
            int[] letters = word.codePoints().toArray();
            for (int i = 0; i + length <= letters.length; i++) grams.add(new String(letters, i, length));
        }
        return grams;
    }
}
