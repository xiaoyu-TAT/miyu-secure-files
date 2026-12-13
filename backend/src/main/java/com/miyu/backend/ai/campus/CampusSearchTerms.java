package com.miyu.backend.ai.campus;

import java.text.Normalizer;
import java.util.Optional;
import java.util.regex.Pattern;

/** 从用户提问构造公开搜索词。知识库的匹配结果和正文不参与构造。 */
final class CampusSearchTerms {
    private static final String SCHOOL = "湖南工商大学";
    private static final int MAX_QUERY_POINTS = 128;
    private static final Pattern PRIVATE_VALUES = Pattern.compile(
            "(?iu)(?:https?://|file:/|www\\.)[^\\s<>\"'，。；！？、]+"
            + "|[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}"
            + "|(?<![0-9])(?:\\+?86[- ]?)?1[3-9][0-9]{9}(?![0-9])"
            + "|(?<![0-9])[0-9]{17}[0-9x](?![0-9])"
            + "|\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b"
            + "|\\b(?:bearer\\s+[a-z0-9._~+/=-]+|sk-[a-z0-9_-]{12,})\\b"
            + "|(?:学号|工号|账号|身份证号|手机号|邮箱|家庭住址|住址|密码|口令|验证码|密钥|令牌|"
            + "\\b(?:password|passwd|api[-_ ]?key|(?:access[-_ ]?|refresh[-_ ]?)?token|secret|authorization)\\b)"
            + "\\s*(?:[:=]|是|为)\\s*(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|"
            + "bearer\\s+[a-z0-9._~+/=-]+|[^\\s，。；！？、,;!?]+)");
    private static final Pattern FORMAT_CHARACTERS = Pattern.compile("\\p{Cf}");
    private static final Pattern WHITESPACE = Pattern.compile("[\\p{Cc}\\p{Z}\\s]+");
    private static final Pattern END_PUNCTUATION = Pattern.compile("[?？!！。]+$");
    private static final Pattern ORGANIZATION_PURPOSE = Pattern.compile(
            "(?:的)?(简介|介绍|官网|招生专业|招生简章|专业设置|师资队伍|地址|有哪些专业)$");
    // 只为明显指本校的简写补充校名，完整的校外问题使用清洗后的原有语义。
    private static final Pattern CAMPUS_SHORTHAND = Pattern.compile(
            "(?:校园网|校内网|校园无线)(?:(?:的)?(?:怎么连(?:接)?|如何连(?:接)?|怎么用|连不上|登录|认证|故障))?"
            + "|(?:学校|本校)(?:有哪些学院|有几个学院|的?学院名单|的?教学机构)");

    /** 外部请求只可使用本类创建的搜索词，避免其他调用者附带本地取证内容。 */
    static final class Query {
        // 已清洗的单轮检索词，搜索和缓存查找沿用同一份文本。
        private final String text;

        private Query(String text) { this.text = text; }

        String text() { return text; }
    }

    private CampusSearchTerms() {}

    /**
     * 从用户输入中去除可识别的私密片段并处理机构简称，按 Unicode 码点限制长度。
     * 没有剩余检索内容时返回空，由服务层标记为 SKIPPED，避免把空问题发给搜索服务。
     */
    static Optional<Query> from(String question, HutbOrganizationDirectory directory) {
        if (question == null || question.isBlank()) return Optional.empty();
        // 先归一化全角分隔符和不可见字符，再去除可能携带内部编号或凭据的片段。
        var normalized = FORMAT_CHARACTERS.matcher(Normalizer.normalize(question, Normalizer.Form.NFKC)).replaceAll("");
        var sanitized = WHITESPACE.matcher(PRIVATE_VALUES.matcher(normalized).replaceAll(" ")).replaceAll(" ").strip();
        sanitized = END_PUNCTUATION.matcher(sanitized).replaceAll("").strip();
        if (sanitized.codePoints().noneMatch(Character::isLetterOrDigit)) return Optional.empty();
        String terms = organizationTerms(sanitized, directory);
        if (terms.codePointCount(0, terms.length()) > MAX_QUERY_POINTS) {
            terms = terms.substring(0, terms.offsetByCodePoints(0, MAX_QUERY_POINTS)).stripTrailing();
        }
        return Optional.of(new Query(terms));
    }

    /** 简称须单独出现或仅带简单事项。完整问题中的同名机构可能属于其他学校。 */
    private static String organizationTerms(String question, HutbOrganizationDirectory directory) {
        if (directory != null) {
            var purpose = ORGANIZATION_PURPOSE.matcher(question);
            boolean hasPurpose = purpose.find();
            String name = hasPurpose ? question.substring(0, purpose.start()).stripTrailing() : question;
            var organization = directory.findExact(name);
            if (organization.isPresent()) {
                String terms = SCHOOL + " " + organization.orElseThrow().name();
                return hasPurpose ? terms + " " + purpose.group(1) : terms;
            }
        }
        return CAMPUS_SHORTHAND.matcher(question).matches() ? SCHOOL + " " + question : question;
    }
}
