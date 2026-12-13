package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 从本机同步的校方公开师资名单核验姓名。查询只读索引，不访问学校网站。 */
@Component
final class HutbFacultyDirectory {
    private static final int MAX_INDEX_BYTES = 256 * 1024;
    private static final Pattern COLLEGE = Pattern.compile("\\p{IsHan}{2,18}学院");
    private final Path index;

    HutbFacultyDirectory(@Value("${miyu.knowledge.hutb-faculty-index:backend/.local/hutb-faculty/official.tsv}") Path index) {
        this.index = index;
    }

    record Entry(String name, String college, String profileUrl) {}

    /** 只接受单人院系问法和唯一的官方师资条目。名单缺失、超限或同名时不生成联网查询。 */
    Optional<Entry> find(String question) {
        return HutbFacultyProfile.requestedName(question).flatMap(this::findName);
    }

    private Optional<Entry> findName(String name) {
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        try (var input = Files.newInputStream(index, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_INDEX_BYTES + 1);
            if (bytes.length > MAX_INDEX_BYTES) return Optional.empty();
            // 同步程序原子替换文件。每次读到的是一份完整名单，重复行去重，同名不同档案视为不确定。
            var matches = new String(bytes, StandardCharsets.UTF_8).lines()
                    .map(line -> line.split("\\t", -1))
                    .filter(row -> row.length == 3 && name.equals(row[0]) && COLLEGE.matcher(row[1]).matches()
                            && HutbFacultyProfile.isOfficialProfile(row[2]))
                    .map(row -> new Entry(row[0], row[1], row[2]))
                    .distinct().limit(2).toList();
            return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
        } catch (IOException | SecurityException unavailable) {
            return Optional.empty();
        }
    }
}
