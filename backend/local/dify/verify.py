"""隔离验收。只处理合成字符串，既不使用密屿的数据库、原件和密钥，也不请求真实模型。"""
import http.client
import json
import secrets
import stat
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Callback(BaseHTTPRequestHandler):
    """替代 Java 固定出口。仅记录协议是否满足契约及调用次数，不保存原请求或许可。"""

    def log_message(self, *args):
        pass

    def do_POST(self):
        self.connection.settimeout(2)
        sample = self.server.sample
        sample["calls"] += 1
        size = self.headers.get("Content-Length")
        correct = (self.path == "/choose" and self.headers.get("Content-Type") == "text/plain"
                   and not self.headers.get("Authorization") and not self.headers.get("Cookie")
                   and size == "43" and self.rfile.read(43) == sample["expected"])
        sample["valid"] &= correct
        self.send_response(sample["status"] if correct else 400)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(sample["reply"])))
        self.end_headers()
        self.wfile.write(sample["reply"])


class Fixture(ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        self.sample["valid"] = False


def check_runtime(session, require):
    """只查看本轮容器的网络、日志驱动、挂载类型和端口，不读取容器环境变量。"""
    require(stat.S_IMODE(session.key.stat().st_mode) == 0o600, "应用密钥访问权限不符合要求。")
    session.owned()
    workflow = session.project + "_workflow"
    loopback = session.project + "_loopback"
    isolated = session.docker("network", "inspect", "--format", "{{.Internal}}", workflow)
    require(isolated.returncode == 0 and isolated.stdout.strip() == b"true", "编排网络没有隔离。")
    for service, directory in (("database", "/var/lib/postgresql/data"), ("cache", "/data"),
                               ("api", "/app/api/storage"), ("relay", None)):
        result = session.compose("ps", "-q", service)
        require(result.returncode == 0 and len(result.stdout.split()) == 1, "未识别本轮服务。")
        template = ("{{.HostConfig.LogConfig.Type}}\n{{json .HostConfig.PortBindings}}\n"
                    "{{range $key, $_ := .NetworkSettings.Networks}}{{$key}} {{end}}\n"
                    "{{json .HostConfig.Tmpfs}}\n{{range .Mounts}}{{.Type}} {{end}}")
        state = session.docker("inspect", "--type", "container", "--format", template,
                               result.stdout.strip().decode("ascii"))
        require(state.returncode == 0, "无法核对本次服务配置。")
        logging, ports, networks, memory, mounts = state.stdout.decode().splitlines()
        require(logging == "none" and "volume" not in mounts.split(), "本轮日志驱动或持久卷不符合要求。")
        if directory:
            require(not json.loads(ports) and networks.split() == [workflow] and directory in json.loads(memory),
                    "编排内部数据、服务端口或网络范围不符合要求。")
        else:
            expected = {"8080/tcp": [{"HostIp": "127.0.0.1", "HostPort": str(session.port)}]}
            require(json.loads(ports) == expected and set(networks.split()) == {workflow, loopback},
                    "编排入口只能暴露本机回环端口。")
    print("已核对应用密钥权限、内存盘、日志驱动、私有网络和回环端口。", flush=True)


def check_empty_branch(session, key, require):
    """在专用容器内单独检查 Dify 分支，防止仅转发器拒绝空证据时误报工作流正确。"""
    probe = """
import http.client, json, secrets, sys
client = http.client.HTTPConnection("127.0.0.1", 5001, timeout=10)
body = {"user": "miyu-retrieval", "response_mode": "blocking",
        "inputs": {"question": "synthetic", "evidence": "[]", "permit": secrets.token_urlsafe(32)}}
client.request("POST", "/v1/workflows/run", json.dumps(body).encode(),
               {"Authorization": "Bearer " + sys.stdin.read(), "Content-Type": "application/json"})
response = client.getresponse()
data = json.loads(response.read(16384))["data"]
if not (response.status == 200 and data["status"] == "succeeded" and not data["outputs"]
        and data["total_steps"] == 3):
    sys.exit(1)
"""
    result = session.compose("exec", "-T", "--user", "dify", "api", "python", "-IB", "-c", probe,
                             body=key.encode("ascii"))
    require(result.returncode == 0, "空数组未按预期从工作流提前结束。")
    print("Dify 独立分支通过，空证据仅经过开始、条件判断和结束三个节点。", flush=True)


def verify(session, require):
    check_runtime(session, require)
    key = session.key.read_text(encoding="ascii")
    check_empty_branch(session, key, require)
    try:
        server = Fixture(("127.0.0.1", 18847), Callback)
    except OSError:
        require(False, "回调端口已占用，未向占用者发送请求。")
    with server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        def run(name, status, *, calls=0, expected=None, reply=None, callback=200, change=None,
                path="/v1/workflows/run", auth=key):
            nonce = secrets.token_urlsafe(32)
            document = {"question": "合成样本中何时交付？",
                        "evidence": json.dumps(["合成约定周一交付。", "演练地点在室内。", "合成约定周三签收。"],
                                               ensure_ascii=False),
                        "permit": nonce}
            payload = {"inputs": document, "user": "miyu-retrieval", "response_mode": "blocking"}
            if change:
                change(payload)
            server.sample = {"calls": 0, "valid": True, "expected": nonce.encode("ascii"),
                             "reply": json.dumps(reply if reply is not None else {"matches": expected}).encode(),
                             "status": callback}
            client = http.client.HTTPConnection("127.0.0.1", session.port, timeout=22)
            try:
                client.request("POST", path, json.dumps(payload, ensure_ascii=False).encode(),
                               {"Authorization": "Bearer " + auth, "Content-Type": "application/json"})
                response = client.getresponse()
                data = response.read(16384)
            finally:
                client.close()
            require(response.status == status and server.sample["calls"] == calls and server.sample["valid"],
                    f"{name} 未通过，HTTP {response.status}，回调 {server.sample['calls']} 次。")
            if status == 200:
                result = json.loads(data)
                selection = result["data"]["outputs"]["selection"]
                require(result["workflow_run_id"] and result["data"]["status"] == "succeeded"
                        and isinstance(selection, str) and json.loads(selection) == {"matches": expected}
                        and nonce.encode() not in data and key.encode() not in data, "编排结果不符合预期。")
            else:
                require(not data, "失败回执不应包含上游细节。")
            print(f"{name} 通过，HTTP {status}，回调 {calls} 次。", flush=True)

        try:
            run("升序候选", 200, calls=1, expected=[1, 3])
            run("保留模型顺序", 200, calls=1, expected=[3, 1])
            run("确无匹配", 200, calls=1, expected=[])
            run("问题和证据长度上限", 200, calls=1, expected=[1], change=lambda p: p["inputs"].update(
                question="问"*512, evidence=json.dumps(["例"*8188], ensure_ascii=False)))
            run("问题为空", 400, change=lambda p: p["inputs"].update(question="  "))
            run("证据为空", 400, change=lambda p: p["inputs"].update(evidence="[]"))
            run("许可为空", 400, change=lambda p: p["inputs"].update(permit=""))
            run("问题超长", 400, change=lambda p: p["inputs"].update(question="问"*513))
            run("片段超过八项", 400, change=lambda p: p["inputs"].update(evidence=json.dumps(["example"]*9)))
            run("不接受混合类型", 400, change=lambda p: p["inputs"].update(evidence='["example",1]'))
            run("禁止附带文件", 400, change=lambda p: p.update(files=[]))
            run("禁止其他调用方", 400, change=lambda p: p.update(user="other"))
            run("拒绝其他应用凭据", 401, auth="app-" + secrets.token_hex(12))
            run("禁止访问控制台", 404, path="/console/api/setup")
            run("许可已失效", 502, calls=1, callback=403, reply={"matches": [1]})
            run("拒绝越界编号", 502, calls=1, reply={"matches": [4]})
            run("拒绝重复编号", 502, calls=1, reply={"matches": [1, 1]})
            run("拒绝布尔值", 502, calls=1, reply={"matches": [True]})
            run("拒绝额外字段", 502, calls=1, reply={"matches": [1], "answer": "合成输出"})
            run("异常后仍可继续", 200, calls=1, expected=[2])
        finally:
            server.shutdown()
            thread.join(timeout=3)
