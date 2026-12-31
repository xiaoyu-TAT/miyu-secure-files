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


    def test_restored_downloads_require_matching_alerts_and_denial(self):
        # 当前正文加三个历史版本，共四次成功读取。告警分别在第三、四次读取时触发并合并。
        # 故意让一次告警按审计编号排在同请求下载之前，另一次排在下载之后。
        def row(action, request, version, second, alert=False):
            return online.Event(action, b"SUCCESS", b"NULL", b"SENSITIVE_DOWNLOAD_VOLUME" if alert else b"BASE_ACCESS",
                                request, b"owner", b"file", version, b"2026-01-01 00:00:0" + second,
                                b"alert" if alert else b"NULL", b"NULL" if alert else b"CONFIDENTIAL",
                                b"HIGH" if alert else b"LOW", b"synthetic")

        history = [b"\t".join(row(b"FILE_UPLOAD", b"upload", b"v1", b"0"))]
        denied = b"FILE_DOWNLOAD\tDENIED\tgrant\tACL_REVOKED\t"
        current = row(b"FILE_DOWNLOAD", b"r1", b"v3", b"1")
        v3 = row(b"FILE_VERSION_DOWNLOAD", b"r2", b"v3", b"2")
        v2 = row(b"FILE_VERSION_DOWNLOAD", b"r3", b"v2", b"3")
        v1 = row(b"FILE_VERSION_DOWNLOAD", b"r4", b"v1", b"4")
        a2 = row(b"DOWNLOAD_ALERT", b"r3", b"v2", b"3", True)
        a1 = row(b"DOWNLOAD_ALERT", b"r4", b"v1", b"4", True)
        last = current._replace(outcome=b"DENIED", grant=b"grant", reason=b"ACL_REVOKED", actor=b"reader")
        expected = [current, v3, a2, v2, v1, a1, last]
        aggregate = [b"\t".join([b"alert", b"owner", b"file", b"v1", b"SENSITIVE_DOWNLOAD_VOLUME", b"HIGH",
                                 b"OPEN", v2.at, v1.at, b"60", b"4", b"2", b"2"])]

        def check(rows, alerts=aggregate):
            final = history + [b"\t".join(r) for r in rows]
            return online.check_appended(history, final, denied, [b"v1", b"v2", b"v3"], alerts)

        self.assertEqual(check(expected), 2)
        for name, rows, error in (
            ("漏记告警", [current, v3, v2, v1, a1, last], "downloadAlertCount"),
            ("重复告警", [current, v3, a2, v2, v1, a1, a1, last], "downloadAlertCount"),
            ("同数错配", [current, v3, a2, v2, v1, a2, last], "downloadAlertPair"),
            ("关联了其他账号", [current, v3, a2._replace(actor=b"reader"), v2, v1, a1, last], "downloadAlertPair"),
            ("调换版本", [current, v3, a2, v1, v2, a1, last], "appendedHistory"),
            ("缺少末次拒绝", expected[:-1], "appendedHistory"),
        ):
            with self.subTest(name=name), self.assertRaisesRegex(RuntimeError, error):
                check(rows)
        with self.assertRaisesRegex(RuntimeError, "downloadAlertAggregate"):
            check(expected, [])
        # 第一笔恰在一分钟左边界，第三次成功取件时窗口中只有两笔，不得误报。
        v2_late = v2._replace(at=b"2026-01-01 00:01:01")
        v1_late = v1._replace(at=b"2026-01-01 00:02:02")
        self.assertEqual(check([current, v3, v2_late, v1_late, last], []), 0)


if __name__ == "__main__":
    unittest.main()
