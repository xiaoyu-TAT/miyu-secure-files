#!/usr/bin/env python3
"""在一次性副本中制造单个违规样例，验证检查器会拒绝违规并放行正常版本。

只复制 Java、浏览器源码和两份接口文本，不读取构建输出、登录配置或个人资料。
无需安装依赖或启动服务。脚本由仓库根目录直接运行，也可用 unittest 发现。
"""
from pathlib import Path
import shutil
import tempfile
import unittest

import check_architecture
import check_contract


JAVA = "backend/src/main/java/com/miyu/backend/"
SUMMARY = "frontend/src/components/MemberAccessSummary.vue"
SPEC = "docs/openapi.yaml"


class ContractGuards(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory(prefix="miyu-guards-")
        cls.addClassCleanup(cls.directory.cleanup)
        cls.root = Path(cls.directory.name)
        for rel in (JAVA, "frontend/src"):
            shutil.copytree(check_contract.ROOT / rel, cls.root / rel)
        (cls.root / "docs").mkdir()
        for rel in (SPEC, "docs/api-contract.md"):
            shutil.copyfile(check_contract.ROOT / rel, cls.root / rel)

    def mutate(self, check, path, before, after, rule):
        """每次仅替换一处已知声明，要求命中指定失败原因。旧样例失效或其他错误都不能算作拒绝成功。"""
        file = self.root / path
        original = file.read_text(encoding="utf-8")
        self.assertEqual(original.count(before), 1, "样例锚点失效，需核对 " + file.name)
        try:
            file.write_text(original.replace(before, after), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "^" + rule + "$"):
                check(self.root)
        finally:
            file.write_text(original, encoding="utf-8")

    def test_baseline_and_comments(self):
        """正常项目以及仅提到历史写法的注释均须通过。"""
        file = self.root / SUMMARY
        with file.open("a", encoding="utf-8") as output:
            output.write("\n// fetch('/api/v1/old')\n/* interface Summary { old: string } */\n")
        self.assertEqual(check_contract.check(self.root)["summarySchema"], "FileAccessSummary")
        self.assertEqual(check_architecture.check(self.root)["permissionEntries"], len(check_architecture.ENTRY_POINTS))

    def test_confirmation_fields_do_not_drift(self):
        self.mutate(check_contract.check, SPEC, "- expectedCurrentVersionId\n      - operationId",
                    "- operationId", "share_confirmation")
        self.mutate(check_contract.check, SPEC, "- required: [expectedGrantPermissions]\n        properties:",
                    "- required: [reason]\n        properties:", "approval_confirmation")
        self.mutate(check_contract.check, "frontend/src/api/workflow.ts", "grantedPermissions: string[];",
                    "grantedPermissions?: string[];", "approval_receipt")
        self.mutate(check_contract.check, SPEC, "- name: versionId\n        in: query\n        description: 省略",
                    "- name: currentId\n        in: query\n        description: 省略", "confirmation_query")
        self.mutate(check_contract.check, "frontend/src/api/workflow.ts", "actualSha256: string | null",
                    "actualSha256: string", "integrity_measurement")

    def test_notices_keep_their_scope(self):
        """模拟误加文件名、版本变为可选、分页漂移或让旧申请也必传新版字段。"""
        self.mutate(check_contract.check, JAVA + "pojo/vo/RequestNotice.java", "UUID fileId, UUID versionId",
                    "UUID fileId, String fileName, UUID versionId", "notice_fields")
        self.mutate(check_contract.check, "frontend/src/api/workflow.ts", "versionId: string;          // 发送时版本",
                    "versionId?: string;         // 发送时版本", "notice_fields")
        self.mutate(check_contract.check, SPEC, "required: [asOf, availableRequests, pendingReviews,",
                    "required: [asOf, pendingReviews,", "notice_count")
        self.mutate(check_contract.check, SPEC, "AccessRequestInput:\n      type: object\n      required:",
                    "AccessRequestInput:\n      type: object\n      required:\n      - noticeVersionId", "notice_version")
        self.mutate(check_contract.check, SPEC, "items:\n            $ref: '#/components/schemas/RequestNotice'",
                    "items:\n            $ref: '#/components/schemas/AccessRequest'", "notice_pagination")

    def test_summary_requires_ticket_key_even_when_null(self):
        self.mutate(check_contract.check, SPEC, "required: [shareId, permission, expiresAt, canRedeem, ticketUntil]",
                    "required: [shareId, permission, expiresAt, canRedeem]", "summary_required")

    def test_summary_ticket_nullable(self):
        self.mutate(check_contract.check, SPEC, "ticketUntil: { type: string, format: date-time, nullable: true",
                    "ticketUntil: { type: string, format: date-time, nullable: false", "summary_nullable")

    def test_summary_java_type(self):
        self.mutate(check_contract.check, JAVA + "pojo/vo/FileAccessSummary.java", "boolean canRedeem",
                    "String canRedeem", "summary_java_Invitation")

    def test_summary_no_new_disclosure(self):
        self.mutate(check_contract.check, JAVA + "pojo/vo/FileAccessSummary.java", "Instant ticketUntil",
                    "Instant ticketUntil, String extraField", "summary_java_Invitation")

    def test_summary_ts_null(self):
        self.mutate(check_contract.check, SUMMARY, "ticketUntil: string | null", "ticketUntil: string",
                    "summary_ts_Invitation")

    def test_summary_ts_scope(self):
        self.mutate(check_contract.check, SUMMARY, "scope: 'OWN_INVITATIONS_ONLY'", "scope: string",
                    "summary_ts_Summary")

    def test_summary_controller_parameter(self):
        self.mutate(check_contract.check, JAVA + "controller/FileAccessSummaryController.java",
                    "@RequestParam UUID subjectId", "@RequestParam String subjectId", "summary_binding")

    def test_controller_repository(self):
        self.mutate(check_architecture.check, JAVA + "controller/FileController.java",
                    "import com.miyu.backend.storage.UploadPolicy;", "import com.miyu.backend.repository.FileRepository;",
                    "controller_dependency_FileController")

    def test_controller_private_storage(self):
        self.mutate(check_architecture.check, JAVA + "controller/FileController.java",
                    "import com.miyu.backend.storage.UploadPolicy;", "import com.miyu.backend.storage.PrivateFileStorage;",
                    "controller_dependency_FileController")

    def test_extra_private_read(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/FileServiceImpl.java",
                    "byte[] content = integrity.read(", "storage.read(version.metadata()); byte[] content = integrity.read(",
                    "unregistered_read_FileServiceImpl")

    def test_hybrid_requires_explicit_consent_and_independent_receipt(self):
        self.mutate(check_contract.check, "frontend/src/api/enterpriseSearch.ts",
                    "  cloud: boolean","  cloud?: boolean","search_consent")
        self.mutate(check_contract.check, SPEC, "enum: [NONE, QUESTION, CONTEXT]",
                    "enum: [NONE, QUESTION]","search_receipt")
        self.mutate(check_contract.check, "frontend/src/api/aiReviews.ts",
                    "const knownPolicy = 'text-v1", "const knownPolicy = 'text-v2","ai_policy")

    def test_hybrid_only_approved_jobs_and_checked_sources(self):
        self.mutate(check_architecture.check, JAVA+"search/SearchWorker.java",
                    "if (!stillApproved(row)) return;", "if (false) return;", "authorization_SearchWorker_vectorize")
        self.mutate(check_architecture.check, JAVA+"search/EnterpriseSearch.java",
                    "var after=catalog.scope(call.actorId(),input);", "var after=before;", "authorization_EnterpriseSearch_finish")
        self.mutate(check_architecture.check, JAVA+"search/ProviderExchange.java",
                    "if (!authorized.getAsBoolean())", "if (false)", "authorization_ProviderExchange_post")

    def test_disposal_receipts_have_distinct_private_identifiers(self):
        self.mutate(check_contract.check, SPEC, "[MINE, PENDING, SUBMITTED, DECIDED]",
                    "[MINE, PENDING]", "destruction_receipt_lookup")
        self.mutate(check_contract.check, SPEC, "clearedCount, operationId, decidedBy]",
                    "clearedCount, operationId]", "destruction_receipt_privacy")

    def test_disposal_still_requires_the_entire_version_scope(self):
        self.mutate(check_contract.check,SPEC,
                    "[expectedCurrentVersionId, expectedVersionCount, expectedTotalBytes, operationId, reason]",
                    "[expectedCurrentVersionId, operationId, reason]", "destruction_confirmation")
        self.mutate(check_architecture.check, JAVA+"service/DestructionService.java",
                    "confirmation.require(", "noConfirmation(", "authorization_DestructionService_decide")

    def test_archive_must_deny_even_before_the_first_object_is_removed(self):
        self.mutate(check_architecture.check, JAVA+"service/ArchiveDownloadService.java",
                    "if (archives.blocksReading(file))", "if (false)", "authorization_ArchiveDownloadService_download")
        self.mutate(check_architecture.check, JAVA+"repository/DestructionRepository.java",
                    '!"PENDING".equals(status)', '"FAILED".equals(status)', "authorization_DestructionRepository_blocksReading")

    def test_archive_tasks_cannot_borrow_ordinary_identity_checks(self):
        self.mutate(check_architecture.check, JAVA+"service/impl/IntegrityServiceImpl.java",
                    "!snapshot.equals(task.archiveSnapshot())", "false", "authorization_IntegrityServiceImpl_processArchive")
        self.mutate(check_architecture.check, JAVA+"service/impl/IntegrityServiceImpl.java",
                    "expected, measurement.actualSha256()", "expected, expected", "authorization_IntegrityServiceImpl_measure")

    def test_extra_delivery_endpoint(self):
        self.mutate(check_architecture.check, JAVA + "controller/FileController.java",
                    '    @GetMapping("/file-capabilities")',
                    '    @GetMapping("/extra")\n    byte[] extra() { return new byte[0]; }\n    @GetMapping("/file-capabilities")',
                    "unregistered_delivery_FileController")

    def test_direct_permission_must_precede_read(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/FileServiceImpl.java",
                    "var rights = access.checkRead(call, caller, file, action, download, time.now());",
                    "var rights = null; // access.checkRead(", "authorization_FileServiceImpl_readContent")

    def test_replacing_version_must_echo_the_original_level(self):
        self.mutate(check_contract.check, "frontend/src/components/FileVersions.vue",
                    "body.set('expectedSecurityLevel', expectedSecurityLevel)",
                    "body.set('oldLevel', expectedSecurityLevel)", "version_level_client")

    def test_level_review_must_include_the_confirmed_original_level(self):
        self.mutate(check_contract.check, SPEC,
                    "required: [expectedCurrentVersionId, expectedSecurityLevel, operationId, targetLevel, reason]",
                    "required: [expectedCurrentVersionId, operationId, targetLevel, reason]", "expected_level")

    def test_expired_share_review_has_an_explicit_terminal_state(self):
        self.mutate(check_contract.check, "frontend/src/api/shareReviews.ts", "'CLOSED' | 'EXPIRED'",
                    "'CLOSED' | 'WAITING'", "enterprise_type_FileReview_status")

    def test_alert_details_match_the_aggregate_counter(self):
        self.mutate(check_contract.check, "frontend/src/api/workflow.ts", "downloadCount: number | null",
                    "downloadCount: string", "enterprise_type_SecurityAlert_downloadCount")

    def test_retention_deadline_must_not_be_treated_as_optional(self):
        self.mutate(check_contract.check, SPEC, "required: [expectedCurrentVersionId, revision, retentionUntil]",
                    "required: [expectedCurrentVersionId, revision]", "retention_revision")

    def test_file_approval_audit_id_must_reach_the_frontend(self):
        self.mutate(check_contract.check, "frontend/src/api/workflow.ts", "fileReviewId: string | null;",
                    "internalReview: string | null;", "audit_review_id")

    def test_receipt_must_follow_the_second_retention_check(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/ShareServiceImpl.java",
                    'checkRecipient(call, locked, "SHARE_REDEEM", checkedAt, true);',
                    'checkPasswordOnly();', "authorization_ShareServiceImpl_redeem")

    def test_file_review_must_check_conflicts_of_interest(self):
        self.mutate(check_architecture.check, JAVA + "service/FileReviewService.java",
                    "current.invitees().stream().anyMatch", "other.stream().anyMatch", "authorization_FileReviewService_lock")

    def test_upload_must_recheck_role_after_scan(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/FileServiceImpl.java",
                    '        access.requireUploadActor(call, "FILE_UPLOAD");', "        checkQuota();",
                    "authorization_FileServiceImpl_upload")

    def test_archive_must_end_pending_access(self):
        self.mutate(check_architecture.check, JAVA + "service/RetentionService.java",
                    "closure.end(job,plan.fileId(),", "finish(job,plan.fileId(),", "authorization_RetentionService_archive")

    def test_invitation_session_required(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/ShareServiceImpl.java",
                    "shares.validTicket(share.id(), call.actorId(), loginSession, credentials.digest(ticket), now)",
                    "true", "authorization_ShareServiceImpl_content")

    def test_citation_published_version(self):
        self.mutate(check_architecture.check, JAVA + "ai/campus/HutbKnowledgeStore.java",
                    "var current = currentPublished(document, version).orElseThrow(HutbKnowledgeStore::notFound);",
                    "var current = null;", "authorization_HutbKnowledgeStore_detail")

    def test_answer_rechecks_current_publication(self):
        self.mutate(check_architecture.check, JAVA + "ai/campus/HutbKnowledgeStore.java",
                    "var current = currentPublished(selected.id(), selected.versionId());",
                    "var current = null;", "authorization_HutbKnowledgeStore_answer")

    def test_direct_grant_java_type(self):
        self.mutate(check_contract.check, JAVA + "pojo/vo/AclView.java",
                    "List<String> permissions", "String permissions", "summary_acl_java_type")

    def test_summary_permission(self):
        self.mutate(check_architecture.check, JAVA + "service/FileAccessSummaryService.java",
                    "access.requireAclRead(call, file)", "null", "authorization_FileAccessSummaryService_read")

    def test_frontend_raw_request(self):
        self.mutate(check_architecture.check, SUMMARY, "function refresh() {",
                    "function refresh() {\n  window.fetch('/extra')", "frontend_request_MemberAccessSummary")

    def test_health_exception_is_limited(self):
        self.mutate(check_architecture.check, "frontend/src/api/health.ts", "credentials: 'omit'",
                    "credentials: 'include'", "health_target")


if __name__ == "__main__":
    unittest.main(verbosity=2)
