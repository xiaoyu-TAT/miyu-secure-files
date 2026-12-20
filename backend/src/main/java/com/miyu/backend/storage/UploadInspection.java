package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.security.FileAccessPolicy;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 首版、换版和历史恢复共用的正文准入。服务先核权限，再交由这里检查本次待写入的字节。 */
@Component
@Profile("mysql")
public class UploadInspection {
    private final UploadPolicy policy;
    private final ClamAvScanner scanner;
    private final FileAccessPolicy access;

    public UploadInspection(UploadPolicy policy, ClamAvScanner scanner, FileAccessPolicy access) {
        this.policy = policy;
        this.scanner = scanner;
        this.access = access;
    }

    public long quotaBytes() { return policy.quotaBytes(); }

    /**
     * 先用廉价的大小、名称和后缀检查排除无效请求。仅在引擎明确通过后调用格式解析器。
     * 业务拒绝单独记 DENIED，技术故障记 FAILURE。二者在写密文和变更版本、授权之前结束。
     */
    public String check(RequestContext call, String action, UUID file, String name, byte[] body) {
        String extension = policy.requireExtension(name, body);
        return switch (scanner.inspect(body)) {
            case CLEAN -> policy.parseType(extension, body);
            case BLOCKED -> throw access.deny(call, action, file, call.actorId(), null, null,
                    422, "FILE_THREAT_DETECTED", "FILE_THREAT_DETECTED");
            case UNAVAILABLE -> {
                access.audit(call, action, "FAILURE", file, call.actorId(), null, null, "FILE_SCAN_UNAVAILABLE");
                throw new FileWorkflowException(503, "FILE_SCAN_UNAVAILABLE");
            }
        };
    }
}
