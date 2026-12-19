package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.FolderSegment;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.WorkspaceRepository;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 上传、目录操作和回收恢复共用的名称及目标校验。结构写入前调用方先锁定所有者。 */
@Component
@Profile("mysql")
public class WorkspacePolicy {
    private final WorkspaceRepository workspace;
    private final FileRepository files;

    public WorkspacePolicy(WorkspaceRepository workspace, FileRepository files) {
        this.workspace = workspace;
        this.files = files;
    }

    /** 拒绝隐藏路径、分隔符和控制字符。业务名称不会被当作私有存储路径。 */
    public static String name(String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip()) || value.length() > 255
                || value.equals(".") || value.equals("..") || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.codePoints().anyMatch(Character::isISOControl)) throw new FileWorkflowException(400, "INVALID_INPUT");
        return value;
    }

    /** 历史内容仍按上传时核定的类型交付，改名或恢复不能更换扩展名。 */
    public static void sameType(String oldName, String newName) {
        int oldDot = oldName.lastIndexOf('.');
        int newDot = newName.lastIndexOf('.');
        if (oldDot < 0 || newDot < 0 || !newName.substring(newDot).equalsIgnoreCase(oldName.substring(oldDot))) {
            throw new FileWorkflowException(422, "EXTENSION_CHANGED");
        }
    }

    /** 按实际父指针向上核对，不能只检查直接父目录。意外旧环也必须终止。 */
    public List<FolderSegment> path(UUID owner, UUID parent, UUID moving) {
        var seen = new HashSet<UUID>();
        var segments = new ArrayList<FolderSegment>();
        for (UUID current = parent; current != null;) {
            if (current.equals(moving) || !seen.add(current)) throw new FileWorkflowException(409, "FOLDER_CYCLE");
            var folder = workspace.owned(owner, current, false, false).filter(WorkspaceRepository.Entry::folder)
                    .orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
            segments.add(new FolderSegment(current, folder.name()));
            current = folder.parent();
        }
        return segments.reversed();
    }

    /** 使用与数据库一致的名称比较，根目录和指定目录的同名冲突互不影响。 */
    public void destination(UUID owner, UUID parent, String name, UUID moving) {
        path(owner, parent, moving);
        if (files.exists(owner, parent, name, moving)) throw new FileWorkflowException(409, "NAME_CONFLICT");
    }
}
