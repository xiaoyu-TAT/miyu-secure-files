package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 核对学校机构名称和官网地址。启动时从受控目录装载索引，匹配用户问题时只读取内存。 */
@Component
final class HutbOrganizationDirectory {
    static final String TEACHING_DIRECTORY_URL = "https://hutb.edu.cn/jgsz/jxyb";
    private static final String DOMAIN = "hutb.edu.cn";
    private static final String BUNDLED_INDEX = "/knowledge/hutb-organizations.tsv";
    private static final int MAX_INDEX_BYTES = 32 * 1024;
    private static final Pattern ORGANIZATION_NAME = Pattern.compile("[\\p{IsHan}、（）]{2,48}");
    // 只在独立简称或常用问法边界识别短词，避免在「设计院」等其他名称中匹配到「计院」。
    private static final String ALIAS_PREFIX = "(?:^|[^\\p{IsHan}]|湖南工商大学(?:的)?|湖工商(?:的)?"
            + "|请问|关于|了解|查找|查询|看看|想去|就读|到|去|在|问)";
    private static final Map<String, List<String>> ALIASES = Map.ofEntries(
            Map.entry("计算机学院", List.of("计院", "计科院")),
            Map.entry("工商管理学院", List.of("工管院", "工管学院")),
            Map.entry("经济与贸易学院", List.of("经贸学院", "经贸院")),
            Map.entry("外国语学院", List.of("外语学院", "外院")),
            Map.entry("数学与统计学院", List.of("数统学院", "数统院")),
            Map.entry("马克思主义学院", List.of("马院")),
            Map.entry("信息与网络中心", List.of("信息中心", "网络中心")));

    /** 通过索引校验的校方机构及官网。 */
    record Entry(
            String name, // 官方目录中的完整机构名称，可能含并列称呼
            String url // 该机构在校方域名下的 HTTPS 官网地址
    ) {
        // 校方用括号或顿号并列公布的机构称呼，也用于核对网页中只写其中一个称呼的情况。
        List<String> officialNames() {
            String label = Normalizer.normalize(name, Normalizer.Form.NFKC);
            return Stream.concat(Stream.of(label), Stream.of(label.split("[、()]")))
                    .filter(part -> part.length() >= 2).distinct().toList();
        }
    }

    /** 启动时把官方名称和常用简称整理为可复用的查询条件。 */
    private record SearchableEntry(
            Entry entry, // 命中后返回的原始机构条目
            List<String> printedNames, // 完整名称及从并列名称拆出的官方称呼
            List<Pattern> aliases // 带上下文边界的简称模式，减少误匹配
    ) {
        boolean matches(String question) {
            return printedNames.stream().anyMatch(question::contains)
                    || aliases.stream().anyMatch(alias -> alias.matcher(question).find());
        }

        boolean matchesExact(String name) {
            return printedNames.contains(name) || aliases.stream().anyMatch(alias -> alias.matcher(name).matches());
        }
    }

    private final List<SearchableEntry> entries;

    /** 优先读取本机同步目录。索引缺失或校验失败时使用随应用发布的版本，两者都不可用则跳过机构展开。 */
    HutbOrganizationDirectory(@Value("${miyu.knowledge.hutb-organization-index:"
            + "${MIYU_HUTB_ORGANIZATION_INDEX:backend/.local/hutb-organizations/official.tsv}}") Path index) {
        var local = readLocal(index);
        var source = local.isEmpty() ? readBundled() : local;
        this.entries = source.stream().map(HutbOrganizationDirectory::makeSearchable).toList();
    }

    /** 只有唯一的官方记录才提供检索种子，多机构问题和链接冲突不能任选一条。 */
    Optional<Entry> find(String question) {
        if (question == null || question.isBlank()) return Optional.empty();
        String lookup = Normalizer.normalize(question, Normalizer.Form.NFKC);
        var matches = entries.stream().filter(entry -> entry.matches(lookup)).limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst().entry()) : Optional.empty();
    }

    /** 核对整个机构词，可使用完整名称或已登记的简称，不能仅命中名称的一部分。 */
    Optional<Entry> findExact(String name) {
        var matches = entries.stream().filter(entry -> entry.matchesExact(name)).limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst().entry()) : Optional.empty();
    }

    private static SearchableEntry makeSearchable(Entry entry) {
        var aliases = ALIASES.getOrDefault(entry.name(), List.of()).stream()
                .map(alias -> Pattern.compile(ALIAS_PREFIX + Pattern.quote(alias))).toList();
        return new SearchableEntry(entry, entry.officialNames(), aliases);
    }

    /** 优先读取本机同步的目录，拒绝符号链接。没有可用条目时返回空列表以便改用内置目录。 */
    private static List<Entry> readLocal(Path index) {
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var input = Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS)) {
            return readIndex(input);
        } catch (IOException | SecurityException unavailable) {
            return List.of();
        }
    }

    /** 从应用资源读取随包发布的目录快照，资源缺失时保留空候选。 */
    private static List<Entry> readBundled() {
        try (var input = HutbOrganizationDirectory.class.getResourceAsStream(BUNDLED_INDEX)) {
            return input == null ? List.of() : readIndex(input);
        } catch (IOException unavailable) {
            return List.of();
        }
    }

    /** 逐行校验机构名和官网两列。文件超限或任一非空行无效都返回空列表，交由构造器决定是否回退。 */
    private static List<Entry> readIndex(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_INDEX_BYTES + 1);
        if (bytes.length > MAX_INDEX_BYTES) return List.of();
        var lines = new String(bytes, StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).toList();
        var valid = lines.stream().map(line -> line.split("\\t", -1))
                .filter(row -> row.length == 2 && ORGANIZATION_NAME.matcher(row[0]).matches() && officialUrl(row[1]))
                .map(row -> new Entry(row[0], row[1])).toList();
        // 损坏的本机索引整体回退到随程序发布的目录，避免一份残缺文件悄悄移除正常条目。
        return valid.size() == lines.size() ? valid.stream().distinct().toList() : List.of();
    }

    private static boolean officialUrl(String value) {
        if (value.length() > 256) return false;
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            return "https".equals(uri.getScheme()) && host != null
                    && (host.equals(DOMAIN) || host.endsWith("." + DOMAIN))
                    && uri.getRawUserInfo() == null && uri.getPort() == -1
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
