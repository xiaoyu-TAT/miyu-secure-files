"""在临时目录模拟 Git 的空字符分隔输出。测试不初始化仓库、不执行 Git、不操作实际索引。"""
import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import check_scope


class ScopeTests(unittest.TestCase):
    SHA = "a" * 40

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve() / "repo"
        self.root.mkdir()
        self.file = self.root.parent / "allow.txt"
        self.file.write_text("A.java\n", encoding="utf-8")
        self.args = ["--allow-file", str(self.file)]
        self.outputs = {}

    def fake_git(self, command, *, cwd, check, capture_output, timeout):
        """校验路径来自仓库根，分别给出暂存、未暂存、新建、基线差异，重命名模拟为删加。"""
        self.assertEqual(command[:2], ["git", "--no-optional-locks"])
        self.assertTrue(check and capture_output)
        args = command[2:]
        if args == ["rev-parse", "--show-toplevel"]:
            output = str(self.root) + "\n"
        else:
            self.assertEqual(cwd, self.root)
            if args[0] == "rev-parse":
                self.assertEqual(args[1], "--verify")
                output = self.SHA + "\n"
            elif args[0] == "ls-files":
                self.assertEqual(args, ["ls-files", "--others", "--exclude-standard", "-z", "--"])
                output = self.outputs.get("new", "")
            else:
                self.assertEqual(args[0], "diff")
                self.assertTrue({"--no-renames", "--name-only", "-z"}.issubset(args))
                if "--cached" in args:
                    self.assertEqual(args[-2:], ["HEAD", "--"])
                    key = "staged"
                elif "HEAD" in args:
                    self.assertEqual(args[-3:], [self.SHA, "HEAD", "--"])
                    key = "base"
                else:
                    key = "unstaged"
                output = self.outputs.get(key, "")
        return subprocess.CompletedProcess(command, 0, stdout=output.encode())

    def invoke(self, args, expected, mock=None):
        out, err = io.StringIO(), io.StringIO()
        with patch.object(subprocess, "run", side_effect=mock or self.fake_git), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            self.assertEqual(check_scope.main(args), expected)
        self.assertEqual(err.getvalue(), "")
        counts = json.loads(out.getvalue())
        self.assertEqual(set(counts), {"changed", "allowed", "outside", "blocked", "errors", "allowlistChecked"})
        self.assertTrue(all(type(n) is int and n >= 0 for n in counts.values()))
        return counts

    def test_union_counts_each_file_once_including_staged_then_reverted(self):
        self.outputs = dict(staged="A.java\0", unstaged="A.java\0B.java\0", new="目录/有 空格.java\0")
        self.assertEqual(self.invoke(self.args, 1)["outside"], 2)
        self.file.write_text("A.java\nB.java\n目录/有 空格.java", encoding="utf-8")
        counts = self.invoke(self.args, 0)
        self.assertEqual((counts["changed"], counts["allowed"], counts["allowlistChecked"]), (3, 3, 1))

    def test_both_rename_paths_and_local_edits_with_base(self):
        self.outputs = dict(base="old.java\0A.java\0", unstaged="C.java\0")
        args = self.args + ["--base", self.SHA[:7]]
        self.assertEqual(self.invoke(args, 1)["outside"], 2)
        self.file.write_text("old.java\nA.java\nC.java\n", encoding="utf-8")
        self.invoke(args, 0)

    def test_ci_counts_do_not_imply_authorization(self):
        self.outputs = dict(base="A.java\0")
        args = ["--base", self.SHA]
        self.assertEqual(self.invoke(args, 0)["allowlistChecked"], 0)
        self.outputs["staged"] = "backend/.local/files/item\0"
        self.assertEqual(self.invoke(args, 1)["blocked"], 1)
        self.outputs = dict(base="docs/security-evidence/backend-2026-12-21.json\0")
        self.invoke(args, 0)

    def test_sensitive_or_invalid_paths_stay_blocked_even_when_listed(self):
        for name in ("../x", "/x", "./x", "x//a", "*.java", " x", "x ", "x\tb", "C:\\x",
                     "backend/.local/x", "api_key.txt", ".env.local", "x.PEM", "output/result.json",
                     "capture.har", "private.pem.bak", "key.txt", "stderr.txt", "history.jsonl",
                     "docs/security-evidence/raw-data.json", "docs/security-evidence/batch/ok.json"):
            with self.subTest(name=name):
                self.file.write_text(name + "\n", encoding="utf-8")
                self.outputs = dict(staged=name + "\0")
                self.assertEqual(self.invoke(self.args, 1)["blocked"], 1)

    def test_manifest_must_be_external_and_unambiguous(self):
        for data in ("", "\n", "A.java\n\nB.java", "A.java\nA.java"):
            self.file.write_text(data, encoding="utf-8")
            self.invoke(self.args, 2)
        inside = self.root / "list"
        inside.write_text("A.java", encoding="utf-8")
        link = self.root.parent / "proxy"
        link.symlink_to(inside)
        for path in (inside, link, Path("relative.txt")):
            self.invoke(["--allow-file", str(path)], 2)

    def test_symlink_cannot_point_out_of_the_tree(self):
        (self.root / "A.java").symlink_to(self.file)
        self.outputs = dict(new="A.java\0")
        self.assertEqual(self.invoke(self.args, 1)["blocked"], 1)

    def test_git_or_input_failure_returns_counts_only(self):
        for args in ([], self.args * 2, ["--base", "HEAD"], ["--base", "b" * 40], ["--unexpected", "private"]):
            self.assertEqual(self.invoke(args, 2)["errors"], 1)
        self.outputs = dict(new="truncated")
        self.invoke(self.args, 2)
        self.invoke(self.args, 2, subprocess.CalledProcessError(1, "private"))


if __name__ == "__main__":
    unittest.main()
