"""规则回归。模拟问题与证据仅在每项测试的临时目录中生成，不写入实际台账或测评留档。"""
from datetime import date
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import remediation as tool


# 用临时证据目录构造有效与无效台账，确保不能只凭自行填写的数量得出通过结论。
class RemediationTests(unittest.TestCase):
    # 每个用例单独准备文件，避免上一个场景的摘要和复测结果影响下一个场景。
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.proofs = self.base / "proofs"
        self.proofs.mkdir()
        self.ledger = json.loads(tool.LEDGER.read_text())
        self.application = self.ledger["application"]
        self.report = dict(kind="application_assessment", version="TEST-1", completedOn="2026-12-01",
                           assessor="TEST-A", automatedRef="TEST-AUTO", manualRef="TEST-MANUAL",
                           confirmed=dict(high=1, medium=1), findings=[
                               dict(id="APP-001", severity="high", basisRef="TEST-1", impactRef="TEST-2"),
                               dict(id="APP-002", severity="medium", basisRef="TEST-3", impactRef="TEST-4")])
        self.retest = dict(kind="application_retest", findingId="APP-001", fixedVersion="TEST-2",
                           fixRef="TEST-FIX", reviewer="TEST-R", retestedOn="2026-12-05",
                           evidenceRef="TEST-RETEST", result="passed")
        self.closure = dict(findingId="APP-001", status="closed", fixedOn="2026-12-03", fixedBy="TEST-D",
                            fixedVersion="TEST-2", fixRef="TEST-FIX", closedOn="2026-12-06")

    def proof(self, record):
        raw = json.dumps(record).encode()
        sha = hashlib.sha256(raw).hexdigest()
        (self.proofs / f"{sha}.json").write_bytes(raw)
        return sha

    def measure(self):
        self.application["assessmentSha256"] = self.proof(self.report)

    def close(self, **retest_changes):
        retest = dict(self.retest, assessmentSha256=self.application["assessmentSha256"])
        retest.update(retest_changes)
        self.application["closures"] = [dict(self.closure, retestSha256=self.proof(retest))]

    def rates(self):
        return tool.application_rates(self.application, self.proofs, date.fromisoformat(self.ledger["asOf"]))

    def test_current_archive_is_reproducible_but_not_a_pass(self):
        command = [sys.executable, "-B", tool.__file__, "--check"]
        run = subprocess.run(command, capture_output=True, check=True)
        record = json.loads(run.stdout)
        for level in ("high", "medium"):
            app = record["application"]["rates"][level]
            self.assertEqual(app["status"], "not_measured")
            self.assertIsNone(app["confirmed"])
            self.assertIsNone(app["closed"])
            self.assertIsNone(app["meetsTarget"])
            deps = record["dependencies"]["rates"][level]
            self.assertEqual(deps["status"], "not_applicable")
            self.assertEqual(deps["confirmed"], 0)
            self.assertIsNone(deps["meetsTarget"])
        self.assertEqual(record["engineering"], dict(rechecked=3, includedInRates=False))
        self.assertEqual(subprocess.run([*command, "--require-targets"], capture_output=True).returncode, 1)

    def test_no_findings_cannot_pass_even_with_report(self):
        self.report.update(confirmed=dict(high=0, medium=0), findings=[])
        self.measure()
        for row in self.rates().values():
            self.assertEqual(row["status"], "not_applicable")
            self.assertIsNone(row["ratePercent"])
            self.assertIsNone(row["meetsTarget"])

    def test_verified_closure_counts_only_its_own_severity(self):
        self.measure()
        self.close()
        rates = self.rates()
        self.assertEqual(rates["high"]["status"], "met")
        self.assertEqual(rates["high"]["ratePercent"], "100.00")
        self.assertEqual(rates["medium"]["status"], "below_target")
        self.assertEqual(rates["medium"]["confirmed"], 1)
        self.assertEqual(rates["medium"]["closed"], 0)

    # 用阈值附近的分数验证判断依据是实际比例，显示时的四舍五入不能改变结论。
    def test_thresholds_do_not_round_up(self):
        self.assertTrue(tool.rate(95, 20, 19)["meetsTarget"])
        for target, total, closed, shown in [(95, 100_000, 94_999, "94.99"), (100, 10**30, 10**30 - 1, "99.99")]:
            with self.subTest(target=target):
                row = tool.rate(target, total, closed)
                self.assertFalse(row["meetsTarget"])
                self.assertEqual(row["ratePercent"], shown)

    def test_bad_counts_are_not_percentages(self):
        for total, closed in [(0, 1), (-1, 0), (True, 1), (1, False), (3.0, 1), (None, 0)]:
            with self.subTest(total=total, closed=closed), self.assertRaises(tool.InvalidRecord):
                tool.rate(95, total, closed)

    def test_no_closures_without_assessment(self):
        self.close()
        with self.assertRaises(tool.InvalidRecord):
            self.rates()

    def test_denominator_is_controlled_by_assessment(self):
        for changes in [dict(confirmed=dict(high=0, medium=1)), dict(findings=[]), dict(manualRef=""),
                        dict(automatedRef="TEST-MANUAL"), dict(completedOn="2026-12-13")]:
            with self.subTest(changes=changes), self.assertRaises(tool.InvalidRecord):
                self.application["assessmentSha256"] = self.proof(dict(self.report, **changes))
                self.rates()

    def test_duplicate_unknown_or_engineering_finding_is_rejected(self):
        original = self.report["findings"][1]
        for changes in [dict(id="APP-001"), dict(severity="unrated"), dict(id="FIX-01"), dict(impactRef="")]:
            with self.subTest(changes=changes), self.assertRaises(tool.InvalidRecord):
                self.report["findings"][1] = dict(original, **changes)
                self.measure()
                self.rates()

    # 同一发现不能重复计入，缺失对应测评的问题也不能作为已关闭项。
    def test_no_double_count_or_orphaned_closure(self):
        self.measure()
        self.close()
        self.application["closures"] *= 2
        with self.assertRaises(tool.InvalidRecord):
            self.rates()
        self.closure["findingId"] = "APP-003"
        self.close(findingId="APP-003")
        with self.assertRaises(tool.InvalidRecord):
            self.rates()

    def test_missing_or_modified_retest_file_is_rejected(self):
        self.measure()
        self.close()
        row = self.application["closures"][0]
        file = self.proofs / (row["retestSha256"] + ".json")
        file.write_text("{}")
        with self.assertRaises(tool.InvalidRecord):
            self.rates()
        row["retestSha256"] = "0" * 64
        with self.assertRaises(tool.InvalidRecord):
            self.rates()

    # 只有独立、通过且能对应原问题的复测才可计入关闭数。
    def test_retest_must_be_independent_passed_and_linked(self):
        self.measure()
        for changes in [dict(result="failed"), dict(result="pending"), dict(reviewer="TEST-D"),
                        dict(evidenceRef=""), dict(assessmentSha256="0" * 64), dict(findingId="APP-002"),
                        dict(fixedVersion="TEST-3"), dict(fixRef="TEST-OTHER"),
                        dict(retestedOn="2026-12-02"), dict(retestedOn="2026-12-07")]:
            with self.subTest(changes=changes), self.assertRaises(tool.InvalidRecord):
                self.close(**changes)
                self.rates()

    def test_closures_need_all_fields_and_valid_dates(self):
        self.measure()
        for changes in [dict(status="risk_accepted"), dict(status="submitted"), dict(status="pending"),
                        dict(fixedOn="2026-11-20"), dict(closedOn="2026-12-13"), dict(closedOn="")]:
            with self.subTest(changes=changes), self.assertRaises(tool.InvalidRecord):
                self.close()
                self.application["closures"][0].update(changes)
                self.rates()
        self.close()
        del self.application["closures"][0]["retestSha256"]
        with self.assertRaises(tool.InvalidRecord):
            self.rates()

    def test_dependency_snapshot_must_be_complete_and_consistent(self):
        name = "dependencies-2026-12-12.json"
        real = json.loads((tool.EVIDENCE / name).read_bytes())
        for changes in [dict(jsonExitCode=1), dict(tableExitCode=False), dict(totalPackages=0),
                        dict(matchedRuntimeJarLibraries=0), dict(identicalFrontendLockfile=False),
                        dict(advisoryMatches=1), dict(scope={"npm": real["scope"]["npm"]})]:
            with self.subTest(keys=list(changes)), self.assertRaises(tool.InvalidRecord):
                self.verify_snapshot(name, dict(real, **changes))
        # 即使分项与汇总相符，命中一条公告也不能继续沿用零匹配口径。
        real["advisoryMatches"] = real["scope"]["npm"]["matches"] = 1
        with self.assertRaises(tool.InvalidRecord):
            self.verify_snapshot(name, real)

    def verify_snapshot(self, name, record):
        raw = json.dumps(record).encode()
        (self.base / name).write_bytes(raw)
        snapshot = dict(self.ledger["dependencySnapshot"], sha256=hashlib.sha256(raw).hexdigest())
        tool.dependency_rates(snapshot, self.base, date.fromisoformat(self.ledger["asOf"]))

    def test_duplicate_json_keys_stop_without_echoing_input(self):
        ledger = self.base / "duplicate.json"
        ledger.write_text('{"asOf":"TEST-PRIVATE","asOf":"2026-12-12"}')
        run = subprocess.run([sys.executable, "-B", tool.__file__, "--ledger", ledger], capture_output=True)
        self.assertEqual(run.returncode, 2)
        self.assertEqual(run.stdout, b"")
        self.assertNotIn(b"TEST-PRIVATE", run.stderr)
        self.assertNotIn(str(ledger).encode(), run.stderr)

    # 核对可留档的汇总不含评审过程中的详细信息。
    def test_valid_summary_does_not_contain_review_details(self):
        self.measure()
        self.close()
        ledger = self.base / "sample.json"
        ledger.write_text(json.dumps(self.ledger))
        public = json.dumps(tool.summarize(ledger))
        self.assertNotIn("TEST-", public)
        self.assertNotIn("APP-001", public)


if __name__ == "__main__":
    unittest.main()
