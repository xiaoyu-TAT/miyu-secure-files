package com.miyu.backend.pojo.dto;

import com.miyu.backend.exception.FileWorkflowException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** 提交申请的权限列表和用途。申请用途和审批意见共用文本限制，驳回必须填写理由。 */
public record AccessInput(
        List<String> permissions, // 申请的动作，至少包含 VIEW（查看）或 DOWNLOAD（下载）之一，不能重复
        String reason,            // 申请用途，提交时必填，不能全为空白，最长 500 个字符
        UUID noticeVersionId // 站内新交接要求携带所见版本，普通文件入口没有此字段
) {
    /**
     * 普通入口省略交接版本，只有这个分支可以按当前文件申请。显式空值和空字符串都不能
     * 降级到普通入口。先读取原始节点再构造输入，避免默认类型转换把两种含义合并。
     */
    public static AccessInput parse(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("permissions").isArray()
                || !body.path("reason").isString()) throw invalid();
        List<String> actions = new ArrayList<>();
        for (JsonNode item : body.get("permissions")) {
            if (!item.isString()) throw invalid();
            actions.add(item.asString());
        }
        UUID version = null;
        if (body.has("noticeVersionId")) {
            JsonNode field = body.get("noticeVersionId");
            if (!field.isString()) throw invalid();
            String text = field.asString();
            try {
                version = UUID.fromString(text);
                // 拒绝 UUID.fromString 可补零的缩写，大小写不改变合法版本的身份。
                if (!version.toString().equalsIgnoreCase(text)) throw invalid();
            } catch (IllegalArgumentException error) {
                throw invalid();
            }
        }
        return new AccessInput(List.copyOf(actions), body.get("reason").asString(), version);
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }

    /** 申请和驳回时 required 为 true。批准可省略意见，但只要提交了文字，就会检查空白和长度，违规返回 400。 */
    public static void validateReason(String reason, boolean required) {
        if ((required && reason == null) || (reason != null && (reason.isBlank() || reason.length() > 500))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
    }
}
