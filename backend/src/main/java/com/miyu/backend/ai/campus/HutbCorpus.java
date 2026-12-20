package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;

import com.miyu.backend.exception.FileWorkflowException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 导入只读服务器配置的语料根与清单，来源 URL 仅作为文字引用，从不由服务端访问。 */
@Component
@Profile("mysql")
public class HutbCorpus {
    private static final int MAX_BATCH = 100;
    private static final int MAX_SYNC = 1000;
    private static final String INDEX = "03-导入/batches.json";
    private static final int MAX_JSON_BYTES = 24 * 1024;
    private final Path directory;
    private final JsonMapper json;

    HutbCorpus(@Value("${miyu.knowledge.hutb-root:${user.home}/Desktop/hutb}") Path directory, JsonMapper json) {
        this.directory = directory;
        this.json = json;
    }

    /** 只登记三位批次号。根清单始终参加同步，未列出的临时目录不读，也不递归读取索引。 */
    record Batches(int schemaVersion, List<String> batches) {}

    /** 校方资料导入清单的顶层结构，先核对清单版本和数量，再逐项读取。 */
    record Manifest(
            int schemaVersion, // 清单格式版本，版本 2 要求逐条事实映射
            List<Entry> documents // 待同步资料列表，每项对应一份本地 JSON 文件
    ) {}

    /** 清单中的文件定位信息。 */
    record Entry(
            String id, // 在各次导入之间保持不变的资料标识，用于查找已有版本
            String path // 相对于语料根目录的路径，只接受指定子目录内的 JSON
    ) {}

    /** 一条可核对的校方出处，供用户判断事实适用范围与时效。 */
    public record Source(
            // 出处与时间
            String title, // 原始网页或公告标题
            String url, // 校方域名下的 HTTPS 引用地址
            String published, // 来源标注的发布日期或时间说明
            String applicable, // 政策或说明适用的时间范围
            String checkedOn, // 最近核对来源的日期，按年、月、日解析

            // 支持范围和限制
            String scope, // 来源可支持的事项或适用对象
            String uncertainty // 尚待核实的限制或可能发生变化的内容
    ) {}

    /** 一个版本的完整资料。检索时用问法匹配，答复时引用事实，详情页提供原始出处。 */
    public record Document(
            String title, // 资料展示标题
            String topic, // 校园业务主题，公开师资另有专门的核对规则
            List<String> questions, // 用于检索和目录展示的示例问句
            List<String> facts, // 可直接摘取的事实原句，次序决定本机模型的候选编号
            List<Source> sources, // 支持这些事实的校方出处列表
            @JsonInclude(JsonInclude.Include.NON_NULL) List<List<Integer>> factSources // 各事实对应的零基出处序号
    ) {
        /** 旧条目不补写空字段，避免不相关的格式升级改变已有摘要与发布状态。 */
        public Document(String title, String topic, List<String> questions, List<String> facts, List<Source> sources) {
            this(title, topic, questions, facts, sources, null);
        }

        /** 旧条目只有一个来源时可以确定出处，多来源缺少对应关系时只引用文档版本。 */
        List<Integer> sourcesFor(int fact) {
            if (factSources != null) return factSources.get(fact);
            return sources.size() == 1 ? List.of(0) : List.of();
        }
    }

    /** 校验完成后交给 HutbKnowledgeStore 同步的一条资料。 */
    record ImportItem(
            String key, // 对应清单的稳定资料标识
            String snapshot, // 统一序列化后的文档内容，入库后按版本保存
            String digest // 快照字节的 SHA-256 摘要，供重复导入时识别内容变化
    ) {}

    /** 先校验整批再入库。重复来源、错路径或坏条目会使导入整批失败，现有版本保留。 */
    List<ImportItem> read() {
        try {
            Path root = directory.toRealPath();
            var roots = new ArrayList<Path>();
            roots.add(root);
            if (!Files.notExists(root.resolve(INDEX), LinkOption.NOFOLLOW_LINKS)) {
                var index = parse(readWithin(root, INDEX), Batches.class);
                if (index == null || index.schemaVersion() != 1 || !bounded(index.batches(), 49)) throw invalid();
                var seen = new HashSet<String>();
                for (String number : index.batches()) {
                    if (number == null || !number.matches("[0-9]{3}") || !seen.add(number)) throw invalid();
                    Path batch = checkedPath(root, "03-导入/增量批次/" + number);
                    if (!Files.isDirectory(batch, LinkOption.NOFOLLOW_LINKS)) throw invalid();
                    roots.add(batch);
                }
            }
            var ids = new HashSet<String>();
            var paths = new HashSet<Path>();
            var result = new ArrayList<ImportItem>();
            var digest = MessageDigest.getInstance("SHA-256");
            for (Path batch : roots) readBatch(batch, ids, paths, result, digest);
            return List.copyOf(result);
        } catch (IOException | JacksonException | NoSuchAlgorithmException | DateTimeParseException
                 | IllegalArgumentException | SecurityException error) {
            throw invalid();
        }
    }

    /** 预检所有批次之后才交给事务层，尾批异常不会让前面批次部分生效。 */
    private void readBatch(Path root, Set<String> ids, Set<Path> paths, List<ImportItem> result,
                           MessageDigest digest) throws IOException {
        var manifest = parse(readWithin(root, "03-导入/manifest.json"), Manifest.class);
        if (manifest == null || (manifest.schemaVersion() != 1 && manifest.schemaVersion() != 2)
                || !bounded(manifest.documents(), MAX_BATCH)
                || result.size() + manifest.documents().size() > MAX_SYNC) throw invalid();
        for (var entry : manifest.documents()) {
            if (entry == null || entry.id() == null || !entry.id().matches("[a-z][a-z0-9-]{0,63}")
                    || !ids.add(entry.id()) || entry.path() == null) throw invalid();
            String relative = entry.path();
            if (!relative.startsWith("01-语料/") || !relative.endsWith(".json")
                    || !paths.add(checkedPath(root, relative).toRealPath())) throw invalid();
            var doc = parse(readWithin(root, relative), Document.class);
            validate(doc);
            if ((manifest.schemaVersion() == 2) != (doc.factSources() != null)) throw invalid();
            byte[] snapshot = json.writeValueAsBytes(doc);
            // 文件缩进不参与摘要，沿用旧版字段顺序，版本变更只由实际内容触发。
            result.add(new ImportItem(entry.id(), new String(snapshot, java.nio.charset.StandardCharsets.UTF_8),
                    HexFormat.of().formatHex(digest.digest(snapshot))));
        }
    }

    /** 逐级拒绝符号链接和非规范路径。增量的文档不能跳到同一知识库的其他批次。 */
    private static Path checkedPath(Path root, String relative) throws IOException {
        if (relative.isBlank() || relative.contains("\\") || relative.contains("//")) throw invalid();
        Path path = root;
        for (String part : relative.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) throw invalid();
            path = path.resolve(part);
            if (Files.isSymbolicLink(path)) throw invalid();
        }
        if (!path.startsWith(root) || !path.toRealPath().startsWith(root)) throw invalid();
        return path;
    }

    /** 读取数据库中已保存的版本。展示引用时只解析登记快照，磁盘语料改动需重新导入。 */
    Document snapshot(String value) { return json.readValue(value, Document.class); }

    /** 导入采用严格 JSON 格式，未知字段和对象后的多余内容均使整批校验失败。 */
    private <T> T parse(byte[] bytes, Class<T> type) {
        return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes);
    }

    /** 同时核对规范路径和真实路径，避免跳出指定目录。超长文件直接拒绝，禁止截断后继续解析。 */
    private static byte[] readWithin(Path root, String relative) throws IOException {
        Path path = checkedPath(root, relative);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_JSON_BYTES + 1);
            if (bytes.length > MAX_JSON_BYTES) throw invalid();
            return bytes;
        }
    }

    /** 约束问句、事实和出处的数量与长度，再核对日期、校方域名及师资标题。异常在导入入口转换为 400。 */
    private static void validate(Document doc) {
        if (doc == null || !shortText(doc.title(), 100) || !shortText(doc.topic(), 40)
                || !bounded(doc.questions(), 4) || doc.questions().stream().anyMatch(line -> !shortText(line, 120))
                || !bounded(doc.facts(), 5) || doc.facts().stream().anyMatch(line -> !shortText(line, 96))
                || !bounded(doc.sources(), 4)) throw invalid();
        if (doc.factSources() != null) {
            if (doc.factSources().size() != doc.facts().size()) throw invalid();
            for (var indices : doc.factSources()) {
                if (!bounded(indices, doc.sources().size()) || new HashSet<>(indices).size() != indices.size()
                        || indices.stream().anyMatch(i -> i == null || i < 0 || i >= doc.sources().size())) throw invalid();
            }
        }
        for (var source : doc.sources()) {
            if (source == null || !shortText(source.title(), 180) || !shortText(source.url(), 900)
                    || !shortText(source.published(), 80) || !shortText(source.applicable(), 80)
                    || !shortText(source.checkedOn(), 10) || !shortText(source.scope(), 160)
                    || !shortText(source.uncertainty(), 220)) throw invalid();
            LocalDate.parse(source.checkedOn());
            URI uri = URI.create(source.url());
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null || uri.getPort() != -1
                    || host == null || !(host.equals("hutb.edu.cn") || host.endsWith(".hutb.edu.cn"))) throw invalid();
        }
        if (HutbFacultyProfile.isProfile(doc) && HutbFacultyProfile.name(doc).isEmpty()) throw invalid();
    }

    private static boolean bounded(List<?> value, int limit) {
        return value != null && !value.isEmpty() && value.size() <= limit;
    }

    /** 按 Unicode 码点限制短字段的长度，拒绝空白和控制字符，防止名单或标题出现不可见内容。 */
    private static boolean shortText(String value, int limit) {
        return value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= limit
                && value.codePoints().noneMatch(Character::isISOControl);
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "HUTB_CORPUS_INVALID"); }
}
