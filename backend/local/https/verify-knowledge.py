#!/usr/bin/env python3
"""使用已发布的工作台示例验收单一知识库。只查本地，账号与资料状态保持不变。"""

import sys

sys.dont_write_bytecode = True
from verify import Client, LOCAL, check, expect

BASE = '/knowledge-bases/hutb-public'


def verify_reader(member):
    """选择目录中的公开示例问法，核对答复所引用的资料和版本仍可打开。"""
    topics = expect(member.send(BASE + '/topics'), 200)
    check(bool(topics), '请先由管理人员发布可查资料')
    source = topics[0]
    result = expect(member.send(BASE + '/questions?localOnly=true', 'POST', {'question': source['question']}), 200)
    check(result['status'] == 'ANSWERED' and len(result['citations']) == 1, '示例问题未命中')
    citation = result['citations'][0]
    check(citation['fileId'] == source['fileId'] and citation['versionId'] == source['versionId'],
          '引用与目录中的资料版本不一致')
    path = BASE + '/sources/' + citation['fileId'] + '/versions/' + citation['versionId']
    detail = expect(member.send(path), 200)
    check(detail['id'] == citation['fileId'] and detail['versionId'] == citation['versionId'], '引用详情版本不符')
    expect(member.send(BASE + '/management'), 403)
    return path


def run():
    """使用默认岗位和已加入的教师账号。管理资格和菜单可见性均不替代阅读授权。"""
    credentials = dict(line.split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {role: Client() for role in ('APPLICANT', 'ADMIN', 'AUDITOR')}
    try:
        for role, client in clients.items():
            client.login(role, credentials['MIYU_DEMO_' + role])
            scopes = expect(client.send('/knowledge-bases'), 200)
            if role == 'AUDITOR':
                check(not scopes, '默认审计岗位不应有知识库阅读或管理资格')
                continue
            check(len(scopes) == 1 and scopes[0]['id'] == 'hutb-public'
                  and scopes[0]['name'] == '湖南工商大学知识库', '知识库范围不符')
            check(scopes[0]['canRead'] == (role == 'APPLICANT') and scopes[0]['manage'] == (role == 'ADMIN'),
                  '请核对默认角色及阅读成员资格')
        reader, manager, auditor = clients.values()
        citation = verify_reader(reader)
        expect(manager.send(BASE + '/management'), 200)
        for denied in (manager, auditor):
            expect(denied.send(BASE + '/topics'), 404)
            expect(denied.send(citation), 404)
        print('湖南工商大学知识库通过单一入口、本地问答、引用版本及权限隔离检查。')
    finally:
        for client in clients.values():
            if client.token:
                expect(client.send('/auth/logout', 'POST'), 204)


if __name__ == '__main__':
    run()
