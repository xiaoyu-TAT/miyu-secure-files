package com.miyu.backend.search.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;

/**
 * 异步任务校验原件并核实媒体类型后，从内存字节提取可检索正文。这里既不读取文件路径也不请求外部资源。
 * 此处的限制独立于上传上限，超过处理预算仍能保留文件名检索。结果为空代表不能确认整份内容，
 * 绝不能把已读到的前几段当作分级或外发审批依据。
 */
public final class DocumentParser {
    static final int MAX_CHARS = 96 * 1024;
    static final int MAX_PAGES = 120;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PARTS = 384;
    private static final int CHUNK = 350;
    private static final int OVERLAP = 24;
    private static final Pattern LINES = Pattern.compile("\\R");
    private static final Pattern INVISIBLE = Pattern.compile("\\p{Cf}");
    private static final String OFFICE = "application/vnd.openxmlformats-officedocument.";
    private final List<Part> parts = new ArrayList<>();
    private int characters;

    private DocumentParser() {}

    /** 接受已按上传策略确认的 MIME，大小写不敏感。TXT 仅按严格 UTF-8 解释，不猜测编码。 */
    public static List<Part> extract(String mediaType, byte[] bytes) {
        if (mediaType == null || bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) return List.of();
        var output = new DocumentParser();
        String type = mediaType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        try {
            switch (type) {
                case "text/plain" -> {
                    if (bytes.length > MAX_CHARS * 3) return List.of();
                    output.lines("", StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
                }
                case "application/pdf" -> PdfText.extract(bytes, output);
                case OFFICE + "wordprocessingml.document" -> OfficeText.extract("word", bytes, output);
                case OFFICE + "spreadsheetml.sheet" -> OfficeText.extract("xl", bytes, output);
                case OFFICE + "presentationml.presentation" -> OfficeText.extract("ppt", bytes, output);
                default -> { return List.of(); }
            }
            return List.copyOf(output.parts);
        } catch (IOException | XMLStreamException | RuntimeException invalid) {
            // 包括格式损坏、无文字或读取不完整。底层异常有时携带原文、XML 或文件路径，禁止拼进日志。
            return List.of();
        }
    }

    /** TXT 和 PDF 按非空行给出段落位置。页内没有有效文字时不能只收录有字的页面。 */
    void lines(String prefix, String text) {
        // \R 也能匹配部分控制字符，先拦截非法值，不能在分行时默默吞掉。
        require(text.length() <= MAX_CHARS && text.codePoints().noneMatch(c ->
                Character.isISOControl(c) && c != '\t' && c != '\r' && c != '\n'));
        int paragraph = 0;
        for (String line : LINES.split(text)) {
            if (line.isBlank()) continue;
            add(prefix + "第" + (++paragraph) + "段", line);
        }
        require(paragraph > 0);
    }

    /**
     * 先登记全部字符预算，按句末或词间空白切分长段。按 Unicode 码点移动，不把扩展汉字拆成两个孤立代理项。
     * 普通长段重叠 24 字。含号码等风险特征时不重叠，保证跨切点的值在整份遮盖时能无损接回。
     */
    void add(String location, String input) {
        require(input.length() <= MAX_CHARS - characters);
        characters += input.length();
        require(input.codePoints().noneMatch(c -> c == 0xfffd || Character.getType(c) == Character.SURROGATE
                || (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r')));
        String text = INVISIBLE.matcher(input).replaceAll("").strip();
        require(!text.isEmpty());
        boolean split = text.codePointCount(0, text.length()) > CHUNK;
        int overlap = split && !Redaction.sensitive(text) ? OVERLAP : 0;
        int start = 0, section = 0;
        while (start < text.length()) {
            require(parts.size() < MAX_PARTS);
            int end = start;
            for (int count = 0; count < CHUNK && end < text.length(); count++) {
                end += Character.charCount(text.codePointAt(end));
            }
            if (end < text.length()) {
                int floor = text.offsetByCodePoints(end, -100);
                for (int at = end; at > floor; at = text.offsetByCodePoints(at, -1)) {
                    int previous = text.codePointBefore(at);
                    if ("。？！；，.!?;".indexOf(previous) >= 0 || Character.isWhitespace(previous)) {
                        end = at;
                        break;
                    }
                }
            }
            String fragment = text.substring(start, end).strip();
            if (!fragment.isEmpty()) {
                String label = split ? location + "·第" + (++section) + "片" : location;
                parts.add(new Part(parts.size() + 1, label, fragment));
            }
            if (end == text.length()) break;
            start = text.offsetByCodePoints(end, -overlap);
        }
    }

    static void require(boolean complete) {
        if (!complete) throw new IllegalArgumentException("无法完整提取正文");
    }
}
