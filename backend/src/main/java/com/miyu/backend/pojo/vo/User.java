package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 人员选择与列表中展示的最小账号信息。 */
public record User(
        UUID id,     // 账号 ID，提交选择结果时用它区分同名用户
        String name  // 用于列表和选择器的显示名称
) {}
