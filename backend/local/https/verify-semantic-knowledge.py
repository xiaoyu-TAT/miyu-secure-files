#!/usr/bin/env python3
"""通过项目 HTTPS 和回环 Chat Completions 替身检查真实语义检索、答复回退及最终授权。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from threading import Barrier, Event, Lock
import time

from importlib import import_module
import sys

sys.dont_write_bytecode = True
knowledge = import_module('verify-knowledge')
from verify import Client, LOCAL, approve, check, expect, request


MATERIAL_QUERY = '垫付费用后要准备什么凭证？'
TIMING_QUERY = '什么时候可以办理费用申领？'
GENERATED = '请准备合成申请单、合成收据及项目编号 ZX-42。'


# 回环服务模拟生成接口，记录本轮请求次数，并允许测试线程在生成过程中改变授权。
class Stub(ThreadingHTTPServer):
    problem = False
    scenario = 'success'

    # 每次启动独立准备调用计数、并发锁和暂停信号，避免不同用例共享状态。
    def __init__(self, port, output_tokens):
        super().__init__(('127.0.0.1', port), Handler)
        self.calls = 0
        self.call_lock = Lock()
        self.output_tokens = output_tokens
        self.entered = Event()
        self.resume = Event()


class Handler(BaseHTTPRequestHandler):
    """只接收回环合成请求。所有例行诊断均省略正文、请求头和源标识。"""

    # 禁用 HTTP 服务默认的请求行日志。
    def log_message(self, *args):
        pass

    # 统计实际到达的生成请求，按场景模拟正常响应、延迟或故障。
    def do_POST(self):
        with self.server.call_lock:
            self.server.calls += 1
        try:
            size = int(self.headers.get('Content-Length', '0'))
            check(0 < size < 4096, '请求体大小不符')
            payload = json.loads(self.rfile.read(size))
            check(self.path == '/chat/completions', '路径不符')
            check(self.headers.get('Authorization') == 'Bearer miyu-test-only', '未使用合成测试凭证')
            check(set(payload) == {'model', 'thinking', 'response_format', 'stream', 'max_tokens', 'messages'},
                  '生成请求字段不符')
            check(payload['model'] == 'deepseek-flash' and payload['stream'] is False
                  and payload['thinking'] == {'type': 'disabled'} and payload['max_tokens'] == self.server.output_tokens
                  and payload['response_format'] == {'type': 'json_object'}, '生成选项不符')
            system, user = payload['messages']
            check(system['role'] == 'system' and user['role'] == 'user', '消息角色不符')
            evidence = json.loads(user['content'])
            check(set(evidence) == {'question', 'sources'} and len(evidence['sources']) == 1,
                  '传入了额外问题或来源字段')
            check(evidence['question'] in (MATERIAL_QUERY, TIMING_QUERY, knowledge.QUESTION), '传入了非预设问题')
            items = ['每周二上午受理', '节假日顺延至下一工作日'] if evidence['question'] == TIMING_QUERY else knowledge.MATERIALS
            check(evidence['sources'] == [{'id': 1, 'items': items}], '传入内容超出获准的合成条目')
        except (AssertionError, KeyError, ValueError, TypeError):
            self.server.problem = True
            self.respond(400, {})
            return
        scenario = self.server.scenario
        if scenario == 'rate':
            self.respond(429, {})
            return
        if scenario == 'error':
            self.respond(503, {})
            return
        if scenario == 'timeout':
            time.sleep(2)
        if scenario == 'pause':
            self.server.entered.set()
            self.server.resume.wait(3)
        citation = 2 if scenario == 'bad_citation' else 1
        line = '报销在每周二上午受理，节假日顺延至下一工作日。' if evidence['question'] == TIMING_QUERY else GENERATED
        content = json.dumps({'answer': [line], 'citations': [citation]}, ensure_ascii=False)
        if scenario == 'bad_json':
            content += ' {}'
        self.respond(200, {'choices': [{'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': content}}]})

    # 把模拟状态码和响应体写回本机调用方，便于验证上层的回退分支。
    def respond(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        try:
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass


# 确认问答请求正常返回，再由具体场景核对回答方式和依据。
def infer(client, question):
    return expect(knowledge.ask(client, question), 200)


# 资料不可用时同时核对回答、引用和内部处理状态都没有泄露。
def refused(client, question):
    result = knowledge.none(knowledge.ask(client, question))
    check(result['retrieval'] == 'NONE' and result['generation'] == 'NOT_RUN', '未发布答复暴露了检索或生成状态')
    return result


# 生成失败时只允许退回授权范围内的摘录，并校验返回的材料。
def fallback(result):
    check(result['mode'] == 'EXTRACTIVE' and result['generation'] == 'FALLBACK'
          and result['answer'] == knowledge.MATERIALS, '材料答复没有按原授权摘取回退')


# 对照模拟服务的实际请求次数，区分关闭、禁止、预算不足和并发等情况。
def verify_call_limits(suite, stub, owner, applicant, owner_password):
    if suite in ('blocked', 'off'):
        result = infer(owner, MATERIAL_QUERY)
        if suite == 'off':
            check(result['mode'] == 'EXTRACTIVE' and result['generation'] == 'DISABLED', '默认生成未关闭')
        else:
            fallback(result)
        check(stub.calls == 0 and result['citations'], '关闭或不满足限制时仍发生调用或遗失原有引用')
        print('受信 HTTPS 验证通过：回环接收次数为零，已授权材料仍在本机答复。')
        return
    if suite == 'timeout-budget':
        stub.scenario = 'timeout'
        first = infer(owner, MATERIAL_QUERY)
        fallback(first)
        check(stub.calls == 1, '生成超时时调用数不是一次')
        stub.scenario = 'success'
        second = infer(owner, MATERIAL_QUERY)
        fallback(second)
        check(stub.calls == 1 and first['citations'] == second['citations'] and not stub.problem,
              '超时后错误退回了本次调用额度')
        print('受信 HTTPS 验证通过：超时只发送一次，第二次提问继续摘取，预算不退回。')
        return

    expect(knowledge.ask(Client(), MATERIAL_QUERY), 401, 'UNAUTHENTICATED')
    refused(applicant, MATERIAL_QUERY)
    fallback(infer(owner, knowledge.QUESTION))
    timing = infer(applicant, TIMING_QUERY)
    free = infer(applicant, '什么时候可以继续办费用核销？')
    check(timing['generation'] == 'FALLBACK' and free['generation'] == 'FALLBACK'
          and timing['citations'] == free['citations'] and timing['citations'],
          '其他合成资料或自由问句没有在本机完成')
    check(stub.calls == 0, '未授权、未获准案例或自由问句产生了回环调用')
    print('受信 HTTPS 验证通过：未登录、无文件授权、相同资料未获准问句、其他合成资料、自由问句均为零调用。')

    other = Client()
    other.login('OWNER', owner_password)
    start = Barrier(8, timeout=5)

    def ask_together(client):
        start.wait()
        return infer(client, MATERIAL_QUERY)

    try:
        with ThreadPoolExecutor(max_workers=8) as workers:
            results = list(workers.map(ask_together, [owner, other] * 4))
        sent = [result for result in results if result['generation'] == 'LOOPBACK_STUB']
        check(stub.calls == 1 and len(sent) == 1 and not stub.problem, '多个会话同时提问突破了单进程调用限制')
        generated = sent[0]
        citation, = generated['citations']
        check(generated['mode'] == 'GENERATED' and generated['answer'] == [GENERATED]
              and citation['title'] == '合成报销材料清单.txt', '获准调用未返回预设结构与引用')
        document = expect(owner.send('/files/' + citation['fileId']), 200)
        check(document['currentVersionId'] == citation['versionId'], '引用与登记版本不一致')
        for result in results:
            if result is not generated:
                fallback(result)
                check(result['citations'] == [citation], '额度用完后的摘取缺少实际授权引用')
        fallback(infer(other, MATERIAL_QUERY))
        check(stub.calls == 1, '本次进程又发起了调用')
        print(f'受信 HTTPS 验证通过：两个会话八路并发只接收一次，max_tokens={stub.output_tokens}，七次摘取回退。')
    finally:
        expect(other.send('/auth/logout', 'POST'), 204)


# 按选择的测试组建立身份，用回环模拟服务验证问答发布与授权复查。
def run(stub, suite):
    credentials = dict(line.split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    owner, applicant, admin, auditor = (Client() for _ in range(4))
    sessions = tuple(zip(('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR'), (owner, applicant, admin, auditor)))
    for role, client in sessions:
        client.login(role, credentials['MIYU_DEMO_' + role])
    grant = None
    try:
        if suite != 'full':
            verify_call_limits(suite, stub, owner, applicant, credentials['MIYU_DEMO_OWNER'])
            return
        result = infer(owner, MATERIAL_QUERY)
        check(result['retrieval'] == 'SEMANTIC' and result['mode'] == 'GENERATED'
              and result['generation'] == 'LOOPBACK_STUB' and result['answer'] == [GENERATED], '语义召回或替身生成未通过')
        citation, = result['citations']
        check(citation['title'] == '合成报销材料清单.txt', '召回了其他资料')
        path = '/files/' + citation['fileId']
        check(expect(owner.send(path), 200)['currentVersionId'] == citation['versionId'], '引用不是实际版本')
        timing = infer(applicant, TIMING_QUERY)
        check(timing['retrieval'] == 'SEMANTIC' and timing['generation'] == 'LOOPBACK_STUB'
              and timing['citations'][0]['title'] == '合成报销受理时间.txt', '办理时间同义召回未通过')
        calls = stub.calls
        local_only = infer(applicant, '什么时候可以继续办费用核销？')
        check(local_only['retrieval'] == 'SEMANTIC' and local_only['generation'] == 'FALLBACK'
              and local_only['citations'] == timing['citations'], '自由问法没有仅在本机完成语义检索')
        refused(applicant, MATERIAL_QUERY)
        refused(owner, '去哪里买火车票？')
        refused(owner, '设备报废需要哪些材料？')
        check(stub.calls == calls, '本来无可用依据的请求进入了生成器')
        print('词义验证通过：同义问法命中两份登记版本。自由问法只在本机计算，无权及无关问题保持空结果。')

        for scenario in ('rate', 'error', 'timeout', 'bad_citation', 'bad_json'):
            stub.scenario = scenario
            answer = infer(owner, MATERIAL_QUERY)
            check(answer['mode'] == 'EXTRACTIVE' and answer['generation'] == 'FALLBACK'
                  and answer['retrieval'] == 'SEMANTIC' and answer['answer'] == knowledge.MATERIALS
                  and answer['citations'] == [citation], '生成失败后未按同一授权依据回退')
        stub.scenario = 'error'
        check(infer(owner, knowledge.QUESTION)['retrieval'] == 'LEXICAL', '原词法备用路径未生效')
        check(not stub.problem, '替身收到不合契约的请求')
        print('生成验证通过：回环请求结构、应用组装引用、429、503、超时、无效引用、无效 JSON、摘取回退与词法备用。')

        grant = approve(admin, expect(request(applicant, path, ['VIEW']), 201))
        stub.scenario = 'success'
        check(infer(applicant, MATERIAL_QUERY)['citations'] == [citation], '获批后未使用登记版本')
        stub.scenario = 'pause'
        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(infer, applicant, MATERIAL_QUERY)
            try:
                check(stub.entered.wait(5), '生成流程未到达回环替身')
                expect(owner.send(path + '/acl/' + grant['aclId'], 'DELETE'), 204)
                grant = None
            finally:
                stub.resume.set()
            discarded = pending.result(timeout=5)
        check(discarded['status'] == 'INSUFFICIENT_EVIDENCE' and discarded['retrieval'] == 'NONE'
              and discarded['generation'] == 'NOT_RUN' and not discarded['answer'] and not discarded['citations'],
              '生成期间撤权后仍发布了结果')
        calls = stub.calls
        refused(applicant, MATERIAL_QUERY)
        check(stub.calls == calls, '撤权后的新请求仍进入生成器')
        expect(applicant.send(path), 403, 'ACL_REVOKED')
        events = expect(auditor.send('/audit-events?q=' + discarded['requestId']), 200)['items']
        event = next(entry for entry in events if entry['action'] == 'KNOWLEDGE_QUESTION')
        encoded = json.dumps(event, ensure_ascii=False)
        check(event['reasonCode'] == 'KNOWLEDGE_SOURCE_CHANGED' and not event['knowledgeSources']
              and MATERIAL_QUERY not in encoded and GENERATED not in encoded, '失权结果持久化了未经复核的内容')
        check(not stub.problem, '替身收到不合契约的请求')
        print('授权验证通过：真实 HTTPS 生成请求等待时撤权，完整答复、引用和审计来源均丢弃。')
    finally:
        if grant:
            expect(owner.send(path + '/acl/' + grant['aclId'], 'DELETE'), 204)
        for _, client in sessions:
            expect(client.send('/auth/logout', 'POST'), 204)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=18765)
    parser.add_argument('--output-tokens', type=int, default=384, help='替身接受的输出 token 上限')
    parser.add_argument('--suite', choices=('full', 'one-call', 'timeout-budget', 'blocked', 'off'), default='full')
    parser.add_argument('--serve', action='store_true', help='仅为隔离浏览器持续提供成功替身')
    options = parser.parse_args()
    with Stub(options.port, options.output_tokens) as stub:
        if options.serve:
            try:
                stub.serve_forever()
            except KeyboardInterrupt:
                pass
        else:
            with ThreadPoolExecutor(max_workers=1) as executor:
                executor.submit(stub.serve_forever)
                try:
                    run(stub, options.suite)
                finally:
                    stub.shutdown()
