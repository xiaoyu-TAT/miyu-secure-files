"""本机防病毒启动器的边界检查。仅读取模拟状态，不连接 Docker 或真实签名服务。"""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import runtime


class RuntimeTests(unittest.TestCase):
    """每一项均固定外部输入，覆盖超期更新、同名冲突和更新失败后的拒绝启动。"""

    def test_age_comes_from_database_header(self):
        now = 1_800_000_000
        with patch.object(runtime.time, "time", return_value=now), patch.object(runtime, "docker") as docker:
            for age, needs in ((0, False), (172799, False), (172800, True), (-3601, True)):
                with self.subTest(age=age):
                    docker.return_value = str(now - age)
                    self.assertEqual(runtime.refresh_due(), needs)
            for stamp in ("", "2026-12-20", "0"):
                with self.subTest(stamp=stamp):
                    docker.return_value = stamp
                    self.assertTrue(runtime.refresh_due())

    def test_unowned_name_never_removed(self):
        with patch.object(runtime, "docker", side_effect=(runtime.NAME, json.dumps([{"Config": {
                "Labels": {"other": "service"}}}]))) as docker:
            with self.assertRaisesRegex(RuntimeError, "同名"):
                runtime.stop()
            self.assertEqual(docker.call_count, 2)

    def test_network_and_path_restrictions(self):
        with patch.dict(runtime.os.environ, {"DOCKER_HOST": "tcp://example.invalid:2375", "DOCKER_CONTEXT": ""}):
            with self.assertRaisesRegex(RuntimeError, "本机 Docker"):
                runtime.local_only()
        with self.assertRaisesRegex(RuntimeError, "未运行"):
            runtime.check_config(None)

    @patch.object(runtime, "current", return_value={"State": {"Running": True}})
    @patch.object(runtime, "check_config")
    @patch.object(runtime, "refresh_due", return_value=False)
    @patch.object(runtime, "version", return_value="current")
    def test_running_and_fresh(self, version, due, check_config, current):
        with patch.object(runtime, "stop") as stop, patch.object(runtime, "refresh") as refresh:
            self.assertEqual(runtime.start(), "current")
            stop.assert_not_called()
            refresh.assert_not_called()
            due.assert_called_once()

    @patch.object(runtime, "current", return_value={"State": {"Running": True}})
    @patch.object(runtime, "check_config")
    @patch.object(runtime, "refresh_due", return_value=True)
    @patch.object(runtime, "prepare", return_value=False)
    def test_expired_running_instance_does_not_ignore_update_failure(self, prepare, due, check_config, current):
        calls = []
        with patch.object(runtime, "stop", side_effect=lambda: calls.append("stop")), \
                patch.object(runtime, "docker", side_effect=RuntimeError("unavailable")) as docker:
            with self.assertRaisesRegex(RuntimeError, "签名更新失败"):
                runtime.start()
            self.assertEqual(calls, ["stop"])
            self.assertEqual(docker.call_count, 1)
            self.assertIn(runtime.NAME + "-update", docker.call_args.args)

    def test_invalid_reply_not_accepted(self):
        for result in (b"", b"PONG", b"ClamAV other", b"ClamAV 1.5.5/1/unknown"):
            with self.subTest(result=result), patch.object(runtime, "exchange", side_effect=(b"PONG", result)):
                with self.assertRaisesRegex(RuntimeError, "版本不符"):
                    runtime.version()


if __name__ == "__main__":
    unittest.main()
