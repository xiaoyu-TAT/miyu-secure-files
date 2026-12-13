package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

/** PDF 逐页栅格化为 PNG，预览响应只传递该页像素，不发送原始 PDF、附件或交互动作。 */
public final class PdfPreview {

    private static final int MAX_RENDER_EDGE = 1600;

    private PdfPreview() {}

    /** 单页渲染结果，文件预览和分享预览共用。 */
    public record Page(
            byte[] png, // 当前页重新渲染并编码后的 PNG 字节
            int current, // 面向用户的当前页码，从 1 开始
            int total // PDF 文档实际页数，用于界面翻页
    ) {}

    /** 调用方传入已获准读取的 PDF 原文和页码。页码越界返回 400，页面尺寸无效返回 415，读写失败抛出 UncheckedIOException。 */
    public static Page render(byte[] body, int page) {
        try (var document = Loader.loadPDF(body)) {
            int total = document.getNumberOfPages();
            if (page < 1 || page > total) throw new FileWorkflowException(400, "INVALID_INPUT");
            // 页面请求从 1 开始，PDFBox 使用从 0 开始的下标。按裁切框估算用户实际看到的页面尺寸。
            var bounds = document.getPage(page - 1).getCropBox();
            float longest = Math.max(bounds.getWidth(), bounds.getHeight());
            if (!Float.isFinite(longest) || longest <= 0 || bounds.getWidth() <= 0 || bounds.getHeight() <= 0) {
                throw new FileWorkflowException(415, "PREVIEW_UNSUPPORTED");
            }
            // 限制预览输出边长。浏览器按需请求一页，避免一次分配整份文档的图像数组。
            float scale = Math.min(1.5f, MAX_RENDER_EDGE / longest);
            var renderer = new PDFRenderer(document);
            renderer.setSubsamplingAllowed(true);
            try (var output = new ByteArrayOutputStream()) {
                var image = renderer.renderImage(page - 1, scale, ImageType.RGB);
                if (!ImageIO.write(image, "png", output)) throw new IllegalStateException("PNG 预览编码不可用");
                return new Page(output.toByteArray(), page, total);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("无法生成 PDF 预览", exception);
        }
    }
}
