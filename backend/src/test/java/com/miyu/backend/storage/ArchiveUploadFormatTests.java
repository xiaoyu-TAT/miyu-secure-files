package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static com.miyu.backend.storage.ArchiveSamples.archive;
import static com.miyu.backend.storage.ArchiveSamples.office;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** 用内存构造的压缩包区分可上传的附件、伪装的文件类型和大小超限。 */
class ArchiveUploadFormatTests {

    private final UploadPolicy policy = new UploadPolicy(1_000_000, 2_000_000);

    /** 核对三类 Office 文件与普通 ZIP 可以作为附件上传，但不提供在线预览。 */
    @Test
    void recognizesThreeOfficeKindsAndOrdinaryZipWithoutAllowingPreview() throws IOException {
        check("docx", office("word/document.xml", "wordprocessingml.document", "wordprocessingml", "document"),
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        check("xlsx", office("xl/workbook.xml", "spreadsheetml.sheet", "spreadsheetml", "workbook"),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        check("pptx", office("ppt/presentation.xml", "presentationml.presentation", "presentationml", "presentation"),
                "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        check("zip", archive(Map.of("目录/说明.txt", "合成说明")), "application/zip");
        check("zip", archive(Map.of()), "application/zip");
    }

    /** 扩展名与内部结构不匹配或格式不在允许列表时拒绝上传。 */
    @Test
    void refusesOrdinaryMislabeledFormatsAndUnsupportedExtensions() throws IOException {
        byte[] zip = archive(Map.of("README.txt", "这是一个普通 ZIP"));
        byte[] docx = office("word/document.xml", "wordprocessingml.document", "wordprocessingml", "document");
        blocked("合成.docx", zip);
        blocked("合成.xlsx", docx);
        blocked("合成.pptx", docx);
        blocked("合成.zip", docx);
        blocked("合成.docx", office("word/document.xml", "wordprocessingml.document", "spreadsheetml", "workbook"));
        for (String extension : new String[]{"doc", "xls", "ppt", "docm", "xlsm", "pptm", "rar", "7z"}) {
            blocked("合成." + extension, zip);
        }
    }

    /** 压缩包同样遵循上传策略的单件字节上限。 */
    @Test
    void archiveUsesTheSameConfiguredByteLimit() throws IOException {
        byte[] zip = archive(Map.of("README.txt", "配额合成文件"));
        var smallerLimit = new UploadPolicy(zip.length - 1, 2_000_000);
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> smallerLimit.mediaType("合成.zip", zip))
                .satisfies(exception -> assertThat(exception.code()).isEqualTo("FILE_TOO_LARGE"));
    }

    private void check(String extension, byte[] body, String mediaType) {
        assertThat(policy.mediaType("合成." + extension, body)).isEqualTo(mediaType);
        assertThat(UploadPolicy.canPreview(mediaType)).isFalse();
    }

    private void blocked(String name, byte[] body) {
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> policy.mediaType(name, body))
                .satisfies(exception -> assertThat(exception.code()).isEqualTo("FILE_TYPE_BLOCKED"));
    }
}
