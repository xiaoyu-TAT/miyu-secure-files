package com.miyu.backend.pojo.entity;

import com.miyu.backend.pojo.vo.FileReview;
import java.util.UUID;

/** 持锁决定时读取的内部参数。控制器只能返回 view，不能输出编码后的口令或业务说明。 */
public record ReviewRow(FileReview view, UUID operation, String passwordHash) {
    @Override public String toString() { return "ReviewRow[" + view.id() + "]"; }
}
