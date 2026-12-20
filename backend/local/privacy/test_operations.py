"""本机运营专项入口。运行 python3 -IB backend/local/privacy/test_operations.py。

每个方法独立创建并回收临时卷内的文件。按测试名和现场观察值输出脱敏统计。
不接受路径或账号参数，任一失败、缺失、跳过或临时目录未回收均返回非零。
"""

import hashlib
import json
import sqlite3
import sys
import unittest
from contextlib import closing
from datetime import UTC, date, datetime, timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import operations as ops


class Scenario(unittest.TestCase):
    """先进入私有工作区，退出上下文后才允许登记成功。"""

    def setUp(self):
        self.observed = {}
        self.root, self.db = self.enterContext(ops.workspace())


class Rights(Scenario):
    def test_unverified_and_other_subject(self):
        for actor in (None, 2):
            for action in ("COPY", "DELETE", "CORRECT"):
                self.assertEqual(ops.handle(self.db, 1, actor, action, approved=True, correction="更新"),
                                 ("DENY", {}))
        count = self.db.execute("SELECT COUNT(*) FROM ops.tickets WHERE status='DENY' AND resolved IS NOT NULL").fetchone()[0]
        self.assertEqual(count, 6)
        self.assertEqual(ops.decisions(self.db)[0], [])
        self.observed["deniedTickets"] = count

    def test_correct_and_reread(self):
        self.assertEqual(ops.handle(self.db, 1, 1, "COPY"), ("COPY", {"display": "合成档案1"}))
        self.assertEqual(ops.handle(self.db, 1, 1, "CORRECT", approved=True, correction="已更正"),
                         ("CORRECT", {}))
        self.assertEqual(ops.handle(self.db, 1, 1, "COPY"), ("COPY", {"display": "已更正"}))
        with closing(sqlite3.connect(self.root / "records.db")) as check:
            copies = check.execute("SELECT kind,display_name FROM copies WHERE id=1 ORDER BY kind").fetchall()
            self.assertEqual(copies, [("CACHE", "已更正"), ("INDEX", "已更正")])
        self.observed["correctedCopies"] = len(copies)

    def test_pending_and_invalid_requests(self):
        for action in ("CORRECT", "DELETE", "UNSUPPORTED"):
            self.assertEqual(ops.handle(self.db, 1, 1, action), ("DENY", {}))
        self.assertEqual(ops.handle(self.db, 1, 1, "CORRECT", approved=True, correction=" "), ("DENY", {}))
        self.assertEqual(ops.handle(self.db, 1, 1, "DELETE", approved=True, restriction="UNKNOWN"),
                         ("REVIEW", {}))
        self.assertEqual(self.db.execute("SELECT status FROM ops.tickets WHERE resolved IS NULL").fetchall(),
                         [("REVIEW",)])
        self.assertEqual(ops.decisions(self.db)[0], [])
        self.observed["openReview"] = 1

    def test_erasure_and_freeze(self):
        self.assertEqual(ops.handle(self.db, 1, 1, "DELETE", approved=True), ("ERASE", {}))
        self.assertEqual(ops.handle(self.db, 2, 2, "DELETE", approved=True, restriction="LEGAL_MINIMUM"),
                         ("RESTRICT", {}))
        self.assertEqual(ops.handle(self.db, 3, 3, "DELETE", approved=True, restriction="TECHNICAL_LIMIT"),
                         ("RESTRICT", {}))
        for actor in range(1, 4):
            for action in ("COPY", "CORRECT", "DELETE"):
                self.assertEqual(ops.handle(self.db, actor, actor, action, approved=True, correction="更新"),
                                 ("DENY", {}))
        self.assertEqual(self.db.execute("SELECT id,restricted FROM accounts ORDER BY id").fetchall(),
                         [(2, 1), (3, 1), (4, 0)])
        self.assertEqual(self.db.execute("SELECT id FROM copies").fetchall(), [(4,), (4,)])
        self.observed.update(erased=1, restricted=2, derivedRemoved=6, unaffected=1)


class Restore(Scenario):
    def setUp(self):
        super().setUp()
        self.source = ops.snapshot(self.root, self.db)
        ops.handle(self.db, 1, 1, "CORRECT", approved=True, correction="先更正")
        ops.handle(self.db, 1, 1, "DELETE", approved=True)
        ops.handle(self.db, 2, 2, "DELETE", approved=True, restriction="LEGAL_MINIMUM")
        ops.handle(self.db, 3, 3, "CORRECT", approved=True, correction="更正保留")
        self.digest = ops.decisions(self.db)[2]

    def test_replay_before_release(self):
        # 原始备份仍有四份可用样本。更正后又删除的主体不再出现在更正字典中。
        with closing(sqlite3.connect(self.root / "old.db")) as before:
            self.assertEqual(before.execute("SELECT COUNT(*) FROM accounts WHERE restricted=0").fetchone(), (4,))
        self.assertEqual(ops.decisions(self.db)[1], {3: "更正保留"})
        applied = ops.restore(self.root, self.db, self.source, self.digest)
        self.assertEqual(applied, 4)
        with closing(sqlite3.connect(self.root / "ready.db")) as check:
            rows = check.execute("SELECT * FROM accounts ORDER BY id").fetchall()
            self.assertEqual(rows, [(2, "合成档案2", 1), (3, "更正保留", 0), (4, "合成档案4", 0)])
            self.assertEqual(check.execute("SELECT DISTINCT id FROM copies ORDER BY id").fetchall(), [(3,), (4,)])
        self.observed.update(decisions=applied, restoredRows=len(rows), erasedReappeared=0, restrictedVisible=0)

    def test_stale_checkpoint(self):
        with self.db:
            self.db.execute("DELETE FROM ops.decisions WHERE seq=4")
        with self.assertRaisesRegex(ValueError, "CHECKPOINT"):
            ops.restore(self.root, self.db, self.source, self.digest)
        self.assertFalse((self.root / "ready.db").exists())

    def test_missing_middle_decision(self):
        with self.db:
            self.db.execute("DELETE FROM ops.decisions WHERE seq=2")
        with self.assertRaisesRegex(ValueError, "DECISION"):
            ops.restore(self.root, self.db, self.source, ops.decisions(self.db)[2])
        self.assertFalse((self.root / "ready.db").exists())

    def test_wrong_subject(self):
        with self.db:
            self.db.execute("UPDATE ops.decisions SET subject=99 WHERE seq=4")
        with self.assertRaisesRegex(ValueError, "SUBJECT"):
            ops.restore(self.root, self.db, self.source, ops.decisions(self.db)[2])
        self.assertFalse((self.root / "ready.db").exists())

    def test_divergent_copy(self):
        with self.db:
            self.db.execute("DELETE FROM copies WHERE id=4 AND kind='CACHE'")
        with self.assertRaisesRegex(ValueError, "DIVERGED"):
            ops.restore(self.root, self.db, self.source, self.digest)
        self.assertFalse((self.root / "ready.db").exists())

    def test_unmatched_snapshot(self):
        with self.assertRaisesRegex(ValueError, "SNAPSHOT"):
            ops.restore(self.root, self.db, "wrong", self.digest)
        self.assertFalse((self.root / "ready.db").exists())


class Retention(Scenario):
    def test_window_and_samples(self):
        manifest = ops.archives(self.root)
        rows = ops.verify_archive(self.root, manifest)
        self.assertEqual((len(manifest), rows), (185, 370))
        # 全量比对后单独回读窗口头尾和中间日，便于复验抽样依据。
        days = [ops.DAYS[i] for i in (0, 92, -1)]
        for day in days:
            raw = (self.root / "daily" / f"{day}.tsv").read_bytes()
            self.assertEqual(hashlib.sha256(raw).hexdigest(), manifest[day])
        self.observed.update(days=len(manifest), rows=rows, samples=[d.isoformat() for d in days])

    def test_month_boundary_no_auto_purge(self):
        ops.archives(self.root)
        for first, due in ((ops.FIRST, ops.LAST), (date(2023, 8, 31), date(2024, 2, 29))):
            next_day = due + timedelta(days=1)
            self.assertEqual(ops.review(first, due, "NETWORK"), "KEEP")
            self.assertEqual(ops.review(first, next_day, "NETWORK"), "REVIEW")
            self.assertEqual(ops.review(first, next_day, "NETWORK", hold=True), "HOLD")
        self.assertEqual(ops.review(ops.FIRST, ops.LAST, "BUSINESS_AUDIT"), "POLICY_REQUIRED")
        self.assertEqual(len(list((self.root / "daily").glob("*.tsv"))), 185)
        self.observed.update(reviewFrom="2026-09-02", deleted=0)

    def test_day_count_and_digest(self):
        manifest = ops.archives(self.root)
        file = self.root / "daily" / f"{ops.FIRST}.tsv"
        raw = file.read_bytes()
        file.write_bytes(raw.splitlines(keepends=True)[0])
        with self.assertRaisesRegex(ValueError, "COUNT"):
            ops.verify_archive(self.root, manifest)
        file.write_bytes(raw.replace(b"23:59:59", b"23:58:59"))
        with self.assertRaisesRegex(ValueError, "DIGEST"):
            ops.verify_archive(self.root, manifest)

    def test_absent_manifest_day(self):
        manifest = ops.archives(self.root)
        del manifest[ops.LAST]
        with self.assertRaisesRegex(ValueError, "CATALOG"):
            ops.verify_archive(self.root, manifest)


class Response(Scenario):
    def setUp(self):
        super().setUp()
        self.manifest = ops.archives(self.root)
        self.day = f"{ops.DAYS[92]}.tsv"
        (self.root / "daily" / self.day).unlink()
        with self.assertRaisesRegex(ValueError, "GAP"):
            ops.verify_archive(self.root, self.manifest)

    def phases(self):
        return [item[0] for item in self.db.execute("SELECT phase FROM ops.events ORDER BY seq")]

    def test_gap_recovered_and_reviewed(self):
        count = ops.respond(self.root, self.db, self.manifest)
        self.assertEqual(count, 370)
        self.assertEqual(self.phases(), ["DETECTED", "HOLD", "REPORT_DECISION_DRILL_ONLY",
                                         "RESTORED", "RECHECKED", "REVIEW_DAILY_RECONCILIATION", "CLOSED"])
        self.assertEqual(self.db.execute("SELECT role FROM ops.events WHERE phase IN ('RESTORED','CLOSED') ORDER BY seq")
                         .fetchall(), [("OPERATOR",), ("REVIEWER",)])
        self.observed.update(phases=self.phases(), rechecked=count)

    def test_bad_replica_stops_before_restore(self):
        (self.root / "replica" / self.day).write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "REPLICA"):
            ops.respond(self.root, self.db, self.manifest)
        self.assertNotIn("RESTORED", self.phases())
        self.assertNotIn("CLOSED", self.phases())
        self.observed.update(lastPhase=self.phases()[-1], closed=False)

    def test_failed_review_prevents_closure(self):
        (self.root / "daily" / f"{ops.LAST}.tsv").write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "COUNT"):
            ops.respond(self.root, self.db, self.manifest)
        self.assertEqual(self.phases()[-1], "RESTORED")
        self.assertNotIn("CLOSED", self.phases())
        self.observed.update(lastPhase=self.phases()[-1], closed=False)


class Reporting(Scenario):
    def test_operator_cards_across_midnight(self):
        # 合成获知时刻刻意放在深夜。三张卡与上述缺档场景相互独立。
        start = datetime.fromisoformat("2026-04-01T23:45:00+08:00")
        for kind, level, targets, expected in (
            ("CII", "较大", ("PROTECTION", "POLICE"), "00:45"),
            ("CENTRAL", "重大", ("DEPARTMENT",), "01:45"),
            ("OTHER", "特别重大", ("PROVINCIAL",), "03:45"),
        ):
            recipients, deadline = ops.initial_report(start, kind, level)
            self.assertEqual(recipients, targets)
            self.assertEqual(deadline.isoformat(), f"2026-04-02T{expected}:00+08:00")
            self.observed[kind] = {"targetGroups": recipients, "deadline": deadline.isoformat()}

    def test_uncertain_report_escalated(self):
        for operator, level, moment in (
            ("UNKNOWN", "较大", datetime(2026, 4, 1, tzinfo=UTC)),
            ("OTHER", "待研判", datetime(2026, 4, 1, tzinfo=UTC)),
            ("CENTRAL", "重大", datetime(2026, 4, 1)),
        ):
            with self.assertRaisesRegex(ValueError, "NEEDS_REVIEW"):
                ops.initial_report(moment, operator, level)
        self.observed["needsReview"] = 3


def main():
    """只发布通过的观察值，失败不输出本地异常和路径。测试发现另可用于临时诊断。"""
    if len(sys.argv) != 1:
        return 2
    groups = {}
    passed = failed = errors = skipped = 0
    for cls, target in ((Rights, 4), (Restore, 6), (Retention, 4), (Response, 3), (Reporting, 2)):
        cases = {}
        for case in unittest.defaultTestLoader.loadTestsFromTestCase(cls):
            result = unittest.TestResult()
            case.run(result)
            ok = result.testsRun == 1 and result.wasSuccessful() and not result.skipped
            passed += int(ok)
            failed += len(result.failures)
            errors += len(result.errors)
            skipped += len(result.skipped)
            cases[case.id().split(".")[-1]] = dict(passed=ok, observed=case.observed if ok else {})
        groups[cls.__name__] = dict(expected=target, cases=cases)
    total = sum(g["expected"] for g in groups.values())
    success = passed == total and all(len(g["cases"]) == g["expected"] for g in groups.values())
    scripts = {name: hashlib.sha256((HERE / name).read_bytes()).hexdigest()
               for name in ("drill.py", "operations.py", "test_operations.py")}
    print(json.dumps(dict(completedAt=datetime.now(UTC).isoformat(timespec="seconds"),
                          scope="synthetic_temporary_sqlite_and_tsv_only", python=sys.version.split()[0],
                          sqlite=sqlite3.sqlite_version, sourceSha256=scripts,
                          calendar="simulated_utc", liveRetentionVerified=False, realUsers=False,
                          notificationsSent=0, groups=groups, total=total, passed=passed, failed=failed,
                          errors=errors, skipped=skipped, ok=success), indent=2))
    return 0 if success else 1


if __name__ == "__main__":
    sys.exit(main())
