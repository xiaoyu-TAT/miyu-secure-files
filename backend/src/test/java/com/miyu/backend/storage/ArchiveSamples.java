package com.miyu.backend.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 供上传策略和密文落盘测试共用的合成压缩包。Office 只构造识别所需的清单、关系与主部件，
 * 用于验证项目的格式检查和原始字节往返，不评估办公软件渲染能力。
 */
public final class ArchiveSamples {

    private ArchiveSamples() {}

    private static final String OPC = "http://schemas.openxmlformats.org/package/2006/";
    private static final String OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument";

    /** 根据主部件路径和文档类型拼出最小 Office 包，供格式检查辨认。 */
    static byte[] office(String part, String main, String vocabulary, String root) throws IOException {
        return office(part,main,vocabulary,root,"");
    }

    /** 权限回归需要一个可被真实解析的 Word 段落。使用固定合成文本，不接受文件路径或宿主输入。 */
    public static byte[] meetingAgenda() throws IOException {
        return office("word/document.xml","wordprocessingml.document","wordprocessingml","document",
                "<body><p><r><t>部门例会需要准备汇报材料。</t></r></p></body>");
    }

    private static byte[] office(String part, String main, String vocabulary, String root, String body) throws IOException {
        String types = """
                <Types xmlns="%scontent-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Override PartName="/%s" ContentType="application/vnd.openxmlformats-officedocument.%s.main+xml"/>
                </Types>
                """.formatted(OPC, part, main);
        String relationships = """
                <Relationships xmlns="%srelationships">
                  <Relationship Id="rId1" Type="%s" Target="%s"/>
                </Relationships>
                """.formatted(OPC, OFFICE, part);
        String document = "<%s xmlns=\"http://schemas.openxmlformats.org/%s/2006/main\">%s</%s>".formatted(root, vocabulary,body,root);
        return archive(Map.of("[Content_Types].xml", types, "_rels/.rels", relationships, part, document));
    }

    /** 将条目名与 UTF-8 文本写入内存 ZIP，供上传和存储测试复用。 */
    static byte[] archive(Map<String, String> parts) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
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
