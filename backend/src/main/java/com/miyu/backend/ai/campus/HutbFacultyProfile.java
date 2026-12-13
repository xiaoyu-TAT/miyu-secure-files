package com.miyu.backend.ai.campus;

import java.net.URI;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** 从已编录的校方师资资料识别公开姓名，仅支持查询当前院系归属。 */
final class HutbFacultyProfile {
    private static final String TOPIC = "公开师资";
    private static final String DOMAIN = "hutb.edu.cn";
    private static final String ROLE = "(?:老师|教师|导师|副教授|教授|讲师)";
    private static final String DEPARTMENT = "(?:学院|院系|系)";
    private static final String WHICH = "(?:哪(?:个|一所|所|里)|什么)";
    private static final Pattern TITLE = Pattern.compile("(\\p{IsHan}{2,4})\\(公开师资\\)");
    private static final Pattern ARTICLE = Pattern.compile("/(?:szdw|jsdw)[a-zA-Z0-9_-]*(?:/[a-zA-Z0-9_-]+)*/content_[0-9]+(?:\\.html)?/?");
    private static final String AFFILIATION_QUESTION =
            "(?:请问|我想问(?:一下)?|想问(?:一下)?)?[\\s,]*"
            + "(?:(?:湖南工商大学|湖工商)(?:的)?\\s*)?"
            + "%s\\s*" + ROLE + "?\\s*(?:"
            + "(?:属于|所属|是|在|任教于)" + WHICH + DEPARTMENT + "(?:的" + ROLE + "?|任教|工作)?"
            + "|(?:的)?(?:所属|所在)" + DEPARTMENT + "(?:是)?" + WHICH + ")[\\s?。.!]*";
    private static final Pattern DIRECTORY_QUESTION = Pattern.compile(AFFILIATION_QUESTION.formatted("(?<person>\\p{IsHan}{2,4}?)"));

    private HutbFacultyProfile() {}

    /** 先按主题区分师资资料与普通校园文档。资料为空时不进入后续姓名核对。 */
    static boolean isProfile(HutbCorpus.Document document) {
        return document != null && TOPIC.equals(document.topic());
    }

    /** 主题、标题和师资栏目来源相互印证后，才返回供匹配的规范姓名。 */
    static Optional<String> name(HutbCorpus.Document document) {
        if (!isProfile(document) || document.title() == null || document.sources() == null) return Optional.empty();
        var title = TITLE.matcher(normalize(document.title()));
        if (!title.matches()) return Optional.empty();
        String candidate = title.group(1);
        return source(document, candidate).map(source -> candidate);
    }

    /** 同时核对师资栏目网址和来源标题中的独立姓名。找不到对应出处时放弃该姓名，避免仅凭相似标题判断。 */
    static Optional<HutbCorpus.Source> source(HutbCorpus.Document document, String candidate) {
        var sourceName = Pattern.compile("(?<!\\p{IsHan})" + Pattern.quote(candidate)
                + "(?=$|\\P{IsHan}|" + ROLE + "|个人(?:主页|简介))");
        return document.sources().stream().filter(source -> source != null && source.title() != null
                && isOfficialProfile(source.url()) && sourceName.matcher(normalize(source.title())).find()).findFirst();
    }

    /** 完整匹配单个已核验姓名的院系问法。带有联系方式、其他姓名或额外要求的问句无法命中。 */
    static Optional<String> matchedName(String question, HutbCorpus.Document document) {
        if (question == null) return Optional.empty();
        String lookup = normalize(question);
        return name(document).filter(candidate -> lookup.matches(AFFILIATION_QUESTION.formatted(Pattern.quote(candidate))));
    }

    /** 解析院系问法。这里只提取候选姓名，需由调用方进一步核对本地名单。 */
    static Optional<String> requestedName(String question) {
        if (question == null) return Optional.empty();
        var lookup = DIRECTORY_QUESTION.matcher(normalize(question));
        return lookup.matches() ? Optional.of(lookup.group("person")) : Optional.empty();
    }

    /** 校方师资栏目文章才可用作教师院系来源。目录、其他栏目和查询参数均不参与核验。 */
    static boolean isOfficialProfile(String url) {
        if (url == null) return false;
        try {
            var uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getPort() != -1 || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            return (host.equals(DOMAIN) || host.endsWith("." + DOMAIN)) && ARTICLE.matcher(uri.getRawPath()).matches();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).strip();
    }
}
