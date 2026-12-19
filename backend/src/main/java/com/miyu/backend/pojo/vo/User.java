package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 人员选择与列表中展示的最小账号信息。 */
public record User(
        UUID id,     // 账号 ID，提交选择结果时用它区分同名用户
        String name, // 用于列表和选择器的显示名称
        String memberCode // 人员目录及授权核对使用，其他视图可省略
) {
    public User(UUID id, String name) { this(id, name, null); }

    /** 使用组织内唯一序号。至少六位，序号增长时不截断。 */
    public static String code(long number) {
        return "M" + String.format(java.util.Locale.ROOT, "%06d", number);
    }
}
