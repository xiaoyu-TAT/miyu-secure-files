"""只用临时合成表验证分组、来源限制与防止误用，绝不执行模型训练。"""
import csv
import json
from pathlib import Path
import random
import string
from tempfile import TemporaryDirectory
import unittest

from dataset import FIELDS, lines, private_root, read_review, split, verify_adapter, verify_formal
from prompt import LEVELS, TOPICS
from dataset import verify_serving_adapter
from unittest.mock import patch


class DatasetTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.sheet = self.root / "data/labeled/review.tsv"
        self.sheet.parent.mkdir(parents=True)
        rng = random.Random(5)
        self.rows = [dict(id=str(i), group="g" + str(i), source="fixture", original="YES",
                          permitted="YES", deidentified="YES", review="SELF", level=TOPICS[reason],
                          reason=reason, text="合成校验" + "".join(rng.choices(string.ascii_letters, k=32)))
                     for i, reason in enumerate(list(TOPICS)[:4] * 20)]

    def save(self):
        with self.sheet.open("w", encoding="utf-8", newline="") as file:
            writer = csv.DictWriter(file, FIELDS, delimiter="\t")
            writer.writeheader()
            writer.writerows(self.rows)

    def test_group_split_and_integrity(self):
        self.rows[1]["group"] = self.rows[0]["group"]
        self.save()
        counts = split(self.root)
        seen = set()
        for part, bucket in counts.items():
            self.assertEqual(set(bucket), set(LEVELS))
            keys = {r["group"] for r in lines(self.root / f"data/processed/{part}.jsonl")}
            self.assertFalse(keys & seen)
            seen.update(keys)
        self.assertEqual(len(seen), 79)
        verify_formal(self.root)
        with self.assertRaises(ValueError):
            split(self.root)
        (self.root / "data/processed/test.jsonl").write_text("{}")
        with self.assertRaises(ValueError):
            verify_formal(self.root)

    def test_no_automatic_truth(self):
        for field, bad in [("review", "PENDING"), ("original", "NO"), ("reason", "PAYROLL_DETAIL"),
                           ("permitted", ""), ("deidentified", "NO"), ("text", self.rows[1]["text"])]:
            old = self.rows[0][field]
            self.rows[0][field] = bad
            self.save()
            with self.assertRaises(ValueError):
                read_review(self.root)
            self.rows[0][field] = old
        self.rows = self.rows[:5]
        self.save()
        with self.assertRaises(ValueError):
            split(self.root)

    def test_cannot_publish_pilot_or_write_inside_project(self):
        (self.root / "experiment.json").write_text(json.dumps({"mode": "pilot"}))
        with self.assertRaises(ValueError):
            verify_adapter(self.root, self.root, self.root)
        with self.assertRaises(ValueError):
            private_root(Path(__file__).parent / "data")

    def test_only_matching_complete_report_before_serving(self):
        self.save()
        counts = split(self.root)["test"]
        total = sum(counts.values())
        meta = {"model": "fixture", "adapter": "test", "data": "revision"}
        report = {**meta, "documents": total, "pilot": False, "methods": {
            key: {"n": total} for key in ("A", "B", "AB", "C", "D", "E", "AB+D", "AB+E")}}
        target = self.root / "reports/evaluation.json"
        target.parent.mkdir()
        with patch("dataset.verify_adapter", return_value=meta):
            with self.assertRaises(FileNotFoundError):
                verify_serving_adapter(self.root, None, None)
            target.write_text(json.dumps(report))
            verify_serving_adapter(self.root, None, None)
            for invalid in ({"pilot": True}, {"adapter": "wrong"}, {"methods": {}}, {"documents": 1}):
                target.write_text(json.dumps(report | invalid))
                with self.assertRaises(ValueError):
                    verify_serving_adapter(self.root, None, None)
