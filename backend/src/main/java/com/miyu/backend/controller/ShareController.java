package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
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

    record Created(@JsonUnwrapped ShareService.View share, String url) {}
    record Redeem(String password) {}

    @PostMapping("/shares")
    ResponseEntity<Created> create(@RequestBody ShareService.Input input, HttpServletRequest request) {
        var created = shares.create(LocalWebConfiguration.call(request), input);
        // 导航用片段保留链接，通过页面登录后才兑换。浏览器请求 SPA 时不会发送片段。
        String url = "https://" + request.getServerName() + ":" + request.getServerPort() + "/s#" + created.linkToken();
        return ResponseEntity.status(201).body(new Created(created.share(), url));
    }

    @GetMapping("/shares")
    ShareService.Page list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size,
                            @RequestParam(required = false) String status, HttpServletRequest request) {
        return shares.list(LocalWebConfiguration.call(request), status, page, size);
    }

    @GetMapping("/shares/{shareId}")
    ShareService.View detail(@PathVariable UUID shareId, HttpServletRequest request) {
        return shares.detail(LocalWebConfiguration.call(request), shareId);
    }

    @DeleteMapping("/shares/{shareId}")
    ResponseEntity<Void> revoke(@PathVariable UUID shareId, HttpServletRequest request) {
        shares.revoke(LocalWebConfiguration.call(request), shareId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/shares/{shareId}/invitees/{inviteeId}")
    ResponseEntity<Void> revokeInvitation(@PathVariable UUID shareId, @PathVariable UUID inviteeId, HttpServletRequest request) {
        shares.revokeInvitation(LocalWebConfiguration.call(request), shareId, inviteeId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/public/shares/{linkToken}")
    ShareService.Entry inspect(@PathVariable String linkToken, HttpServletRequest request) {
        return shares.inspect(LocalWebConfiguration.call(request), linkToken);
    }

    @PostMapping("/public/shares/{linkToken}/sessions")
    ResponseEntity<ShareService.Access> redeem(@PathVariable String linkToken, @RequestBody Redeem input,
                                                HttpServletRequest request) {
        var access = shares.redeem(LocalWebConfiguration.call(request), LocalWebConfiguration.identity(request).session(),
                linkToken, input.password());
        return ResponseEntity.status(201).body(access);
    }

    @GetMapping("/public/shares/{linkToken}/preview")
    ResponseEntity<byte[]> preview(@PathVariable String linkToken, @RequestParam(defaultValue = "1") int page,
                                   @RequestHeader(name = "X-Share-Ticket", required = false) String ticket,
                                   HttpServletRequest request) {
        return content(linkToken, ticket, false, page, request);
    }

    @GetMapping("/public/shares/{linkToken}/download")
    ResponseEntity<byte[]> download(@PathVariable String linkToken,
                                    @RequestHeader(name = "X-Share-Ticket", required = false) String ticket,
                                    HttpServletRequest request) {
        return content(linkToken, ticket, true, 1, request);
    }

    private ResponseEntity<byte[]> content(String link, String ticket, boolean download, int page, HttpServletRequest request) {
        return FileController.content(shares.content(LocalWebConfiguration.call(request),
                LocalWebConfiguration.identity(request).session(), link, ticket, download, page), download);
    }
}
