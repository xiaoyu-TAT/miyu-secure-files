package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.search.AiProcessing;
import com.miyu.backend.search.EnterpriseModels.*;
import com.miyu.backend.search.EnterpriseSearch;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import com.miyu.backend.exception.FileWorkflowException;
import static com.miyu.backend.controller.WorkspaceController.string;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * 企业文件正文与外发审批入口。提问和引用均通过请求体传递，地址和查询参数不带正文。
 * 不接收调用者自行声明的身份、白名单、模型配置或凭据。
 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class EnterpriseSearchController {
    private final EnterpriseSearch search;
    private final AiProcessing processing;

    public EnterpriseSearchController(EnterpriseSearch search,AiProcessing processing) {
        this.search=search;
        this.processing=processing;
    }

    @PostMapping("/enterprise-search/query")
    Result query(@RequestBody JsonNode raw,HttpServletRequest request) {
        // 不进行字符串、数字和布尔值之间的自动转换。范围或意愿含糊时不能借默认值扩大检索或外发。
        if (!raw.isObject() || raw.has("cloud") && !raw.path("cloud").isBoolean()
                || !Set.of("question","scope","targetId","level","format","cloud").containsAll(raw.propertyNames()))
            throw new FileWorkflowException(400,"INVALID_INPUT");
        UUID target=null;
        if (raw.has("targetId")) {
            String value=string(raw,"targetId");
            try {
                target=UUID.fromString(value);
                if (!target.toString().equalsIgnoreCase(value)) throw new FileWorkflowException(400,"INVALID_INPUT");
            } catch (IllegalArgumentException invalid) { throw new FileWorkflowException(400,"INVALID_INPUT"); }
        }
        var input=new Question(string(raw,"question"),string(raw,"scope"),target,string(raw,"level"),
                string(raw,"format"),raw.has("cloud") && raw.path("cloud").asBoolean());
        return search.query(LocalWebConfiguration.call(request),input);
    }

    @PostMapping("/enterprise-search/sources/resolve")
    Source resolve(@RequestBody Reference input,HttpServletRequest request) {
        return search.resolve(LocalWebConfiguration.call(request),input);
    }

    @GetMapping("/files/{fileId}/index-status")
    State index(@PathVariable UUID fileId,HttpServletRequest request) {
        return processing.state(LocalWebConfiguration.call(request),fileId);
    }

    @PostMapping("/files/{fileId}/index-rebuilds")
    ResponseEntity<State> rebuild(@PathVariable UUID fileId,@RequestBody Rebuild input,HttpServletRequest request) {
        return ResponseEntity.accepted().body(processing.rebuild(LocalWebConfiguration.call(request),fileId,input));
    }

    @PostMapping("/files/{fileId}/ai-reviews")
    Review propose(@PathVariable UUID fileId,@RequestBody Proposal input,HttpServletRequest request) {
        return processing.propose(LocalWebConfiguration.call(request),fileId,input);
    }

    @GetMapping("/ai-reviews")
    Page<Review> list(@RequestParam String scope,@RequestParam(required=false) UUID reviewId,
                      @RequestParam(defaultValue="1") int page,
                      @RequestParam(defaultValue="5") int size,@RequestParam(required=false) UUID operationId,
                      HttpServletRequest request) {
        return processing.list(LocalWebConfiguration.call(request),scope,reviewId,operationId,page,size);
    }

    @PostMapping("/ai-reviews/{id}/decisions")
    Review decide(@PathVariable UUID id,@RequestBody Decision input,HttpServletRequest request) {
        return processing.decide(LocalWebConfiguration.call(request),id,input);
    }

    @DeleteMapping("/ai-reviews/{id}")
    ResponseEntity<Void> withdraw(@PathVariable UUID id,HttpServletRequest request) {
        processing.withdraw(LocalWebConfiguration.call(request),id);
        return ResponseEntity.noContent().build();
    }
}
