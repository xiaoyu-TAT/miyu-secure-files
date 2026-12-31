"""检查工程试跑与补充观察按家族隔离。"""
import unittest

from contrast import remaining
from prompt import messages
from report import origins, pilot_checks
from evaluate import OUTPUTS, summary


class ContrastTests(unittest.TestCase):
    def test_whole_group_exclusion(self):
        pool = [{"id": i, "group": i, "text": f"样例{i}"} for i in range(14)]
        pool[12]["group"] = 0
        pilot = [{"id": i, "group": i, "messages": messages(f"样例{i}", "PUBLIC_NOTICE")} for i in range(12)]
        self.assertEqual(remaining(pool, pilot[:10], pilot[10:]), ["样例13"])
        pool[0]["text"] += "改动"
        with self.assertRaises(ValueError):
            remaining(pool, pilot[:10], pilot[10:])

    def test_report_rejects_mismatched_splits_and_weights(self):
        trace = dict(model="base", adapter="pilot", data="pool", split="selected")
        score = dict(summary(["PUBLIC"]), timing={"medianMs": 1})
        check = dict(trace, pilot=True, labels=OUTPUTS, documents=1, before=score, after=score)
        metrics = summary(list(OUTPUTS[:4]), OUTPUTS[:4])
        test = dict(trace, syntheticOnly=True, documents=4,
                    methods={k: metrics for k in ("AB", "base", "pilot", "AB+base", "AB+pilot")})
        self.assertIn("低判风险", pilot_checks(trace, check, test))
        for key in ("split", "data", "model", "adapter", "documents"):
            with self.assertRaises(ValueError):
                pilot_checks(trace, check | {key: 2}, test)
        with self.assertRaises(ValueError):
            pilot_checks(trace, check, test | {"syntheticOnly": False})

    def test_only_aggregate_source_counts_for_the_same_batch(self):
        record = dict(selected={"bid": 1, "docfee": 2}, scanned={"bid": 3, "docfee": 4},
                      sha256="private-batch", groups=3)
        trace = dict(data="private-batch")
        data = dict(groups=3, documents=3)
        self.assertNotIn("private-batch", origins(record, trace, data))
        with self.assertRaises(ValueError):
            origins(record, trace, data | {"groups": 1})
