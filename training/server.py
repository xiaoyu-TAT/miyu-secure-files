"""本机分级服务。只兼容密屿所需的非流式 chat 请求，不提供远程模型加载、工具或文件接口。
先初始化 MLX，再绑定 127.0.0.1。健康握手与推理共用一次连接。仅加载显式选定的本地权重。
"""
import argparse
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import stat
import time

from dataset import private_root, verify_serving_adapter
from model import Predictor
from prompt import decode, supported, unique

MODEL = "miyu-qwen-v1"
HEX = re.compile(r"[0-9a-f]{64}")


def local_key(root):
    """只在专用目录首次创建随机凭据。拒绝链接、共享权限、已有错误配置，不覆盖旧密钥。"""
    path = private_root(root) / "loopback.key"
    try:
        with open(path, "x", encoding="ascii", opener=lambda p, flags: os.open(p, flags, 0o600)) as f:
            f.write(secrets.token_hex(32))
    except FileExistsError:
        pass
    with open(path, "rb", opener=lambda p, flags: os.open(p, flags | os.O_NOFOLLOW | os.O_NONBLOCK)) as f:
        info = os.fstat(f.fileno())
        if (info.st_uid != os.getuid() or not stat.S_ISREG(info.st_mode)
                or stat.S_IMODE(info.st_mode) not in (0o400, 0o600) or info.st_nlink != 1):
            raise ValueError("本机服务凭据权限错误")
        key = f.read(65).decode("ascii")
        if not HEX.fullmatch(key):
            raise ValueError("本机服务凭据格式错误")
        return key


def request_text(payload, expected_model=MODEL):
    """不允许请求切换模型、聊天模板或调用工具。限制的是解码后的 UTF-8 字节数。"""
    obj = json.loads(payload.decode("utf-8"), object_pairs_hook=unique)
    if (not isinstance(obj, dict) or set(obj) != {"model", "messages", "stream"}
            or obj["model"] != expected_model or obj["stream"] is not False):
        raise ValueError
    chat = obj["messages"]
    if (not isinstance(chat, list) or len(chat) != 1 or not isinstance(chat[0], dict)
            or set(chat[0]) != {"role", "content"} or chat[0]["role"] != "user"
            or not supported(chat[0]["content"])):
        raise ValueError
    return chat[0]["content"]


class LocalServer(HTTPServer):
    """串行推理，避免在统一内存中同时展开多个模型上下文。"""
    # 协议由进程启动入口确定。试用子类使用不同标识和端口，不允许请求体切换。
    model_id = MODEL

    def __init__(self, predictor, key, port=8088):
        self.predictor, self.key = predictor, key
        super().__init__(("127.0.0.1", port), Handler)

    def handle_error(self, request, client_address):
        # 断连和异常均不可将正文、请求行或运行库的输入片段带入诊断。
        pass


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 2
    authenticated_channel = False

    def log_message(self, *args):
        pass

    def reply(self, status, obj=None, proof=None):
        body = b"" if obj is None else json.dumps(obj).encode()
        self.send_response_only(status)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if proof:
            self.send_header("X-Miyu-Proof", proof)
        else:
            self.close_connection = True
            self.send_header("Connection", "close")
        if body:
            self.send_header("Content-Type", "application/json")
        self.end_headers()
        if body:
            self.wfile.write(body)

    def do_GET(self):
        challenge = self.headers.get("X-Miyu-Challenge", "")
        if (self.path != "/health" or self.authenticated_channel or not HEX.fullmatch(challenge)
                or self.headers.get("Transfer-Encoding") or self.headers.get("Content-Length", "0") != "0"):
            return self.reply(400)
        proof = hmac.new(self.server.key.encode(), challenge.encode(), hashlib.sha256).hexdigest()
        self.authenticated_channel = True
        self.reply(200, proof=proof)

    def do_POST(self):
        bearer = self.headers.get("Authorization", "")
        if (not self.authenticated_channel or self.path != "/v1/chat/completions"
                or len(self.headers.get_all("Authorization", [])) != 1 or not bearer.isascii()
                or not hmac.compare_digest(bearer, "Bearer " + self.server.key)):
            return self.reply(403)
        length = self.headers.get("Content-Length", "")
        if (len(self.headers.get_all("Content-Length", [])) != 1 or "Transfer-Encoding" in self.headers
                or self.headers.get_content_type() != "application/json"
                or not re.fullmatch("[0-9]{1,6}", length) or not 1 <= int(length) <= 400000):
            return self.reply(400)
        try:
            body = self.rfile.read(int(length))
            if len(body) != int(length):
                raise ValueError
            text = request_text(body, self.server.model_id)
        except (RecursionError, ValueError):
            return self.reply(400)
        try:
            answer = self.server.predictor.predict(text, deadline=time.monotonic() + 8)
            content = json.dumps(answer, separators=(",", ":"))
            if not decode(content):
                return self.reply(422)
        except Exception:
            # 不回显生成文本、异常消息或栈。Java 会保留原有分级结果。
            return self.reply(503)
        self.reply(200, {"model": self.server.model_id, "choices": [{"finish_reason": "stop",
            "message": {"role": "assistant", "content": content}}]})


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=private_root, required=True)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--adapter", type=Path, help="仅接受与正式四档数据及基座一致的适配器")
    args = parser.parse_args()
    if args.adapter:
        verify_serving_adapter(args.root, args.model, args.adapter)
    predictor = Predictor(args.model, args.adapter)
    with LocalServer(predictor, local_key(args.root)) as service:
        print("仅本机分级服务已就绪", "正式适配器" if args.adapter else "未微调基座", flush=True)
        try:
            service.serve_forever()
        except KeyboardInterrupt:
            pass
