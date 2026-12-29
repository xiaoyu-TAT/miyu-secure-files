#!/usr/bin/env python3
"""运行六个新增的业务控制样例。只在 backend 临时副本增加测试类，原项目与常用数据均不改动。

从 run_examples 进入。分步创建临时库、合成清单和本轮身份，然后执行 ControlExamples。
测试失败时仅输出固定类型、方法及行号，绝不打印会话、附件、清单内容及原始构建日志。
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from observe_controls import (JAVA, BROWSER, ROOT, BACKEND, MVC, check, fingerprint, instrument,
                              now, operations, read_counts, sha)
from security_check import BASE, isolated_mysql, load_selected, run
from recovery.journey import database_identity, check_cleanup


def synthetic_catalog(base):
    """清单仅用于验证读取、发布和有效成员权限。地址是合成元数据，本地导入不会联网。"""
    (base / '01-语料').mkdir(parents=True)
    (base / '03-导入').mkdir()
    source = dict(title='合成说明', url='https://example.hutb.edu.cn/synthetic', published='2026-12-20',
                  applicable='合成本地演练', checkedOn='2026-12-20', scope='权限核对', uncertainty='不作真实引用')
    document = dict(title='合成目录验收', topic='智慧校园', questions=['如何查看合成目录？'],
                    facts=['仅演练成员可查看合成目录。'], sources=[source])
    rel = '01-语料/sample.json'
    (base / rel).write_text(json.dumps(document))
    (base / '03-导入/manifest.json').write_text(json.dumps(dict(schemaVersion=1,
        documents=[dict(id='exercise', path=rel)])))


def run_examples(root):
    """仅接受本次 TemporaryDirectory 创建的新目录。隔离 MySQL、口令、文件、清单和测试编译输出。"""
    _, routes = operations()
    build, state, certs = root / 'backend', root / 'db', root / 'https'
    build.mkdir()
    shutil.copy2(BACKEND / 'pom.xml', build)
    shutil.copytree(BACKEND / 'src', build / 'src')
    code = fingerprint(build)
    # 复用被动计数器，恢复原测试源码，新增类独立编译和执行。
    (root / BROWSER).parent.mkdir(parents=True)
    shutil.copy2(ROOT / BROWSER, root / BROWSER)
    instrument(root, routes)
    for suite in MVC:
        path = JAVA + '/' + suite + '.java'
        shutil.copy2(ROOT / path, root / path)
    shutil.copy2(HERE / 'ControlExamples.java', root / JAVA)
    synthetic_catalog(root / 'catalog')
    proof = dict(startedAt=now(), backendSha256=code, exampleSha256=sha(HERE / 'ControlExamples.java'),
                 runnerSha256=sha(Path(__file__)), observerSha256=sha(HERE / 'observe_controls.py'))
    with isolated_mysql(state) as (mysql, port):
        _, project = database_identity(root, mysql)
        env = dict(BASE, MIYU_CONTROL_EXAMPLES='true', MIYU_DB_PORT=port,
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / 'files'), MIYU_HTTPS_DIRECTORY=str(certs),
                   MIYU_MULTIPART_DIRECTORY=str(root / 'parts'), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / 'absent'),
                   MIYU_HUTB_AI='false', MIYU_KNOWLEDGE_SEMANTIC='false',
                   MIYU_HUTB_CORPUS_ROOT=str(root / 'catalog'), MIYU_HUTB_FACULTY_INDEX=str(root / 'absent.tsv'))
        run([BACKEND / 'local/https/prepare.sh'], root, env)
        load_selected(env, state / 'mysql.env', {'MIYU_DB_APP_PASSWORD', 'MIYU_DB_MIGRATION_PASSWORD'})
        load_selected(env, certs / 'runtime.env', {'MIYU_SESSION_SIGNING_KEY', 'MIYU_FILE_STORAGE_KEY'})
        load_selected(env, certs / 'demo.env', {'MIYU_DEMO_' + key for key in
                                               ('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR', 'SUPERADMIN')})
        cmd = ['mvn', '-o', '-B', '-ntp', '-DargLine=-Djava.awt.headless=true', '-Dtest=ControlExamples', 'test']
        proc = subprocess.run(cmd, cwd=build, env=env, capture_output=True, timeout=240)
        xml = build / 'target/surefire-reports/TEST-com.miyu.backend.security.ControlExamples.xml'
        if proc.returncode:
            for pattern in (rb'ControlExamples.java[:\[]+[0-9,]+', rb'[A-Za-z]+Exception',
                            rb'Status expected:<[0-9]+> but was:<[0-9]+>', rb'expected: "(?:SKIPPED|PUBLISHED)"',
                            rb'but was: "(?:UNAVAILABLE|SKIPPED|PUBLISHED)"'):
                print(sorted({m.decode() for m in re.findall(pattern, proc.stdout)})[:12], file=sys.stderr)
            raise ValueError('examples')
        suite = ET.parse(xml).getroot()
        check([int(suite.get(k)) for k in ('tests', 'failures', 'errors', 'skipped')] == [6, 0, 0, 0], 'surefire')
        methods = sorted(t.get('name') for t in suite.findall('testcase'))
        check(len(set(methods)) == 6 and all(re.fullmatch('[a-zA-Z]+', v) for v in methods), 'methodNames')
        counts = read_counts(root / 'counters/ControlExamples', routes)
        check('OTHER' not in counts, 'unexpectedOperation')
        # 仅接受实际兑换请求的两种拒绝。检查链接和读取分享使用不同的契约操作，不能互相补位。
        redemption = counts.get('redeemShareLink', {})
        check(all(redemption.get(code, 0) > 0 for code in ('403', '410')), 'redemptionDenied')
        proof.update(methods=methods, counts=counts, exitCode=proc.returncode,
                     tests=6, failures=0, errors=0, skipped=0)
    check_cleanup(root, project)
    return proof


if __name__ == '__main__':
    os.umask(0o077)
    try:
        if sys.platform == 'darwin':
            BASE['JAVA_HOME'] = run(['/usr/libexec/java_home', '-v', '21'], '/tmp', BASE).decode().strip()
        working = ROOT / '.local/supplement-app'
        working.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='examples-', dir=working) as folder:
            output = run_examples(Path(folder))
        check(not Path(folder).exists(), 'cleanup')
        output.update(completedAt=now(), cleanupVerified=True)
        print(json.dumps(output, indent=2, ensure_ascii=False))
    except Exception as ex:
        reason = str(ex) if type(ex) is ValueError and re.fullmatch('[a-zA-Z]{1,40}', str(ex)) else type(ex).__name__
        sys.exit('业务用例未完成，未记录通过结果 ' + reason)
