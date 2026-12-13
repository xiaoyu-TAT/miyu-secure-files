package com.miyu.backend.pojo.entity;

import java.util.List;
import java.util.UUID;

/** 在职账号当前部门与角色权限快照，仅用于本次事务的业务判断。 */
public record Account(UUID id, UUID department, List<String> permissions) {
    public boolean mayWorkWithFiles() {
        return permissions.contains("MANAGE_FILES");
    }
}
