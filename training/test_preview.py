"""仅用临时文件和合成回执验证本机试用。无需训练资料、GPU 或业务数据库。"""
from http.client import HTTPConnection
import json
from pathlib import Path
import secrets
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import Mock, patch

from dataset import digest
from preview import PREVIEW_MODEL, PreviewServer, run, verify_preview
from server import MODEL, request_text


class PreviewTests(unittest.TestCase):
    def test_protocol_separation(self):
        # 同一个客户端请求不能在两个用途不同的端口上都成功。
        key = secrets.token_hex(32)
        predictor = Mock()
        predictor.predict.return_value = {"level": "INTERNAL", "reason": "INTERNAL_GUIDE"}
        with PreviewServer(predictor, key, port=0) as server:
            Thread(target=server.serve_forever, args=(.02,), daemon=True).start()
            try:
                for model, status in [(MODEL, 400), (PREVIEW_MODEL, 200)]:
                    data = json.dumps(dict(model=model, stream=False, messages=[dict(role="user", content="合成试用")]))
                    client = HTTPConnection(*server.server_address, timeout=3)
                    self.addCleanup(client.close)
                    client.request("GET", "/health", headers={"X-Miyu-Challenge": secrets.token_hex(32)})
                    self.assertEqual(client.getresponse().read(), b"")
                    client.request("POST", "/v1/chat/completions", data, {"Authorization": "Bearer " + key,
                                                                       "Content-Type": "application/json"})
                    response = client.getresponse()
                    self.assertEqual(response.status, status)
                    if status == 200:
                        self.assertEqual(json.loads(response.read())["model"], PREVIEW_MODEL)
                        with self.assertRaises(ValueError):
                            request_text(data.encode())
                    else:
                        self.assertEqual(response.read(), b"")
            finally:
                server.shutdown()
            predictor.predict.assert_called_once()

    def test_pinned_experiment(self):
        with TemporaryDirectory() as folder:
            root = Path(folder).resolve()
            adapter = root / "adapters/research"
            adapter.mkdir(parents=True)
            reports = root / "reports"
            reports.mkdir()
            versions = {"model": "sample", "adapter": "sample", "data": "sample"}
            stats = {"train": {"missingLevels": []}, "test": {"n": 4}}
            record = dict(versions, splits=stats, mode="research", humanReviewed=False)
            files = {adapter / "experiment.json": record, reports / "training.json": record,
                     reports / "evaluation.json": dict(record, documents=4, completedUtc="fixture"),
                     reports / "benchmark-pins.json": {"models": {"R2": versions}},
                     reports / "checked.json": {"matricesVerified": True}}
            for path, obj in files.items():
                path.write_text(json.dumps(obj))
            (root / "sha256.json").write_text(json.dumps({str(p.relative_to(root)): digest(p) for p in files}))
            with patch("preview.validate", return_value=versions), patch("preview.partitions", return_value=({}, stats)):
                self.assertEqual(verify_preview(root, root), adapter)
                with patch("preview.validate", return_value=dict(versions, model="other")):
                    with self.assertRaises(ValueError):
                        verify_preview(root, root)
                (reports / "checked.json").write_text("{}")
                with self.assertRaises(ValueError):
                    verify_preview(root, root)

    @patch("preview.verify_preview")
    @patch("preview.Predictor")
    @patch("preview.PreviewServer")
    @patch("preview.subprocess.Popen")
    def test_workbench_exit_cleans_key(self, launch, server, predictor, validation):
        with TemporaryDirectory() as folder:
            server.return_value.__enter__.return_value = Mock()
            launch.return_value.poll.return_value = 2
            launch.return_value.returncode = 2
            self.assertEqual(run(Path(folder), Path(folder), True), 2)
            env = launch.call_args.kwargs["env"]
            self.assertEqual((env["MIYU_QWEN_PREVIEW"], env["MIYU_QWEN_ENABLED"]), ("true", "false"))
            self.assertFalse(Path(env["MIYU_QWEN_KEY_FILE"]).exists())
            self.assertIn("--no-open", launch.call_args.args[0])
