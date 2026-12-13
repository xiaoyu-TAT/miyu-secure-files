package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * SEC-01 的存储层补充证据。先用实际上传策略识别合成原件，再用实际存储组件写入隔离目录。
 * 每项生成独立密钥，不接触日常目录和凭据。这里只覆盖正式正文，数据库版本登记、密级和授权
 * 由业务集成用例另外验证。按扩展名统计时，jpg 与 jpeg 是同一媒体类型的两个入口。
 */
class EncryptedStorageCoverageTests {

    private static final int LIMIT = 20_000_000;
    private final UploadPolicy policy = new UploadPolicy(LIMIT, 200_000_000);
    private final byte[] key = new SecureRandom().generateSeed(32);

    @TempDir
    Path directory;

    private PrivateFileStorage storage() {
        return new PrivateFileStorage(directory, Base64.getEncoder().encodeToString(key));
    }

    /** 直接使用允许列表作为测试输入。新增格式若没有合成样本，会触发明确失败。 */
    static List<String> extensions() {
        return UploadPolicy.EXTENSIONS;
    }

    /** 同一份原件重复保存时必须使用不同的随机数并得到不同密文，同时能还原原始内容。 */
    @ParameterizedTest
    @MethodSource("extensions")
    void repeatedOriginalsHaveDistinctNoncesAndCiphertexts(String extension) throws Exception {
        byte[] body = sample(extension);
        String mediaType = policy.mediaType("合成原件." + extension, body);
        assertThat(UploadPolicy.canPreview(mediaType)).isEqualTo(UploadPolicy.PREVIEWABLE_EXTENSIONS.contains(extension));

        var storage = storage();
        var first = storage.write(body);
        var second = storage.write(body);
        assertThat(first.key()).isNotEqualTo(second.key());
        assertThat(Arrays.equals(first.nonce(), second.nonce())).isFalse();
        byte[] left = verifyObject(storage, first, body);
        byte[] right = verifyObject(storage, second, body);
        // 去掉末尾认证标签后再比较。只检查完整文件不同会把存储键变化引起的标签差异也算进去。
        assertThat(Arrays.equals(left, 0, body.length, right, 0, body.length)).isFalse();
        try (var files = Files.list(directory)) {
            assertThat(files.toList()).containsExactlyInAnyOrder(
                    directory.resolve(first.key().toString()), directory.resolve(second.key().toString()));
        }
    }

    /** 从最小非空字节到本机默认单件上限，包含 16 字节和 64 KiB 两侧。 */
    @ParameterizedTest
    @ValueSource(ints = {1, 15, 16, 17, 65_535, 65_536, 65_537, LIMIT})
    void exactTextSizesRoundTrip(int size) throws Exception {
        byte[] body = new byte[size];
        Arrays.fill(body, (byte) 'A');
        body[size - 1] = 'Z';
        assertThat(policy.mediaType("合成边界.txt", body)).isEqualTo("text/plain");
        var storage = storage();
        verifyObject(storage, storage.write(body), body);
    }

    /** 拒绝项止于上传策略，不计入成功落盘的分母。 */
    @ParameterizedTest
    @ValueSource(ints = {0, LIMIT + 1})
    void emptyAndOversizedTextAreRefused(int size) {
        assertThatExceptionOfType(FileWorkflowException.class)
                .isThrownBy(() -> policy.mediaType("合成边界.txt", new byte[size]))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(size == 0 ? 400 : 413);
                    assertThat(error.code()).isEqualTo(size == 0 ? "INVALID_INPUT" : "FILE_TOO_LARGE");
                });
    }

    /**
     * 每项只改变一处合成副本或登记信息。先独立验证正常对象，随后要求存储层中止读取，
     * 避免把环境本身不可读误计为正确拒绝。故障夹具不重复纳入正例统计。
     */
    @ParameterizedTest
    @ValueSource(strings = {"密文", "认证标签", "登记长度", "摘要", "随机数", "存储标识", "解密密钥"})
    void mismatchedObjectOrMetadataIsNeverReturned(String field) throws Exception {
        var storage = storage();
        byte[] body = sample("txt");
        var stored = storage.write(body);
        byte[] ciphertext = verifyObject(storage, stored, body);
        UUID id = stored.key();
        Path object = directory.resolve(id.toString());
        byte[] nonce = stored.nonce().clone();
        byte[] digest = stored.digest().clone();
        long size = stored.size();
        switch (field) {
            case "密文", "认证标签" -> {
                ciphertext[field.equals("密文") ? 0 : ciphertext.length - 1] ^= 1;
                Files.write(object, ciphertext);
            }
            case "登记长度" -> size++;
            case "摘要" -> digest[0] ^= 1;
            case "随机数" -> nonce[0] ^= 1;
            case "存储标识" -> {
                // 保持密文及其他元数据不变，确认 GCM 的关联数据把对象绑定到原存储标识。
                id = UUID.randomUUID();
                Files.copy(object, directory.resolve(id.toString()));
            }
            case "解密密钥" -> key[0] ^= 1;
            default -> throw new AssertionError(field);
        }
        var metadata = new PrivateFileStorage.Stored(id, nonce, digest, size);
        var reader = storage();
        assertThatExceptionOfType(PrivateFileStorage.ReadFailure.class)
                .isThrownBy(() -> reader.read(metadata))
                .satisfies(error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo("FILE_INTEGRITY_FAILED");
                });
    }

    /**
     * 直接读磁盘并独立构造 AES-256-GCM 解密器，再复核项目自身读取结果。
     * 两次都逐字节比较，避免只用长度判断明密文。大样本只输出比较结果。
     */
    private byte[] verifyObject(PrivateFileStorage storage, PrivateFileStorage.Stored stored, byte[] body) throws Exception {
        byte[] ciphertext = Files.readAllBytes(directory.resolve(stored.key().toString()));
        assertThat(ciphertext.length).isEqualTo(body.length + 16);
        assertThat(stored.size()).isEqualTo(body.length);
        assertThat(stored.nonce()).hasSize(12);
        assertThat(stored.digest()).containsExactly(MessageDigest.getInstance("SHA-256").digest(body));
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, stored.nonce()));
        cipher.updateAAD(stored.key().toString().getBytes(StandardCharsets.US_ASCII));
        assertThat(Arrays.equals(cipher.doFinal(ciphertext), body)).isTrue();
        assertThat(Arrays.equals(storage.read(stored), body)).isTrue();
        return ciphertext;
    }

    private static byte[] sample(String extension) throws IOException {
        return switch (extension) {
            case "txt" -> "密屿合成存储验证原件".getBytes(StandardCharsets.UTF_8);
            case "pdf" -> {
                var bytes = new ByteArrayOutputStream();
                try (var pdf = new PDDocument()) {
                    pdf.addPage(new PDPage());
                    pdf.save(bytes);
                }
                yield bytes.toByteArray();
            }
            case "png", "jpg", "jpeg" -> {
                var bytes = new ByteArrayOutputStream();
                var image = new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB);
                assertThat(ImageIO.write(image, extension, bytes)).isTrue();
                yield bytes.toByteArray();
            }
            case "docx" -> ArchiveSamples.office("word/document.xml", "wordprocessingml.document", "wordprocessingml", "document");
            case "xlsx" -> ArchiveSamples.office("xl/workbook.xml", "spreadsheetml.sheet", "spreadsheetml", "workbook");
            case "pptx" -> ArchiveSamples.office("ppt/presentation.xml", "presentationml.presentation", "presentationml", "presentation");
            case "zip" -> ArchiveSamples.archive(Map.of("目录/说明.txt", "合成说明"));
            default -> throw new AssertionError("请补充允许格式的合成样本 " + extension);
        };
    }
}
