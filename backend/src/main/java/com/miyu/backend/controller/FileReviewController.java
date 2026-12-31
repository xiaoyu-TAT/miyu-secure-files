package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.pojo.vo.FileReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.service.FileReviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 机密分享及密级调整的站内审批。返回审批信息，不复用领取凭证的响应模型。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1")
public class FileReviewController {
    private final FileReviewService service;
    public FileReviewController(FileReviewService service) { this.service=service; }

    @PostMapping("/share-reviews")
    ResponseEntity<FileReview> propose(@RequestBody FileReviewService.ShareProposal input, HttpServletRequest request) {
        return ResponseEntity.status(201).body(service.propose(LocalWebConfiguration.call(request),input));
    }

    @PostMapping("/files/{fileId}/classification-reviews")
    ResponseEntity<FileReview> lower(@PathVariable UUID fileId, @RequestBody FileReviewService.LevelProposal input,
                                     HttpServletRequest request) {
        return ResponseEntity.status(201).body(service.lower(LocalWebConfiguration.call(request),fileId,input));
    }

    @GetMapping("/file-reviews")
    Page<FileReview> list(@RequestParam String scope, @RequestParam(required=false) UUID operationId,
                          @RequestParam(required=false) UUID reviewId,
                          @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="5") int size,
                          HttpServletRequest request) {
        return service.list(LocalWebConfiguration.call(request),scope,operationId,reviewId,page,size);
    }

    @PostMapping("/file-reviews/{reviewId}/decisions")
    FileReview decide(@PathVariable UUID reviewId, @RequestBody FileReviewService.Decision input,
                      HttpServletRequest request) {
        return service.decide(LocalWebConfiguration.call(request),reviewId,input);
    }

    @DeleteMapping("/file-reviews/{reviewId}")
    ResponseEntity<Void> withdraw(@PathVariable UUID reviewId, HttpServletRequest request) {
        service.withdraw(LocalWebConfiguration.call(request),reviewId);
        return ResponseEntity.noContent().build();
    }
}
