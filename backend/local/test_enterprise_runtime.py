#!/usr/bin/env python3
"""一体入口合成回归。只复制启动代码，随机回环端口和自建进程代替服务，不接触 Docker、已有桶或密钥。"""
from pathlib import Path
import os
import select
import shutil
import signal
import socket
import subprocess
import sys
import time
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import enterprise_runtime as enterprise
import minio_runtime as stores
import test_launch

write = test_launch.write

# 替身保持与真实入口相同的父子进程关系。信号收尾顺序写到合成目录，不打印凭据或服务原始输出。
SERVICE = """import os,signal,sys,time
from pathlib import Path
def observe(folder,name):
    def stop(*_):
        (folder/(name+'-stopped')).touch()
        sys.exit(0)
    signal.signal(signal.SIGTERM,stop)
    (folder/name).write_text(str(os.getpid()))
"""
STORE = SERVICE + """
from http.server import BaseHTTPRequestHandler, HTTPServer
class Ready(BaseHTTPRequestHandler):
    def do_GET(self):
        assert self.path == '/minio/health/ready'
        self.send_response_only(200)
        self.send_header('Server','MinIO')
        self.send_header('X-Amz-Request-Id','test')
        self.end_headers()
    def log_message(self,*_): pass
assert set(os.environ).isdisjoint({'MIYU_MINIO_ACCESS_KEY','MIYU_MINIO_SECRET_KEY','MIYU_DB_APP_PASSWORD'})
observe(Path.cwd(),'store')
with HTTPServer(('127.0.0.1',int(sys.argv[3].split(':')[1])),Ready) as server:
    server.timeout=0.1
    while not Path('exit-store').exists(): server.handle_request()
"""
DIFY = SERVICE + """
assert sys.argv[1:3] == ['serve','--home']
assert not any(k.startswith('MIYU_') for k in os.environ)
home=Path(sys.argv[3])
observe(home,'dify')
if (home/'fail').exists(): sys.exit(1)
if not (home/'delay').exists(): print('Dify 已就绪，入口为合成替身',flush=True)
while not (home/'expire').exists():
    if (home/'crash').exists(): os.kill(os.getpid(), signal.SIGKILL)
    time.sleep(0.03)
(home/'dify-stopped').touch()
"""
GATEWAY = SERVICE + """
env=os.environ
assert env['MIYU_COMPOSE_PROJECT']=='miyu-enterprise' and env['MIYU_DB_PORT']=='15406'
assert env['MIYU_STORAGE_PROVIDER']=='minio' and env['MIYU_MINIO_ACCESS_KEY']=='x'*20
assert env['MIYU_ENTERPRISE_ACCOUNTS']=='true' and env['MIYU_SEED_DEMO_ACCOUNTS']=='false'
assert env['MIYU_HUTB_KNOWLEDGE']==env['MIYU_HUTB_AI']=='false'
assert env['MIYU_DB_APP_PASSWORD']=='synthetic-db' and env['MIYU_DEMO_OWNER']=='synthetic-demo'
assert not {'MIYU_MINIO_ENV_FILE','MIYU_ENTERPRISE_STORE_ID','MINIO_ROOT_USER','MINIO_ROOT_PASSWORD',
            'DEEPSEEK_API_KEY','SILICONFLOW_API_KEY','DIFY_APP_KEY','MIYU_SEARCH_CLOUD'} & env.keys()
Path('model').write_text(env['MIYU_ENTERPRISE_AI'])
Path('monitor').write_text(env.get('MIYU_ENTERPRISE_DIFY_PID','')+'|'+env.get('MIYU_ENTERPRISE_COORDINATOR_PID',''))
observe(Path.cwd(),'gateway')
while True: time.sleep(0.05)
"""


class EnterpriseTests(unittest.TestCase):
    """沿用网关测试的合成企业卷标记、工具链和不允许构建进程继承业务凭据的断言。"""

    def setUp(self):
        fixture = test_launch.StartupTests()
        self.addCleanup(fixture.doCleanups)
        fixture.setUp()
        self.root = fixture.root
        self.home = self.root.parent
        # 污染的父环境不能充当本轮服务。替身已就绪也必须由协调器重新提供这两个编号。
        self.env = dict(fixture.env, HOME=str(self.home), MIYU_SEARCH_CLOUD="true",
                        MIYU_ENTERPRISE_DIFY_PID="1", MIYU_ENTERPRISE_COORDINATOR_PID="1")
        self.demo = self.home / "miyu-minio-demo"
        self.ai = self.home / ".config/miyu/enterprise"
        self.local = self.root / "backend/local"
        for name in ("minio_runtime.py", "enterprise_runtime.py"):
            shutil.copyfile(HERE / name, self.local / name)
        write(self.root / "jdk/bin/nginx", "#!/bin/bash\nexit 92\n", 0o700)
        write(self.home / "miyu-minio-tools/minio", "#!" + sys.executable + "\n" + STORE, 0o700)
        write(self.local / "nginx/gateway.py", GATEWAY)
        write(self.local / "dify/runtime.py", DIFY)
        for name in ("DEEPSEEK_API_KEY", "SILICONFLOW_API_KEY"):
            write(self.ai / name, "synthetic-not-a-provider-key")
        with socket.socket() as temporary:
            temporary.bind(("127.0.0.1", 0))
            self.port = temporary.getsockname()[1]
        settings = stores.initialize(self.demo, self.port)
        bucket = settings["bucket"]
        self.original = self.demo / "objects" / bucket
        self.original.mkdir(mode=0o700)
        system = self.demo / "objects/.minio.sys"
        write(system / "format.json", "{}")
        self.metadata = system / "buckets" / bucket / ".metadata.bin/xl.meta"
        for directory in (system / "buckets", system / "buckets" / bucket):
            directory.mkdir(mode=0o700)
        write(self.metadata, "test")
        fields = dict(MIYU_STORAGE_PROVIDER="minio", MIYU_MINIO_ENDPOINT=f"http://127.0.0.1:{self.port}",
                      MIYU_MINIO_BUCKET=bucket, MIYU_MINIO_ACCESS_KEY="x"*20, MIYU_MINIO_SECRET_KEY="y"*40)
        self.app = self.demo / "app.env"
        write(self.app, "".join(f"export {k}={v}\n" for k, v in fields.items()))

    def start(self, **settings):
        p = subprocess.Popen(["/bin/bash", self.root / "start.sh", "enterprise"], cwd=self.root,
                             env={**self.env, **settings}, stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        self.addCleanup(self.cleanup_process, p)
        return p

    @staticmethod
    def cleanup_process(process):
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=15)
        process.stdout.close()

    def await_file(self, process, path):
        deadline = time.monotonic()+15
        while not path.is_file() and process.poll() is None and time.monotonic() < deadline:
            time.sleep(0.04)
        self.assertTrue(path.is_file(), path.name + " 未就绪")

    def finish(self, process, success):
        output = process.communicate(timeout=18)[0]
        self.assertEqual(process.returncode == 0, success)
        for secret in (b"x"*20, b"y"*40, b"synthetic-"):
            self.assertNotIn(secret, output)

    def assert_gateway(self, process, enabled):
        self.await_file(process, self.root / "gateway")
        self.assertEqual((self.root / "model").read_text(), "true" if enabled else "false")
        expected = (self.ai / "dify").read_text() + "|" + str(process.pid) if enabled else "|"
        self.assertTrue((self.root / "monitor").read_text() == expected, "网关未绑定本轮监护进程")
        self.assertEqual((self.root / "prepared").read_text().splitlines(), ["selected","built","built","built"])

    def test_local_only_default_and_term(self):
        process = self.start()
        self.assert_gateway(process, False)
        self.assertFalse((self.ai / "dify").exists())
        process.terminate()
        self.finish(process, True)
        self.assertTrue((self.root / "gateway-stopped").exists())
        self.assertTrue((self.demo / "store-stopped").exists())
        self.assertTrue(self.metadata.is_file())

    def test_opt_in_and_interrupt(self):
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.assert_gateway(process, True)
        process.send_signal(signal.SIGINT)
        self.finish(process, True)
        self.assertTrue((self.ai / "dify-stopped").is_file())
        self.assertTrue((self.demo / "store-stopped").is_file())

    def test_stop_during_orchestration_startup(self):
        (self.ai / "delay").touch()
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.await_file(process, self.ai / "dify")
        process.terminate()
        self.finish(process, True)
        self.assertTrue((self.ai / "dify-stopped").exists())
        self.assertTrue((self.demo / "store-stopped").exists())
        self.assertFalse((self.root / "prepared").exists())

    def test_term_during_gateway_build_stops_its_own_subprocess(self):
        # 构建中的 gateway 仍由 Bash 持有，光通知 Bash 可能让正在运行的命令成为孤儿。
        # 独立于该进程组的其他工具和容器不属于本轮启动器。
        write(self.root / "jdk/bin/mvn", "#!" + sys.executable + "\n" + SERVICE + """
observe(Path.cwd(),'builder')
while True: time.sleep(0.05)
""", 0o700)
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.await_file(process, self.root / "builder")
        process.terminate()
        self.finish(process, True)
        self.assertTrue((self.root / "builder-stopped").is_file())
        self.assertTrue((self.ai / "dify-stopped").is_file())
        self.assertTrue((self.demo / "store-stopped").is_file())
        self.assertFalse((self.root / "gateway").exists())

    def test_optional_orchestration_failure_falls_back(self):
        (self.ai / "fail").touch()
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.assert_gateway(process, False)
        self.assertTrue((self.ai / "dify").is_file())
        process.terminate()
        self.finish(process, True)

    def test_expiry_leaves_gateway_running_but_storage_exit_stops_it(self):
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.assert_gateway(process, True)
        (self.ai / "expire").touch()
        self.await_file(process, self.ai / "dify-stopped")
        self.assertIsNone(process.poll())
        self.assertFalse((self.root / "gateway-stopped").exists())
        (self.demo / "exit-store").touch()
        self.finish(process, False)
        self.assertTrue((self.root / "gateway-stopped").exists())

    def test_abnormal_dify_exit_reports_cleanup_without_stopping_gateway(self):
        # 只中止独立替身。模拟 SIGKILL 导致服务未执行 finally，即使凭据仍存在也要提示回收。
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.assert_gateway(process, True)
        write(self.ai / "DIFY_APP_KEY", "synthetic-leftover")
        (self.ai / "crash").touch()
        output = b""
        deadline = time.monotonic()+8
        while b"clean" not in output and time.monotonic() < deadline:
            if select.select([process.stdout], [], [], 0.2)[0]:
                chunk = os.read(process.stdout.fileno(), 1024)
                if not chunk:
                    break
                output += chunk
        self.assertTrue(b"clean" in output and "本机检索".encode() in output)
        self.assertNotIn(b"synthetic-", output)
        self.assertIsNone(process.poll())
        self.assertFalse((self.root / "gateway-stopped").exists())
        self.assertTrue((self.ai / "DIFY_APP_KEY").is_file())
        process.terminate()
        self.finish(process, True)

    def test_missing_store_or_swapped_configuration_never_initializes(self):
        for path in (self.original, self.metadata):
            moved = path.rename(path.with_name("absent"))
            self.finish(self.start(), False)
            self.assertFalse(path.exists())
            moved.rename(path)
        write(self.app, self.app.read_text().replace(str(self.port), "19002" if self.port != 19002 else "19003"))
        self.finish(self.start(), False)
        self.assertFalse((self.demo / "store").exists())
        self.assertFalse((self.root / "prepared").exists())

    def test_conflicting_instances_and_existing_process_are_untouched(self):
        self.finish(self.start(MIYU_MINIO_ENV_FILE=str(self.app)), False)
        self.finish(self.start(MIYU_COMPOSE_PROJECT="other", MIYU_LOCAL_STATE_DIRECTORY=str(self.home)), False)
        with socket.socket() as occupied:
            occupied.bind(("127.0.0.1", self.port))
            occupied.listen()
            self.finish(self.start(), False)
            self.assertEqual(occupied.getsockname()[1], self.port)
        (self.root / "backend/.local/enterprise.primary").unlink()
        self.finish(self.start(), False)
        self.assertFalse((self.root / "prepared").exists())
        self.assertFalse((self.demo / "store").exists())

    def test_avoid_stale_dify_and_application_config(self):
        write(self.ai / "DIFY_APP_KEY", "synthetic-foreign")
        process = self.start(MIYU_ENTERPRISE_AI="true")
        self.assert_gateway(process, False)
        process.terminate()
        self.finish(process, True)
        self.assertFalse((self.ai / "dify").exists())
        self.assertEqual((self.ai / "DIFY_APP_KEY").read_text(), "synthetic-foreign")
        env = {}
        enterprise.storage({"MIYU_MINIO_HOME": str(self.demo)}, env)
        write(self.app, self.app.read_text().replace(str(self.port), "19002" if self.port != 19002 else "19003"))
        with patch.object(enterprise.launch, "check_store") as probe, self.assertRaises(RuntimeError):
            enterprise.launch.configure("gateway", env)
        probe.assert_not_called()


if __name__ == "__main__":
    unittest.main()
