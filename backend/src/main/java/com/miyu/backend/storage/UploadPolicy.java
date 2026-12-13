package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 统一定义上传传输上限、账号配额和内容允许列表。媒体类型以服务端解析结果为准。 */
@Component
@Profile("mysql")
public class UploadPolicy {

    public static final List<String> PREVIEWABLE_EXTENSIONS = List.of("pdf", "txt", "png", "jpg", "jpeg");
    public static final List<String> ATTACHMENT_EXTENSIONS = List.of("docx", "xlsx", "pptx", "zip");
    public static final List<String> EXTENSIONS = java.util.stream.Stream.concat(
            PREVIEWABLE_EXTENSIONS.stream(), ATTACHMENT_EXTENSIONS.stream()).toList();
    private static final Set<String> PREVIEWABLE_MEDIA = Set.of("application/pdf", "text/plain", "image/png", "image/jpeg");
    private static final long FORM_OVERHEAD = 65_536;
    private static final long DECODE_SAMPLE_PIXELS = 4_000_000;
    private final long maxFileBytes;
    private final long quotaBytes;

    public UploadPolicy(@Value("${miyu.upload.max-file-bytes}") long maxFileBytes,
                        @Value("${miyu.upload.account-quota-bytes}") long quotaBytes) {
        if (maxFileBytes < 1 || maxFileBytes > Integer.MAX_VALUE - FORM_OVERHEAD || quotaBytes < 1) {
            throw new IllegalArgumentException("上传大小和配额必须是可用的正整数字节数");
        }
        this.maxFileBytes = maxFileBytes;
        this.quotaBytes = quotaBytes;
    }

    public long maxFileBytes() { return maxFileBytes; }

    public long maxRequestBytes() { return maxFileBytes + FORM_OVERHEAD; }

    public long quotaBytes() { return quotaBytes; }

    /** 列表投影与正文读取共用预览允许列表，附件类型永远不会作为预览返回。 */
    public static boolean canPreview(String mediaType) {
        return mediaType != null && PREVIEWABLE_MEDIA.contains(mediaType);
    }

    /** 先拒绝空正文、超限和非法文件名，再按后缀调用对应的真实解析器。 */
    public String mediaType(String name, byte[] body) {
        if (body == null || body.length == 0 || name == null || name.isBlank() || name.length() > 255
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        if (body.length > maxFileBytes) throw new FileWorkflowException(413, "FILE_TOO_LARGE");
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (extension.length() == name.length() || !EXTENSIONS.contains(extension)) throw blocked();
        try {
            return switch (extension) {
                case "txt" -> textType(body);
                case "pdf" -> pdfType(body);
                case "png" -> imageType(body, "png", "image/png");
                case "jpg", "jpeg" -> imageType(body, "JPEG", "image/jpeg");
                case "docx", "xlsx", "pptx", "zip" -> ArchiveUploadFormat.requireMatch(extension, body);
                default -> throw blocked();
            };
        } catch (IOException | IllegalArgumentException exception) {
            throw blocked();
        }
    }

    private static String textType(byte[] body) throws IOException {
        var decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body));
        if (decoded.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            throw blocked();
        }
        return "text/plain";
    }

    private static String pdfType(byte[] body) throws IOException {
        if (body.length < 8 || !new String(body, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) throw blocked();
        // 严格解析结构，拒绝损坏及需口令打开的 PDF，不渲染页面或处理其中的附件。
        try (var input = new RandomAccessReadBuffer(body); var document = new PDFParser(input).parse(false)) {
            if (document.isEncrypted() || document.getNumberOfPages() == 0) throw blocked();
            return "application/pdf";
        }
    }

    private static String imageType(byte[] body, String format, String mediaType) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(body))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw blocked();
            ImageReader reader = readers.next();
            try {
                if (!reader.getFormatName().equalsIgnoreCase(format)) throw blocked();
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 1_000_000) throw blocked();
                // 抽样校验压缩大图，避免彩色像素数组占满内存。私有存储仍保留原始字节。
                int step = Math.max(1, (int) Math.ceil(Math.sqrt((long) width * height / (double) DECODE_SAMPLE_PIXELS)));
                var read = reader.getDefaultReadParam();
                read.setSourceSubsampling(step, step, 0, 0);
                reader.addIIOReadWarningListener((source, warning) -> { throw blocked(); });
                if (reader.read(0, read) == null) throw blocked();
                return mediaType;
            } finally {
                reader.dispose();
            }
        }
    }

    private static FileWorkflowException blocked() { return new FileWorkflowException(415, "FILE_TYPE_BLOCKED"); }
}
