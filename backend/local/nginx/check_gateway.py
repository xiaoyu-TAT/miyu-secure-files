#!/usr/bin/env python3
"""真实本机网关复验，仅读取源码和构建后的前端。数据库、凭据、证书、原件和端口全部隔离。

先构建前端并准备好项目的 ClamAV、MySQL 镜像及 Maven 离线依赖，再运行本脚本。
可加 --minio 在本轮新建私有桶，独立验证完整应用链路。默认只使用合成私有目录。
只输出可公开的计数、摘要与状态。授权演练从一次性合成会话开始，人工密码与验证码登录另验。
"""
import argparse
from collections import Counter
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]
from gateway import free_port, reject_direct, serve, tls
from recovery.journey import check_cleanup, database_identity
from security_check import BACKEND, BASE, fingerprint, isolated_mysql, load_selected, run


def require(condition, label):
    """错误只引用固定步骤及数字，不能含路径、表单、查询内容、Cookie 或原始响应。"""
    if not condition:
        raise ValueError(label)


class Probe:
    """每次都经用户入口，按独立请求编号核对错误体与真实应用事件。客户端不自动重试或跟随跳转。"""

    def __init__(self, public, folder):
        self.port = public
        self.origin = f"https://localhost:{public}"
        self.context = tls(folder)
        self.events = {}
        self.versions = set()

    def send(self, method, path, headers=None, body=None):
        client = http.client.HTTPSConnection("localhost", self.port, context=self.context, timeout=20)
        try:
            client.connect()
            self.versions.add(client.sock.version())
            client.request(method, path, body=body, headers=headers or {})
            reply = client.getresponse()
            return reply.status, reply.headers, reply.read()
        finally:
            client.close()

    def api(self, label, path, expected, token=None, method="GET", data=None, headers=None, code=None, raw=False):
        """服务端只认可真实会话和每次重新判断的权限。所有返回都检查网关、请求号及禁缓存策略。"""
        fields = dict(headers or {})
        if token:
            fields["Authorization"] = "Bearer " + token
        if isinstance(data, dict):
            fields["Content-Type"] = "application/json"
            data = json.dumps(data).encode("utf-8")
        status, reply, body = self.send(method, "/api/v1" + path, fields, data)
        require(status == expected, f"{label}Status{status}")
        trace = reply.get("X-Request-Id")
        require(reply.get("X-Miyu-Gateway") == "nginx" and "no-store" in reply.get("Cache-Control", "")
                and trace and uuid.UUID(trace).version == 4 and trace not in self.events, label + "Headers")
        group = ("AUTH" if path.startswith("/auth/") else "SHARE" if path.startswith("/public/shares/")
                 else "FILE" if path.startswith("/files") else "OTHER")
        self.events[trace] = (group, method, str(status))
        payload = body if raw else json.loads(body) if body else None
        if code:
            require(payload["code"] == code and payload["requestId"] == trace
                    and isinstance(payload["details"], dict) and payload["message"], label + "Error")
        if status == 401:
            require(reply.get("WWW-Authenticate") == "Bearer" and not reply.get("Location"), label + "Bearer")
        if raw:
            require("sandbox" in reply.get("Content-Security-Policy", ""), label + "Sandbox")
        return payload, reply

    def sessions(self, mysql):
        """只在本轮空库为合成账号预置一次性刷新摘要，通过真实续期接口取得短期业务身份。"""
        # Web 端口开放与 ApplicationRunner 提交演示账号不必同一时刻。先只读等待合成身份，
        # 不靠重复插入刷新记录掩盖一次性账号尚未建成的问题。
        deadline = time.monotonic() + 25
        while mysql("mysql", "-NBe", "SELECT COUNT(*) FROM accounts WHERE username IN ('jw','js','sp','sj')"
                    " AND status='ACTIVE'").strip() != b"4":
            require(time.monotonic() < deadline, "demoAccounts")
            time.sleep(0.25)
        result = {}
        for user in ("jw", "js", "sp", "sj"):
            seed = secrets.token_urlsafe(32)
            digest = hashlib.sha256(seed.encode("ascii")).hexdigest()
            # 摘要只通过数据库客户端标准输入传递，清单、进程参数和命令回显均不含明文或摘要。
            statement = f"""INSERT INTO account_sessions (id,account_id,refresh_token_hash,created_at,expires_at)
                SELECT UUID(),id,UNHEX('{digest}'),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 1 HOUR
                FROM accounts WHERE username='{user}' AND status='ACTIVE'; SELECT ROW_COUNT();"""
            require(mysql("mysql", "-NB", data=statement.encode()).strip() == b"1", "seedSession")
            fields = {"Cookie": "refreshToken=" + seed, "Origin": self.origin}
            session, reply = self.api("renew", "/auth/refresh", 200, method="POST", headers=fields)
            cookie = reply["Set-Cookie"]
            require(all(value in cookie for value in ("Secure", "HttpOnly", "SameSite=Lax", "Path=/api/v1/auth"))
                    and seed not in cookie and "refreshToken" not in session, "rotatedCookie")
            self.api("oldCookie", "/auth/refresh", 401, method="POST", headers=fields, code="UNAUTHENTICATED")
            token = session["accessToken"]
            member, _ = self.api("profile", "/me", 200, token)
            result[user] = (token, member["id"], cookie.split(";", 1)[0])
        return result


def ingress(probe, dist):
    """真实 Vite 首页和 JS 由 Nginx 交付，深链接由工作台路由处理。未知主机和明文都不能取得身份。"""
    code, headers, index = probe.send("GET", "/")
    require(code == 200 and index == (dist / "index.html").read_bytes() and not headers.get("X-Miyu-Gateway")
            and "form-action 'self'" in headers["Content-Security-Policy"], "index")
    asset = re.search(rb'src="/assets/([A-Za-z0-9_.-]+\.js)"', index).group(1).decode("ascii")
    code, headers, body = probe.send("GET", "/assets/" + asset)
    require(code == 200 and body == (dist / "assets" / asset).read_bytes()
            and "javascript" in headers["Content-Type"] and not headers.get("X-Miyu-Gateway"), "script")
    code, headers, body = probe.send("GET", "/s")
    require(code == 200 and body == index and headers.get("X-Miyu-Gateway") == "nginx", "deepLink")
    require(probe.send("GET", "/", {"Host": "example.invalid"})[0] == 403, "invalidHost")
    plain = http.client.HTTPConnection("127.0.0.1", probe.port, timeout=3)
    try:
        plain.request("GET", "/api/v1/me")
        reply = plain.getresponse()
        require(reply.status == 400 and not reply.getheader("Set-Cookie"), "plainRejected")
        reply.read()
    finally:
        plain.close()
    probe.api("anonymous", "/me", 401, code="UNAUTHENTICATED")
    probe.api("noOrigin", "/auth/captcha", 403, method="POST", code="FORBIDDEN")
    probe.api("wrongOrigin", "/auth/refresh", 403, method="POST",
              headers={"Origin": "https://example.invalid"}, code="FORBIDDEN")
    challenge, _ = probe.api("captcha", "/auth/captcha", 200, method="POST", headers={"Origin": probe.origin})
    require(challenge["image"].startswith("data:image/png;base64,") and "answer" not in challenge, "challenge")
    probe.api("missingCaptcha", "/auth/login", 400, method="POST", data={},
              headers={"Origin": probe.origin}, code="INVALID_CAPTCHA")


def flow(probe, mysql):
    """以同一合成文件验证入口内的审批、下载、撤销、独立邀请和审计，不将浏览器保存计入结论。"""
    users = probe.sessions(mysql)
    owner, reader, admin, auditor = (users[key][0] for key in ("jw", "js", "sp", "sj"))
    target = users["js"][1]
    content = b"Miyu synthetic notice.\n" * 50000  # 超过 1 MiB，同时低于应用单件上限。
    boundary = uuid.uuid4().hex
    chunks = [f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="notice.txt"\r\n'
              'Content-Type: text/plain\r\n\r\n'.encode(), content, b"\r\n"]
    for key, value in (("securityLevel", "INTERNAL"), ("requestApplicantId", target)):
        chunks.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
    chunks.append(f"--{boundary}--\r\n".encode())
    saved, _ = probe.api("upload", "/files", 201, owner, "POST", b"".join(chunks),
                         {"Content-Type": "multipart/form-data; boundary=" + boundary})
    file = "/files/" + saved["id"]
    require(saved["sizeBytes"] == len(content), "uploadSize")
    _, denied = probe.api("beforeGrant", file + "/download", 403, reader, code="ACCESS_REQUESTABLE")
    request, _ = probe.api("apply", file + "/access-requests", 201, reader, "POST",
                           {"permissions": ["VIEW", "DOWNLOAD"], "reason": "合成资料核对"})
    detail, _ = probe.api("review", "/access-requests/" + request["id"], 200, admin)
    require(set(detail["proposedPermissions"]) == {"VIEW", "DOWNLOAD"}, "grantScope")
    result, _ = probe.api("approve", "/access-requests/" + request["id"] + "/decisions", 200, admin, "POST",
                          {"decision": "APPROVE", "expectedGrantPermissions": detail["proposedPermissions"]})
    require(result["status"] == "APPROVED" and set(result["grantedPermissions"]) == {"VIEW", "DOWNLOAD"}, "grant")
    body, allowed = probe.api("download", file + "/download", 200, reader, raw=True)
    require(body == content, "downloadBytes")
    # 前向头中故意使用合成的非本机名称，响应仍只能给出用户访问的真实网关地址。
    share, _ = probe.api("invite", "/shares", 201, owner, "POST", {
        "fileId": saved["id"], "expectedCurrentVersionId": saved["currentVersionId"], "operationId": str(uuid.uuid4()),
        "audience": "INVITED", "permission": "DOWNLOAD", "inviteeIds": [target], "maxAccessCount": 1,
        "expiresAt": (datetime.now(timezone.utc) + timedelta(minutes=10)).isoformat()},
        {"X-Forwarded-Host": "example.invalid", "Forwarded": "host=example.invalid;proto=http"})
    require(share["url"].startswith(probe.origin + "/s#"), "publicOrigin")
    link = "/public/shares/" + share["url"].split("#", 1)[1]
    probe.api("anonymousShare", link, 401, code="UNAUTHENTICATED")
    access, _ = probe.api("claim", link + "/sessions", 201, reader, "POST", {})
    credential = {"X-Share-Ticket": access["accessTicket"]}
    probe.api("revoke", file + "/acl/" + result["aclId"], 204, owner, "DELETE")
    _, revoked = probe.api("afterRevoke", file + "/download", 403, reader, code="ACL_REVOKED")
    shared, _ = probe.api("independentTicket", link + "/download", 200, reader, headers=credential, raw=True)
    require(shared == content, "sharedBytes")
    probe.api("cancelInvite", "/shares/" + share["id"], 204, owner, "DELETE")
    probe.api("endedTicket", link + "/download", 410, reader, headers=credential, code="SHARE_UNAVAILABLE")

    # 使用短期手工授权实际等待到期，不改数据库时间，也不替换应用时钟。
    expires = datetime.now(timezone.utc) + timedelta(seconds=3)
    probe.api("temporaryGrant", file + "/acl", 201, owner, "POST",
              {"subjectType": "USER", "subjectId": target, "permissions": ["VIEW", "DOWNLOAD"],
               "expiresAt": expires.isoformat()})
    require(probe.api("temporaryRead", file + "/download", 200, reader, raw=True)[0] == content, "temporaryBytes")
    time.sleep(max(0, (expires - datetime.now(timezone.utc)).total_seconds()) + 0.2)
    _, expired = probe.api("expired", file + "/download", 403, reader, code="ACL_EXPIRED")
    audits = [(denied, "DENIED"), (allowed, "SUCCESS"), (revoked, "DENIED"), (expired, "DENIED")]
    for headers, outcome in audits:
        trace = headers["X-Request-Id"]
        events, _ = probe.api("audit", "/audit-events?q=" + trace, 200, auditor)
        rows = [row for row in events["items"] if row["action"] == "FILE_DOWNLOAD" and row["requestId"] == trace]
        require(len(rows) == 1 and rows[0]["outcome"] == outcome and rows[0]["targetId"] == saved["id"]
                and rows[0]["actorId"] == target, "downloadAudit")
    probe.api("logout", "/auth/logout", 204, method="POST", headers={"Cookie": users["js"][2], "Origin": probe.origin})
    probe.api("endedSession", "/me", 401, reader, code="UNAUTHENTICATED")
    return {"syntheticBytes": len(content), "downloadAudits": len(audits), "approved": True,
            "revoked": True, "expired": True, "independentInvitation": True, "logout": True}


@contextmanager
def storage(root, use_minio):
    """默认不连接对象存储。联合验收仅接收本次新建的私桶参数，绝不载入已有库、桶、目录或密钥。"""
    if not use_minio:
        yield {"MIYU_STORAGE_PROVIDER": "local"}
        return
    from minio_runtime import initialize, provision, server
    folder = root / "store"
    settings = initialize(folder, free_port(8443))
    with server(folder, settings) as process:
        yield provision(folder, settings)
    require(process.poll() is not None, "minioCleanup")


def check_storage(root, mysql, config, length):
    """核对版本记录与唯一密文实体。独立查桶只使用受限账号，不把临时授权、对象名或 SDK 输出写入报告。"""
    files = root / "db" / "files"
    if config["MIYU_STORAGE_PROVIDER"] == "local":
        objects = list(files.iterdir())
        require(len(objects) == 1 and objects[0].is_file() and objects[0].stat().st_size == length + 16, "localObject")
        return {"provider": "LOCAL", "objects": 1, "ciphertextBytes": length + 16}

    from minio_runtime import executable, isolated_env
    rows = mysql("mysql", "-NBe", "SELECT storage_backend, storage_key, size_bytes FROM file_versions")
    backend, key, size = rows.decode("ascii").split()
    require(backend == "MINIO" and str(uuid.UUID(key)) == key and int(size) == length and not any(files.iterdir()),
            "minioVersion")
    endpoint = config["MIYU_MINIO_ENDPOINT"]
    require(re.fullmatch(r"http://127[.]0[.]0[.]1:[0-9]{1,5}", endpoint), "minioEndpoint")
    host = endpoint.removeprefix("http://")
    bucket = config["MIYU_MINIO_BUCKET"]
    app = config["MIYU_MINIO_ACCESS_KEY"] + ":" + config["MIYU_MINIO_SECRET_KEY"]
    env = dict(isolated_env(root / "store"), MC_UPDATE="off", MC_DISABLE_PAGER="1", MC_HOST_check=f"http://{app}@{host}")
    listing = subprocess.run([executable("MIYU_MC_BINARY", "mc"), "--json", "ls", "check/" + bucket + "/"],
                             cwd=root / "store", env=env, capture_output=True, check=True, timeout=15)
    # 全新桶只允许这次上传的一个对象。json.loads 对多条并列对象会拒绝，避免只验列表第一项。
    item = json.loads(listing.stdout)
    require(item["status"] == "success" and item["key"] == key and item["size"] == length + 16, "minioObject")
    anonymous = http.client.HTTPConnection("127.0.0.1", int(host.split(":")[1]), timeout=5)
    try:
        anonymous.request("GET", "/" + bucket + "/" + key)
        require(anonymous.getresponse().status == 403, "privateBucket")
    finally:
        anonymous.close()
    return {"provider": backend, "objects": 1, "ciphertextBytes": item["size"], "anonymousRead": 403,
            "localCopies": 0}


def digest(directory, paths):
    """用相对路径和文件内容标识本次构建或脚本。只统计显式选择的公开输入，不读任何运行目录。"""
    result = hashlib.sha256()
    for path in sorted(paths):
        if path.is_file() and path.name != ".DS_Store" and not path.name.startswith("._"):
            result.update(path.relative_to(directory).as_posix().encode() + b"\0")
            result.update(hashlib.sha256(path.read_bytes()).digest())
    return result.hexdigest()


def verify(root, use_minio=False):
    """先在独立副本构建，再运行单一新库。销毁临时目录之前校验子进程、代理缓存和原始事件的字段。"""
    build, state, certs, dist = (root / name for name in ("backend", "db", "https", "ui"))
    build.mkdir()
    shutil.copy2(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    source = BACKEND.parent / "frontend" / "dist"
    require((source / "index.html").is_file() and not any(p.is_symlink() for p in source.rglob("*")), "frontendBuild")
    shutil.copytree(source, dist)
    frontend_hash = digest(dist, dist.rglob("*"))
    scripts = [HERE / name for name in ("gateway.py", "check_gateway.py", "nginx.conf.template")]
    if use_minio:
        scripts.append(HERE.parent / "minio_runtime.py")
    gateway_hash = digest(HERE.parent, scripts)
    run(["mvn", "-o", "-B", "-ntp", "package"], build, BASE)
    jar, = (build / "target").glob("miyu-backend-*.jar")
    with isolated_mysql(state) as (mysql, port), storage(root, use_minio) as config:
        _, project = database_identity(root, mysql)
        env = dict(BASE, MIYU_DB_PORT=port, MIYU_LOCAL_STATE_DIRECTORY=str(state),
                   MIYU_HTTPS_PORT=str(free_port(8443)), MIYU_HTTPS_DIRECTORY=str(certs),
                   MIYU_FRONTEND_DIRECTORY=str(dist), MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"),
                   MIYU_MULTIPART_DIRECTORY=str(root / "parts"), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_AI="false", MIYU_HUTB_KNOWLEDGE="false", MIYU_KNOWLEDGE_SEMANTIC="false",
                   MIYU_HUTB_CORPUS_ROOT=str(root / "unused"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"),
                   MIYU_DEMO_ENABLED="true", SPRING_PROFILES_ACTIVE="mysql,https")
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + role for role in
                                              ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        # 准备 HTTPS 证书和业务环境后再为后端提供本轮存储配置。网关只接收启动工具所需的 PATH。
        env.update(config)
        with serve(jar, env, root) as (public, internal, folder, java, nginx):
            probe = Probe(public, folder)
            reject_direct(internal, probe.context)
            ingress(probe, dist)
            proof = flow(probe, mysql)
            require(not any(p.is_file() for name in ("body", "proxy") for p in (folder / name).rglob("*"))
                    and not list(folder.rglob("*.log")), "rawGatewayFiles")
        proof["storage"] = check_storage(root, mysql, config, proof["syntheticBytes"])
        require(java.poll() is not None and nginx.poll() is not None and not folder.exists(), "serverCleanup")
        # 等服务退出后再比对，确保最后一次未登录拒绝也已补记，不记录原始行或请求编号。
        rows = [line.split("\t") for file in (state / "api-events").glob("*.tsv")
                for line in file.read_text(encoding="ascii").splitlines()]
        require(len(rows) == len(probe.events) and all(len(row) == 5 for row in rows)
                and {row[1]: tuple(row[2:]) for row in rows} == probe.events, "requestEvents")
        require(not any(p.is_file() for p in (root / "parts").rglob("*")), "requestCleanup")
        proof.update(backendSha256=fingerprint(build), frontendSha256=frontend_hash, gatewaySha256=gateway_hash,
                     tls=sorted(probe.versions), clientCertificateRequired=True,
                     directConnectionRejected=True, staticResources=True, requests=len(rows),
                     apiEventsByStatus=dict(Counter(row[4] for row in rows)), syntheticRefreshSessions=4)
    check_cleanup(root, project)
    require(fingerprint(BACKEND) == proof["backendSha256"], "changedBackend")
    require(digest(source, source.rglob("*")) == frontend_hash == digest(dist, dist.rglob("*")), "changedFrontend")
    require(digest(HERE.parent, scripts) == gateway_hash, "changedGateway")
    return proof


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minio", action="store_true", help="在本次新建的回环 MinIO 完成实际上传、读取、撤权和私桶核对")
    args = parser.parse_args()
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        with tempfile.TemporaryDirectory(prefix="miyu-gateway-") as work:
            evidence = verify(Path(work), args.minio)
        require(not Path(work).exists(), "directoryCleanup")
        evidence.update(status="passed", cleanupVerified=True, completedAt=datetime.now(timezone.utc).isoformat())
        print(json.dumps(evidence, sort_keys=True, indent=2))
    except Exception as error:
        label = str(error) if type(error) is ValueError and re.fullmatch("[a-zA-Z0-9]{1,60}", str(error)) else type(error).__name__
        sys.exit("网关验收未完成，失败阶段 " + label)
