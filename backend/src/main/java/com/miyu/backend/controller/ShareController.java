package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.service.ShareService;

import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 沿用现有分享契约路径。所有端点都经企业登录拦截器，路径中的 public 不授予匿名访问。 */
@RestController
@RequestMapping("/api/v1")
@Profile("mysql & https")
class ShareController {
    private final ShareService shares;

    ShareController(ShareService shares) { this.shares = shares; }

    /** 分享创建成功的 HTTP 响应。后续查询不再提供原始链接。 */
    record Created(
            @JsonUnwrapped ShareService.View share, // 展开为响应顶层字段的分享详情
            String url                              // 带链接片段的访问地址，仅交付给创建人
    ) {}

    /** 受邀人领取临时访问凭证时提供的附加验证信息。 */
    record Redeem(
            String password  // 创建者设置的分享口令，未启用口令时可为空
    ) {}

    /** 为指定收件人创建分享，返回 201 和带访问地址的详情。链接只在本次响应生成。 */
    @PostMapping("/shares")
    ResponseEntity<Created> create(@RequestBody ShareService.Input input, HttpServletRequest request) {
        var created = shares.create(LocalWebConfiguration.call(request), input);
        // 导航用片段保留链接，通过页面登录后才兑换。浏览器请求 SPA 时不会发送片段。
        String url = "https://" + request.getServerName() + ":" + request.getServerPort() + "/s#" + created.linkToken();
        return ResponseEntity.status(201).body(new Created(created.share(), url));
    }

    /** 按状态查询本人发出的分享，页码从 1 开始。列表不含访问地址或口令。 */
    @GetMapping("/shares")
    ShareService.Page list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size,
                            @RequestParam(required = false) String status,
                            @RequestParam(required = false) String operationId, HttpServletRequest request) {
        // 显式传空值或残缺编号不能退化成查询整页，以免把别的邀请误认为本次创建。
        UUID operation = null;
        if (operationId != null) {
            try {
                operation = UUID.fromString(operationId);
            } catch (IllegalArgumentException invalid) {
                throw new FileWorkflowException(400, "INVALID_INPUT");
            }
            if (!operation.toString().equalsIgnoreCase(operationId)) throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        return shares.list(LocalWebConfiguration.call(request), status, page, size, operation);
    }

    /** 用分享业务编号回读本人创建的分享，包括受邀账号及各自的撤回时间。 */
    @GetMapping("/shares/{shareId}")
    ShareService.View detail(@PathVariable UUID shareId, HttpServletRequest request) {
        return shares.detail(LocalWebConfiguration.call(request), shareId);
    }

    /** 以创建者身份终止整条分享，使已签发的临时访问凭证一并失效，成功返回 204。 */
    @DeleteMapping("/shares/{shareId}")
    ResponseEntity<Void> revoke(@PathVariable UUID shareId, HttpServletRequest request) {
        shares.revoke(LocalWebConfiguration.call(request), shareId);
        return ResponseEntity.noContent().build();
    }

    /** 用分享编号和账号编号定位一份邀请。仅撤回该收件人的资格，成功返回 204。 */
    @DeleteMapping("/shares/{shareId}/invitees/{inviteeId}")
    ResponseEntity<Void> revokeInvitation(@PathVariable UUID shareId, @PathVariable UUID inviteeId, HttpServletRequest request) {
        shares.revokeInvitation(LocalWebConfiguration.call(request), shareId, inviteeId);
        return ResponseEntity.noContent().build();
    }

    /** 登录后凭链接查询领取条件，服务先核验收件人资格，此步不会消耗领取次数。 */
    @GetMapping("/public/shares/{linkToken}")
    ShareService.Entry inspect(@PathVariable String linkToken, HttpServletRequest request) {
        return shares.inspect(LocalWebConfiguration.call(request), linkToken);
    }

    /** 向服务传入当前登录会话、链接和可选口令。验证通过后返回 201 及绑定该会话的短期凭证。 */
    @PostMapping("/public/shares/{linkToken}/sessions")
    ResponseEntity<ShareService.Access> redeem(@PathVariable String linkToken, @RequestBody Redeem input,
                                                HttpServletRequest request) {
        var access = shares.redeem(LocalWebConfiguration.call(request), LocalWebConfiguration.identity(request).session(),
                linkToken, input.password());
        return ResponseEntity.status(201).body(access);
    }

    /** 携带链接和请求头中的凭证读取指定预览页。服务端按分享设置渲染预览图。 */
    @GetMapping("/public/shares/{linkToken}/preview")
    ResponseEntity<byte[]> preview(@PathVariable String linkToken, @RequestParam(defaultValue = "1") int page,
                                   @RequestHeader(name = "X-Share-Ticket", required = false) String ticket,
                                   HttpServletRequest request) {
        return content(linkToken, ticket, false, page, request);
    }

    /** 仅允许持有效凭证且分享允许下载的收件人领取原件，预览专用分享不能下载。 */
    @GetMapping("/public/shares/{linkToken}/download")
    ResponseEntity<byte[]> download(@PathVariable String linkToken,
                                    @RequestHeader(name = "X-Share-Ticket", required = false) String ticket,
                                    HttpServletRequest request) {
        return content(linkToken, ticket, true, 1, request);
    }

    /** 关联登录会话并调用分享服务复核授权。仅 HTTP 交付格式与直接文件访问共用。 */
    private ResponseEntity<byte[]> content(String link, String ticket, boolean download, int page, HttpServletRequest request) {
        return FileController.content(shares.content(LocalWebConfiguration.call(request),
                LocalWebConfiguration.identity(request).session(), link, ticket, download, page), download);
    }
}
