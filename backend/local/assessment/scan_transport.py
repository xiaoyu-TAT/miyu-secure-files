#!/usr/bin/env python3
"""隔离复验真实 HTTPS 和本机 ClamAV 的联合准入。只留脱敏摘要。"""
from pathlib import Path
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from run_examples import (JAVA, ROOT, BACKEND, check, fingerprint, now, sha, BASE,
                          isolated_mysql, load_selected, run, database_identity, check_cleanup)


def exercise(root):
    """使用独立数据库与文件目录。仅调整临时副本中的测试助手可见性，保留原服务与真实引擎。"""
    build, state, certs = root / 'backend', root / 'db', root / 'https'
    build.mkdir()
    shutil.copy2(BACKEND / 'pom.xml', build)
    shutil.copytree(BACKEND / 'src', build / 'src')
    test = HERE / 'ScanTransport.java'
    proof = dict(startedAt=now(), backendSha256=fingerprint(build), testSha256=sha(test),
                 runnerSha256=sha(Path(__file__)), mode='trusted_https_real_clamav_mysql')
    shutil.copy2(test, root / JAVA)
    helper = root / JAVA / 'SecurityTransportDrill.java'
    code = helper.read_text()
    for method in ('HttpClient client()', 'String login(', 'HttpRequest.Builder request('):
        check(code.count('private ' + method) == 1, 'helper')
        code = code.replace('private ' + method, method)
    helper.write_text(code)
    with isolated_mysql(state) as (mysql, port):
        _, project = database_identity(root, mysql)
        env = dict(BASE, MIYU_DB_PORT=port, MIYU_SCAN_TRANSPORT="true", MIYU_CLAMAV_PORT="3310",
                   MIYU_HTTPS_EVENTS=str(root/"events"), MIYU_FILE_STORAGE_DIRECTORY=str(state / 'files'),
                   MIYU_HTTPS_DIRECTORY=str(certs), MIYU_MULTIPART_DIRECTORY=str(root / 'parts'),
                   MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / 'absent'), MIYU_HUTB_AI='false',
                   MIYU_KNOWLEDGE_SEMANTIC='false', MIYU_HUTB_CORPUS_ROOT=str(root / 'empty'),
                   MIYU_HUTB_FACULTY_INDEX=str(root / 'absent.tsv'))
        run([BACKEND / 'local/https/prepare.sh'], root, env)
        load_selected(env, state / 'mysql.env', {'MIYU_DB_APP_PASSWORD', 'MIYU_DB_MIGRATION_PASSWORD'})
        load_selected(env, certs / 'runtime.env', {'MIYU_SESSION_SIGNING_KEY', 'MIYU_FILE_STORAGE_KEY'})
        load_selected(env, certs / 'demo.env', {'MIYU_DEMO_' + key for key in
                                               ('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR', 'SUPERADMIN')})
        proc = subprocess.run(['mvn','-o','-B','-ntp','-Dtest=ScanTransport','test'], cwd=build, env=env,
                              capture_output=True, timeout=240)
        if proc.returncode:
            print(sorted(set(m.decode() for m in re.findall(
                rb'SCAN_CHECK [a-zA-Z0-9]+|ScanTransport.java[:\[]+[0-9,]+|[A-Za-z]+Exception|expected:<[0-9]+> but was:<[0-9]+>',proc.stdout)))[:15],
                file=sys.stderr)
            raise ValueError('scanTransport')
        xml = build / 'target/surefire-reports/TEST-com.miyu.backend.security.ScanTransport.xml'
        suite = ET.parse(xml).getroot()
        check([int(suite.get(k)) for k in ('tests','failures','errors','skipped')] == [1,0,0,0], 'suite')
        names = sorted(t.get('name') for t in suite.findall('testcase'))
        check(names == ['scanBeforeCommit'], 'cases')
        check(fingerprint(BACKEND) == proof['backendSha256'] and sha(test) == proof['testSha256'], 'source')
        proof.update(methods=names, tls='TLSv1.3', temporaryCa=True, hostnameChecked=True,
                     clamavLoopbackPort=3310, normalWrites201=['uploadFile','uploadVersion','restoreVersion'],
                     blocked422=['EICAR_TEXT','EICAR_IN_ZIP','EICAR_NEW_VERSION'],
                     rejectionCode='FILE_THREAT_DETECTED', unchangedSnapshots=3,
                     matchedWriteAuditRows=6, byteComparedDownloads200=2, restoredNumber=3)
    check_cleanup(root, project)
    return proof


if __name__ == '__main__':
    os.umask(0o077)
    if sys.platform == 'darwin':
        BASE['JAVA_HOME'] = run(['/usr/libexec/java_home','-v','21'],'/tmp',BASE).decode().strip()
    with tempfile.TemporaryDirectory(prefix='miyu-scan-') as area:
        result = exercise(Path(area))
    check(not Path(area).exists(), 'cleanup')
    print(json.dumps(dict(result, completedAt=now(), cleanupVerified=True), indent=2))
