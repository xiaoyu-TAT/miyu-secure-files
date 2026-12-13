"""密屿隐私流程的离线演练。只使用下方内置合成样本，不接收文件、数据库或账号参数。

先读 request 和 review，再读恢复到隔离副本的 replay。末尾三组测试分别核对
主体与范围、按日归档复核、恢复时执行最新决定。输出仅含时间、范围和分组计数。
身份核验结果、处置审批和最新决定序号均为测试输入，不能供应用直接执行。
"""

import calendar
import json
import sys
import unittest
from dataclasses import dataclass, replace
from datetime import UTC, date, datetime, timedelta


@dataclass(frozen=True)
class Entry:
    """一份合成档案。主体编号只参与本地比对，不在查阅结果中返回。"""

    subject: int  # 所属主体的合成编号
    display: str  # 允许返回的展示内容
    restricted: bool = False  # 是否已限制查阅


def request(entry: Entry, actor: int | None, action: str, *,
            deletion_approved: bool = False, restriction: str | None = None):
    """actor 为已核验的本人编号。限制事由必须由运营方审查，不能从系统角色推断。"""
    if actor is None or actor != entry.subject:
        return "DENY", {}
    if action == "COPY" and not entry.restricted:
        return "COPY", {"display": entry.display}
    if action != "DELETE" or not deletion_approved:
        return "DENY", {}
    if restriction in ("LEGAL_MINIMUM", "TECHNICAL_LIMIT"):
        return "RESTRICT", {}
    if restriction is not None:
        return "REVIEW", {}
    return "ERASE", {}


def review(archive_day: date, today: date, category: str, *, hold: bool = False) -> str:
    """事件日和当前日均按 UTC 计算。日档中最后一条记录也须留足自然月。

    这里只验证六个月和三年的示例下限。遇到不存在的对应日取月末，满期次日
    才送复核。已冻结或期限未知时不放行，任何日期都不会触发自动清除。
    """
    if hold:
        return "HOLD"
    months = {"NETWORK": 6, "ASSESSMENT": 36, "EXTERNAL_PROCESSING": 36}.get(category)
    if months is None:
        return "POLICY_REQUIRED"
    year_add, index = divmod(archive_day.month - 1 + months, 12)
    year, month = archive_day.year + year_add, index + 1
    last_day = calendar.monthrange(year, month)[1]
    first_review = date(year, month, min(last_day, archive_day.day)) + timedelta(days=1)
    return "REVIEW" if today >= first_review else "KEEP"


# 恢复演练中独立于快照保存的处置决定，恢复前按序号逐一复核。
@dataclass(frozen=True)
class Decision:
    sequence: int  # 处置顺序，从 1 开始且必须连续
    object_id: int  # 快照中需要处理的档案编号
    subject: int  # 核对档案归属的主体编号
    action: str  # 处置动作，限制使用或清除


def replay(snapshot: dict[int, Entry], ledger: list[Decision], latest: int) -> dict[int, Entry]:
    """在工作副本重放独立台账。校验失败时抛错，不交付部分结果。

    序号从 1 连续增长，latest 源自独立的已知检查点。真实部署还须校验
    来源、签批和完整性。缺少某对象可表示它已被清理，不得从台账重建正文。
    """
    if latest != len(ledger):
        raise ValueError("CHECKPOINT")
    restored = snapshot.copy()
    for number, event in enumerate(ledger, 1):
        if event.sequence != number or event.action not in ("RESTRICT", "ERASE"):
            raise ValueError("DECISION")
        entry = restored.get(event.object_id)
        if entry is None:
            continue
        if entry.subject != event.subject:
            raise ValueError("SUBJECT")
        if event.action == "ERASE":
            del restored[event.object_id]
        else:
            restored[event.object_id] = replace(entry, restricted=True)
    return restored


# 检查主体身份、最少展示范围与删除审批是否分别生效。
class Rights(unittest.TestCase):
    sample = Entry(1, "合成甲")

    def test_minimum_projection(self):
        self.assertEqual(request(self.sample, 1, "COPY"), ("COPY", {"display": "合成甲"}))

    def test_unverified_and_other_subject(self):
        for actor in (None, 2):
            for action in ("COPY", "DELETE"):
                self.assertEqual(request(self.sample, actor, action, deletion_approved=True), ("DENY", {}))

    def test_no_implicit_approval(self):
        self.assertEqual(request(self.sample, 1, "DELETE"), ("DENY", {}))
        self.assertEqual(request(self.sample, 1, "OTHER", deletion_approved=True), ("DENY", {}))

    def test_decision_requires_reason_check(self):
        for basis, expected in ((None, "ERASE"), ("LEGAL_MINIMUM", "RESTRICT"),
                                ("TECHNICAL_LIMIT", "RESTRICT"), ("UNKNOWN", "REVIEW")):
            result = request(self.sample, 1, "DELETE", deletion_approved=True, restriction=basis)
            self.assertEqual(result, (expected, {}))


# 核对月末、闰年和冻结状态，满足期限只能进入复核。
class Retention(unittest.TestCase):
    def test_calendar_months_and_final_day(self):
        # 3 月至 9 月跨过多个 31 天月份，固定按 180 天会过早送审。
        day = date(2026, 3, 1)
        self.assertEqual(review(day, day + timedelta(days=180), "NETWORK"), "KEEP")
        self.assertEqual(review(day, date(2026, 9, 1), "NETWORK"), "KEEP")
        self.assertEqual(review(day, date(2026, 9, 2), "NETWORK"), "REVIEW")

    def test_month_end_and_leap_year(self):
        for year in (2024, 2025):
            day = date(year - 1, 8, 31)
            boundary = date(year, 3, 1)
            self.assertEqual(review(day, boundary - timedelta(days=1), "NETWORK"), "KEEP")
            self.assertEqual(review(day, boundary, "NETWORK"), "REVIEW")

    def test_processing_records(self):
        for kind in ("ASSESSMENT", "EXTERNAL_PROCESSING"):
            day = date(2020, 2, 29)
            self.assertEqual(review(day, date(2023, 2, 28), kind), "KEEP")
            self.assertEqual(review(day, date(2023, 3, 1), kind), "REVIEW")

    def test_hold_and_unconfirmed_policy(self):
        day, now = date(2020, 1, 1), date(2026, 12, 12)
        self.assertEqual(review(day, now, "NETWORK", hold=True), "HOLD")
        self.assertEqual(review(day, now, "BUSINESS_AUDIT"), "POLICY_REQUIRED")


# 验证恢复时重放最新决定，不能重新交付已清除或受限的资料。
class Recovery(unittest.TestCase):
    def setUp(self):
        self.old = {10: Entry(1, "合成甲"), 20: Entry(2, "合成乙"), 30: Entry(3, "合成丙")}
        self.ledger = []
        for key, actor, reason in ((10, 1, None), (20, 2, "LEGAL_MINIMUM")):
            action, _ = request(self.old[key], actor, "DELETE", deletion_approved=True, restriction=reason)
            self.ledger.append(Decision(len(self.ledger) + 1, key, actor, action))

    def test_erased_restricted_and_unaffected(self):
        result = replay(self.old, self.ledger, 2)
        self.assertNotIn(10, result)
        self.assertTrue(result[20].restricted)
        self.assertEqual(request(result[20], 2, "COPY"), ("DENY", {}))
        self.assertEqual(request(result[30], 3, "COPY"), ("COPY", {"display": "合成丙"}))
        self.assertEqual(replay(result, self.ledger, 2), result)
        self.assertFalse(self.old[20].restricted)
        self.assertIn(10, self.old)

    def test_restriction_lifts_only_after_new_approval(self):
        restricted = replay(self.old, self.ledger, 2)
        self.assertEqual(request(restricted[20], 2, "DELETE"), ("DENY", {}))
        action, _ = request(restricted[20], 2, "DELETE", deletion_approved=True)
        cleared = replay(self.old, self.ledger + [Decision(3, 20, 2, action)], 3)
        self.assertEqual(cleared, {30: self.old[30]})

    def test_incomplete_or_wrong_order(self):
        with self.assertRaisesRegex(ValueError, "CHECKPOINT"):
            replay(self.old, self.ledger[:1], 2)
        with self.assertRaisesRegex(ValueError, "DECISION"):
            replay(self.old, self.ledger[::-1], 2)

    def test_subject_conflict_or_unknown_decision(self):
        first, second = self.ledger
        with self.assertRaisesRegex(ValueError, "SUBJECT"):
            replay(self.old, [first, replace(second, subject=1)], 2)
        with self.assertRaisesRegex(ValueError, "DECISION"):
            replay(self.old, [first, replace(second, action="UNKNOWN")], 2)
        self.assertIn(10, self.old)


def main():
    """只发布各组汇总。测试缺失、跳过、错误或失败都使本次运行失败。"""
    if len(sys.argv) != 1:
        return 2
    groups = {}
    for group in (Rights, Retention, Recovery):
        result = unittest.TestResult()
        unittest.defaultTestLoader.loadTestsFromTestCase(group).run(result)
        groups[group.__name__] = {
            "tests": result.testsRun, "failed": len(result.failures), "errors": len(result.errors),
            "skipped": len(result.skipped),
            "passed": result.testsRun == 4 and result.wasSuccessful() and not result.skipped,
        }
    ok = all(row["passed"] for row in groups.values())
    print(json.dumps({
        "completedAt": datetime.now(UTC).isoformat(timespec="seconds"),
        "scope": "synthetic_in_memory_only", "groups": groups,
        "tests": sum(row["tests"] for row in groups.values()), "passed": ok,
    }, indent=2))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
