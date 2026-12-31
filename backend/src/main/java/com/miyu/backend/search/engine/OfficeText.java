package com.miyu.backend.search.engine;

import static com.miyu.backend.search.engine.DocumentParser.require;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * 对三类附件的正文按 Office 结构定位，不把作者、工作表名、文件名和任意 XML 属性当作正文。
 * 仅支持能完整解释的常规文字段落、表格值和幻灯片文本。读取权限仍由服务端按“附件”判断。
 */
final class OfficeText {
    private static final String WORD = "wordprocessingml";
    private static final String EXCEL = "spreadsheetml";
    private static final String SLIDES = "presentationml";
    private static final String DRAWING = "drawingml";
    private static final String WORKBOOK = "xl/workbook.xml";
    private static final String PRESENTATION = "ppt/presentation.xml";
    private static final String STRINGS = "xl/sharedStrings.xml";
    private static final Pattern WORD_EXTRA = Pattern.compile("word/(?:header\\d+|footer\\d+|footnotes|endnotes)\\.xml");
    private static final Set<String> UNSUPPORTED = Set.of("del", "delText", "instrText", "vanish", "altChunk",
            "fldSimple", "pict", "object", "oleObj", "AlternateContent", "txbxContent", "graphicFrame");

    private OfficeText() {}

    static void extract(String module, byte[] bytes, DocumentParser output) throws IOException, XMLStreamException {
        switch (module) {
            case "word" -> word(new OfficePackage(bytes, "word/document.xml"), output);
            case "xl" -> workbook(new OfficePackage(bytes, WORKBOOK), output);
            case "ppt" -> slides(new OfficePackage(bytes, PRESENTATION), output);
            default -> throw new IllegalArgumentException("不支持的附件类型");
        }
    }

    private static void word(OfficePackage book, DocumentParser output) throws XMLStreamException {
        var paragraphs = new Paragraphs(output, "", WORD);
        book.read("word/document.xml", "document", WORD, paragraphs);
        require(paragraphs.count > 0);
        for (String name : book.names().stream().filter(path -> WORD_EXTRA.matcher(path).matches()).sorted().toList()) {
            String part = name.substring(5, name.length() - 4);
            String kind = part.replaceAll("[0-9]", "");
            String root = switch (kind) {
                case "header" -> "hdr";
                case "footer" -> "ftr";
                default -> kind;
            };
            String label = switch (kind) {
                case "header" -> "页眉" + part.substring(6);
                case "footer" -> "页脚" + part.substring(6);
                case "footnotes" -> "脚注";
                default -> "尾注";
            };
            book.read(name, root, WORD, new Paragraphs(output, label + "·", WORD));
        }
    }

    private static void slides(OfficePackage book, DocumentParser output) throws XMLStreamException {
        List<String> pages = sequence(book, false);
        for (int i = 0; i < pages.size(); i++) {
            var text = new Paragraphs(output, "第" + (i + 1) + "张幻灯片·", DRAWING);
            book.read(pages.get(i), "sld", SLIDES, text);
            require(text.count > 0);
        }
    }

    private static void workbook(OfficePackage book, DocumentParser output) throws XMLStreamException {
        var shared = new SharedStrings();
        if (book.names().contains(STRINGS)) book.read(STRINGS, "sst", EXCEL, shared);
        List<String> pages = sequence(book, true);
        for (int i = 0; i < pages.size(); i++) {
            var rows = new Rows(output, shared.values, i + 1);
            book.read(pages.get(i), "worksheet", EXCEL, rows);
        }
    }

    /** 依据目录内 r:id 找到实际部件，拒绝丢页、重复引用、隐藏页和未列在目录中的工作表或幻灯片。 */
    private static List<String> sequence(OfficePackage book, boolean excel) throws XMLStreamException {
        String main = excel ? WORKBOOK : PRESENTATION;
        String family = excel ? EXCEL : SLIDES;
        String page = excel ? "sheet" : "sldId";
        String folder = excel ? "xl/worksheets/" : "ppt/slides/";
        List<String> result = new ArrayList<>();
        book.read(main, excel ? "workbook" : "presentation", family, reader -> {
            if (!reader.isStartElement() || !page.equals(reader.getLocalName())) return;
            String state = reader.getAttributeValue(null, "state");
            require(OfficePackage.matches(reader, family) && (state == null || "visible".equals(state)));
            String path = book.linked(main, reader);
            require(path.startsWith(folder) && path.endsWith(".xml") && result.size() < DocumentParser.MAX_PAGES);
            result.add(path);
        });
        var referenced = new HashSet<>(result);
        require(!result.isEmpty() && referenced.size() == result.size());
        for (String path : book.names()) {
            if (path.startsWith(folder) && path.endsWith(".xml")) require(referenced.contains(path));
        }
        return result;
    }

    /** 同一段常被字体和样式拆成多个 run。合并 run 的文本才可识别跨样式词语或号码。 */
    private static final class Paragraphs implements Consumer<XMLStreamReader> {
        final DocumentParser output;
        final String prefix;
        final String family;
        final StringBuilder value = new StringBuilder();
        int count;
        boolean paragraph;
        boolean capture;

        Paragraphs(DocumentParser output, String prefix, String family) {
            this.output = output;
            this.prefix = prefix;
            this.family = family;
        }

        @Override public void accept(XMLStreamReader reader) {
            if (reader.isCharacters()) {
                if (capture) append(value, reader.getText());
                else require(reader.isWhiteSpace());
                return;
            }
            String name = reader.getLocalName();
            if (reader.isStartElement()) {
                require(!UNSUPPORTED.contains(name));
                if ("sld".equals(name)) {
                    String show = reader.getAttributeValue(null, "show");
                    require(show == null || "1".equals(show) || "true".equals(show));
                }
            }
            if (!OfficePackage.matches(reader, family)) return;
            boolean start = reader.isStartElement();
            switch (name) {
                case "p" -> {
                    require(start != paragraph);
                    paragraph = start;
                    if (!start && !value.toString().isBlank()) output.add(prefix + "第" + (++count) + "段", value.toString());
                    value.setLength(0);
                }
                case "t" -> {
                    require(paragraph && capture != start);
                    capture = start;
                }
                case "br", "tab", "cr" -> {
                    if (start && paragraph) append(value, " ");
                }
                default -> { }
            }
        }
    }

    /** 字符串表保留空项占位及富文本顺序，不能跳过空项造成后续单元格指向另一条字符串。 */
    private static final class SharedStrings implements Consumer<XMLStreamReader> {
        final List<String> values = new ArrayList<>();
        final StringBuilder value = new StringBuilder();
        boolean capture;

        @Override public void accept(XMLStreamReader reader) {
            if (reader.isCharacters()) {
                if (capture) append(value, reader.getText());
                else require(reader.isWhiteSpace());
            } else if (OfficePackage.matches(reader, EXCEL)) {
                String name = reader.getLocalName();
                if ("t".equals(name)) capture = reader.isStartElement();
                if (reader.isEndElement() && "si".equals(name)) {
                    require(values.size() < 20_000);
                    values.add(value.toString());
                    value.setLength(0);
                }
            }
        }
    }

    /** 只接受静态值。不执行公式，也不采用可能过期的计算缓存。保留真实行号，跳过空行。 */
    private static final class Rows implements Consumer<XMLStreamReader> {
        final DocumentParser output;
        final List<String> shared;
        final String prefix;
        final StringBuilder row = new StringBuilder();
        final StringBuilder cell = new StringBuilder();
        int number;
        boolean capture;
        boolean insideRow;
        String kind;

        Rows(DocumentParser output, List<String> shared, int sheet) {
            this.output = output;
            this.shared = shared;
            prefix = "第" + sheet + "张工作表·第";
        }

        @Override public void accept(XMLStreamReader reader) {
            if (reader.isCharacters()) {
                if (capture) append(cell, reader.getText());
                return;
            }
            if (!OfficePackage.matches(reader, EXCEL)) return;
            String name = reader.getLocalName();
            boolean start = reader.isStartElement();
            if (start) {
                String hidden = reader.getAttributeValue(null, "hidden");
                require(hidden == null || "0".equals(hidden) || "false".equals(hidden));
            }
            switch (name) {
                case "f", "drawing", "oleObjects", "legacyDrawing" -> require(false);
                case "row" -> {
                    require(start != insideRow);
                    insideRow = start;
                    if (start) {
                        String index = reader.getAttributeValue(null, "r");
                        int next = index == null ? number + 1 : Integer.parseInt(index);
                        require(next > number && next <= 1_048_576);
                        number = next;
                        row.setLength(0);
                    } else if (!row.toString().isBlank()) {
                        output.add(prefix + number + "行", row.toString());
                    }
                }
                case "c" -> {
                    require(insideRow);
                    if (start) {
                        kind = reader.getAttributeValue(null, "t");
                        cell.setLength(0);
                    } else {
                        String data = cell.toString();
                        String value = switch (kind == null ? "n" : kind) {
                            case "s" -> shared.get(Integer.parseInt(data.strip()));
                            case "inlineStr", "str", "d", "n", "b" -> data;
                            default -> throw new IllegalArgumentException("不支持的单元格类型");
                        };
                        if (!value.isBlank()) {
                            if (!row.isEmpty()) append(row, " ");
                            append(row, value);
                        }
                    }
                }
                case "v", "t" -> {
                    require(insideRow && capture != start);
                    capture = start;
                }
                default -> { }
            }
        }
    }

    private static void append(StringBuilder target, String value) {
        require(value.length() <= DocumentParser.MAX_CHARS - target.length());
        target.append(value);
    }
}
