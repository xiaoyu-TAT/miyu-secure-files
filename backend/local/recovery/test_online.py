"""持续写入演练的失败样例，仅使用临时目录和合成记录，无需 Docker。"""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parent))
import online


class OnlineRecoveryTests(unittest.TestCase):
    def test_idle_source_is_not_concurrent(self):
        with tempfile.TemporaryDirectory() as directory, self.assertRaisesRegex(RuntimeError, "noConcurrentWrites"):
            online.window(Path(directory), lambda: b"synthetic")

    def test_unusable_manifest_is_not_a_backup(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            a, b = str(uuid.uuid4()), str(uuid.uuid4())
            for keys, code in (([a, a], "manifestSize"), ([a, b], "missingObject")):
                with self.subTest(code=code), self.assertRaisesRegex(RuntimeError, code):
                    online.copy_manifest(root, root, keys, None, root)

    def test_second_authority_change_stops_before_import(self):
        # 已观察到第一次撤权。若新候选期间再次发生授权变更，不能继续导入。
        with tempfile.TemporaryDirectory() as directory, patch.object(online, "await_writer"), \
                patch.object(online, "acl", side_effect=[b"active", b"revoked", b"changed"]), \
                patch.object(online, "counts", return_value=["1", "2", "0", "0", "1"]), \
                patch.object(online, "window", return_value=(b"candidate", {})), \
                patch.object(online, "restore_sql") as restore:
            root = Path(directory)
            with self.assertRaisesRegex(RuntimeError, "authorityChangedDuringDump"):
                online.capture(root, root, root, None, None, root, None, {})
            restore.assert_not_called()

    def test_reordered_audit_rows_are_rejected_even_with_equal_counts(self):
        with patch.object(online, "counts", side_effect=[["1", "2", "0", "0", "1"], ["1", "3", "0", "0", "1"]]), \
                patch.object(online, "acl", return_value=b"revoked"), \
                patch.object(online, "versions", side_effect=[[1, 2], [1, 2, 3]]), \
                patch.object(online, "events", side_effect=[[b"B", b"A"], [b"A", b"B", b"C"]]), \
                self.assertRaisesRegex(RuntimeError, "orderedHistory"):
            online.verify(None, None, 2, {})


if __name__ == "__main__":
    unittest.main()
