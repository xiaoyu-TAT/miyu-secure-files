package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** 用小样本验证扩展名、字节内容和单件大小三项约束。 */
class UploadPolicyTests {

    /** 将允许上传的扩展名和实际内容配对验证，防止只凭文件名放行。 */
    @Test
    void acceptsOnlyMatchingSupportedPayloads() throws Exception {
        UploadPolicy policy = new UploadPolicy(20_000, 100_000);
        byte[] text = "合成样本".getBytes(StandardCharsets.UTF_8);
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        var png = new ByteArrayOutputStream();
        var jpeg = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", png)).isTrue();
        assertThat(ImageIO.write(image, "jpeg", jpeg)).isTrue();
        var pdf = new ByteArrayOutputStream();
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(pdf);
        }

        assertThat(policy.mediaType("合成.txt", text)).isEqualTo("text/plain");
        assertThat(policy.mediaType("合成.png", png.toByteArray())).isEqualTo("image/png");
        assertThat(policy.mediaType("合成.JPEG", jpeg.toByteArray())).isEqualTo("image/jpeg");
        assertThat(policy.mediaType("合成.pdf", pdf.toByteArray())).isEqualTo("application/pdf");
        PdfPreview.Page page = PdfPreview.render(pdf.toByteArray(), 2);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.current()).isEqualTo(2);
        assertThat(policy.mediaType("合成预览.png", page.png())).isEqualTo("image/png");
        rejected(policy, "合成.pdf", text, "FILE_TYPE_BLOCKED");
        rejected(policy, "合成.jpg", png.toByteArray(), "FILE_TYPE_BLOCKED");
        rejected(policy, "合成.txt", png.toByteArray(), "FILE_TYPE_BLOCKED");
        for (String extension : new String[]{"docx", "xlsx", "pptx", "zip"}) {
            rejected(policy, "合成." + extension, text, "FILE_TYPE_BLOCKED");
        }
    }

    /** 上传边界只接受单个可展示的名称。目录归属单独由服务端校验，名称不能带路径或控制字符。 */
    @Test
    void fileNamesAreSingleComponentsWithAnExplicitLengthLimit() {
        var policy = new UploadPolicy(100, 1000);
        byte[] text = "合成文本".getBytes(StandardCharsets.UTF_8);
        assertThat(policy.mediaType("测".repeat(251) + ".txt", text)).isEqualTo("text/plain");
        for (String invalid : new String[]{"", " ", "目录/测试.txt", "目录\\测试.txt", "换\n行.txt",
                "测".repeat(252) + ".txt"}) {
            rejected(policy, invalid, text, "INVALID_INPUT");
        }
    }

    /** 用小额字节上限检查临界值和超限行为，避免为边界测试分配大文件。 */
    @Test
    void configuredByteBoundaryIsUsedWithoutLargeFiles() {
        byte[] content = "1234".getBytes(StandardCharsets.UTF_8);
        rejected(new UploadPolicy(3, 8), "合成.txt", content, "FILE_TOO_LARGE");
        UploadPolicy adjusted = new UploadPolicy(4, 9);
        assertThat(adjusted.mediaType("合成.txt", content)).isEqualTo("text/plain");
        assertThat(adjusted.maxRequestBytes()).isEqualTo(65_540);
        assertThat(adjusted.quotaBytes()).isEqualTo(9);
    }

    private static void rejected(UploadPolicy policy, String name, byte[] body, String code) {
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> policy.mediaType(name, body))
                .satisfies(error -> assertThat(error.code()).isEqualTo(code));
    }
}
