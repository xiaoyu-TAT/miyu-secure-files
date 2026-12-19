package com.miyu.backend.pojo.dto;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.utils.SearchTerm;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 审计检索与导出共用的条件。表单日期由界面转换成包含起点、不含终点的 UTC 范围。 */
public record AuditFilter(String query, String category, String action, String outcome,
                          String risk, String actor, Instant start, Instant end) {
    /** 只允许结构化的代码和有效的区间。操作人与关键词可含中文，后续统一走参数绑定。 */
    public AuditFilter checked() {
        if (category != null && !Set.of("FILE","LOGIN","PERMISSION","INTEGRITY","ALERT","SHARE","ADMIN","KNOWLEDGE").contains(category)
                || action != null && !action.matches("[A-Z][A-Z0-9_]{0,63}")
                || outcome != null && !Set.of("SUCCESS","DENIED","FAILURE").contains(outcome)
                || risk != null && !Set.of("LOW","MEDIUM","HIGH","CRITICAL").contains(risk)
                || start != null && end != null && !start.isBefore(end)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        String person = actor == null ? "" : SearchTerm.normalize(actor);
        return new AuditFilter(SearchTerm.normalize(query), category, action, outcome, risk,
                person.isEmpty() ? null : person, start, end);
    }

    /** 审计自身只保留条件种类。不得序列化筛选对象或把用户输入的名称与编号复制到导出日志。 */
    public List<String> dimensions() {
        var names = new ArrayList<String>();
        if (query != null && !query.isBlank()) names.add("Q");
        if (category != null) names.add("CATEGORY");
        if (action != null) names.add("ACTION");
        if (outcome != null) names.add("OUTCOME");
        if (risk != null) names.add("RISK");
        if (actor != null && !actor.isBlank()) names.add("ACTOR");
        if (start != null) names.add("FROM");
        if (end != null) names.add("TO");
        return List.copyOf(names);
    }
}
