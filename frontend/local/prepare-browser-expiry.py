"""为浏览器到期用例准备一份专用合成文件。复用 HTTPS 客户端、项目 CA 和服务器授予的实际截止时间。"""
import datetime
import json
from pathlib import Path
import sys
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "backend/local/https"))
from verify import Client, LOCAL, approve, expect, request


# 用三个独立会话分别上传、申请和批准，返回文件编号与服务端确认的截止时刻，供页面等待自然到期。
def prepare():
    names = ("OWNER", "APPLICANT", "ADMIN")
    passwords = dict(line.split("=", 1) for line in (LOCAL / "demo.env").read_text().splitlines() if "=" in line)
    clients = [Client() for _ in names]
    try:
        for client, name in zip(clients, names):
            client.login(name, passwords["MIYU_DEMO_" + name])
        owner, applicant, admin = clients
        subject = expect(applicant.send("/me"), 200)["id"]
        file = expect(owner.upload(f"expiry-ui-{uuid.uuid4().hex[:10]}.txt", b"synthetic-expiry-preview", subject), 201)
        application = expect(request(applicant, "/files/" + file["id"], ["VIEW", "DOWNLOAD"]), 201)
        # 短期授权给页面留出打开正文的窗口。浏览器以审批回执为准，不自行推测服务端有效期。
        end = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=12)
        decision = approve(admin, application, expiresAt=end.isoformat())
        return {"file": file["id"], "expires": decision["expiresAt"]}
    finally:
        # 中途断言失败也尽量结束已登录的测试会话，不把它们留给后续浏览器用例。
        for client in clients:
            if client.token:
                client.send("/auth/logout", "POST")


if __name__ == "__main__":
    print(json.dumps(prepare()))
