"""离线研究评测的边界检查。只在临时目录使用协议样例，不读取实验数据或加载模型。"""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import evaluate
import research_eval as ev
from prompt import LEVELS, messages


class MetricsTests(unittest.TestCase):
    def test_missing_class_and_abstention(self):
        actual = ["PUBLIC", "INTERNAL", "CONFIDENTIAL", "CONFIDENTIAL"]
        result = ev.score(["REVIEW", "RESTRICTED", "INTERNAL", "REVIEW"], actual)
        self.assertEqual(result["matrix"][2], [0, 1, 0, 0, 1])
        self.assertEqual(result["matrix"][3], [0] * 5)
        self.assertEqual(result["perLevel"]["RESTRICTED"]["precision"], 0)
        self.assertIsNone(result["perLevel"]["RESTRICTED"]["f1"])
        self.assertIsNone(result["perLevel"]["RESTRICTED"]["recall"])
        self.assertEqual(result["presentMacroF1"], 0)
        self.assertIsNone(result["macroF1"])
        self.assertEqual(result["coverage"], .5)
        self.assertEqual(result["sensitiveLowerRate"], .5)
        self.assertEqual(result["sensitiveReviewRate"], .5)
        self.assertIsNone(result["restrictedToConfidentialRate"])
        self.assertEqual(result["perLevel"]["PUBLIC"]["f1"], 0)
        with self.assertRaises(ValueError):
            evaluate.summary(actual, actual)

    def test_equivalent_to_formal_metrics_when_complete(self):
        actual = list(LEVELS) * 2
        guesses = list(LEVELS) + ["INTERNAL", "REVIEW", "PUBLIC", "CONFIDENTIAL"]
        out = ev.score(guesses, actual)
        for key, value in evaluate.summary(guesses, actual).items():
            self.assertEqual(out[key], value)
        self.assertEqual(out["presentMacroF1"], out["macroF1"])
        self.assertEqual(out["restrictedToConfidential"], 1)
        self.assertEqual(out["restrictedToConfidentialRate"], .5)
        self.assertEqual(out["sensitiveLower"], 1)

    def test_invalid_labels_and_empty_denominators(self):
        for predicted, actual in ((["INVALID"], ["PUBLIC"]), (["PUBLIC"], ["REVIEW"]),
                                  ([], []), (["PUBLIC"], ["PUBLIC", "INTERNAL"])):
            with self.assertRaises(ValueError):
                ev.score(predicted, actual)
        out = ev.score(["REVIEW"], ["INTERNAL"])
        for key in ("sensitiveLowerRate", "sensitiveReviewRate", "answeredAccuracy", "publicHigherRate"):
            self.assertIsNone(out[key])

    def test_single_training_level_is_not_a_logistic_model(self):
        out = ev.linear(["样例"], ["PUBLIC"], ["测试"], ["PUBLIC"])
        self.assertTrue(out["unavailable"])
        self.assertEqual(out["missingTrainLevels"], list(LEVELS[1:]))
        self.assertNotIn("matrix", out)


class ResearchTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.folder = self.root / "data/processed"
        self.folder.mkdir(parents=True)
        for part in ev.PARTS:
            self.write(part)
        self.model = self.root / "model"
        self.adapter = self.root / "adapters/research"
        self.meta = self.adapter / "experiment.json"
        self.report = self.root / "reports/evaluation.json"
        # 文件内容仅用于计算指纹。真实推理在工作流测试中替换为固定返回值。
        for directory, names in (
            (self.model, ("config.json", "tokenizer.json", "tokenizer_config.json",
                          "chat_template.jinja", "model.safetensors")),
            (self.adapter, ("adapter_config.json", "adapters.safetensors")),
        ):
            directory.mkdir(parents=True)
            for name in names:
                (directory / name).write_text(name, encoding="utf-8")
        self.record = dict(mode="research", reload=True, humanReviewed=False,
                           data=ev.fingerprint(self.folder, ev.FILES), model=ev.model_digest(self.model),
                           adapter=ev.adapter_digest(self.adapter))
        self.meta.write_text(json.dumps(self.record), encoding="utf-8")

    def write(self, part, **changes):
        rows = [dict(id=f"{part}{i}", group=f"g-{part}{i}", source="unit",
                     messages=messages(f"合成输入{part}{i}", topic))
                for i, topic in enumerate(("PUBLIC_NOTICE", "INTERNAL_GUIDE", "BUSINESS_RECORD"))]
        rows[0].update(changes)
        data = "".join(json.dumps(row) + "\n" for row in rows)
        (self.folder / (part + ".jsonl")).write_text(data, encoding="utf-8")

    def test_family_can_repeat_only_within_split(self):
        self.write("test", group="g-test1", extra=True)
        data, stats = ev.partitions(self.folder)
        self.assertEqual(stats["test"]["groups"], 2)
        self.assertEqual(stats["test"]["counts"]["RESTRICTED"], 0)
        self.assertEqual(data["test"][1], list(LEVELS[:3]))
        self.write("test", group="g-valid1")
        with self.assertRaises(ValueError):
            ev.partitions(self.folder)

    def test_reject_duplicates_within_and_across_splits(self):
        for part in ("test", "train"):
            self.write("test", id=part + "1")
            with self.assertRaises(ValueError):
                ev.partitions(self.folder)
            self.write("test", messages=messages(f"合成 输入{part.upper()}１", "BUSINESS_RECORD"))
            with self.assertRaises(ValueError):
                ev.partitions(self.folder)

    def test_reject_malformed_or_empty_rows(self):
        broken = messages("合成输入", "INTERNAL_GUIDE")
        broken[1]["role"] = "assistant"
        for changes in (dict(id=None), dict(group="  "), dict(source=""), dict(messages=broken),
                        dict(messages=[{}, {}]), dict(messages=messages(" ", "BUSINESS_RECORD"))):
            self.write("test", **changes)
            with self.assertRaises(ValueError):
                ev.partitions(self.folder)
        path = self.folder / "test.jsonl"
        for content in ("", "null", '{"id":"a","id":"b"}'):
            path.write_text(content, encoding="utf-8")
            with self.assertRaises(ValueError):
                ev.partitions(self.folder)

    def test_record_requires_research_and_boolean_flags(self):
        ev.validate(self.root, self.model, self.adapter)
        for change in (dict(mode="pilot"), dict(mode="formal"), dict(reload=False), dict(reload=1),
                       dict(humanReviewed=True), dict(humanReviewed=0), dict(humanReviewed=None)):
            self.meta.write_text(json.dumps(self.record | change), encoding="utf-8")
            with self.assertRaises(ValueError):
                ev.validate(self.root, self.model, self.adapter)
        del self.record["humanReviewed"]
        self.meta.write_text(json.dumps(self.record), encoding="utf-8")
        with self.assertRaises(ValueError):
            ev.validate(self.root, self.model, self.adapter)

    def test_every_partition_and_model_is_pinned(self):
        for path in [*(self.folder / name for name in ev.FILES),
                     self.model / "tokenizer.json", self.adapter / "adapters.safetensors"]:
            original = path.read_bytes()
            path.write_bytes(original + b" ")
            with self.assertRaises(ValueError):
                ev.validate(self.root, self.model, self.adapter)
            path.write_bytes(original)
        other = self.root / "adapters/other"
        self.adapter.rename(other)
        with self.assertRaises(ValueError):
            ev.validate(self.root, self.model, other)

    def test_reject_links_even_with_identical_content(self):
        alias = self.root / "alias"
        alias.symlink_to(self.root)
        with self.assertRaises(ValueError):
            ev.validate(alias, self.model, self.adapter)
        alias.unlink()
        for path in (self.folder / "test.jsonl", self.folder, self.folder.parent, self.meta, self.adapter,
                     self.model / "model.safetensors", self.model):
            target = path.rename(path.with_name("copy"))
            path.symlink_to(target)
            with self.assertRaises(ValueError):
                ev.validate(self.root, self.model, self.adapter)
            if path in (self.folder.parent, self.folder, self.folder / "test.jsonl"):
                with self.assertRaises(ValueError):
                    ev.partitions(self.folder)
            path.unlink()
            target.rename(path)
        self.report.parent.mkdir()
        self.report.symlink_to(self.root / "missing.json")
        with self.assertRaises(FileExistsError):
            ev.run(self.root, self.model, self.adapter)
        self.assertFalse((self.root / "missing.json").exists())

    def test_cli_binds_adapter_and_hides_private_errors(self):
        args = ["research_eval.py", "--root", str(self.root), "--model", str(self.model)]
        with patch("sys.argv", args), patch("os.umask"), patch("sys.stderr") as errors, \
                patch.object(ev, "run", side_effect=ValueError("合成敏感内容")) as run, self.assertRaises(SystemExit):
            ev.main()
        run.assert_called_once_with(self.root.resolve(), self.model, self.adapter.resolve())
        self.assertNotIn("合成敏感内容", str(errors.write.call_args_list))

    def test_workflow_with_inference_stubs(self):
        fake = {k: (["REVIEW"] * 3, {}) for k in ("A", "B", "AB")}
        with patch.object(ev, "java_groups", return_value=fake), patch.object(ev, "version", return_value="unit"), \
                patch.object(ev, "qwen", return_value=(LEVELS[:3], {}, 0)) as predict:
            result = ev.run(self.root, self.model, self.adapter)
            self.assertEqual([args.args[1] for args in predict.call_args_list], [None, self.adapter])
            methods = result["methods"]
            self.assertEqual(set(methods), {"A", "B", "AB", "C", "D", "E", "AB+D", "AB+E"})
            self.assertEqual(methods["C"]["missingTrainLevels"], ["RESTRICTED"])
            self.assertEqual(methods["E"]["presentMacroF1"], 1)
            self.assertIsNone(methods["AB+E"]["macroF1"])
            self.assertIs(result["humanReviewed"], False)
            output = self.report.read_text(encoding="utf-8")
            for private in ("合成输入", "g-valid1", "test0", str(self.root)):
                self.assertNotIn(private, output)
            with self.assertRaises(FileExistsError):
                ev.run(self.root, self.model, self.adapter)
            self.assertEqual(self.report.read_text(encoding="utf-8"), output)

    def test_drift_during_inference_never_publishes(self):
        def change(*_):
            self.write("valid", id="changed")
            return LEVELS[:3], {}, 0

        fake = {k: (["REVIEW"] * 3, {}) for k in ("A", "B", "AB")}
        with patch.object(ev, "java_groups", return_value=fake), patch.object(ev, "version", return_value="unit"), \
                patch.object(ev, "qwen", side_effect=change), self.assertRaises(ValueError):
            ev.run(self.root, self.model, self.adapter)
        self.assertFalse(self.report.exists())


if __name__ == "__main__":
    unittest.main()
