package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.TrashEntry;
import com.miyu.backend.pojo.vo.VersionView;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 维护真实版本和可逆回收站。所有读写按调用瞬间的身份及文件权限重新验证。 */
public interface LifecycleService {
    List<VersionView> versions(RequestContext call, UUID file);
    FilePayload download(RequestContext call, UUID file, UUID version);
    /** 保留内部兼容入口。新内容需要提高密级时，未确认的旧调用也会收到冲突。 */
    VersionView upload(RequestContext call, UUID file, UUID expected, String name, byte[] body, String note);
    VersionView upload(RequestContext call, UUID file, UUID expected, String name, byte[] body, String note, String confirmed, String expectedLevel);
    VersionView restoreVersion(RequestContext call, UUID file, UUID source, UUID expected, String note);
    VersionView restoreVersion(RequestContext call, UUID file, UUID source, UUID expected, String note, String confirmed, String expectedLevel);
    void trash(RequestContext call, UUID id, Instant expected);
    Page<TrashEntry> trash(RequestContext call, String q, int page, int size);
    FileView restore(RequestContext call, UUID id, boolean move, UUID parent, String name, Instant expected);
}
