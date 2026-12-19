package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import java.util.UUID;

/** 校验发起、任务执行、交付保护和处置边界。任务执行仅供进程内调度调用。 */
public interface IntegrityService {
    IntegrityCheck submit(RequestContext call, UUID file);
    IntegrityCheck check(RequestContext call, UUID id);
    void process(UUID id);
    /** 已通过文件或邀请授权的调用方才可使用，调用期间必须持有文件行锁。 */
    byte[] read(UUID file, UUID version, ContentVersion content);
    Page<SecurityAlert> alerts(RequestContext call, String status, String risk, UUID file, int page, int size);
    SecurityAlert alert(RequestContext call, UUID id);
    SecurityAlert handle(RequestContext call, UUID id, String state, String resolution, Integer revision);
}
