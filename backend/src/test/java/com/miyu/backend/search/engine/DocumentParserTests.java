package com.miyu.backend.search.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * 只生成内存样本。合成附件包含部件清单、包关系和实际段落，测试的是正文提取与出处，
 * 不代表第三方办公软件或所有导出的 PDF 都能被完整解释。
 */
class DocumentParserTests {
    private static final String MIME = "application/vnd.openxmlformats-officedocument.";
    private static final String DOCX = MIME + "wordprocessingml.document";
    private static final String PPTX = MIME + "presentationml.presentation";
    private static final String XLSX = MIME + "spreadsheetml.sheet";
    private static final String NS = "http://schemas.openxmlformats.org/";
    private static final String REL = NS + "officeDocument/2006/relationships";
    private static final String WORD = NS + "wordprocessingml/2006/main";
    private static final String EXCEL = NS + "spreadsheetml/2006/main";
    private static final String SLIDES = NS + "presentationml/2006/main";
    private static final String DRAWING = NS + "drawingml/2006/main";

    @Test void utf8HasTraceableOrderedParagraphsAndSentenceOverlap() {
        assertEquals(List.of(new Part(1, "第1段", "付款安排"), new Part(2, "第2段", "延期交货")),
                txt("\ufeff付款安排\r\n \r\n延期交货"));
        String content = "附".repeat(288) + "延期须赔偿。" + "𠀋".repeat(440);
        List<Part> result = txt(content);
        assertEquals(3, result.size());
        assertTrue(result.getFirst().text().endsWith("延期须赔偿。"));
        assertTrue(result.get(1).text().contains("延期须赔偿。"));
        StringBuilder reconstructed = new StringBuilder(result.getFirst().text());
        for (int i = 0; i < result.size(); i++) {
            Part part = result.get(i);
            assertEquals(i + 1, part.number());
            assertEquals("第1段·第" + (i + 1) + "片", part.location());
            assertTrue(part.text().codePointCount(0, part.text().length()) <= 350);
            assertFalse(part.text().codePoints().anyMatch(ch -> Character.getType(ch) == Character.SURROGATE));
            if (i > 0) reconstructed.append(part.text().substring(part.text().offsetByCodePoints(0, 24)));
        }
        assertEquals(content, reconstructed.toString());
    }

    @Test void neverKeepsSafeLookingPrefixWhenParseIsIncomplete() {
        assertTrue(txt("第一段正常\n第二段破损\u0000").isEmpty());
        assertTrue(txt("第一段正常\f下一段").isEmpty());
        assertTrue(txt("第一段正常\n不可解码\ufffd").isEmpty());
        assertTrue(txt("第一段正常\n" + "甲".repeat(DocumentParser.MAX_CHARS)).isEmpty());
        assertTrue(txt("段落\n".repeat(385)).isEmpty());
        assertTrue(DocumentParser.extract("text/plain", new byte[]{0x41, (byte)0xc3}).isEmpty());
        assertTrue(DocumentParser.extract("image/png", new byte[]{0x41}).isEmpty());
        assertTrue(DocumentParser.extract("application/zip", new byte[]{0x41}).isEmpty());
        assertTrue(DocumentParser.extract("application/pdf", new byte[]{0x41}).isEmpty());
    }

    @Test void onlyCompletePdfTextLayersSupplyPageAndParagraph() throws IOException {
        var two = DocumentParser.extract("application/pdf", pdf("Section A", "Section B"));
        assertEquals(List.of(new Part(1, "第1页·第1段", "Section A"), new Part(2, "第2页·第1段", "Section B")), two);
        assertTrue(DocumentParser.extract("application/pdf", pdf("Section A", "")).isEmpty());
        assertTrue(DocumentParser.extract("application/pdf", pdf("")).isEmpty());
        assertTrue(DocumentParser.extract("application/pdf", pdf(new String[121])).isEmpty());
    }

    @Test void docxCombinesRunsAndRejectsExternalOrAmbiguousParts() throws IOException {
        String path = "word/document.xml";
        String body = """
                <w:document xmlns:w="%s"><w:body>
                  <w:p><w:r><w:t>延期</w:t></w:r><w:r><w:t>赔偿</w:t></w:r></w:p>
                  <w:p><w:r><w:t>支付条款</w:t></w:r></w:p></w:body></w:document>
                """.formatted(WORD);
        var files = parts(path, DOCX, body);
        assertEquals(List.of(new Part(1, "第1段", "延期赔偿"), new Part(2, "第2段", "支付条款")),
                DocumentParser.extract(DOCX.toUpperCase(java.util.Locale.ROOT), zip(files)));
        files.put("word/_rels/document.xml.rels",
                rels("<Relationship Id='rId2' Type='hyperlink' TargetMode='External' Target='https://example.invalid/'/>"));
        assertTrue(DocumentParser.extract(DOCX, zip(files)).isEmpty());
        files.remove("word/_rels/document.xml.rels");
        files.put(path, "<!DOCTYPE document [<!ENTITY label '占位'>]>" + body.replace("支付条款", "&label;"));
        assertTrue(DocumentParser.extract(DOCX, zip(files)).isEmpty());
        files.put(path, body.replace("支付条款", "文本".repeat(600_000)));
        assertTrue(DocumentParser.extract(DOCX, zip(files)).isEmpty());
        files.put(path, body.replace("</w:body>", "<w:altChunk/></w:body>"));
        assertTrue(DocumentParser.extract(DOCX, zip(files)).isEmpty());
    }

    @Test void xlsxCombinesSharedAndInlineTextWithoutExposingSheetNameOrEvaluatingFormulas() throws IOException {
        var files = parts("xl/workbook.xml", XLSX, """
                <workbook xmlns="%s" xmlns:r="%s"><sheets>
                  <sheet name="不能暴露的表名" r:id="r2"/></sheets></workbook>
                """.formatted(EXCEL, REL));
        files.put("xl/_rels/workbook.xml.rels", rels(link("r2", "worksheet", "/xl/worksheets/sheet5.xml")));
        files.put("xl/sharedStrings.xml", """
                <sst xmlns="%s"><si><t></t></si><si><r><t>延期</t></r><r><t>条款</t></r></si></sst>
                """.formatted(EXCEL));
        String sheet = """
                <worksheet xmlns="%s"><sheetData>
                <row r="5"><c t="s"><v>1</v></c><c t="inlineStr"><is><t>违约金</t></is></c><c><v>15</v></c></row>
                <row r="9"><c t="str"><v>货物签收</v></c></row></sheetData></worksheet>
                """.formatted(EXCEL);
        String path = "xl/worksheets/sheet5.xml";
        files.put(path, sheet);
        assertEquals(List.of(new Part(1, "第1张工作表·第5行", "延期条款 违约金 15"),
                new Part(2, "第1张工作表·第9行", "货物签收")), DocumentParser.extract(XLSX, zip(files)));
        files.put(path, sheet.replace("<v>15", "<f>3*5</f><v>15"));
        assertTrue(DocumentParser.extract(XLSX, zip(files)).isEmpty());
        files.put(path, sheet.replace("<v>1</v>", "<v>8</v>"));
        assertTrue(DocumentParser.extract(XLSX, zip(files)).isEmpty());
        files.put(path, sheet.replace("r=\"9\"", "r=\"9\" hidden=\"1\""));
        assertTrue(DocumentParser.extract(XLSX, zip(files)).isEmpty());
    }

    @Test void pptxUsesDeclaredOrderInsteadOfPhysicalSlideNamesAndRefusesMissingPages() throws IOException {
        var files = parts("ppt/presentation.xml", PPTX, """
                <p:presentation xmlns:p="%s" xmlns:r="%s"><p:sldIdLst>
                <p:sldId id="301" r:id="r2"/><p:sldId id="302" r:id="r1"/></p:sldIdLst></p:presentation>
                """.formatted(SLIDES, REL));
        files.put("ppt/_rels/presentation.xml.rels",
                rels(link("r1", "slide", "slides/slide1.xml") + link("r2", "slide", "slides/slide2.xml")));
        String slide = """
                <p:sld xmlns:p="%s" xmlns:a="%s"><p:cSld><p:spTree><p:sp><p:txBody>
                <a:p><a:r><a:t>条款</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>
                """.formatted(SLIDES, DRAWING);
        files.put("ppt/slides/slide1.xml", slide.replace("条款", "验收"));
        files.put("ppt/slides/slide2.xml", slide.replace("条款", "采购"));
        assertEquals(List.of(new Part(1, "第1张幻灯片·第1段", "采购"), new Part(2, "第2张幻灯片·第1段", "验收")),
                DocumentParser.extract(PPTX, zip(files)));
        files.remove("ppt/slides/slide1.xml");
        assertTrue(DocumentParser.extract(PPTX, zip(files)).isEmpty());
    }

    private static List<Part> txt(String body) {
        return DocumentParser.extract("text/plain; charset=UTF-8", body.getBytes(StandardCharsets.UTF_8));
    }

    /** 空页画一个无文字的形状。可验证整份失败，而不是通过 OCR 得到虚构的正文。 */
    private static byte[] pdf(String... pages) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            for (String text : pages) {
                var page = new PDPage();
                doc.addPage(page);
                try (var pen = new PDPageContentStream(doc, page)) {
                    if (text == null || text.isEmpty()) {
                        pen.addRect(30, 60, 120, 60);
                        pen.fill();
                    } else {
                        pen.beginText();
                        pen.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        pen.newLineAtOffset(80, 680);
                        pen.showText(text);
                        pen.endText();
                    }
                }
            }
            doc.save(bytes);
        }
        return bytes.toByteArray();
    }

    private static Map<String, String> parts(String path, String mediaType, String main) {
        var entries = new HashMap<String, String>();
        entries.put("[Content_Types].xml", """
                <Types xmlns="%spackage/2006/content-types">
                  <Override PartName="/%s" ContentType="%s.main+xml"/>
                </Types>""".formatted(NS, path, mediaType));
        entries.put("_rels/.rels", rels(link("r1", "officeDocument", path)));
        entries.put(path, main);
        return entries;
    }

    private static String rels(String contents) {
        return "<Relationships xmlns=\"" + NS + "package/2006/relationships\">" + contents + "</Relationships>";
    }

    private static String link(String id, String kind, String path) {
        return "<Relationship Id=\"" + id + "\" Type=\"" + REL + "/" + kind + "\" Target=\"" + path + "\"/>";
    }

    private static byte[] zip(Map<String, String> parts) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            for (var part : parts.entrySet()) {
                out.putNextEntry(new ZipEntry(part.getKey()));
                out.write(part.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
