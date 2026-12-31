package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.TrashEntry;
import com.miyu.backend.pojo.vo.VersionView;
import com.miyu.backend.service.LifecycleService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

/** 文件历史版本和回收站的 HTTPS 入口。下载响应复用直接取件的附件和缓存控制。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class LifecycleController {
    private final LifecycleService service;
    public LifecycleController(LifecycleService service) { this.service = service; }

    @GetMapping("/files/{fileId}/versions")
    List<VersionView> versions(@PathVariable UUID fileId, HttpServletRequest request) {
        return service.versions(LocalWebConfiguration.call(request), fileId);
    }

    @PostMapping(path="/files/{fileId}/versions", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<VersionView> upload(@PathVariable UUID fileId, @RequestParam UUID expectedCurrentVersionId,
            @RequestParam MultipartFile file, @RequestParam(required=false) String note,
            @RequestParam(required=false) String confirmedSecurityLevel, @RequestParam(required=false) String expectedSecurityLevel,
            HttpServletRequest request) throws IOException {
        return ResponseEntity.status(201).body(service.upload(LocalWebConfiguration.call(request), fileId,
                expectedCurrentVersionId, file.getOriginalFilename(), file.getBytes(), note, confirmedSecurityLevel, expectedSecurityLevel));
    }

    @GetMapping("/files/{fileId}/versions/{versionId}/download")
    ResponseEntity<byte[]> download(@PathVariable UUID fileId, @PathVariable UUID versionId, HttpServletRequest request) {
        return FileController.content(service.download(LocalWebConfiguration.call(request), fileId, versionId), true);
    }

    public record VersionRestore(UUID expectedCurrentVersionId, String note, String confirmedSecurityLevel, String expectedSecurityLevel) {}

    @PostMapping("/files/{fileId}/versions/{versionId}/restorations")
    ResponseEntity<VersionView> restoreVersion(@PathVariable UUID fileId, @PathVariable UUID versionId,
            @RequestBody VersionRestore input, HttpServletRequest request) {
        return ResponseEntity.status(201).body(service.restoreVersion(LocalWebConfiguration.call(request), fileId,
                versionId, input.expectedCurrentVersionId(), input.note(), input.confirmedSecurityLevel(), input.expectedSecurityLevel()));
    }

    @DeleteMapping("/files/{fileId}")
    ResponseEntity<Void> trash(@PathVariable UUID fileId, @RequestParam(required=false) Instant expectedUpdatedAt,
                               HttpServletRequest request) {
        service.trash(LocalWebConfiguration.call(request), fileId, expectedUpdatedAt);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/trash")
    Page<TrashEntry> trash(@RequestParam(defaultValue="") String q, @RequestParam(defaultValue="1") int page,
                           @RequestParam(defaultValue="20") int size, HttpServletRequest request) {
        return service.trash(LocalWebConfiguration.call(request), q, page, size);
    }

    /** 空对象恢复到原目录，显式 parentId 为 null 恢复到根目录。 */
    @PostMapping("/trash/{fileId}/restorations")
    FileView restore(@PathVariable UUID fileId, @RequestBody JsonNode input, HttpServletRequest request) {
        if (!input.isObject() || !Set.of("name","parentId","expectedDeletedAt").containsAll(input.propertyNames())) {
            throw WorkspaceController.invalid();
        }
        return service.restore(LocalWebConfiguration.call(request), fileId, input.has("parentId"),
                WorkspaceController.parent(input), WorkspaceController.string(input,"name"),
                WorkspaceController.instant(input,"expectedDeletedAt"));
    }
}
