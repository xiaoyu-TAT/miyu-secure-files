#!/usr/bin/env python3
"""在一次性副本复跑已有工作台与 MVC 回归，仅统计契约操作名与响应状态。

阅读顺序为 replay → instrument → read_counts。没有新的业务请求，亦不修改项目源码或构建产物。
业务源码、静态构建、脚本与原测试分别记录摘要。统计不含 URL、参数、账号、请求内容或原始响应。
标准输出为脱敏 JSON。使用 docs/local-development.md 规定的 JDK 21、本地镜像和 Firefox 测试依赖。
"""
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))
import check_contract
from security_check import fingerprint

ROOT = check_contract.ROOT
BACKEND = ROOT / 'backend'
FRONTEND = ROOT / 'frontend'
BROWSER = 'frontend/local/verify-workspace.mjs'
JAVA = 'backend/src/test/java/com/miyu/backend/security'
MVC = {'RolePolicyHttpTests': 'expectedStatus', 'ContentSecurityTests': 'expected', 'KnowledgeMenuAcceptance': 'expected'}
SCRIPTS = ('backend/local/security_check.py', 'backend/local/workspace_check.py', 'backend/local/recovery/drill.py',
           'backend/local/https/prepare.sh', 'backend/local/mysql/compose.yaml', 'backend/local/mysql/up.sh',
           'backend/local/mysql/init-users.sh', BROWSER)


def check(ok, name):
    """只允许固定错误分类显示到外部。任何异常都不应引入原始 URL 或浏览器数据。"""
    if not ok:
        raise ValueError(name)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def now():
    return datetime.now(timezone.utc).isoformat(timespec='seconds')


def dist(base):
    """取实际前端静态文件名及内容摘要，忽略 Finder 目录属性。"""
    return {p.relative_to(base).as_posix(): sha(p) for p in sorted(base.rglob('*'))
            if p.is_file() and p.name != '.DS_Store' and not p.name.startswith('._')}


def operations():
    """沿用项目同一 Ruby 安全解析器。先对照 Java 控制器与规划项，再生成限定的路径模板。"""
    report = check_contract.check()
    parser = 'puts JSON.generate(YAML.safe_load(File.read(ARGV.fetch(0)), aliases: true))'
    tree = json.loads(subprocess.check_output(
        ['ruby', '-ryaml', '-rjson', '-e', parser, str(ROOT / 'docs/openapi.yaml')], stderr=subprocess.DEVNULL))
    routes = {}
    for path, entry in tree['paths'].items():
        for method, spec in entry.items():
            if method not in ('get', 'post', 'patch', 'delete', 'put') or spec.get('x-implementation-status') == 'planned':
                continue
            op = spec['operationId']
            check(re.fullmatch('[a-zA-Z][a-zA-Z0-9]+', op) and
                  re.fullmatch('/[A-Za-z0-9{}_/-]+', path), 'contractSyntax')
            routes[op] = dict(method=method.upper(), path=path, title=spec['summary'],
                              security=spec.get('security', tree['security']))
    check(report['implemented'] == len(routes), 'incomplete')
    return report, routes


def instrument(tmp, routes):
    """仅在临时副本增加计数。保持原有请求、同源限制与断言不变。

    MockMvc 的三个 JSON 助手都在 perform 后立即断言具体 HTTP 状态，记录的是断言目标，
    为防止把预期当实测，仅原回归全部通过才输出。独立调用 perform 的用例留在单测汇总内。
    浏览器改为直接监听原有页面的 response 事件，不保存地址和请求参数，且不增加跳转或重试。
    """
    patterns = [(op, spec['method'], '^/api/v1' + re.sub(r'\{\w+\}', '[^/]+', spec['path']) + '$')
                for op, spec in routes.items()]
    sink = tmp / 'counters'
    sink.mkdir()
    # 只把契约中的公开常量写入计数列。历史已下线路径等未匹配情况合并为 OTHER。
    java_rows = ',\n'.join('        {' + ','.join(json.dumps(value) for value in row) + '}' for row in patterns)
    java_code = '''
package com.miyu.backend.security;
import java.nio.file.*;
final class ContractCounts {
    static final String[][] operations = {
@@ROWS@@
    };
    static synchronized void note(String suite, String method, String path, int expected) {
        String matched = "OTHER";
        for (var row : operations) {
            if (row[1].equals(method) && path.matches(row[2])) {
                if (!matched.equals("OTHER")) throw new IllegalStateException("Duplicate mapping");
                matched = row[0];
            }
        }
        try {
            Files.writeString(Path.of(@@FOLDER@@, suite), matched + " " + expected + System.lineSeparator(),
                  StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Counter write");
        }
    }
}
'''
    (tmp / JAVA / 'ContractCounts.java').write_text(
        java_code.replace('@@ROWS@@', java_rows).replace('@@FOLDER@@', json.dumps(str(sink), ensure_ascii=False)))
    for suite, expected in MVC.items():
        f = tmp / JAVA / (suite + '.java')
        original = f.read_text()
        anchor = 'http.perform(request.secure(true)'
        check(original.count(anchor) == 1 and
              '.andExpect(status().is(' + expected + ')).andReturn()' in original.split(anchor)[1].split(';\n')[0],
              'mvcHelper')
        note = ('.with(sample -> { ContractCounts.note("' + suite + '", sample.getMethod(), '
                'sample.getRequestURI(), ' + expected + '); return sample; })')
        f.write_text(original.replace(anchor, anchor + note))
    browser = tmp / BROWSER
    content = browser.read_text()
    anchor = "page.on('response', response => { if (response.status() >= 500) failures.push('server') })"
    done = "process.stdout.write('passed')"
    check(content.count(anchor) == content.count(done) == 1, 'listener')
    js = """
import { writeFileSync } from 'node:fs'
const matrix = @@ROWS@@.map(([name, method, path]) => [name, method, new RegExp(path)])
const observed = []
function note(reply) {
  const path = new URL(reply.url()).pathname
  if (!path.startsWith('/api/v1/')) return
  const matches = matrix.filter(([, verb, pattern]) => reply.request().method() === verb && pattern.test(path))
  assert(matches.length <= 1)
  observed.push((matches[0]?.[0] ?? 'OTHER') + ' ' + reply.status())
}
"""
    save = "writeFileSync(@@SINK@@, observed.join('\\n') + '\\n', { mode: 0o600, flag: 'wx' })"
    browser.write_text(js.replace('@@ROWS@@', json.dumps(patterns)) + content.replace(
        anchor, anchor + "\n  page.on('response', note)").replace(
            done, save.replace('@@SINK@@', json.dumps(str(sink / 'browser'), ensure_ascii=False)) + '\n  ' + done))


def read_counts(file, routes):
    """按操作、状态汇总，只保留白名单内的编号，拒绝未经审阅的新格式。"""
    rows = Counter()
    for line in file.read_text().splitlines():
        name, status = line.split()
        check((name in routes or name == 'OTHER') and re.fullmatch('[245][0-9]{2}', status), 'rowShape')
        rows[name, status] += 1
    check(rows, 'noRows')
    return {name: {code: rows[name, code] for op, code in sorted(rows) if op == name}
            for name in sorted({op for op, _ in rows})}


def replay(tmp):
    """对照原始副本，复跑与读取严格分离。一个批次异常时不输出部分计数。"""
    report, routes = operations()
    env = {key: os.environ[key] for key in ('HOME', 'PATH', 'LANG', 'JAVA_HOME', 'MIYU_PLAYWRIGHT_DIR') if key in os.environ}
    check('MIYU_PLAYWRIGHT_DIR' in env and Path(env['MIYU_PLAYWRIGHT_DIR']).is_absolute(), 'browserPath')
    playwright = Path(env['MIYU_PLAYWRIGHT_DIR']) / 'node_modules/playwright/package.json'
    backend = tmp / 'backend'
    for rel in (*SCRIPTS, 'backend/pom.xml'):
        (tmp / rel).parent.mkdir(exist_ok=True, parents=True)
        shutil.copy2(ROOT / rel, tmp / rel)
    shutil.copytree(BACKEND / 'src', backend / 'src')
    shutil.copytree(FRONTEND / 'dist', tmp / 'frontend/dist')
    build = fingerprint(backend)
    result = dict(startedAt=now(), backendSha256=build, controllerPaths=report['controllerPaths'],
                  frontend=dist(tmp / 'frontend/dist'), playwright=json.loads(playwright.read_text())['version'],
                  sourceSha256={p: sha(tmp / p) for p in SCRIPTS}, observerSha256=sha(Path(__file__)),
                  openapiSha256=sha(ROOT / 'docs/openapi.yaml'), runs=[])
    instrument(tmp, routes)
    result['instrumentedTestsSha256'] = fingerprint(backend)
    # 前后两次工作台运行分离临时库。服务脚本已有动态端口、回环限制、脱敏输出和 finally 资源回收。
    variants = [
        ('mvc', ['backend/local/security_check.py', '--json'], [('RolePolicyHttpTests', 'RolePolicyHttpTests'),
                                                              ('ContentSecurityTests', 'ContentSecurityTests')]),
        ('workspace', ['backend/local/workspace_check.py'], [('browser', 'workspaceFirefox')]),
        ('catalog', ['backend/local/workspace_check.py', '--catalog'],
         [('browser', 'catalogFirefox'), ('KnowledgeMenuAcceptance', 'KnowledgeMenuAcceptance')])]
    for phase, args, files in variants:
        start = now()
        completed = subprocess.run([sys.executable, '-B', *args], cwd=tmp, env=env, capture_output=True)
        check(completed.returncode == 0, phase)
        summary = dict(name=phase, startedAt=start, completedAt=now(), exitCode=completed.returncode, counts={})
        if phase == 'mvc':
            proof = json.loads(completed.stdout)
            check(proof['backendSha256'] == result['instrumentedTestsSha256'], 'testSource')
            summary['suites'] = {s: proof['regression']['suites'][s] for s, _ in files}
        else:
            labels = [s.split()[-1] for s in completed.stdout.decode().splitlines()]
            check(labels == (['catalog', 'knowledge'] if phase == 'catalog' else ['prepare', 'verify']), 'browserPhases')
            summary['passedPhases'] = labels
        for name, label in files:
            file = tmp / 'counters' / name
            summary['counts'][label] = read_counts(file, routes)
            file.unlink()
        result['runs'].append(summary)
        print('计数完成', phase, file=sys.stderr, flush=True)
    check(build == fingerprint(BACKEND) and dist(FRONTEND / 'dist') == result['frontend'], 'buildChanged')
    return result


if __name__ == '__main__':
    os.umask(0o077)
    try:
        working = ROOT / '.local/supplement-app'
        working.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='observer-', dir=working) as folder:
            output = replay(Path(folder))
        check(not Path(folder).exists(), 'cleanup')
        output.update(completedAt=now(), temporaryCopyRemoved=True)
        print(json.dumps(output, ensure_ascii=False, indent=2))
    except Exception as ex:
        reason = str(ex) if type(ex) is ValueError and re.fullmatch('[a-zA-Z]{1,40}', str(ex)) else type(ex).__name__
        sys.exit('未留存不完整的操作计数，请复核本地运行状态 ' + reason)
