package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.DestructionReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.service.ArchiveDownloadService;
import com.miyu.backend.service.DestructionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/**
 * 归档只读与不可逆处置。请求体只接收当前步骤要求的字段，不能用字符串或缺省 0 冒充已确认的范围。
 * 认证由工作台统一处理，取件和审批都以服务端身份、文件状态及版本清单为准。
 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class ArchiveController {
    private final ArchiveDownloadService downloads;
    private final DestructionService reviews;

    public ArchiveController(ArchiveDownloadService downloads, DestructionService reviews) {
        this.downloads = downloads;
        this.reviews = reviews;
    }

    @GetMapping("/workspace/archives/{fileId}/download")
    ResponseEntity<byte[]> download(@PathVariable UUID fileId, @RequestParam UUID versionId,
                                    HttpServletRequest request) {
        return FileController.content(downloads.download(LocalWebConfiguration.call(request),fileId,versionId),true);
    }

    @PostMapping("/files/{fileId}/destruction-reviews")
    DestructionReview submit(@PathVariable UUID fileId, @RequestBody JsonNode body, HttpServletRequest request) {
        fields(body,"operationId","expectedCurrentVersionId","expectedVersionCount","expectedTotalBytes","reason");
        return reviews.submit(LocalWebConfiguration.call(request),fileId,id(body,"operationId"),scope(body),reason(body));
    }

    @GetMapping("/destruction-reviews")
    Page<DestructionReview> list(@RequestParam String scope, @RequestParam(required=false) UUID fileId,
                                 @RequestParam(required=false) UUID operationId,
                                 @RequestParam(required=false) UUID reviewId,
                                 @RequestParam(defaultValue="1") int page,
                                 @RequestParam(defaultValue="5") int size, HttpServletRequest request) {
        // 可选 UUID 的空串会被参数绑定转换为 null。空值、重复值和非标准编号都不能被当成省略筛选，
        // 否则本来要精确核对的一笔操作可能意外变成历史列表，或查到另一个编号。
        var fields=Set.of("scope","fileId","operationId","reviewId","page","size");
        request.getParameterMap().forEach((key,values) -> {
            if (!fields.contains(key) || values.length!=1 || values[0].isBlank()) throw invalid();
        });
        identifier(request,"fileId",fileId);
        identifier(request,"operationId",operationId);
        identifier(request,"reviewId",reviewId);
        return reviews.list(LocalWebConfiguration.call(request),scope,fileId,operationId,reviewId,page,size);
    }

    private static void identifier(HttpServletRequest request, String name, UUID value) {
        String raw=request.getParameter(name);
        if (raw!=null && (value==null || !value.toString().equalsIgnoreCase(raw))) throw invalid();
    }

    /** 驳回不能被误解为确认删除。两个分支的必填字段独立验证，缺失决定时绝不默认批准。 */
    @PostMapping("/destruction-reviews/{id}/decisions")
    DestructionReview decide(@PathVariable UUID id, @RequestBody JsonNode body, HttpServletRequest request) {
        var call = LocalWebConfiguration.call(request);
        if (!body.path("decision").isString()) throw invalid();
        return switch (body.get("decision").asString()) {
            case "APPROVE" -> {
                fields(body,"decision","expectedCurrentVersionId","expectedVersionCount","expectedTotalBytes");
                yield reviews.decide(call,id,true,scope(body),null);
            }
            case "REJECT" -> {
                fields(body,"decision","reason");
                yield reviews.decide(call,id,false,null,reason(body));
            }
            default -> throw invalid();
        };
    }

    @PostMapping("/destruction-reviews/{id}/retries")
    ResponseEntity<DestructionReview> retry(@PathVariable UUID id, @RequestBody JsonNode body,
                                            HttpServletRequest request) {
        fields(body,"expectedAttempt");
        return ResponseEntity.accepted().body(reviews.retry(LocalWebConfiguration.call(request),id,
                positive(body,"expectedAttempt")));
    }

    private static void fields(JsonNode body, String... names) {
        if (!body.isObject() || body.size() != names.length || !Set.of(names).containsAll(body.propertyNames())) {
            throw invalid();
        }
    }

    private static String reason(JsonNode body) {
        if (!body.path("reason").isString()) throw invalid();
        return body.get("reason").asString();
    }

    private static UUID id(JsonNode body, String name) {
        if (!body.path(name).isString()) throw invalid();
        String raw = body.get(name).asString();
        try {
            UUID id = UUID.fromString(raw);
            if (!id.toString().equalsIgnoreCase(raw)) throw invalid();
            return id;
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static int positive(JsonNode body, String name) {
        if (!body.path(name).isInt() || body.get(name).asInt() < 1) throw invalid();
        return body.get(name).asInt();
    }

    private static DestructionService.Scope scope(JsonNode body) {
        var bytes = body.path("expectedTotalBytes");
        if ((!bytes.isInt() && !bytes.isLong()) || bytes.asLong() < 0) throw invalid();
        return new DestructionService.Scope(id(body,"expectedCurrentVersionId"),
                positive(body,"expectedVersionCount"),bytes.asLong());
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
