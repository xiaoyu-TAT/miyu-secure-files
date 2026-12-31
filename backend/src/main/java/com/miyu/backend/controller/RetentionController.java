package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.ArchivedFile;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.Retention;
import com.miyu.backend.service.RetentionService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.DateTimeException;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/** 以登录人身份维护本人文件的保留计划。归档后的专用只读取件和销毁申请由归档控制器再次核对原所有者。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class RetentionController {
    private final RetentionService plans;
    public RetentionController(RetentionService plans) { this.plans=plans; }

    @GetMapping("/files/{fileId}/retention")
    Retention current(@PathVariable UUID fileId, HttpServletRequest request) {
        return plans.current(LocalWebConfiguration.call(request),fileId);
    }

    /** 明确区分缺字段和有意取消。意外丢失截止时间时返回 400，不能改成永久保留。 */
    @PutMapping("/files/{fileId}/retention")
    Retention set(@PathVariable UUID fileId, @RequestBody JsonNode body, HttpServletRequest request) {
        if (!body.isObject() || body.size()!=3 || !Set.of("revision","retentionUntil","expectedCurrentVersionId").containsAll(body.propertyNames())
                || !body.path("expectedCurrentVersionId").isString() || !body.path("revision").isInt()
                || body.path("revision").asInt()<0 || !(body.path("retentionUntil").isNull() || body.path("retentionUntil").isString())) {
            throw invalid();
        }
        UUID version;
        Instant deadline;
        try {
            String raw=body.path("expectedCurrentVersionId").asString();
            version=UUID.fromString(raw);
            if (!version.toString().equalsIgnoreCase(raw)) throw invalid();
            deadline=body.get("retentionUntil").isNull()?null:Instant.parse(body.get("retentionUntil").asString());
        } catch (IllegalArgumentException | DateTimeException badInput) { throw invalid(); }
        return plans.set(LocalWebConfiguration.call(request),fileId,version,body.get("revision").asInt(),deadline);
    }

    @GetMapping("/workspace/archives")
    Page<ArchivedFile> archives(@RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="5") int size,
                                HttpServletRequest request) {
        return plans.archives(LocalWebConfiguration.call(request),page,size);
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
