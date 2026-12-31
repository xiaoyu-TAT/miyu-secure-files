"""用合成回执验证同连接认证、消息边界和异常时的最小响应，不依赖 MLX。"""
from http.client import HTTPConnection
import hmac
import json
from pathlib import Path
import secrets
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import Mock

from server import LocalServer, MODEL, local_key, request_text


def request():
    return {"model": MODEL, "stream": False, "messages": [{"role": "user", "content": "合成样例"}]}


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.key = secrets.token_hex(32)
        self.predictor = Mock()
        self.service = LocalServer(self.predictor, self.key, port=0)
        thread = Thread(target=self.service.serve_forever, args=(.02,), daemon=True)
        thread.start()
        self.addCleanup(self.service.server_close)
        self.addCleanup(self.service.shutdown)

    def post(self, challenge=True, valid=True):
        with self.subTest(challenge=challenge, valid=valid):
            client = HTTPConnection(*self.service.server_address, timeout=3)
            self.addCleanup(client.close)
            if challenge:
                nonce = secrets.token_hex(32)
                client.request("GET", "/health", headers={"X-Miyu-Challenge": nonce})
                proof = client.getresponse()
                self.assertEqual(proof.status, 200)
                self.assertEqual(proof.read(), b"")
                self.assertEqual(proof.getheader("X-Miyu-Proof"),
                                 hmac.digest(self.key.encode(), nonce.encode(), "sha256").hex())
            client.request("POST", "/v1/chat/completions", json.dumps(request()),
                           {"Authorization": "Bearer " + (self.key if valid else "invalid"),
                            "Content-Type": "application/json"})
            response = client.getresponse()
            return response.status, response.read()

    def test_only_authenticated(self):
        self.assertEqual(self.post(challenge=False), (403, b""))
        self.assertEqual(self.post(valid=False), (403, b""))
        self.predictor.predict.assert_not_called()
        answer = {"level": "INTERNAL", "reason": "INTERNAL_GUIDE"}
        self.predictor.predict.return_value = answer
        status, result = self.post()
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(json.loads(result)["choices"][0]["message"]["content"]), answer)

    def test_never_echo_freetext(self):
        self.predictor.predict.return_value = {"level": "PUBLIC", "reason": "不允许回显"}
        self.assertEqual(self.post(), (422, b""))
        self.predictor.predict.side_effect = RuntimeError("不允许回显")
        self.assertEqual(self.post(), (503, b""))

    def test_invalid_requests(self):
        for change in ({"stream": True}, {"stream": 0}, {"tools": []}, {"model": "other"},
                       {"messages": [{"role": "system", "content": "合成样例"}]},
                       {"messages": [{"role": "user", "content": "字" * 21846}]}):
            with self.assertRaises(ValueError):
                request_text(json.dumps(request() | change).encode())
        with self.assertRaises(ValueError):
            request_text(b'{"stream":true,"stream":false}')

    def test_private_file(self):
        with TemporaryDirectory() as d:
            root = Path(d)
            self.assertEqual(local_key(root), local_key(root))
            (root / "loopback.key").chmod(0o644)
            with self.assertRaises(ValueError):
                local_key(root)
