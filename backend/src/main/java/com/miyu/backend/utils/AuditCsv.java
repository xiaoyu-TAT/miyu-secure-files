package com.miyu.backend.utils;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.AuditExport;
import com.miyu.backend.pojo.vo.AuditExportRow;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 将限定字段映射为办公软件可读的 UTF-8 CSV。列次序及标题固定，时间统一为上海时间。 */
public final class AuditCsv {
    public static final int MAX_ROWS = 10_000;
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final String HEADER = "事件编号,发生时间（上海）,类别,动作,结果,风险,原因码,操作人编号,关联账号编号,目标编号,"
            + "请求追踪号,申请编号,授权编号,查看申请编号,查看授权编号,原件版本,来源版本,预览页码,分享编号,校验编号,告警编号,"
            + "权限代码,授权截止（上海）,策略角色,策略版本,分级请求编号,导出行数";
    private AuditCsv() {}

    /**
     * 除了规范化的 UUID、时间和非负数字，字符串只接受受控代码。
     * 对可能来自旧版本的陌生格式直接留空，杜绝换行、额外列和表格公式，不能仅依赖双引号。
     */
    public static AuditExport encode(List<AuditExportRow> rows) {
        if (rows.size() > MAX_ROWS) throw new FileWorkflowException(422, "EXPORT_LIMIT_EXCEEDED");
        var csv = new StringBuilder("\uFEFF").append(HEADER).append("\r\n");
        for (var row : rows) {
            var permissions = row.permissions().stream().filter(AuditCsv::validCode).collect(Collectors.joining("|"));
            csv.append(String.join(",",
                    row.id().toString(), timestamp(row.occurredAt()), code(row.category()), code(row.action()),
                    code(row.outcome()), code(row.risk()), code(row.reasonCode()), id(row.actorId()), id(row.subjectId()),
                    id(row.targetId()), id(row.requestId()), id(row.accessRequestId()), id(row.aclId()),
                    id(row.viewAccessRequestId()), id(row.viewAclId()), id(row.versionId()), id(row.sourceVersionId()),
                    number(row.previewPage()), id(row.shareId()), id(row.checkId()), id(row.alertId()),
                    permissions, timestamp(row.expiresAt()), code(row.policyRoleId()), number(row.policyVersion()),
                    id(row.classificationRequestId()), number(row.exportRows()))).append("\r\n");
        }
        return new AuditExport(csv.toString().getBytes(StandardCharsets.UTF_8), rows.size());
    }

    private static boolean validCode(String value) { return value != null && CODE.matcher(value).matches(); }
    private static String code(String value) { return validCode(value) ? value : ""; }
    private static String id(java.util.UUID value) { return Objects.toString(value, ""); }
    private static String timestamp(Instant value) { return value == null ? "" : TIME.format(value); }
    private static String number(Number value) { return value == null || value.longValue() < 0 ? "" : value.toString(); }
}
