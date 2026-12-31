"""复验短时编排会话的重启与回收。仅对本进程刚创建的前台子进程模拟意外中断。

两个演示均使用临时目录和内核分配的回环端口，不监听 18847，也不发送问题。
应用凭据不输出。若 Docker 在演练中意外停止，保留专属状态，以便恢复后执行 clean。
"""
import os
from pathlib import Path
import secrets
import selectors
import socket
import subprocess
import sys
import tempfile


RUNTIME = Path(__file__).resolve().with_name("runtime.py")


def expect(condition):
    if not condition:
        raise RuntimeError


def exercise(home, port):
    def command(action):
        return [sys.executable, "-IB", str(RUNTIME), action, "--home", str(home), "--port", str(port)]

    def once(action):
        return subprocess.run(command(action), capture_output=True, timeout=130).returncode

    key = home / "DIFY_APP_KEY"
    last = None
    for cycle in (1, 2):
        child = subprocess.Popen(command("serve"), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            with selectors.DefaultSelector() as ready:
                ready.register(child.stdout, selectors.EVENT_READ)
                expect(ready.select(360) and "就绪" in child.stdout.readline())
                expect(key.is_file() and key.read_bytes() != last)
                last = key.read_bytes()
                print(f"第 {cycle} 次启动取得独立的应用凭据。", flush=True)
                if cycle == 1:
                    expect(once("serve") != 0 and once("clean") != 0 and key.read_bytes() == last)
                    # 等过一次容器状态检查，确认前台进程确实在持续看管本轮资源。
                    expect(not ready.select(17) and child.poll() is None)
                    child.terminate()
                    child.communicate(timeout=130)
                    expect(child.returncode == 0 and not key.exists())
                    print("拒绝重叠部署及运行中清理，正常停机回收通过。", flush=True)
                else:
                    # 仅中断 subprocess.Popen 返回的本轮子进程，不按名称或端口定位进程。
                    child.kill()
                    child.communicate(timeout=30)
                    replacement = secrets.token_bytes(64)
                    other = home / "synthetic"
                    other.write_bytes(replacement)
                    os.replace(other, key)
                    # 模拟本机工具额外留下的文件。应先清空本轮容器和凭据，再保留状态供后续重试。
                    marker = home / ".miyu-dify-session"
                    extra = marker / "synthetic-note"
                    content = secrets.token_bytes(48)
                    with extra.open("xb") as note:
                        note.write(content)
                    try:
                        expect(once("clean") != 0 and key.read_bytes() == replacement)
                        expect({item.name for item in marker.iterdir()} == {"state", extra.name})
                        expect(extra.read_bytes() == content)
                    finally:
                        # 仅回收本用例写入的合成样本，其他文件保持原样。
                        if not extra.is_symlink() and extra.is_file() and extra.read_bytes() == content:
                            extra.unlink()
                    expect(once("clean") == 0 and key.read_bytes() == replacement and not marker.exists())
                    key.unlink()
                    print("中断后清理通过，保留了后来替换的同名合成文件。", flush=True)
                    # 无状态时只可收回空目录。若有未识别的文件，手动清理也不能猜测其归属。
                    marker.mkdir(mode=0o700)
                    with extra.open("xb") as note:
                        note.write(content)
                    expect(once("clean") != 0 and extra.read_bytes() == content)
                    extra.unlink()
                    expect(once("clean") == 0 and not marker.exists())
                    print("额外文件已保留，移开后可继续清理。", flush=True)
        finally:
            if child.poll() is None:
                child.terminate()
                child.communicate(timeout=130)
            if (home / ".miyu-dify-session").is_dir():
                once("clean")


if __name__ == "__main__":
    os.umask(0o077)
    directory = Path(tempfile.mkdtemp(prefix="miyu-dify-life-")).resolve()
    try:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            assigned = sock.getsockname()[1]
        exercise(directory, assigned)
        directory.rmdir()
    except Exception:
        if not any(directory.iterdir()):
            directory.rmdir()
        else:
            print("如需继续清理，请对本次临时目录执行 clean --home", directory, file=sys.stderr)
        sys.exit("本机编排的生命周期检查未通过。")
