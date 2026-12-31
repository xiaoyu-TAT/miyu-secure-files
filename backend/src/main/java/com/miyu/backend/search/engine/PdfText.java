package com.miyu.backend.search.engine;

import static com.miyu.backend.search.engine.DocumentParser.require;

import java.io.IOException;
import java.io.StringWriter;
import java.util.zip.InflaterInputStream;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * 只提取普通文本层，不执行动作、不跟随链接、不做 OCR，也不把前几页的结果当作完整文档。
 * 带交互表单、附件、批注或图像等其他内容的 PDF 不在本次提取范围。
 */
final class PdfText extends PDFTextStripper {
    private static final int STREAM_BUDGET = 8 * 1024 * 1024;
    private final StringWriter buffer = new StringWriter();
    private final DocumentParser output;
    private int pages;
    private int positions;

    private PdfText(DocumentParser output) throws IOException {
        this.output = output;
        setSortByPosition(true);
        setShouldSeparateByBeads(false);
        setPageStart("");
        setPageEnd("");
    }

    static void extract(byte[] bytes, DocumentParser output) throws IOException {
        try (var source = new RandomAccessReadBuffer(bytes); var doc = new PDFParser(source).parse(false)) {
            int total = doc.getNumberOfPages();
            require(!doc.isEncrypted() && total > 0 && total <= DocumentParser.MAX_PAGES);
            var catalog = doc.getDocumentCatalog().getCOSObject();
            require(!catalog.containsKey(COSName.ACRO_FORM) && !catalog.containsKey(COSName.NAMES)
                    && !catalog.containsKey(COSName.AA) && !catalog.containsKey(COSName.OPEN_ACTION));
            int remaining = STREAM_BUDGET;
            int seen = 0;
            for (var page : doc.getPages()) {
                require(++seen <= total && page.hasContents() && page.getAnnotations().isEmpty()
                        && !page.getCOSObject().containsKey(COSName.AA));
                var resources = page.getResources();
                require(resources != null && !resources.getXObjectNames().iterator().hasNext());
                remaining = inspectStreams(page, remaining);
            }
            require(seen == total);
            var text = new PdfText(output);
            text.writeText(doc, text.buffer);
            require(text.pages == total);
        }
    }

    /** 先限量解压页面指令流。仅允许未压缩或单层 Flate，不由解析器猜测损坏、外部或多重压缩的来源。 */
    private static int inspectStreams(PDPage page, int remaining) throws IOException {
        var streams = page.getContentStreams();
        byte[] scratch = new byte[8192];
        int count = 0;
        while (streams.hasNext()) {
            var stream = streams.next();
            var dictionary = stream.getCOSObject();
            require(++count <= 128 && !dictionary.containsKey(COSName.F) && !dictionary.containsKey(COSName.DECODE_PARMS));
            var filters = stream.getFilters();
            boolean plain = filters == null || filters.isEmpty();
            require(plain || (filters.size() == 1 && COSName.FLATE_DECODE.equals(filters.getFirst())));
            try (var raw = dictionary.createRawInputStream();
                 var decoded = plain ? raw : new InflaterInputStream(raw)) {
                for (int n; (n = decoded.read(scratch)) != -1;) {
                    remaining -= n;
                    require(remaining >= 0);
                }
            }
        }
        require(count > 0);
        return remaining;
    }

    /** PDFBox 会先暂存一页字符再排序，故在进入页面集合前也需要限制总量。 */
    @Override protected void processTextPosition(TextPosition position) {
        String value = position.getUnicode();
        require(value != null && !value.isEmpty() && value.length() <= 64);
        positions += value.length();
        require(positions <= DocumentParser.MAX_CHARS);
        super.processTextPosition(position);
    }

    @Override protected void endPage(PDPage page) throws IOException {
        super.endPage(page);
        output.lines("第" + (++pages) + "页·", buffer.toString());
        buffer.getBuffer().setLength(0);
    }
}
