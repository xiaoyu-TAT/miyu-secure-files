package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Dashboard;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestNotice;
import com.miyu.backend.pojo.vo.InvitationNotice;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.FolderSegment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 个人目录及快捷入口。移动和重命名可在一次操作中完成，路径只能由所有者读取。 */
public interface WorkspaceService {
    /** 角色有多种功能时仍只返回指定的分布，避免侧栏各页不必要地交换其他岗位的统计。 */
    record Summary(String scope, long total, java.util.Map<String,Long> counts) {}

    /** 每次按会话及当前权限重算，SUMMARY 只查数量，DETAIL 再投影可见项。 */
    Dashboard dashboard(RequestContext call, String view);

    /** 收件人可以直接在工作台领取的邀请，不同于需另行申请授权的交接待办。 */
    Page<InvitationNotice> invitations(RequestContext call, int page, int size);

    /** 新交接不是已发起的申请。单独分页，避免混入审批记录或已授权的文件列表。 */
    Page<RequestNotice> requestNotices(RequestContext call, int page, int size);

    /** FILES 为当前可查看文件，MINE 为本人申请，REVIEW 为有权审批的队列。 */
    Summary summary(RequestContext call, String scope);
    FileView create(RequestContext call, UUID parent, String name, String level);
    List<FolderSegment> path(RequestContext call, UUID id);
    FileView change(RequestContext call, UUID id, String name, boolean move, UUID parent, Instant expected);
    void favorite(RequestContext call, UUID id, boolean value);
}
