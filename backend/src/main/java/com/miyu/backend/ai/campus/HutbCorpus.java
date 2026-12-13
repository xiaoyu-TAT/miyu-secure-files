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
    private static final int MAX_DOCUMENTS = 100;
    private static final int MAX_JSON_BYTES = 24 * 1024;
    private final Path directory;
    private final JsonMapper json;

    HutbCorpus(@Value("${miyu.knowledge.hutb-root:${user.home}/Desktop/hutb}") Path directory, JsonMapper json) {
        this.directory = directory;
        this.json = json;
    }

    /** 校方资料导入清单的顶层结构，先核对清单版本和数量，再逐项读取。 */
    record Manifest(
            int schemaVersion, // 清单格式版本，当前只识别版本 1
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
            List<Source> sources // 支持这些事实的校方出处列表
    ) {}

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
            var manifest = parse(readWithin(root, "03-导入/manifest.json"), Manifest.class);
            if (manifest == null || manifest.schemaVersion() != 1 || !bounded(manifest.documents(), MAX_DOCUMENTS)) {
                throw invalid();
            }
            var ids = new HashSet<String>();
            var paths = new HashSet<Path>();
            var result = new ArrayList<ImportItem>();
            for (var entry : manifest.documents()) {
                if (entry == null || entry.id() == null || !entry.id().matches("[a-z][a-z0-9-]{0,63}")
                        || !ids.add(entry.id()) || entry.path() == null) throw invalid();
                Path path = Path.of(entry.path());
                if (path.isAbsolute() || !path.equals(path.normalize()) || !path.startsWith("01-语料")
                        || !entry.path().endsWith(".json") || !paths.add(path)) throw invalid();
                var doc = parse(readWithin(root, entry.path()), Document.class);
                validate(doc);
                // 对解析后的字段重新序列化，避免源文件缩进或空行变化导致重复创建版本。
                byte[] snapshot = json.writeValueAsBytes(doc);
                result.add(new ImportItem(entry.id(), new String(snapshot, java.nio.charset.StandardCharsets.UTF_8),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot))));
            }
            return List.copyOf(result);
        } catch (IOException | JacksonException | NoSuchAlgorithmException | DateTimeParseException
                 | IllegalArgumentException | SecurityException error) {
            throw invalid();
        }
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
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || !path.toRealPath().startsWith(root)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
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
