"""观察器自测。只在临时目录复制合成夹具、调用本机 Node，不启动工作台、数据库或浏览器。"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import observe_controls as observer


ROUTES = {'getFileAccessSummary': {'method': 'GET', 'path': '/files/{fileId}/access-summary'}}


def copy_helpers(tmp):
    """按 run_examples 的最小依赖准备 Java 助手及浏览器脚本原文，不提供前端依赖。"""
    (tmp / observer.JAVA).mkdir(parents=True, exist_ok=True)
    for suite in observer.MVC:
        shutil.copy2(observer.ROOT / observer.JAVA / (suite + '.java'), tmp / observer.JAVA)
    (tmp / observer.BROWSER).parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(observer.ROOT / observer.BROWSER, tmp / observer.BROWSER)


class ObserverTests(unittest.TestCase):
    def test_original_copy_and_fixture_only_both_fail_before_browser(self):
        """保留两个真实模块解析反例。去掉 Playwright 环境变量和输入，即使回归也无法操作浏览器。"""
        with tempfile.TemporaryDirectory() as folder:
            tmp = Path(folder)
            for rel in observer.SCRIPTS:
                if rel.startswith('backend/') or rel == observer.BROWSER:
                    (tmp / rel).parent.mkdir(exist_ok=True, parents=True)
                    shutil.copy2(observer.ROOT / rel, tmp / rel)
            for missing in [b'xlsx-fixtures.mjs', b'@zip.js/zip.js']:
                if missing.startswith(b'@'):
                    shutil.copy2(observer.ROOT / observer.FIXTURE, tmp / observer.FIXTURE)
                result = subprocess.run(['node', observer.BROWSER], cwd=tmp, env={'PATH': os.environ['PATH']},
                                        stdin=subprocess.DEVNULL, capture_output=True, timeout=15)
                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(b'ERR_MODULE_NOT_FOUND' in result.stderr and missing in result.stderr)
        self.assertFalse(tmp.exists())

    def test_stages_only_locked_dependency_and_checks_instrumented_copy(self):
        """真实 Node 解析、生成两份合成工作簿，并核对实际加入计数后的脚本语法及前后摘要。"""
        with tempfile.TemporaryDirectory() as folder:
            tmp = Path(folder)
            sources, proof = observer.stage_scripts(tmp)
            self.assertEqual(proof['source'], proof['copy'])
            self.assertEqual(proof['copy']['name'], '@zip.js/zip.js')
            self.assertEqual(sources[observer.FIXTURE], observer.sha(tmp / observer.FIXTURE))
            self.assertEqual({p.name for p in (tmp / 'frontend/node_modules').iterdir()}, {'@zip.js'})
            self.assertEqual({p.name for p in (tmp / 'frontend/node_modules/@zip.js').iterdir()}, {'zip.js'})
            self.assertFalse(any(p.is_symlink() for p in tmp.rglob('*')))
            copy_helpers(tmp)
            observer.instrument(tmp, ROUTES)
            browser = observer.sha(tmp / observer.BROWSER)
            self.assertNotEqual(browser, sources[observer.BROWSER])
            observer.check_inputs(tmp, sources, proof, browser)
            subprocess.run(['node', '--check', observer.BROWSER], cwd=tmp, check=True, capture_output=True)
            # 即使包版本号没变，篡改副本代码或演练脚本也不能继续出具验收结果。
            (tmp / observer.ZIP_DIR / 'lib/zip-core-native.js').write_text('// synthetic')
            with self.assertRaisesRegex(ValueError, 'zipChanged'):
                observer.check_inputs(tmp, sources, proof, browser)
            (tmp / observer.FIXTURE).write_text('// synthetic')
            with self.assertRaisesRegex(ValueError, 'copyChanged'):
                observer.check_inputs(tmp, sources, proof, browser)
        self.assertFalse(tmp.exists())

    def test_rejects_version_drift_and_linked_entries(self):
        with tempfile.TemporaryDirectory() as folder:
            tmp = Path(folder)
            observer.stage_scripts(tmp)
            manifest = tmp / observer.ZIP_DIR / 'package.json'
            package = json.loads(manifest.read_text())
            package['version'] = '0.0.0'
            manifest.write_text(json.dumps(package))
            with self.assertRaisesRegex(ValueError, 'zipVersion'):
                observer.zip_snapshot(tmp)
            (manifest.parent / 'linked').symlink_to(manifest)
            with self.assertRaisesRegex(ValueError, 'zipEntry'):
                observer.zip_snapshot(tmp)
            lock = tmp / 'frontend/package-lock.json'
            locked = json.loads(lock.read_text())
            locked['packages']['node_modules/@zip.js/zip.js']['version'] = '0.0.0'
            lock.write_text(json.dumps(locked))
            with self.assertRaisesRegex(ValueError, 'zipLock'):
                observer.zip_snapshot(tmp)

    def test_instrument_preserves_assertions_and_needs_no_frontend_runtime(self):
        """插桩本身只改临时脚本原文。逐个还原新增计数语句后，原 Java 测试应字节一致。"""
        with tempfile.TemporaryDirectory() as folder, patch.object(observer.subprocess, 'run') as run:
            tmp = Path(folder)
            copy_helpers(tmp)
            observer.instrument(tmp, ROUTES)
            run.assert_not_called()
            for suite in observer.MVC:
                path = Path(observer.JAVA) / (suite + '.java')
                observed = (tmp / path).read_text()
                note = ('.andDo(observedCall -> ContractCounts.note("' + suite + '", '
                        'observedCall.getRequest().getMethod(), observedCall.getRequest().getRequestURI(), '
                        'observedCall.getResponse().getStatus()))')
                self.assertEqual(observed.count(note), 2 if suite == 'ContentSecurityTests' else 1)
                self.assertEqual(observed.replace(note, ''), (observer.ROOT / path).read_text())
                if suite == 'ContentSecurityTests':
                    denied = observed.split('private void summaryDenied(', 1)[1].split('\n    }', 1)[0]
                    self.assertIn('.andExpect(status().is(expected))' + note + '.andReturn()', denied)

    def test_missing_denial_assertion_stops_instrumentation_and_cleans_up(self):
        with self.assertRaisesRegex(ValueError, 'mvcStatus'), tempfile.TemporaryDirectory() as folder:
            tmp = Path(folder)
            copy_helpers(tmp)
            content = tmp / observer.JAVA / 'ContentSecurityTests.java'
            content.write_text(content.read_text().replace(
                'http.perform(request).andExpect(status().is(expected))', 'http.perform(request)', 1))
            observer.instrument(tmp, ROUTES)
        self.assertFalse(tmp.exists())

    def test_retry_and_archive_cannot_use_another_endpoint_for_coverage(self):
        traces = {operation: {'202': 1, '409': 1} for operation in observer.DISPOSAL}
        observer.check_enterprise_counts(traces, observer.DISPOSAL)
        for required in observer.DISPOSAL:
            with self.assertRaisesRegex(ValueError, 'enterpriseCounts'):
                observer.check_enterprise_counts({**traces, required: {'202': 100, '500': 1}}, observer.DISPOSAL)

    def test_each_enterprise_operation_requires_its_own_success_and_denial(self):
        traces = {operation: {'200': 1, '403': 1} for operation in observer.ENTERPRISE}
        observer.check_enterprise_counts(traces)
        for operation in observer.ENTERPRISE:
            for missing in ('200','403'):
                partial = {**traces, operation: {k: v for k, v in traces[operation].items() if k != missing}}
                partial[operation]['500'] = 1
                with self.assertRaisesRegex(ValueError, 'enterpriseCounts'):
                    observer.check_enterprise_counts(partial)

    def test_member_summary_needs_both_success_and_rejection_evidence(self):
        """未匹配的操作、少一次正常返回、少一种拒绝原因均不能补足成员汇总覆盖。"""
        with tempfile.TemporaryDirectory() as folder:
            events = Path(folder) / 'ContentSecurityTests'
            rows = ['getFileAccessSummary ' + code for code in ('200', '200', '200', '400', '400', '401', '403', '404')]
            events.write_text('\n'.join(rows))
            counts = observer.read_counts(events, ROUTES)
            observer.check_summary_counts(counts)
            for index in range(len(rows)):
                events.write_text('\n'.join(rows[:index] + ['OTHER 200'] + rows[index + 1:]))
                with self.assertRaisesRegex(ValueError, 'summaryCounts'):
                    observer.check_summary_counts(observer.read_counts(events, ROUTES))
            events.write_text('getFileAccessSummary 200 extra')
            with self.assertRaises(ValueError):
                observer.read_counts(events, ROUTES)


if __name__ == '__main__':
    unittest.main()
