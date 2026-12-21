package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.pojo.vo.FileAccessSummary;
import com.miyu.backend.service.FileAccessSummaryService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 文件授权详情的单人汇总。调用者由服务端会话确定，成员编号只能用于选择核对对象。 */
@RestController
@RequestMapping("/api/v1/files")
@Profile("mysql & https")
public class FileAccessSummaryController {
    private final FileAccessSummaryService summaries;

    public FileAccessSummaryController(FileAccessSummaryService summaries) {
        this.summaries = summaries;
    }

    /** 只返回本次可见的授权和邀请。撤销仍经原有授权或单人邀请入口逐项确认。 */
    @GetMapping("/{fileId}/access-summary")
    FileAccessSummary read(@PathVariable UUID fileId, @RequestParam UUID subjectId, HttpServletRequest request) {
        return summaries.read(LocalWebConfiguration.call(request), fileId, subjectId);
    }
}
