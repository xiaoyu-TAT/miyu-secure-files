package com.miyu.backend.controller;

import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 只把已知工作台路径指向 SPA 入口。业务 API 和私有文件目录没有静态回退。 */
@RestController
@Profile("mysql & https")
class WorkspaceEntry {

    private final Resource index;

    WorkspaceEntry(@Value("${miyu.https.frontend}") Path frontend) {
        index = new FileSystemResource(frontend.resolve("index.html").toAbsolutePath());
    }

    @GetMapping({"/", "/employee", "/admin", "/auditor", "/files/{id}", "/login", "/shares", "/s", "/settings/roles", "/audit/overview", "/audit/denied", "/knowledge/hutb-public",
            "/knowledge/hutb-public/source/{documentId}/{versionId}"})

    /** 为已列出的前端路由提供同一份入口页，支持浏览器直接打开或刷新。未构建入口文件时返回 404。 */
    ResponseEntity<Resource> index() {
        if (!index.exists()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(index);
    }
}
