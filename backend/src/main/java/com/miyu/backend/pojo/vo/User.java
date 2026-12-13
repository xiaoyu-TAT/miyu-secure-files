package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 人员选择与列表中展示的最小账号信息。 */
public record User(UUID id, String name) {}
