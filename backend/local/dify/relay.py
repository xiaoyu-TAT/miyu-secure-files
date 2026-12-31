"""密屿演示专用 Dify 网关。入口只执行一个工作流，出口只把本次许可交回 Java。

两个监听口共用一份在途表。即使节点收到重复回执，也不能再次触发 Java。真正的用户权限、
文档版本、内容和许可由 Java 核对。这里不持有企业数据库、模型密钥或任何文件目录。
"""
import http.client
import json
import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


WORKFLOW = "/v1/workflows/run"
CALLBACK = "http://host.docker.internal:18847/choose"
PERMIT = re.compile(r"[A-Za-z0-9_-]{43}")
LOCK = threading.Lock()
PENDING = {}


class Ticket:
    """仅保留许可对应的数量及已通过校验的候选编号，绝不缓存问题和片段。"""

    def __init__(self, size):
        self.size = size
        self.consumed = False
        self.selection = None


def unique_fields(pairs):
    """拒绝重名字段，以免代理和服务端对同一份输入作出不同解释。"""
    fields = dict(pairs)
    if len(pairs) != len(fields):
        raise ValueError
    return fields


def decode(value):
    return json.loads(value, object_pairs_hook=unique_fields)


def request(host, port, path, data, headers, timeout, limit):
    """使用固定目标和标准库直连。不读取系统代理，不跟随重定向，不重试。"""
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        conn.request("POST", path, body=data, headers=headers)
        response = conn.getresponse()
        if response.status != 200:
            return response.status, b""
        body = response.read(limit + 1)
        if len(body) > limit:
            raise ValueError
        return response.status, body
    finally:
        conn.close()


class Guard(BaseHTTPRequestHandler):
    """仅接收有长度上限的固定协议。任何异常返回空错误，不打印请求、栈或上游错误页。"""

    def setup(self):
        self.request.settimeout(4)
        super().setup()

    def log_message(self, *args):
        pass

    def send_error(self, code, *args):
        self.respond(code)

    def respond(self, code, body=b""):
        self.close_connection = True
        self.send_response_only(code)
        self.send_header("Connection", "close")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_input(self, content_type, limit):
        lengths = self.headers.get_all("Content-Length", [])
        if (len(lengths) != 1 or not lengths[0].isdigit()
                or self.headers.get("Transfer-Encoding") or self.headers.get("Content-Encoding")
                or len(self.headers.get_all("Content-Type", [])) != 1
                or self.headers.get_content_type() != content_type):
            raise ValueError
        size = int(lengths[0])
        if not 0 < size <= limit:
            raise ValueError
        data = self.rfile.read(size)
        if len(data) != size:
            raise ValueError
        return data

    def do_POST(self):
        try:
            status, result = self.forward()
        except Exception:
            # 仅返回通用故障。Java 遇到这些错误时沿用本地检索结果。
            status, result = 502, b""
        self.respond(status, result)


class Inbound(Guard):
    """本机 Java 唯一可访问的 Dify 入口。禁止会话历史、用户自定义地址及文件参数。"""

    def forward(self):
        if self.path != WORKFLOW:
            return 404, b""
        auth = self.headers.get_all("Authorization", [])
        if len(auth) != 1 or not re.fullmatch(r"Bearer app-[a-zA-Z0-9_-]{24,64}", auth[0]):
            return 401, b""
        try:
            body = self.read_input("application/json", 65536)
            payload = decode(body)
            if (not isinstance(payload, dict) or set(payload) != {"inputs", "user", "response_mode"}
                    or payload["user"] != "miyu-retrieval" or payload["response_mode"] != "blocking"):
                raise ValueError
            values = payload["inputs"]
            if (not isinstance(values, dict) or set(values) != {"permit", "question", "evidence"}
                    or not all(isinstance(item, str) and item.strip() for item in values.values())):
                raise ValueError
            permit = values["permit"]
            if (not PERMIT.fullmatch(permit) or len(values["question"]) > 512
                    or len(values["evidence"]) > 8192):
                raise ValueError
            parts = decode(values["evidence"])
            if (not isinstance(parts, list) or not 1 <= len(parts) <= 8
                    or not all(isinstance(p, str) and p.strip() for p in parts)):
                raise ValueError
        except (ValueError, TypeError, RecursionError):
            return 400, b""

        ticket = Ticket(len(parts))
        with LOCK:
            if permit in PENDING or len(PENDING) >= 8:
                return 409, b""
            PENDING[permit] = ticket
        try:
            status, raw = request("api", 5001, WORKFLOW, body,
                                  {"Content-Type": "application/json", "Authorization": auth[0]}, 17, 65536)
            if status in (401, 403):
                return status, b""
            if status != 200:
                return 502, b""
            reply = decode(raw)
            data = reply["data"]
            # 拒绝没有对应受控回调的回答。原始流程日志、输入、来源地址和错误细节都不返回。
            if (data["status"] != "succeeded" or not ticket.selection
                    or data["outputs"]["selection"] != ticket.selection):
                return 502, b""
            result = {"workflow_run_id": reply["workflow_run_id"],
                      "data": {"status": "succeeded", "outputs": {"selection": ticket.selection}}}
            return 200, json.dumps(result).encode()
        finally:
            with LOCK:
                del PENDING[permit]


class Outbound(Guard):
    """仅供 Dify HTTP 节点使用的显式代理。忽略上游所有其他头，仅重建一次纯文本请求。"""

    def forward(self):
        if self.path != CALLBACK or self.headers.get("Host") != "host.docker.internal:18847":
            return 403, b""
        raw = self.read_input("text/plain", 43)
        permit = raw.decode("ascii")
        with LOCK:
            ticket = PENDING.get(permit)
            if not ticket or ticket.consumed:
                return 403, b""
            # 在调用前消耗，网络超时也不复用。Java 另行检查有效期和文件权限。
            ticket.consumed = True
        status, raw = request("host.docker.internal", 18847, "/choose", raw,
                              {"Content-Type": "text/plain"}, 14, 1024)
        if status != 200:
            return 502, b""
        result = decode(raw)
        if not isinstance(result, dict) or set(result) != {"matches"}:
            return 502, b""
        matches = result["matches"]
        if (not isinstance(matches, list) or len(matches) > 3
                or any(type(n) is not int or not 1 <= n <= ticket.size for n in matches)
                or len(matches) != len(set(matches))):
            return 502, b""
        # 只重新编码核准的编号。空数组表示模型没有找到依据，与编排故障明确区分。
        ticket.selection = json.dumps(result, separators=(",", ":"))
        return 200, ticket.selection.encode("ascii")


class QuietServer(ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        # 客户端取消请求等连接异常可能带有私有信息，不能把 traceback 写入容器日志。
        pass


if __name__ == "__main__":
    with QuietServer(("", 8081), Outbound) as outbound, QuietServer(("", 8080), Inbound) as inbound:
        threading.Thread(target=outbound.serve_forever, daemon=True).start()
        inbound.serve_forever()
