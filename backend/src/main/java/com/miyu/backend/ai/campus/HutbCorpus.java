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

    record Manifest(int schemaVersion, List<Entry> documents) {}
    record Entry(String id, String path) {}
    public record Source(String title, String url, String published, String applicable, String checkedOn,
                         String scope, String uncertainty) {}
    public record Document(String title, String topic, List<String> questions, List<String> facts, List<Source> sources) {}
    record ImportItem(String key, String snapshot, String digest) {}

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

    Document snapshot(String value) { return json.readValue(value, Document.class); }

    private <T> T parse(byte[] bytes, Class<T> type) {
        return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes);
    }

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

    private static boolean shortText(String value, int limit) {
        return value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= limit
                && value.codePoints().noneMatch(Character::isISOControl);
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "HUTB_CORPUS_INVALID"); }
}
