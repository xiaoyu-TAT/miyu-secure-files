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
FIXTURE = 'frontend/local/xlsx-fixtures.mjs'
ZIP = '@zip.js/zip.js'
ZIP_DIR = 'frontend/node_modules/' + ZIP
JAVA = 'backend/src/test/java/com/miyu/backend/security'
MVC = {'DestructionFlowTests': 'code', 'EnterpriseFlowTests': 'expected', 'RolePolicyHttpTests': 'expectedStatus', 'ContentSecurityTests': 'expected', 'KnowledgeMenuAcceptance': 'expected'}
SCRIPTS = ('backend/local/security_check.py', 'backend/local/workspace_check.py', 'backend/local/recovery/drill.py',
           'backend/local/https/prepare.sh', 'backend/local/mysql/compose.yaml', 'backend/local/mysql/up.sh',
           'backend/local/mysql/init-users.sh', 'backend/local/mysql/instance.sh', BROWSER, FIXTURE, 'frontend/package.json', 'frontend/package-lock.json')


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


def zip_snapshot(root):
    """从项目声明、锁文件和已安装包交叉核对版本。仅汇总代码目录，拒绝指向外部的链接。"""
    package = root / ZIP_DIR
    manifest = json.loads((root / 'frontend/package.json').read_text())
    locked = json.loads((root / 'frontend/package-lock.json').read_text())['packages']
    version = locked['node_modules/' + ZIP]['version']
    check(re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', version)
          and manifest['dependencies'][ZIP] == locked['']['dependencies'][ZIP] == version, 'zipLock')
    check(package.is_dir() and package.resolve() == root.resolve() / ZIP_DIR, 'zipPath')
    digest = hashlib.sha256()
    files = 0
    for path in sorted(package.rglob('*')):
        check(not path.is_symlink() and (path.is_file() or path.is_dir()), 'zipEntry')
        if path.is_file():
            digest.update(path.relative_to(package).as_posix().encode() + b'\0')
            digest.update(hashlib.sha256(path.read_bytes()).digest())
            files += 1
    installed = json.loads((package / 'package.json').read_text())
    check(installed['name'] == ZIP and installed['version'] == version, 'zipVersion')
    return dict(name=ZIP, version=version, files=files, sha256=digest.hexdigest())


def stage_scripts(tmp):
    """只在完整观察流程准备前端依赖。独立 MVC 样例调用 instrument 时无需 Node 或浏览器。"""
    sources = {rel: sha(ROOT / rel) for rel in SCRIPTS}
    dependency = zip_snapshot(ROOT)
    for rel in SCRIPTS:
        (tmp / rel).parent.mkdir(exist_ok=True, parents=True)
        shutil.copy2(ROOT / rel, tmp / rel)
    check(sources == {rel: sha(tmp / rel) for rel in SCRIPTS}, 'scriptCopy')
    # 复制一个已安装的包，不链接原项目 node_modules，也不在临时环境重新联网安装。
    shutil.copytree(ROOT / ZIP_DIR, tmp / ZIP_DIR, symlinks=True)
    copied = zip_snapshot(tmp)
    check(copied == dependency, 'zipCopy')
    # 在启动数据库之前使用真实 ESM 解析器生成内存中的合成工作簿。只接受副本中的解析路径，
    # 避免测试目录上层恰好装有同名包时掩盖缺失。此处不会加载 Playwright 或访问业务接口。
    probe = """
import assert from 'node:assert/strict'
import { workbook, baseline, revision } from './xlsx-fixtures.mjs'
const entry = '@zip.js/zip.js/lib/zip-core-native.js'
assert.equal(import.meta.resolve(entry), new URL('../node_modules/' + entry, import.meta.url).href)
for (const bytes of [await workbook(baseline), await workbook(revision, true)]) {
  assert.equal(bytes.readUInt32LE(0), 0x04034b50)
}
"""
    result = subprocess.run(['node', '--input-type=module', '-e', probe], cwd=(tmp / FIXTURE).parent,
                            env={'PATH': os.environ['PATH']}, capture_output=True, timeout=30)
    check(result.returncode == 0, 'xlsxFixture')
    return sources, dict(source=dependency, copy=copied)


def check_inputs(tmp, sources, dependency, browser):
    """运行完成前再次核对两端，只有临时浏览器入口允许存在已记录的被动计数改动。"""
    check(sources == {rel: sha(ROOT / rel) for rel in SCRIPTS}, 'sourceChanged')
    check({**sources, BROWSER: browser} == {rel: sha(tmp / rel) for rel in SCRIPTS}, 'copyChanged')
    check(zip_snapshot(ROOT) == dependency['source'] == dependency['copy'] == zip_snapshot(tmp), 'zipChanged')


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

    MockMvc 在原有状态断言通过后读取实际响应，覆盖五组通用助手和成员汇总拒绝助手。
    其他直接调用 perform 的用例留在单测汇总内，不把预设状态或未完成的请求记成实测。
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
    static synchronized void note(String suite, String method, String path, int status) {
        String matched = "OTHER";
        for (var row : operations) {
            if (row[1].equals(method) && path.matches(row[2])) {
                if (!matched.equals("OTHER")) throw new IllegalStateException("Duplicate mapping");
                matched = row[0];
            }
        }
        try {
            Files.writeString(Path.of(@@FOLDER@@, suite), matched + " " + status + System.lineSeparator(),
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
        anchors = ['http.perform(request.secure(true)']
        if suite == 'ContentSecurityTests':
            # 只纳入成员汇总拒绝助手，其他同样调用 http.perform(request) 的读取路径不能重复计数。
            anchors.append('private void summaryDenied(')
        assertion = '.andExpect(status().is(' + expected + '))'
        note = ('.andDo(observedCall -> ContractCounts.note("' + suite + '", '
                'observedCall.getRequest().getMethod(), observedCall.getRequest().getRequestURI(), '
                'observedCall.getResponse().getStatus()))')
        for anchor in anchors:
            check(original.count(anchor) == 1, 'mvcHelper')
            position = original.index(anchor)
            if anchor.startswith('private'):
                helper = original[position:].split('\n    }', 1)[0]
                check(helper.count('http.perform(request)') == 1, 'mvcDenied')
                position = original.index('http.perform(request)', position)
            expression = original[position:].split(';\n', 1)[0]
            check(expression.count(assertion + '.andReturn()') == 1, 'mvcStatus')
            offset = position + expression.index(assertion) + len(assertion)
            original = original[:offset] + note + original[offset:]
        f.write_text(original)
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


def check_summary_counts(counts):
    """原用例含三次授权状态核对、两次输入拒绝，以及未登录、无权和资源不存在各一次。"""
    minimum = {'200': 3, '400': 2, '401': 1, '403': 1, '404': 1}
    observed = counts.get('getFileAccessSummary', {})
    check(all(observed.get(code, 0) >= value for code, value in minimum.items()), 'summaryCounts')


ENTERPRISE = ('assessFileLevel', 'requestShareReview', 'requestLevelReview', 'listFileReviews', 'decideFileReview',
              'withdrawFileReview', 'listReceivedInvitations', 'getFileRetention', 'setFileRetention', 'listArchives',
              'queryEnterpriseFiles', 'resolveEnterpriseSource', 'getIndexStatus', 'rebuildIndex',
              'requestAiProcessing', 'listAiReviews', 'decideAiReview', 'withdrawAiReview')
DISPOSAL = ('downloadArchive', 'requestDestruction', 'listDestructionReviews', 'decideDestruction', 'retryDestruction')


def check_enterprise_counts(counts, required=ENTERPRISE):
    """每条企业操作必须有自身成功与明确拒绝。其他路径的数量、错误或浏览器模拟响应不能补位。"""
    for operation in required:
        statuses = counts.get(operation, {})
        for family in ('2', '4'):
            check(any(status.startswith(family) and count > 0 for status, count in statuses.items()), 'enterpriseCounts')


def replay(tmp):
    """对照原始副本，复跑与读取严格分离。一个批次异常时不输出部分计数。"""
    report, routes = operations()
    env = {key: os.environ[key] for key in ('HOME', 'PATH', 'LANG', 'JAVA_HOME', 'MIYU_PLAYWRIGHT_DIR') if key in os.environ}
    check('MIYU_PLAYWRIGHT_DIR' in env and Path(env['MIYU_PLAYWRIGHT_DIR']).is_absolute(), 'browserPath')
    playwright = Path(env['MIYU_PLAYWRIGHT_DIR']) / 'node_modules/playwright/package.json'
    backend = tmp / 'backend'
    sources, dependency = stage_scripts(tmp)
    shutil.copy2(BACKEND / 'pom.xml', backend / 'pom.xml')
    shutil.copytree(BACKEND / 'src', backend / 'src')
    shutil.copytree(FRONTEND / 'dist', tmp / 'frontend/dist')
    build = fingerprint(backend)
    result = dict(startedAt=now(), backendSha256=build, controllerPaths=report['controllerPaths'],
                  frontend=dist(tmp / 'frontend/dist'), playwright=json.loads(playwright.read_text())['version'],
                  sourceSha256=sources, xlsxDependency=dependency, observerSha256=sha(Path(__file__)),
                  openapiSha256=sha(ROOT / 'docs/openapi.yaml'), runs=[])
    instrument(tmp, routes)
    result['instrumentedTestsSha256'] = fingerprint(backend)
    result['instrumentedBrowserSha256'] = sha(tmp / BROWSER)
    # 前后两次工作台运行分离临时库。服务脚本已有动态端口、回环限制、脱敏输出和 finally 资源回收。
    variants = [
        ('mvc', ['backend/local/security_check.py', '--json'], [('RolePolicyHttpTests', 'RolePolicyHttpTests'),
                                                              ('ContentSecurityTests', 'ContentSecurityTests'),
                                                              ('EnterpriseFlowTests', 'EnterpriseFlowTests'),
                                                              ('DestructionFlowTests', 'DestructionFlowTests')]),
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
        if phase == 'mvc':
            # 成员汇总必须出现实际的正常和拒绝响应。其他操作、浏览器计数或仅有通过总数不能补位。
            check_summary_counts(summary['counts']['ContentSecurityTests'])
            check_enterprise_counts(summary['counts']['EnterpriseFlowTests'])
            check_enterprise_counts(summary['counts']['DestructionFlowTests'], DISPOSAL)
        result['runs'].append(summary)
        print('计数完成', phase, file=sys.stderr, flush=True)
    check_inputs(tmp, sources, dependency, result['instrumentedBrowserSha256'])
    check(build == fingerprint(BACKEND) and fingerprint(backend) == result['instrumentedTestsSha256']
          and dist(FRONTEND / 'dist') == result['frontend'] == dist(tmp / 'frontend/dist'), 'buildChanged')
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
