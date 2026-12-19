package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.FolderSegment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 个人目录及快捷入口。移动和重命名可在一次操作中完成，路径只能由所有者读取。 */
public interface WorkspaceService {
    FileView create(RequestContext call, UUID parent, String name, String level);
    List<FolderSegment> path(RequestContext call, UUID id);
    FileView change(RequestContext call, UUID id, String name, boolean move, UUID parent, Instant expected);
    void favorite(RequestContext call, UUID id, boolean value);
}
