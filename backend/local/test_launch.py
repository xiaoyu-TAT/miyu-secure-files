#!/usr/bin/env python3
"""工作台启动回归。仅复制入口代码，使用合成配置和构建替身，不连接任何存量实例。"""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import launch


def write(path, text, mode=0o600):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    path.chmod(mode)


class PrivateConfigurationTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="miyu-launch-")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.file = self.root / "bucket" / "app.env"
        self.values = {
            "MIYU_STORAGE_PROVIDER": "minio",
            "MIYU_MINIO_ENDPOINT": "http://127.0.0.1:19000",
            "MIYU_MINIO_BUCKET": "miyu-" + "a" * 16,
            "MIYU_MINIO_ACCESS_KEY": "x" * 20,
            "MIYU_MINIO_SECRET_KEY": "y" * 40,
        }
        self.body = "".join(f"export {k}={v}\n" for k, v in self.values.items())
        write(self.file, self.body)
        self.env = {launch.APP_FILE: str(self.file)}

    def test_opt_in_only_and_never_contact_other_endpoints(self):
        with patch.object(launch, "check_store") as check:
            self.assertEqual(launch.configure("https", {}), {"MIYU_STORAGE_PROVIDER": "local"})
            check.assert_not_called()
            self.assertEqual(launch.configure("gateway", self.env), self.values)
            check.assert_called_once_with(self.values, 8443, 13306)
            for key in [*self.values, "MIYU_STORAGE_MINIO_ENDPOINT"]:
                with self.subTest(name=key), self.assertRaises(RuntimeError):
                    launch.configure("https", {**self.env, key: "override"})
            for value in ["", "app.env", str(self.file) + ".missing"]:
                with self.assertRaises(RuntimeError):
                    launch.configure("https", {launch.APP_FILE: value})
            self.assertEqual(check.call_count, 1)

    def test_format_never_evaluates_assignments_or_returns_values_on_error(self):
        marker = self.root / "must-not-run"
        for malformed in [self.body + "export SERVER_PORT=9091\n", self.body + self.body,
                          self.body.replace("19000", "19000/path"), self.body.replace("127.0.0.1", "localhost"),
                          self.body.replace("minio\n", "local\n"), self.body.replace("export ", ""),
                          self.body + "x" * launch.MAX_BYTES, self.body.replace("export MIYU_MINIO_BUCKET", "\rexport MIYU_MINIO_BUCKET"),
                          self.body.replace(self.values["MIYU_MINIO_ACCESS_KEY"], f"$(touch {marker})"),
                          self.body.split("export MIYU_MINIO_SECRET_KEY")[0]]:
            write(self.file, malformed)
            with self.assertRaisesRegex(RuntimeError, "^" + launch.INVALID + "$"):
                launch.read_settings(str(self.file))
        self.assertFalse(marker.exists())

    def test_private_regular_owned_document_outside_project(self):
        for path, mode in [(self.file, 0o644), (self.file, 0o400), (self.file.parent, 0o750)]:
            original = path.stat().st_mode
            path.chmod(mode)
            with self.assertRaises(RuntimeError):
                launch.read_settings(str(self.file))
            path.chmod(original)
        with patch.object(launch, "ROOT", self.root), self.assertRaises(RuntimeError):
            launch.read_settings(str(self.file))
        with patch.object(os, "getuid", return_value=-1), self.assertRaises(RuntimeError):
            launch.read_settings(str(self.file))
        alias = self.root / "alias"
        alias.symlink_to(self.file.parent)
        with self.assertRaises(RuntimeError):
            launch.read_settings(str(alias / self.file.name))
        original = self.file.rename(self.file.with_name("other"))
        self.file.symlink_to(original)
        with self.assertRaises(RuntimeError):
            launch.read_settings(str(self.file))
        self.file.unlink()
        os.link(original, self.file)
        with self.assertRaises(RuntimeError):
            launch.read_settings(str(self.file))
        self.file.unlink()
        os.mkfifo(self.file, 0o600)
        with self.assertRaises(RuntimeError):
            launch.read_settings(str(self.file))

    def test_probe_uses_no_app_credentials_and_rejects_redirects(self):
        with patch.object(launch.http.client, "HTTPConnection") as client:
            for port in (8443, 19000, 99999):
                with self.assertRaises(RuntimeError):
                    launch.check_store(dict(self.values, MIYU_MINIO_ENDPOINT=f"http://127.0.0.1:{port}"), 8443, 19000)
            client.assert_not_called()
            connection = client.return_value
            response = connection.getresponse.return_value
            response.getheader.side_effect = {"Server": "MinIO", "X-Amz-Request-Id": "synthetic"}.get
            response.status = 302
            with self.assertRaises(RuntimeError):
                launch.configure("gateway", self.env)
            connection.request.assert_called_once_with("GET", "/minio/health/ready")
            connection.close.assert_called_once()
            response.status = 200
            self.assertEqual(launch.configure("gateway", self.env), self.values)
            client.assert_called_with("127.0.0.1", 19000, timeout=2)

    def test_config_reaches_the_launcher_only_in_the_environment(self):
        jar = self.root / "backend/target/miyu-backend-0.0.1-SNAPSHOT.jar"
        write(jar, "synthetic")
        for mode, entry in [("https", "run-jar.sh"), ("gateway", "nginx/gateway.py")]:
            with patch.object(launch, "ROOT", self.root), patch.object(launch, "configure", return_value=self.values), \
                    patch.dict(os.environ, {**self.env, "SPRING_PROFILES_ACTIVE": "mysql,https"}, clear=True), \
                    patch.object(sys, "argv", ["launch.py", "run", mode]), patch.object(os, "execve") as execute, \
                    patch("builtins.print"):
                launch.main()
                _, arguments, env = execute.call_args.args
                self.assertIn(str(HERE / entry), arguments)
                self.assertEqual(arguments[-1], str(jar))
                self.assertNotIn(launch.APP_FILE, env)
                for key, val in self.values.items():
                    self.assertEqual(env.get(key), val)
                    self.assertNotIn(val, arguments)


class StartupTests(unittest.TestCase):
    """跑真实的 start.sh、实例选择和 Python 交接。伪造的外部程序在发现任何业务口令时立即报错。"""

    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="miyu-standalone-")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve() / "含空格 的项目"
        local = self.root / "backend/local"
        for path in ["start.sh", "backend/local/mysql/instance.sh", "backend/local/launch.py"]:
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(launch.ROOT / path, self.root / path)
        self.state = self.root / "backend/.local/enterprise"
        self.state.mkdir(parents=True)
        (self.state / "files").mkdir()
        write(self.state.parent / "enterprise.primary", "synthetic")
        for name in ("ca.pem", "server.pem", "server.key"):
            write(self.state / "https" / name, "synthetic")
        write(self.state / "mysql.env", "MIYU_DB_APP_PASSWORD=synthetic-db\nMIYU_DB_ROOT_PASSWORD=synthetic-admin\n")
        write(self.state / "https/runtime.env", "MIYU_FILE_STORAGE_KEY=synthetic-file\n")
        write(self.state / "https/demo.env", "MIYU_DEMO_OWNER=synthetic-demo\n")
        tools = self.root / "jdk/bin"
        self.env = {"PATH": str(tools) + os.pathsep + "/usr/bin:/bin", "JAVA_HOME": str(tools.parent),
                    "HOME": str(self.root)}
        write(tools / "javac", "#!/bin/bash\necho javac 21\n", 0o700)
        write(tools / "openssl", "#!/bin/bash\necho OpenSSL 3.5.0\n", 0o700)
        (tools / "python3").symlink_to(sys.executable)
        for name in ("docker", "node", "perl", "java"):
            write(tools / name, "#!/bin/bash\nexit 92\n", 0o700)
        # 路径、业务口令及应用凭据都不允许被构建脚本继承。
        for name in ("mvn", "npm"):
            write(tools / name, """#!/bin/bash
for key in MIYU_DB_APP_PASSWORD MIYU_DB_ROOT_PASSWORD MIYU_FILE_STORAGE_KEY MIYU_DEMO_OWNER MIYU_MINIO_SECRET_KEY MIYU_MINIO_ENV_FILE; do
    [[ -z "${!key-}" ]] || exit 93
done
echo built >> prepared
""", 0o700)
        write(local / "mysql/up.sh", "echo selected >> prepared\n")
        write(local / "https/prepare.sh", "exit 0\n")
        write(local / "antivirus/runtime.py", "pass\n")
        write(self.root / "backend/target/miyu-backend-0.0.1-SNAPSHOT.jar", "synthetic")
        write(local / "run-jar.sh", "exec python3 -IB backend/local/nginx/gateway.py direct\n")
        write(local / "nginx/gateway.py", """import os,sys
from pathlib import Path
e = os.environ
assert e["MIYU_COMPOSE_PROJECT"] == "miyu-enterprise" and e["MIYU_DB_PORT"] == "15406"
assert Path(e["MIYU_FILE_STORAGE_DIRECTORY"]) == Path.cwd() / "backend/.local/enterprise/files"
assert e["MIYU_DB_APP_PASSWORD"] == "synthetic-db" and e["MIYU_DEMO_OWNER"] == "synthetic-demo"
assert e["MIYU_FILE_STORAGE_KEY"] == "synthetic-file" and "MIYU_DB_ROOT_PASSWORD" not in e
assert e["SPRING_PROFILES_ACTIVE"] == "mysql,https" and e["MIYU_STORAGE_PROVIDER"] == "local"
Path("result").write_text("direct" if sys.argv[1] == "direct" else "gateway")
""")

    def start(self, mode, **extras):
        return subprocess.run(["/bin/bash", self.root / "start.sh", mode], cwd=self.root, env={**self.env, **extras},
                              stdin=subprocess.DEVNULL, capture_output=True, timeout=20)

    def test_invalid_input_precedes_instance_startup(self):
        for mode, extra in [("bogus", {}), ("https", {"MIYU_MINIO_ENV_FILE": ""}),
                            ("mysql", {"MIYU_MINIO_ENV_FILE": "invalid"}),
                            ("https", {"MIYU_MINIO_ENV_FILE": "/missing/app.env"}),
                            ("https", {"MIYU_MINIO_SECRET_KEY": "synthetic-override"}),
                            ("https", {"MIYU_STORAGE_MINIO_ENDPOINT": "synthetic-override"}),
                            ("gateway", {})]:
            result = self.start(mode, **extra)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn(b"synthetic-", result.stderr + result.stdout)
            self.assertFalse((self.root / "prepared").exists())

    def test_two_modes_share_the_exact_same_enterprise_instance(self):
        write(self.root / "jdk/bin/nginx", "#!/bin/bash\nexit 92\n", 0o700)
        for mode, expected in [("https", "direct"), ("gateway", "gateway")]:
            result = self.start(mode, MIYU_DB_APP_PASSWORD="prior", MIYU_DEMO_OWNER="prior", MIYU_FILE_STORAGE_KEY="prior")
            self.assertEqual(result.returncode, 0)
            self.assertEqual((self.root / "result").read_text(), expected)
            self.assertEqual((self.root / "prepared").read_text().splitlines(), ["selected", "built", "built", "built"])
            self.assertNotIn(b"synthetic-", result.stderr + result.stdout)
            (self.root / "prepared").unlink()
            (self.root / "result").unlink()


if __name__ == "__main__":
    unittest.main()
