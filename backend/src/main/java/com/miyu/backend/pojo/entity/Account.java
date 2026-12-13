package com.miyu.backend.pojo.entity;

import java.util.List;
import java.util.UUID;

/** 在职账号当前部门与角色权限快照，仅用于本次事务的业务判断。 */
public record Account(
        UUID id,                  // 账号 ID，用于比对文件所有者、申请人和授权接收人
        UUID department,          // 账号所属部门 ID
        List<String> permissions  // 角色授予的功能权限，例如 MANAGE_FILES（使用文件工作台）
) {
    /** 判断是否具备文件工作台功能。访问某份文件还要继续核对所有者身份或具体授权。 */
    public boolean mayWorkWithFiles() {
        return permissions.contains("MANAGE_FILES");
    }
}
