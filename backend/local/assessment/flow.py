#!/usr/bin/env python3
"""复用一次性工作台夹具运行同文件两次审批到注销的 Firefox 验收。

使用已有项目本机依赖。成功才保留审核范围内的 PNG 和脱敏 JSON。
使用独立的临时目录作为工作台入口，无需改写原有脚本、后端源码或前端产物。
"""
import argparse
import contextlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from observe_controls import BACKEND, FRONTEND, ROOT, SCRIPTS, check, dist, fingerprint, now, sha
import workspace_check

IMAGES = ('approval-view', 'view-only', 'approval-download', 'invite-allowed', 'invite-revoked',
          'audit-denied', 'audit-share-denied', 'export-range')


def replay(tmp, output):
    """原夹具固定读取前端 local 目录。只在本次进程中将该入口改为专用临时副本。"""
    start = now()
    browser = HERE / 'browser_flow.mjs'
    scripts = [ROOT / rel for rel in SCRIPTS if rel.startswith('backend/')]
    scripts.extend([browser, Path(__file__), HERE / 'observe_controls.py'])
    sources = {str(path.relative_to(ROOT)): sha(path) for path in scripts}
    js = tmp / 'frontend/local/verify-live-classification.mjs'
    js.parent.mkdir(parents=True)
    js.write_text(browser.read_text().replace("'@@TARGET@@'", json.dumps(str(tmp))))
    shutil.copytree(FRONTEND / 'dist', tmp / 'frontend/dist')
    for rel in ('pom.xml', 'local/https/prepare.sh'):
        path = tmp / 'backend' / rel
        path.parent.mkdir(exist_ok=True, parents=True)
        shutil.copy2(BACKEND / rel, path)
    shutil.copytree(BACKEND / 'src', tmp / 'backend/src')
    build = fingerprint(tmp / 'backend')
    snapshot = dist(tmp / 'frontend/dist')
    runtime = tmp / 'runtime'
    runtime.mkdir()
    os.environ.pop('MIYU_UI_DIST', None)
    os.environ.pop('MIYU_BROWSER_EVIDENCE_DIRECTORY', None)
    workspace_check.BACKEND = tmp / 'backend'
    progress = io.StringIO()
    with contextlib.redirect_stdout(progress):
        workspace_check.verify(runtime, classification=True)
    phases = [line.split()[-1] for line in progress.getvalue().splitlines()]
    check(phases == ['prepare', 'verify'], 'phase')
    check(build == fingerprint(BACKEND) and snapshot == dist(FRONTEND / 'dist'), 'sources')
    check(all(sha(p) == sources[str(p.relative_to(ROOT))] for p in scripts), 'tests')
    report = json.loads((tmp / 'results.json').read_text())
    report.update(startedAt=start, completedAt=now(), backendSha256=build, frontend=snapshot,
                  passedPhases=phases, scriptsSha256=sources, imagesSha256={})
    # 只保留明确列出的合成区域，其他所有数据随专用目录回收。绝不归档工作台或浏览器日志。
    for key in IMAGES:
        path = tmp / ('flow-' + key + '.png')
        check(path.read_bytes().startswith(b'\x89PNG\r\n\x1a\n'), 'image')
        report['imagesSha256'][path.name] = sha(path)
    for name in report['imagesSha256']:
        if output is not None:
            shutil.copyfile(tmp / name, output / name)
    print(json.dumps(report, indent=2, ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--discard-images", action="store_true", help="仍校验截图，结束时随临时副本清理，避免覆盖已有批次")
    options = parser.parse_args()
    os.umask(0o077)
    output = ROOT / '.local/supplement-app'
    output.mkdir(exist_ok=True, parents=True)
    try:
        with tempfile.TemporaryDirectory(prefix='flow-', dir=output) as folder:
            replay(Path(folder), None if options.discard_images else output)
    except Exception as exc:
        # 只放行原夹具识别的阶段名和脚本行号，避免回显地址、账号和表单内容。
        safe = re.fullmatch('工作台验收未通过，阶段 (prepare|verify)，步骤 [a-z0-9_ -]{1,100}', str(exc))
        sys.exit(safe.group() if safe else '工作台演练停止 ' + type(exc).__name__)
