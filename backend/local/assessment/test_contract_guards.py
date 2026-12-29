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

    def test_extra_delivery_endpoint(self):
        self.mutate(check_architecture.check, JAVA + "controller/FileController.java",
                    '    @GetMapping("/file-capabilities")',
                    '    @GetMapping("/extra")\n    byte[] extra() { return new byte[0]; }\n    @GetMapping("/file-capabilities")',
                    "unregistered_delivery_FileController")

    def test_direct_permission_must_precede_read(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/FileServiceImpl.java",
                    "var rights = access.checkRead(call, caller, file, action, download, time.now());",
                    "var rights = null; // access.checkRead(", "authorization_FileServiceImpl_readContent")

    def test_invitation_session_required(self):
        self.mutate(check_architecture.check, JAVA + "service/impl/ShareServiceImpl.java",
                    "shares.validTicket(share.id(), call.actorId(), loginSession, digest(ticket), now)",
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
