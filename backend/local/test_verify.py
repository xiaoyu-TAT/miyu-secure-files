"""统一入口负例。直接构造子进程返回值，不访问数据库或依赖网络。"""
import json
import subprocess
import unittest
from unittest.mock import patch

import verify


class RunnerTests(unittest.TestCase):
    def test_full_contains_all_local_groups(self):
        names = [s.name for s in verify.plan("full")]
        self.assertEqual(len(names), len(set(names)))
        for group in verify.MODES:
            self.assertTrue({s.name for s in verify.plan(group)}.issubset(names))
        self.assertTrue({"backend", "workspace", "catalog", "model", "flow", "journey", "online",
                         "observer", "scan-transport", "mock-xlsx-comparison"}.issubset(names))

    def test_quick_has_no_service_dependency(self):
        self.assertFalse(any(set(s.needs) & {"docker", "clam", "model", "firefox"}
                             for s in verify.plan("quick")))

    def test_nonzero_never_becomes_success(self):
        failed = subprocess.CompletedProcess([], 1, b"private", b"sensitive")
        with patch.object(verify, "run", return_value=failed):
            row = verify.execute(verify.Step("contract", ["false"]), {}, {}, False)
        self.assertEqual(row["status"], "failed")
        self.assertNotIn("sensitive", json.dumps(row))
        self.assertNotIn("private", json.dumps(row))

    def test_prerequisites_and_dependencies(self):
        with patch.object(verify, "run") as run:
            step = verify.Step("workspace", [], ("firefox",), ("build",))
            self.assertEqual(verify.execute(step, {"build": "failed"}, {}, False)["status"], "skipped")
            self.assertEqual(verify.execute(step, {"build": "passed"}, {"firefox": False}, False)["status"],
                             "unavailable")
            run.assert_not_called()

    def test_incomplete_proofs(self):
        for name in ("contract", "backend", "workspace", "catalog", "flow", "observer", "unittest-runner"):
            with self.subTest(name=name), patch.object(verify, "run", return_value=
                    subprocess.CompletedProcess([], 0, b"{}", b"")):
                self.assertEqual(verify.execute(verify.Step(name, ["stub"]), {}, {}, False)["status"], "failed")

    def test_false_positive_markers(self):
        # 子脚本异常地以零退出时，失败文案、首个子场景或空统计都不能替代整轮证据。
        for name, output in (
                ("mock-homepage", "未通过"),
                ("mock-sharing-knowledge", "分享控件通过：第一项"),
                ("mock-role-workspaces", "HTTP 五岗位预览、图表切换和健康检查通过"),
                ("workspace", "失败 prepare\n失败 verify"),
                ("architecture", '{"javaSources":0,"serviceMethods":0,"permissionEntries":0}')):
            with self.subTest(name=name), self.assertRaises(ValueError):
                verify.proof(name, subprocess.CompletedProcess([], 0, output.encode(), b""))

    def test_expected_markers(self):
        for name, output in (("catalog", "校园目录通过 catalog\n校园目录通过 knowledge"),
                             ("workspace", "工作台演练通过 prepare\n工作台演练通过 verify"),
                             ("mock-xlsx-comparison", "Firefox 表格核对通过。")):
            with self.subTest(name=name):
                self.assertTrue(verify.proof(name, subprocess.CompletedProcess([], 0, output.encode(), b"")))

    def test_exit_codes(self):
        for statuses, expected in ((["passed"], 0), (["failed", "unavailable"], 1),
                                   (["skipped"], 1), (["unavailable", "skipped"], 2), ([], 1)):
            self.assertEqual(verify.exit_code(statuses), expected)


if __name__ == "__main__":
    unittest.main()
