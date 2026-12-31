"""统一入口负例。直接构造子进程返回值，不访问数据库或依赖网络。"""
import json
from pathlib import Path
import shutil
import tempfile
import subprocess
import unittest
from unittest.mock import patch

import verify


class InstanceSelectionTests(unittest.TestCase):
    """只在临时目录放入占位文件，检查普通入口、既有企业实例与隔离验证的选择顺序。"""

    def test_primary_does_not_capture_an_ephemeral_database(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            script = root / "backend/local/mysql/instance.sh"
            script.parent.mkdir(parents=True)
            shutil.copyfile(Path(__file__).parent / "mysql/instance.sh", script)
            state = root / "backend/.local/enterprise"
            (state / "https").mkdir(parents=True)
            (state / "files").mkdir()
            command = ('set -eu; source "$1"; '
                       'echo "${MIYU_COMPOSE_PROJECT:-default}|${MIYU_DB_PORT:-default}|'
                       '${MIYU_FILE_STORAGE_DIRECTORY:-default}|${MIYU_SEED_DEMO_ACCOUNTS:-default}"')

            def select(**env):
                return subprocess.run(["/bin/bash", "-c", command, "probe", str(script)],
                                      env=dict(PATH="/bin:/usr/bin", **env), text=True, capture_output=True)

            self.assertEqual(select().stdout.strip(), "default|default|default|default")
            (state.parent / "enterprise.primary").touch()
            self.assertNotEqual(select().returncode, 0)
            # 即使主库需要修复，也不能改变合成演练的随机库名和端口。
            isolated = select(MIYU_COMPOSE_PROJECT="miyu-recovery-probe", MIYU_DB_PORT="0",
                              MIYU_LOCAL_STATE_DIRECTORY=str(root / "independent"))
            self.assertEqual(isolated.stdout.strip(), "miyu-recovery-probe|0|default|default")
            for name in ["mysql.env", "https/runtime.env", "https/demo.env", "https/ca.pem",
                         "https/server.pem", "https/server.key"]:
                (state / name).write_text("placeholder")
            self.assertEqual(select().stdout.strip(), f"miyu-enterprise|15406|{state}/files|false")
            self.assertNotEqual(select(MIYU_DB_PORT="13306").returncode, 0)
            self.assertNotEqual(select(MIYU_COMPOSE_PROJECT="miyu-local").returncode, 0)
            (state / "https/runtime.env").unlink()
            self.assertNotEqual(select().returncode, 0)


class RunnerTests(unittest.TestCase):
    def test_must_observe_both_status_classes_per_operation(self):
        routes = {"readOne", "readTwo"}
        positive = {"readOne": {"200": 1}, "readTwo": {"201": 2}}
        negative = {"readOne": {"410": 1}, "readTwo": {"403": 1}}
        self.assertEqual(verify.operation_coverage(routes, positive, negative), {"implemented": 2, "both": 2})
        for invalid in ({"readOne": {"410": 1}, "OTHER": {"403": 1}},
                        {"readOne": {"410": 1}, "readTwo": {"503": 1}},
                        {"readOne": {"410": 1}, "readTwo": {"403": 0}},
                        {"readOne": {"410": 1}, "readTwo": {"403": True}},
                        {**negative, "extra": {"200": 1, "403": 1}}):
            with self.subTest(sample=invalid), self.assertRaises(ValueError):
                verify.operation_coverage(routes, positive, invalid)

    def test_model_http_success_requires_real_inference(self):
        # 同样是 HTTP 200，降级响应、少一次调用、明文和重复调用均不得计入真实模型成功。
        load = dict(operation="LOAD_FIXTURE", method="GET", http=200, business="SUCCESS", tls="TLSv1.3")
        suggest = dict(load, operation="CLASSIFICATION_SUGGESTION", method="POST", business="AVAILABLE")
        model = dict(source="LOCAL_MODEL", status="AVAILABLE", suggestedSecurityLevel="PUBLIC")
        def sample(calls, **changes):
            return verify.classification_sample(dict(classification=dict(model, **changes), steps=[dict(calls=calls)]))
        self.assertEqual(sample([load, suggest]), {"loadLocalClassificationFixture": {"200": 1},
                                                 "suggestFileClassification": {"200": 1}})
        for cases in ([load], [suggest], [load, load, suggest], [load, dict(suggest, tls=None)],
                      [dict(load, http=400), suggest], [load, dict(suggest, method="GET")],
                      [load, dict(suggest, business="UNAVAILABLE")]):
            with self.assertRaises(ValueError):
                sample(cases)
        for changes in ({"source": "MOCK"}, {"status": "UNAVAILABLE"}, {"suggestedSecurityLevel": None}):
            with self.assertRaises(ValueError):
                sample([load, suggest], **changes)

    def test_full_contains_all_local_groups(self):
        names = [s.name for s in verify.plan("full")]
        self.assertEqual(len(names), len(set(names)))
        for group in verify.MODES:
            self.assertTrue({s.name for s in verify.plan(group)}.issubset(names))
        self.assertTrue({"backend", "workspace", "catalog", "model", "flow", "journey", "online",
                         "observer", "scan-transport", "mock-xlsx-comparison",
                         "mock-share-confirmation", "mock-history-check", "mock-request-notices", "upgrade",
                         "mock-level-advice", "mock-audit-reviews", "mock-file-reviews", "mock-governance",
                         "mock-invitations", "level-evaluation", "minio", "gateway", "gateway-minio",
                         "enterprise-browser", "unittest-launch", "unittest-enterprise", "hybrid",
                         "dify-lifecycle", "enterprise-cold", "mock-enterprise-search", "mock-disposal", "mock-ai-reviews"}.issubset(names))

    def test_cold_start_must_enable_the_second_workflow_and_clean_it(self):
        def prove(dify, cleaned, accounts=5):
            obj = dict(phases=[dict(dify=value, asset=True, guest=401, health="UP", store=True)
                               for value in (False, dify)], reused=True, enterpriseAccounts=accounts, cleaned=cleaned,
                       repeatedEntry=verify.sys.platform == "darwin")
            return verify.proof("enterprise-cold", subprocess.CompletedProcess([], 0, json.dumps(obj).encode(), b""))

        self.assertTrue(prove(True, True)["cleaned"])
        with self.assertRaises(ValueError):
            prove(True, True, 4)
        for dify, cleaned in [(False, True), (True, False), (1, True)]:
            with self.assertRaises(ValueError):
                prove(dify, cleaned)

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
                ("mock-request-notices", "站内交接分页与输入核对通过"),
                ("mock-sharing-knowledge", "分享控件通过：第一项"),
                ("mock-role-workspaces", "HTTP 五岗位预览、图表切换和健康检查通过"),
                ("workspace", "失败 prepare\n失败 verify"),
                ("enterprise-browser", "企业协作演练未通过 enterprise"),
                ("mock-invitations", "未通过站内邀请与机密审批通过"),
                ("architecture", '{"javaSources":0,"serviceMethods":0,"permissionEntries":0}')):
            with self.subTest(name=name), self.assertRaises(ValueError):
                verify.proof(name, subprocess.CompletedProcess([], 0, output.encode(), b""))

    def test_expected_markers(self):
        for name, output in (("catalog", "校园目录通过 catalog\n校园目录通过 knowledge"),
                             ("workspace", "工作台演练通过 prepare\n工作台演练通过 verify"),
                             ("mock-request-notices", "站内交接分页与输入核对通过\n站内交接冲突与结果核对通过"),
                             ("mock-xlsx-comparison", "Firefox 表格核对通过。")):
            with self.subTest(name=name):
                self.assertTrue(verify.proof(name, subprocess.CompletedProcess([], 0, output.encode(), b"")))

    def test_exit_codes(self):
        for statuses, expected in ((["passed"], 0), (["failed", "unavailable"], 1),
                                   (["skipped"], 1), (["unavailable", "skipped"], 2), ([], 1)):
            self.assertEqual(verify.exit_code(statuses), expected)


if __name__ == "__main__":
    unittest.main()
