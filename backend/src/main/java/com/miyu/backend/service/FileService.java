package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import java.util.List;
import java.util.UUID;

/** 处理文件上传、预览和下载。 */
public interface FileService {
    /** 按当前会话计算本人所有保留版本的配额占用。 */
    long usedBytes(RequestContext call);

    /** 按指定申请人上传文件，不使用分级建议。 */
    FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId);

    /**
     * 核对配额和建议引用，写入加密正文与首个版本，失败时清理已写入的对象。
     * applicantId 指可申请查看的人，上传不会直接给他授权。suggestionRequest 指向本次上传关联的分级建议。
     */
    FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId, UUID suggestionRequest);

    /** 指定父目录时，必须在当前所有者的有效空间内，不可自动退回根目录。 */
    FileInfo upload(RequestContext call, String name, byte[] body, String securityLevel, UUID applicantId,
                    UUID suggestionRequest, UUID parent);

    /** 页面可将请求限定到刚核对的版本。旧客户端携带的知识库引用标志仅用于拒绝旧链接，防止误读普通文件。 */
    record ReadCondition(UUID expectedVersionId, boolean fromKnowledge) {
        public static final ReadCondition CURRENT = new ReadCondition(null, false);
    }

    /** 核验查看权并写审计，返回当前版本信息。 */
    FileView view(RequestContext call, UUID fileId);

    /** 附带页面版本条件读取详情，过期引用不会返回新版本的文件名或权限。 */
    FileView view(RequestContext call, UUID fileId, ReadCondition condition);

    /** 复核下载权后返回原件字节。 */
    byte[] download(RequestContext call, UUID fileId);

    /** 读取正文，预览默认第一页。 */
    FilePayload readContent(RequestContext call, UUID fileId, boolean download);

    /**
     * 在文件锁内判断权限、核验完整性并按页交付。
     * download 为 true 时读取原件，否则按预览规则处理。PDF 预览返回选定页的图片，其余格式只接受第一页。
     */
    FilePayload readContent(RequestContext call, UUID fileId, boolean download, int page);

    /** 分页与下载逐次核对版本条件，条件只能进一步缩小可读范围。 */
    FilePayload readContent(RequestContext call, UUID fileId, boolean download, int page, ReadCondition condition);

    /** 按当前账号可见范围回读文件投影。 */
    FileView file(RequestContext call, UUID id);

    /** 按当前账号可见范围筛选和分页。 */
    Page<FileView> files(RequestContext call, String search, String scope, UUID parent, UUID department,
                                String kind, String mediaType, String securityLevel, String sort, int page, int size);

    /** 按上传或分享所需权限筛选人员。 */
    List<User> people(RequestContext call, String query, boolean applicants);
}
