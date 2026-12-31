"""只在新建 API 容器内运行。通过控制台接口完整导入并发布 DSL。

该版本登录接口按约定接收 Base64 字段。工作台密码只在内存存活，不分发管理员账号。
标准输出是父进程捕获的管道，只传一次应用凭据。禁止把上游报错、Cookie、请求体写到日志。
"""
import base64
import http.client
import http.cookies
import json
import re
import secrets
import sys


def install():
    cookies = {}

    def post(stage, path, data):
        # 使用容器回环连接，避免暴露控制台端口。失败只标明步骤和状态码。
        client = http.client.HTTPConnection("127.0.0.1", 5001, timeout=20)
        try:
            headers = {"Content-Type": "application/json"}
            if cookies:
                headers["Cookie"] = "; ".join(name + "=" + value for name, value in cookies.items())
                headers["X-CSRF-Token"] = cookies["csrf_token"]
            client.request("POST", "/console/api/" + path, json.dumps(data).encode(), headers)
            response = client.getresponse()
            if response.status not in (200, 201):
                sys.exit(stage + " " + str(response.status))
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    for key, item in http.cookies.SimpleCookie(value).items():
                        cookies[key] = item.value
            return json.loads(response.read(16384))
        finally:
            client.close()

    owner = "workflow-" + secrets.token_hex(6) + "@example.com"
    password = "Aa9" + secrets.token_hex(12)
    post("setup", "setup", {"name": "本机演示", "language": "zh-Hans", "email": owner, "password": password})
    post("login", "login", {"email": owner, "password": base64.b64encode(password.encode()).decode()})
    result = post("import", "apps/imports", {"mode": "yaml-content", "yaml_content": sys.stdin.read()})
    if result.get("status") != "completed" or not re.fullmatch(r"[a-f0-9-]{36}", result.get("app_id", "")):
        sys.exit("import")
    app = "apps/" + result["app_id"]
    post("publish", app + "/workflows/publish", {})
    key = post("token", app + "/api-keys", {})["token"]
    if not re.fullmatch(r"app-[A-Za-z0-9_-]{24,64}", key):
        sys.exit("token")
    sys.stdout.write(key)


if __name__ == "__main__":
    if sys.stdout.isatty() or sys.stdin.isatty():
        sys.exit("本程序只能从专用部署脚本启动。")
    try:
        install()
    except Exception:
        sys.exit("bootstrap")
