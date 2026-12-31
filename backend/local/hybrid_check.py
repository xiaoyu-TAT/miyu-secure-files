#!/usr/bin/env python3
"""一条命令检查真实的 HTTPS 业务、Dify 工作流、回调、权限与复用。只替换两个远程模型。"""
from contextlib import redirect_stdout
import io
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sys
import tempfile

# 只按固定路径加载本机脚本。不会从父进程继承 Python 插件或模型凭据。
LOCAL = Path(__file__).resolve().parent
sys.path.insert(0, str(LOCAL))
from dify import runtime
from dify.verify import verify as verify_workflow
from security_check import BACKEND, fingerprint
from workspace_check import verify as drive
from nginx.check_gateway import storage


def check(directory, home, created):
    runtime.check_local()
    runtime.check_directory(home)
    runtime.listen_check(18847)
    # 占位值只满足本机私有文件格式检查。网络动作由测试类替换，产品地址和运行模式不可通过客户端变更。
    for name in ("DEEPSEEK_API_KEY", "SILICONFLOW_API_KEY"):
        value = secrets.token_urlsafe(30).encode()
        runtime.private_file(home / name, value)
        created[name] = ((home / name).lstat().st_ino, hashlib.sha256(value).digest())
    session = runtime.Session(home)
    digest = fingerprint(BACKEND)
    session.create(18981)
    try:
        session.launch()
        ledger = io.StringIO()
        with redirect_stdout(ledger):
            verify_workflow(session, runtime.require)
        checks = re.findall(r"^.+ 通过，HTTP ([1-5][0-9]{2})，回调 ([01]) 次。$", ledger.getvalue(), re.M)
        runtime.require(len(checks) == 20, "Dify 受控请求记录不完整。")
        print("Dify 合成输入、编排和输出检查通过", file=sys.stderr, flush=True)
        with storage(directory, True) as config, redirect_stdout(sys.stderr):
            report = drive(directory, hybrid_home=home, hybrid_storage=config)
        runtime.require(fingerprint(BACKEND) == digest, "验证期间源码发生变化，需重新执行。")
    finally:
        session.close()
    runtime.require(not session.key.exists() and not session.directory.exists(), "编排临时文件回收失败。")
    return dict(backendSha256=digest, workflowChecks=len(checks), workflowCallbacks=sum(int(c[1]) for c in checks),
                phases=["hybrid","hybrid_restart"], modelMode="ISOLATED", verifiedWithdraw=True,
                cleanupVerified=True, **report)


if __name__ == "__main__":
    os.umask(0o077)
    # 编排资源的清理可能需要先恢复 Docker。不要让通用临时目录清理把唯一恢复记录一并带走。
    home = Path(tempfile.mkdtemp(prefix="miyu-hybrid-workflow-")).resolve()
    created = {}
    try:
        with tempfile.TemporaryDirectory(prefix="miyu-hybrid-") as tmp:
            result = check(Path(tmp).resolve(), home, created)
    finally:
        if os.path.lexists(home / runtime.MARKER):
            print(f"编排尚未回收。保留本轮目录供 runtime.py clean --home {home} 使用。", file=sys.stderr)
        else:
            # 占位文件只按本次创建的身份和内容回收，额外文件或已替换的对象原样保留。
            for name, (inode, signature) in created.items():
                path = home / name
                if (not path.is_symlink() and path.is_file() and path.stat().st_ino == inode
                        and path.stat().st_size == 40 and hashlib.sha256(path.read_bytes()).digest() == signature):
                    path.unlink()
            if any(home.iterdir()):
                print(f"检测到额外文件或替换，已保留本轮目录 {home}。", file=sys.stderr)
            else:
                home.rmdir()
    print(json.dumps(result))
