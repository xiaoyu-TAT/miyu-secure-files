package com.miyu.backend.filter;

import com.miyu.backend.config.LocalWebConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.UUID;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 全部记录写到临时目录。时间采用指定瞬间，不改系统时间，不读取日常归档。 */
class ApiEventFilterTests {
    @TempDir Path root;

    @Test
    void switchesDayAtMidnightAndLimitsColumns() throws Exception {
        Path directory = root.resolve("daily");
        var filter = new ApiEventFilter(directory);
        UUID id = UUID.randomUUID();
        filter.append(Instant.parse("2026-12-12T23:59:59Z"), id, "/api/v1/auth/login", "POST", 403);
        filter.append(Instant.parse("2026-12-13T00:00:00Z"), id, "/api/v1/public/shares/sample", "GET", 200);
        filter.append(Instant.parse("2026-12-13T00:00:01Z"), id, "/api/v1/me", "OTHER_METHOD", 401);
        Path second = directory.resolve("2026-12-13.tsv");
        assertThat(Files.getPosixFilePermissions(directory)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(Files.getPosixFilePermissions(second)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.readAllLines(directory.resolve("2026-12-12.tsv")))
                .containsExactly("2026-12-12T23:59:59Z\t" + id + "\tAUTH\tPOST\t403");
        assertThat(Files.readAllLines(second)).containsExactly(
                "2026-12-13T00:00:00Z\t" + id + "\tSHARE\tGET\t200",
                "2026-12-13T00:00:01Z\t" + id + "\tOTHER\tOTHER\t401");
    }

    @Test
    void rejectsPublicDirectoryAndLinkedArchive() throws Exception {
        Path directory = Files.createDirectory(root.resolve("invalid"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        assertThatThrownBy(() -> new ApiEventFilter(directory)).isInstanceOf(IOException.class);
        var filter = new ApiEventFilter(root.resolve("private"));
        Path original = Files.writeString(root.resolve("original"), "protected");
        Files.createSymbolicLink(root.resolve("private/2026-12-12.tsv"), original);
        assertThatThrownBy(() -> filter.append(Instant.parse("2026-12-12T00:00:00Z"), UUID.randomUUID(),
                "/api/v1/files", "GET", 200)).isInstanceOf(IOException.class);
        assertThat(Files.readString(original)).isEqualTo("protected");
    }

    @Test
    void staticRequestsAreSkippedAndServiceErrorsArePreserved() throws Exception {
        Path directory = root.resolve("daily");
        var filter = new ApiEventFilter(directory);
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/assets/icon.svg"), response, (req, res) -> {});
        assertThat(directory).isEmptyDirectory();
        var request = new MockHttpServletRequest("GET", "/api/v1/files/sample");
        var error = new ServletException("合成服务失败");
        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> { throw error; })).isSameAs(error);
        try (var files = Files.list(directory)) {
            var records = Files.readAllLines(files.findFirst().orElseThrow());
            assertThat(records).hasSize(1);
            assertThat(records.getFirst()).endsWith("\t" + LocalWebConfiguration.trace(request) + "\tFILE\tGET\t500");
        }
    }

    @Test
    void writeFailurePreservesCommittedStatus() throws Exception {
        Path directory = root.resolve("unavailable");
        var filter = new ApiEventFilter(directory);
        Files.delete(directory);
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", "/api/v1/files"), response,
                (req, res) -> response.setStatus(201));
        assertThat(response.getStatus()).isEqualTo(201);
    }
}
