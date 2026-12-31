"""检查研究训练的隔离约束。用临时文件和标量夹具，不需要 MLX 或真实文件。"""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from dataset import verify_serving_adapter
import research_train as research


class TrainingTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.folder = self.root / "data/processed"
        self.folder.mkdir(parents=True)
        for name in research.PARTITION_FILES:
            (self.folder / name).write_text("{}\n")

    def test_schedule(self):
        with self.assertRaises(ValueError):
            research.training_config(1)
        for count in (2, 15, 48):
            config = research.training_config(count)
            self.assertEqual((1, 1, True), (config["num_layers"], config["batch_size"], config["mask_prompt"]))
            lr = config["lr_schedule"]
            self.assertEqual(lr["warmup"] + lr["arguments"][1], 2 * count)
            self.assertGreater(lr["arguments"][1], 0)

    def test_version_includes_test_and_blocks_links(self):
        before = research.data_version(self.root)
        test = self.folder / "test.jsonl"
        test.write_text("\n")
        self.assertNotEqual(before, research.data_version(self.root))
        test.unlink()
        test.symlink_to(self.folder / "train.jsonl")
        with self.assertRaises(ValueError):
            research.data_version(self.root)

    def test_reject_shared_or_existing_runs_before_loading(self):
        for name in ("reports/training.json", "reports/evaluation.json", "adapters/research",
                     "data/processed/manifest.json"):
            with self.subTest(name=name):
                path = self.root / name
                path.parent.mkdir(exist_ok=True, parents=True)
                path.touch()
                with self.assertRaises(FileExistsError):
                    research.run(self.root, self.root)
                path.unlink()

    def test_missing_labels_do_not_start_training(self):
        with patch.object(research, "train_local") as train:
            with self.assertRaises(ValueError):
                research.run(self.root, self.root)
            train.assert_not_called()

    def test_root_link_rejected_before_reading_partitions(self):
        alias = self.root / "linked"
        alias.symlink_to(self.root, target_is_directory=True)
        with patch.object(research, "partitions") as partitions:
            with self.assertRaises(ValueError):
                research.run(alias, self.root)
            partitions.assert_not_called()

    def test_research_metadata_never_satisfies_formal_guard(self):
        weights = self.root / "adapters/research"
        weights.mkdir(parents=True)
        research.save(weights / "experiment.json", dict(mode="research", reload=True, humanReviewed=False))
        with self.assertRaisesRegex(ValueError, "不可用于正式评测和服务"):
            verify_serving_adapter(self.root, self.root, weights)
        with self.assertRaises(FileExistsError):
            research.save(weights / "experiment.json", {})


if __name__ == "__main__":
    unittest.main()
