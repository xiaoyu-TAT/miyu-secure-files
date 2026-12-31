package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import com.miyu.backend.service.IntegrityService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** HTTPS 校验和告警入口。正文或存储位置不会通过任务或告警接口返回。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class IntegrityController {
    private final IntegrityService service;
    public IntegrityController(IntegrityService service) { this.service = service; }

    @PostMapping("/files/{fileId}/integrity-checks")
    ResponseEntity<IntegrityCheck> submit(@PathVariable UUID fileId, @RequestParam(required=false) UUID versionId,
                                          HttpServletRequest request) {
        // 只有完全省略参数才表示默认校验当前版。防止空串、重复值或被宽松转换的编号指向意外版本。
        String[] values = request.getParameterValues("versionId");
        if (values != null && (values.length != 1 || versionId == null || !versionId.toString().equalsIgnoreCase(values[0]))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        return ResponseEntity.accepted().body(service.submit(LocalWebConfiguration.call(request), fileId, versionId));
    }

    @GetMapping("/integrity-checks/{checkId}")
    IntegrityCheck get(@PathVariable UUID checkId, HttpServletRequest request) {
        return service.check(LocalWebConfiguration.call(request), checkId);
    }

    @GetMapping("/security-alerts")
    Page<SecurityAlert> alerts(@RequestParam(required=false) String status, @RequestParam(required=false) String risk,
            @RequestParam(required=false) UUID fileId, @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size, HttpServletRequest request) {
        return service.alerts(LocalWebConfiguration.call(request), status, risk, fileId, page, size);
    }

    @GetMapping("/security-alerts/{alertId}")
    SecurityAlert alert(@PathVariable UUID alertId, HttpServletRequest request) {
        return service.alert(LocalWebConfiguration.call(request), alertId);
    }

    /** 客户端必须提交自己核对过的记录版本，防止覆盖新结果。 */
    public record Handling(String status, String resolution, Integer revision) {}

    @PatchMapping("/security-alerts/{alertId}")
    SecurityAlert handle(@PathVariable UUID alertId, @RequestBody Handling input, HttpServletRequest request) {
        return service.handle(LocalWebConfiguration.call(request), alertId, input.status(), input.resolution(), input.revision());
    }
}
