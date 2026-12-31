package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import java.time.LocalDateTime;
import java.util.UUID;

/** 校验发起、任务执行、交付保护和处置边界。任务执行仅供进程内调度调用。 */
public interface IntegrityService {
    IntegrityCheck submit(RequestContext call, UUID file);
    /** 普通当前版任务换版后失效，历史复检只针对指定版本。归档须指定确切当前版本，权限限原所有者。 */
    IntegrityCheck submit(RequestContext call, UUID file, UUID version);
    /** 由回收事务持有文件锁后调用，包含尚在退避期内的任务。 */
    void supersedeOnTrash(RequestContext call, UUID file, LocalDateTime now);
    /** 归档使用独立结束原因，不把归档误报为回收。 */
    void supersedeOnArchive(RequestContext call, UUID file, LocalDateTime now);
    /** 销毁批准事务持有文件锁，立即终止尚未执行或等待重试的任务。 */
    void supersedeOnDestruction(RequestContext call, UUID file, LocalDateTime now);
    IntegrityCheck check(RequestContext call, UUID id);
    void process(UUID id);
    /** 已通过文件或邀请授权的调用方才可使用，调用期间必须持有文件行锁。 */
    byte[] read(UUID file, UUID version, ContentVersion content);
    Page<SecurityAlert> alerts(RequestContext call, String status, String risk, UUID file, int page, int size);
    SecurityAlert alert(RequestContext call, UUID id);
    SecurityAlert handle(RequestContext call, UUID id, String state, String resolution, Integer revision);
}
