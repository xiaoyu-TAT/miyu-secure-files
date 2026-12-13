package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** 分享预览统一提供栅格图。文档元数据、源图像编码和 TXT 原件均不从预览端点返回。 */
public final class SharedPreview {
    private static final int EDGE = 1400;
    private static final int TEXT_COLUMNS = 55;
    private static final int TEXT_ROWS = 28;

    private SharedPreview() {}

    /** 交给分享服务的最终预览结果。 */
    public record Page(
            byte[] png, // 重新编码的本页 PNG，按调用方要求添加水印
            int total // 可供接收人翻阅的预览页数
    ) {}

    /** 内部绘图步骤共用的中间结果，留边和水印在下一步统一绘制。 */
    private record Canvas(
            BufferedImage image, // 解码图片、PDF 渲染页或文本排版产生的像素画布
            int total // 按原件类型计算出的预览总页数
    ) {}

    /**
     * 分享服务在核对权限和可预览类型后传入原件字节、媒体类型、页码和可选水印。
     * PDF 和纯文本按页处理，图片只有一页。页码越界返回 400，无法识别的图片返回 415，读写错误交由上游处理。
     */
    public static Page render(byte[] body, String type, int page, String watermark) {
        if (page < 1) throw new FileWorkflowException(400, "INVALID_INPUT");
        try {
            Canvas canvas = switch (type) {
                case "application/pdf" -> {
                    PdfPreview.Page pdf = PdfPreview.render(body, page);
                    yield new Canvas(ImageIO.read(new ByteArrayInputStream(pdf.png())), pdf.total());
                }
                case "text/plain" -> text(body, page);
                default -> {
                    if (page != 1) throw new FileWorkflowException(400, "INVALID_INPUT");
                    yield new Canvas(image(body), 1);
                }
            };
            // 新画布固定留边，确保原件既不会直出，也不会把原图的元数据带进预览。
            int width = Math.max(canvas.image().getWidth() + 24, watermark == null ? 0 : 440);
            var stamped = new BufferedImage(width, canvas.image().getHeight() + 40, BufferedImage.TYPE_INT_RGB);
            var graphics = stamped.createGraphics();
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, stamped.getWidth(), stamped.getHeight());
            graphics.drawImage(canvas.image(), (width - canvas.image().getWidth()) / 2, 12, null);
            if (watermark != null) {
                graphics.setColor(Color.DARK_GRAY);
                graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
                graphics.drawString(watermark, 12, stamped.getHeight() - 9);
            }
            graphics.dispose();
            var output = new ByteArrayOutputStream();
            if (!ImageIO.write(stamped, "png", output)) throw new IllegalStateException("PNG 预览编码不可用");
            return new Page(output.toByteArray(), canvas.total());
        } catch (IOException error) {
            throw new UncheckedIOException("无法生成分享预览", error);
        }
    }

    /** 按最长边计算采样间隔，直接读取缩小后的首帧，减少解码大图时的内存占用。 */
    private static BufferedImage image(byte[] bytes) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new FileWorkflowException(415, "PREVIEW_UNSUPPORTED");
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int longest = Math.max(reader.getWidth(0), reader.getHeight(0));
                int step = Math.max(1, (longest + EDGE - 1) / EDGE);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(step, step, 0, 0);
                return reader.read(0, params);
            } finally {
                reader.dispose();
            }
        }
    }

    /** 按 Unicode 码点换行，将回车换行组合计作一次换行。仅绘制目标页，遍历全部行用于计算总页数。 */
    private static Canvas text(byte[] bytes, int page) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        long firstRow = (long) (page - 1) * TEXT_ROWS;
        var selected = new ArrayList<String>(TEXT_ROWS);
        int row = 0;
        int start = 0;
        int columns = 0;
        // 保留单页的行字符串，累积其余行数用于分页，不为整份文本创建图像或行列表。
        for (int offset = 0; offset < text.length();) {
            int code = text.codePointAt(offset);
            int next = offset + Character.charCount(code);
            if (code == '\n' || code == '\r') {
                addRow(text, start, offset, row++, firstRow, selected);
                if (code == '\r' && next < text.length() && text.charAt(next) == '\n') next++;
                start = next;
                columns = 0;
            } else {
                if (columns == TEXT_COLUMNS) {
                    addRow(text, start, offset, row++, firstRow, selected);
                    start = offset;
                    columns = 0;
                }
                columns++;
            }
            offset = next;
        }
        addRow(text, start, text.length(), row++, firstRow, selected);
        if (selected.isEmpty()) throw new FileWorkflowException(400, "INVALID_INPUT");
        var paper = new BufferedImage(1120, 780, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = paper.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, paper.getWidth(), paper.getHeight());
        graphics.setColor(Color.BLACK);
        graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 18));
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        for (int index = 0; index < selected.size(); index++) {
            graphics.drawString(selected.get(index).replace('\t', ' '), 28, 38 + 26 * index);
        }
        graphics.dispose();
        return new Canvas(paper, (row + TEXT_ROWS - 1) / TEXT_ROWS);
    }

    private static void addRow(String text, int start, int end, int row, long first, ArrayList<String> selected) {
        if (row >= first && row < first + TEXT_ROWS) selected.add(text.substring(start, end));
    }
}
