"""离线评测的合成边界检查。所有样例均在临时目录运行，不参与真实语料评测或学习。"""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import evaluate as ev
from prompt import messages
from report import combine, render


class EvaluationTests(unittest.TestCase):
    def test_review_remains_in_denominator(self):
        actual = list(ev.LEVELS) * 2
        guesses = ["INTERNAL", "INTERNAL", "PUBLIC", "CONFIDENTIAL",
                   "PUBLIC", ev.REVIEW, ev.REVIEW, "INTERNAL"]
        score = ev.summary(guesses, actual)
        self.assertEqual(score["matrix"][3], [0, 1, 1, 0, 0])
        self.assertEqual(score["accuracy"], 2 / 8)
        self.assertEqual(score["answeredAccuracy"], 2 / 6)
        self.assertEqual(score["coverage"], 6 / 8)
        self.assertEqual(score["sensitiveLowerRate"], 2 / 4)
        self.assertEqual(score["restrictedToConfidential"], 1)
        self.assertEqual(score["publicHigherRate"], .5)
        self.assertEqual(score["sensitiveReview"], 1)
        self.assertEqual(score["perLevel"]["RESTRICTED"]["f1"], 0)
        self.assertIsNone(score["perLevel"]["RESTRICTED"]["precision"])
        self.assertAlmostEqual(score["macroF1"], (.5 + .4) / 4)
        no_results = ev.summary([ev.REVIEW] * 4, ev.LEVELS)
        self.assertIsNone(no_results["answeredAccuracy"])
        self.assertEqual(no_results["macroF1"], 0)
        self.assertEqual(no_results["sensitiveLowerRate"], 0)
        self.assertEqual(no_results["sensitiveReview"], 2)

    def test_missing_any_class_or_invalid_count_is_not_a_result(self):
        for guesses, truths in [(["PUBLIC"], ["PUBLIC"]), (ev.LEVELS[:3], ev.LEVELS),
                                (["INVALID"] * 4, ev.LEVELS), ([], None)]:
            with self.assertRaises(ValueError):
                ev.summary(guesses, truths)
        with self.assertRaises(ValueError):
            ev.merge(["PUBLIC"], [])

    def test_timing_includes_abstentions(self):
        def timeout(_):
            raise TimeoutError

        answers, cost = ev.measure(["合成样例"], timeout)
        self.assertEqual(answers, [ev.REVIEW])
        self.assertEqual(cost["timeouts"], 1)
        self.assertIsNone(cost["warmMedianMs"])
        self.assertIsNone(cost["p95Ms"])
        self.assertEqual(ev.timing([k * 10**6 for k in range(1, 21)])["p95Ms"], 19)

    def test_pilot_runs_production_java_without_publishing_text_or_labels(self):
        # 检查多行及全角数字，确保 stdin 分帧、兼容规范化及较严格建议均正确。
        samples = ["展馆周末免费开放，欢迎市民通过官网报名参观。",
                   "合成标识\n１３８００００００００", "合成员工甲本月实发工资 12800 元。", "合成"]
        with TemporaryDirectory() as temp:
            root = Path(temp)
            path = root / "data/cleaned/pilot.jsonl"
            path.parent.mkdir(parents=True)
            path.write_text("".join(json.dumps(dict(text=text, id=f"id{i}", group=f"group{i}")) + "\n"
                                    for i, text in enumerate(samples)), encoding="utf-8")
            result = ev.experiment(root, True, None, None)
            self.assertEqual(result["methods"]["A"]["counts"]["CONFIDENTIAL"], 1)
            self.assertEqual(result["methods"]["B"]["counts"]["PUBLIC"], 1)
            self.assertEqual(result["methods"]["AB"]["counts"]["RESTRICTED"], 1)
            self.assertEqual(set(result["methods"]["AB"]), {"n", "counts", "coverage", "timing"})
            output = json.dumps(result, ensure_ascii=False) + render(result)
            for forbidden in ("合成标识", "id0", "group1", "accuracy", "准确率", "macroF1", "matrix"):
                self.assertNotIn(forbidden, output)
            with self.assertRaises(ValueError):
                ev.experiment(root, True, None, root)
            with self.assertRaises(ValueError):
                ev.experiment(root, False, None, None)
            with path.open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(dict(id="id0", text="重复", group="test")) + "\n")
            with self.assertRaises(ValueError):
                ev.read(path, True)

    def test_formal_scoring_and_explicit_limit_on_invalid_training(self):
        with TemporaryDirectory() as temp:
            path = Path(temp) / "test.jsonl"
            reasons = ["PUBLIC_NOTICE", "INTERNAL_GUIDE", "BUSINESS_RECORD", "BID_FLOOR"]
            samples = ["合成开放公示", "合成办事流程", "合成交易明细", "合成底价清单"]
            path.write_text("".join(json.dumps(dict(messages=messages(samples[i], reason),
                                                    id=f"id{i}", group=f"g{i}")) + "\n"
                                    for i, reason in enumerate(reasons)), encoding="utf-8")
            texts, labels, groups = ev.read(path, False)
            self.assertEqual(groups, 4)
            self.assertEqual(labels, list(ev.LEVELS))
            self.assertEqual(texts, samples)
            with self.assertRaises(ValueError):
                ev.logistic(texts[:2], labels[:2])
            predictions, _ = ev.measure(texts, ev.logistic(texts, labels))
            self.assertTrue(set(predictions) <= set(ev.LEVELS))
            fixture = {"pilot": False, "documents": 4, "groups": 4, "startedUtc": "2026-01-01",
                       "medianChars": 8, "maxChars": 10, "parseMs": 1, "pythonPeakRssMiB": 0,
                       "rows": ev.LEVELS, "columns": ev.OUTPUTS,
                       "methods": {"C": ev.summary([ev.REVIEW] * 4, labels)}}
            self.assertIn("混淆矩阵", render(fixture))

    def test_loss_chart_rejects_other_experiments(self):
        # 纯排版夹具，校验横轴按更新步数落点，训练和验证采样间隔不同。
        data = {"pilot": True, "documents": 2, "groups": 2, "startedUtc": "2026-01-01",
                "medianChars": 8, "maxChars": 10, "parseMs": 1, "pythonPeakRssMiB": 0,
                "rows": ev.LEVELS, "columns": ev.OUTPUTS, "data": "batch", "model": "base",
                "methods": {"D": ev.summary(["PUBLIC", ev.REVIEW])}}
        trace = {"mode": "pilot", "data": "batch", "model": "base", "reload": True, "steps": 3,
                 "train_count": 3, "valid_count": 1, "selected_step": 3, "train_seconds": 2, "peak_gb": 1.2,
                 "train": [{"iteration": 1, "train_loss": 1.0}, {"iteration": 3, "train_loss": .9}],
                 "validation": [{"iteration": 0, "val_loss": 1.1}, {"iteration": 3, "val_loss": .95}]}
        html = combine(data, trace, "pilot")
        self.assertEqual(html.count("<polyline "), 2)
        self.assertEqual(html.count("<circle "), 4)
        self.assertIn("0.9500", html)
        for change in ({"mode": "formal"}, {"data": "other"}, {"model": "other"},
                       {"reload": False}, {"steps": 0}, {"validation": []}):
            with self.assertRaises(ValueError):
                combine(data, {**trace, **change}, "pilot")

    def test_existing_formal_result_is_protected(self):
        with TemporaryDirectory() as temp:
            report = Path(temp) / "reports/evaluation.json"
            report.parent.mkdir()
            report.write_text("{}", encoding="utf-8")
            with patch("sys.argv", ["evaluate.py", "--root", temp]), patch("sys.stderr"), \
                    patch("os.umask"), \
                    patch.object(ev, "experiment") as run, self.assertRaises(SystemExit):
                ev.main()
            run.assert_not_called()
            self.assertEqual(report.read_text(encoding="utf-8"), "{}")


if __name__ == "__main__":
    unittest.main()
