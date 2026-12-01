#!/usr/bin/env python3
"""TASK09/10 black-box verification on disposable MySQL8 and one frozen built jar.

Never builds, modifies production data, or invents acceptance evidence. SQL is used
only for isolated identity/fault fixtures and assertions; behavior is tested by HTTP.
Run only after the integrating agent has finished the serialized Maven build.
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import uuid
import zipfile

from verify_task02_mysql import BACKEND, MIGRATION_DIR, ROOT, IMAGE, MysqlHarness, docker, find_java, require
from verify_task03_mysql import Application, expect, parallel_calls
from verify_task060708_mysql import upload, PNG, binary_request


def key():
    return str(uuid.uuid4())


class Verification:
    def __init__(self, harness, app):
        self.h, self.app = harness, app
        self.state = {'password': secrets.token_urlsafe(24)}

    def sql(self, statement):
        require(self.h.mysql(statement).returncode == 0,
                'isolated SQL fixture failed; raw statement/output withheld')

    def req(self, method, path, body=None, actor='owner', request_key=None):
        return self.app.request(method, path, body, token=self.state[actor + '_token'],
                                extra=[('Idempotency-Key', request_key)] if request_key else None)

    def config(self):
        return expect(self.req('GET', '/admin/config', actor='admin'), 200).data['configVersion']

    def version(self, aid):
        return self.h.scalar(f'SELECT CAST(row_version AS CHAR) FROM application WHERE id={aid}')

    def create(self, kind='TRAVEL', **extra):
        data = expect(self.req('POST', '/applications', dict(type=kind, **extra), request_key=key()), 201).data
        aid = data.get('applicationId', data.get('id'))
        require(isinstance(aid, str) and aid.isdigit(), 'application ID must be decimal string')
        return aid

    def save(self, aid, payload):
        return expect(self.req('PUT', f'/applications/{aid}/draft', {'expectedVersion': self.version(aid),
            'title': 'Isolated TASK09/10 verification', 'remark': '', 'payload': payload}, request_key=key()), 200).data

    def setup(self):
        self.app.prepare_jar()
        with zipfile.ZipFile(self.app.runtime_jar) as archive:
            for migration in sorted(MIGRATION_DIR.glob('V*.sql')):
                require(archive.read('BOOT-INF/classes/db/migration/' + migration.name) == migration.read_bytes(),
                        'stale jar migration; integrating agent must build serially')
        self.h.start()
        result = subprocess.run([str(self.h.java), '-jar', str(self.app.runtime_jar),
            '--spring.profiles.active=db,migrate', '--spring.main.web-application-type=none'], cwd=ROOT,
            env=self.h.app_env('approval', 'approval_migrator', self.h.migration_password, demo=False),
            capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=180)
        require(result.returncode == 0, 'fresh V1-latest migration failed; raw logs withheld')
        require(self.h.scalar('SELECT COUNT(*) FROM user') == '0', 'demo identities leaked into migration')
        self.app.start()
        for who, role in [('owner', 'EMPLOYEE'), ('other', 'EMPLOYEE'), ('head', 'DEPT_HEAD'),
                          ('finance', 'FINANCE_APPROVER'), ('manager', 'ENTERPRISE_HEAD'), ('admin', 'SYS_ADMIN'),
                          ('head2', 'EMPLOYEE'), ('finance2', 'FINANCE_APPROVER'), ('manager2', 'ENTERPRISE_HEAD')]:
            self.sql('DELETE FROM rate_limit_bucket')
            uid = expect(self.app.request('POST', '/native-auth/register', {
                'username': 'fixture_' + who, 'name': 'Isolated ' + who, 'email': who + '@example.test',
                'password': self.state['password'], 'requestedDepartmentId': '1'}), 201).data['userId']
            self.state[who + '_id'] = uid
            self.sql(f"UPDATE user SET status='ACTIVE',department_id=1 WHERE id={uid}")
            self.sql(f"INSERT INTO user_role(user_id,role_id,created_at) SELECT {uid},id,UTC_TIMESTAMP(6) FROM role WHERE code IN ('EMPLOYEE','{role}')")
            self.state[who + '_token'] = expect(self.app.request('POST', '/native-auth/login', {
                'username': 'fixture_' + who, 'password': self.state['password']}), 200).data['token']
        self.sql(f"UPDATE department SET manager_user_id={self.state['head_id']} WHERE id=1")
        self.sql('UPDATE department SET enabled=0 WHERE id<>1')
        denied = self.h.mysql('CREATE TABLE forbidden_runtime_probe(id INT)', user='approval_app', password=self.h.app_password)
        require(denied.returncode != 0, 'runtime account unexpectedly has DDL privilege')
        return 'fresh real MySQL V1-latest; no demo users; SQL identities only; runtime approval_app rejects CREATE TABLE'

    def run(self):
        self.h.check('isolated latest migration and least privilege startup', self.setup)
        self.workflow_checks()
        self.template_checks()

    def travel(self, amount='20000.00'):
        return {'origin': 'Hangzhou', 'destination': 'Shanghai', 'startAt': '2026-11-10T01:00:00Z',
                'endAt': '2026-11-10T02:00:00Z', 'purpose': 'Meeting', 'transport': 'TRAIN', 'budget': amount}

    def detail(self, aid, actor='owner'):
        return expect(self.req('GET', f'/applications/{aid}', actor=actor), 200).data

    def submit(self, aid, request_key=None, expected_version=None, status=200):
        return expect(self.req('POST', f'/applications/{aid}/submit',
            {'expectedVersion': expected_version or self.version(aid)}, request_key=request_key or key()), status).data

    def workflow_checks(self):
        def publish_policy():
            definition = {'schemaVersion': 1, 'purchaseThreshold': '5000.00', 'travelThreshold': '20000.00',
                'reimbursementThreshold': '5000.00', 'timeoutHours': 24, 'maxFileBytes': '10485760',
                'maxFiles': 20, 'maxTotalBytes': '104857600',
                'finance': {'primaryUserId': self.state['finance_id'], 'backupUserId': self.state['finance2_id']},
                'enterprise': {'primaryUserId': self.state['manager_id'], 'backupUserId': self.state['manager2_id']},
                'departments': [{'departmentId': '1', 'backupUserId': self.state['head2_id']}]}
            self.state['policy_definition'] = definition
            data = expect(self.req('POST', '/admin/policy-versions', {'expectedConfigVersion': self.config(),
                'reason': 'Isolated verification', 'definition': definition}, actor='admin'), 201).data
            pid = data.get('id', data.get('policyVersionId'))
            require(isinstance(pid, str), 'policy candidate ID must be string')
            before = self.config()
            expect(self.req('POST', f'/admin/policy-versions/{pid}/publish', {
                'expectedConfigVersion': before, 'reason': 'Isolated verification'}, actor='admin'), 200)
            expect(self.req('POST', f'/admin/policy-versions/{pid}/publish', {
                'expectedConfigVersion': before, 'reason': 'Stale publication'}, actor='admin'), 409)
            expect(self.req('GET', '/admin/policy-versions', actor='owner'), 403)
            require(self.h.scalar(f"SELECT COUNT(*) FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id={self.state['head2_id']} AND r.code IN ('DEPT_HEAD','FINANCE_APPROVER','ENTERPRISE_HEAD')") == '0',
                    'department backup fixture must be an ordinary employee, not a second manager')
            aid = expect(self.req('POST', '/applications', {'type': 'TRAVEL'},
                actor='head', request_key=key()), 201).data['id']
            expect(self.req('PUT', f'/applications/{aid}/draft', {'expectedVersion': self.version(aid),
                'title': 'Department manager self application', 'remark': '', 'payload': self.travel('1.00')},
                actor='head', request_key=key()), 200)
            submitted = expect(self.req('POST', f'/applications/{aid}/submit',
                {'expectedVersion': self.version(aid)}, actor='head', request_key=key()), 200).data
            require(submitted['nodes'][0]['approverId'] == self.state['head2_id'],
                    'manager self application did not select the ordinary department backup')
            tasks = expect(self.req('GET', '/tasks?pageSize=100', actor='head2'), 200).data['items']
            require(any(item['id'] == aid for item in tasks), 'ordinary backup cannot see assigned task')
            self.act(aid, actor='head', status=403)
            self.act(aid, actor='head2')
            self.act(aid, actor='finance')
            require(expect(self.req('GET', f'/applications/{aid}', actor='head'), 200).data['status'] == 'APPROVED',
                    'ordinary department backup could not complete approval')
            return 'candidate+publication through HTTP with ordinary employee backup; manager self application uses backup and completes; stale config409; employee cannot manage policy'
        self.h.check('policy publication and configuration version', publish_policy)

        def thresholds():
            counts = []
            for amount in ('20000.00', '20000.01'):
                aid = self.create(); self.save(aid, self.travel(amount))
                preview = expect(self.req('POST', f'/applications/{aid}/preview-route',
                    {'expectedVersion': self.version(aid)}), 200).data
                nodes = preview['nodes']
                counts.append(len(nodes))
                before = self.version(aid)
                data = self.submit(aid)
                require(len(data['nodes']) == len(nodes), 'preview and frozen route disagree')
                require(int(self.version(aid)) == int(before) + 1, 'submit must increment once')
                require(self.h.scalar(f'SELECT COUNT(*) FROM application_draft WHERE application_id={aid}') == '0',
                        'submitted draft JSON retained')
                require(data['applicationNo'].startswith('CL-'), 'travel number prefix mismatch')
                self.state['boundary_' + amount] = aid
            require(counts[1] == counts[0] + 1, 'travel threshold must be strict greater-than, not greater-or-equal')
            return '20000.00 and 20000.01 preview+submit freeze routes differing by exactly one enterprise node; draft removed'
        self.h.check('strict threshold boundary and frozen submission', thresholds)

        def purchase_and_expense():
            for kind in ('PURCHASE', 'REIMBURSEMENT'):
                counts = []
                for amount in ('5000.00', '5000.01'):
                    if kind == 'PURCHASE':
                        payload = {'reason': 'Equipment', 'expectedDate': '2026-12-01', 'project': 'Fixture',
                            'budget': amount, 'freightAmount': '0.00', 'otherAmount': '0.00',
                            'items': [{'clientKey': 'item1', 'name': 'Device', 'specification': 'Fixture', 'quantity': '1.000', 'unit': 'piece', 'unitPrice': amount}],
                            'quotes': [{'clientKey': 'quote1', 'supplier': 'Fixture Supplier', 'quoteDate': '2026-11-10', 'total': amount,
                                'sourceType': 'OFFLINE', 'basisText': 'Written offer'}],
                            'selectedQuoteKey': 'quote1', 'selectionReason': 'Fit', 'singleSourceReason': 'Only authorized supplier'}
                    else:
                        payload = {'description': 'Fixture expense', 'independentReason': 'No prior application',
                            'items': [{'clientKey': 'expense1', 'type': 'OFFICE', 'expenseDate': '2026-11-10',
                                'purpose': 'Equipment', 'amount': amount, 'noReceipt': True, 'noReceiptReason': 'Lost'}]}
                    aid = self.create(kind); self.save(aid, payload)
                    submitted = self.submit(aid)
                    counts.append(len(submitted['nodes']))
                    require(submitted['amount'] == amount, 'submitted amount not server-frozen')
                    if kind == 'PURCHASE':
                        require(self.h.scalar(f'SELECT COUNT(*) FROM purchase p JOIN supplier_quote q ON q.id=p.selected_quote_id AND q.application_id=p.application_id WHERE p.application_id={aid}') == '1',
                                'selected quotation did not map to formal same-application FK')
                        require(self.h.scalar(f'SELECT COUNT(*) FROM purchase_item WHERE application_id={aid}') == '1', 'formal purchase items missing')
                    else:
                        require(self.h.scalar(f'SELECT COUNT(*) FROM expense_item WHERE application_id={aid}') == '1', 'formal expense item missing')
                require(counts[1] == counts[0] + 1, kind + ' threshold not strictly greater than5000')
            return 'purchase/reimbursement5000.00 versus5000.01 routes; server frozen amounts; selected quotation and formal detail mappings persisted'
        self.h.check('purchase reimbursement thresholds and formal mappings', purchase_and_expense)

        def submit_race():
            aid = self.create(); self.save(aid, self.travel('1.00'))
            ver, request_key = self.version(aid), key()
            replies = parallel_calls(2, lambda _: self.req('POST', f'/applications/{aid}/submit',
                {'expectedVersion': ver}, request_key=request_key))
            require(all(r.status == 200 for r in replies), 'same-key submit race did not replay200')
            require(replies[0].data == replies[1].data, 'submit replay differs')
            require(int(self.version(aid)) == int(ver) + 1, 'same-key submit incremented twice')
            self.submit(aid, expected_version=ver, status=409)
            require(self.h.scalar(f'SELECT COUNT(*) FROM flow_instance WHERE application_id={aid}') == '1',
                    'duplicate workflow instance')
            self.state['race_application'] = aid
            return 'two real parallel same-key submissions return identical200 with one instance/version; other-key stale409'
        self.h.check('submission idempotency and stale version', submit_race)
        self.workflow_actions()

    def node(self, aid, status='PENDING'):
        rows = self.h.query(f"SELECT CAST(n.id AS CHAR),CAST(n.approver_id AS CHAR),CAST(n.assignment_version AS CHAR) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id WHERE f.application_id={aid} AND n.status='{status}' ORDER BY n.order_no LIMIT 1")
        require(len(rows) == 1, 'expected one workflow node fixture')
        return rows[0]

    def actor_for(self, uid):
        return next(who[:-3] for who, value in self.state.items() if who.endswith('_id') and value == uid)

    def act(self, aid, action='approve', actor=None, request_key=None, expected_version=None, status=200):
        nid, uid, _ = self.node(aid)
        return expect(self.req('POST', f'/tasks/{nid}/{action}', {
            'expectedVersion': expected_version or self.version(aid), 'opinion': 'Isolated decision'},
            actor=actor or self.actor_for(uid), request_key=request_key or key()), status).data

    def workflow_actions(self):
        def rollback():
            aid = self.create(); self.save(aid, self.travel('1.00'))
            before, request_key = self.version(aid), key()
            self.sql("CREATE TRIGGER task0910_submit_fault BEFORE INSERT ON approval_record FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated submit failure'")
            try:
                self.submit(aid, request_key=request_key, expected_version=before, status=503)
                require(self.version(aid) == before, 'failed submit changed version')
                for table in ('travel', 'flow_instance'):
                    require(self.h.scalar(f'SELECT COUNT(*) FROM {table} WHERE application_id={aid}') == '0',
                            'failed submit leaked formal row or instance')
                require(self.h.scalar(f'SELECT COUNT(*) FROM application_draft WHERE application_id={aid}') == '1',
                        'failed submit destroyed draft')
            finally:
                self.sql('DROP TRIGGER task0910_submit_fault')
            self.submit(aid, request_key=request_key, expected_version=before)
            return 'late approval-record fault rolls back formal travel/flow/version/draft deletion; same-key retry recovers'
        self.h.check('submission atomic formal-row rollback', rollback)

        def binding_mapping_rollback():
            aid = self.create('PURCHASE')
            self.save(aid, {'reason': 'Device', 'expectedDate': '2026-12-01', 'project': 'Fixture',
                'budget': '1.00', 'freightAmount': '0.00', 'otherAmount': '0.00',
                'items': [{'clientKey': 'mapitem', 'name': 'Device', 'specification': 'Fixture', 'quantity': '1.000', 'unit': 'piece', 'unitPrice': '1.00'}],
                'quotes': [{'clientKey': 'mapquote', 'supplier': 'Supplier', 'quoteDate': '2026-11-10', 'total': '1.00',
                    'sourceType': 'OFFLINE', 'basisText': 'Written offer'}], 'selectedQuoteKey': 'mapquote',
                'selectionReason': 'Fit', 'singleSourceReason': 'Only supplier'})
            fid = expect(upload(self.app, self.state['owner_token'], PNG + b'quotation mapping'), 201).data['fileId']
            expect(self.req('POST', f'/applications/{aid}/bindings', {'expectedVersion': self.version(aid),
                'fileId': fid, 'purpose': 'QUOTE_EVIDENCE', 'draftTargetKey': 'mapquote'}, request_key=key()), 200)
            before, request_key = self.version(aid), key()
            self.sql("CREATE TRIGGER task0910_mapping_fault BEFORE INSERT ON approval_record FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated mapping failure'")
            try:
                self.submit(aid, request_key=request_key, expected_version=before, status=503)
                row = self.h.query(f'SELECT draft_target_key,quote_id FROM file_binding WHERE application_id={aid}')[0]
                require(row == ['mapquote', 'NULL'], 'failed submit did not rollback binding mapping')
                require(self.h.scalar(f'SELECT COUNT(*) FROM supplier_quote WHERE application_id={aid}') == '0', 'failed mapping leaked quotation')
            finally:
                self.sql('DROP TRIGGER task0910_mapping_fault')
            self.submit(aid, request_key=request_key, expected_version=before)
            require(self.h.scalar(f'SELECT COUNT(*) FROM file_binding b JOIN supplier_quote q ON b.quote_id=q.id AND b.application_id=q.application_id WHERE b.application_id={aid} AND b.draft_target_key IS NULL') == '1',
                    'draft quotation key failed to map same-application formal quotation')
            return 'real uploaded quote evidence maps stable draft key to same-application formal FK; late failure restores key/null FK and deletes new formal rows; same-key recovers'
        self.h.check('quote attachment mapping rollback and recovery', binding_mapping_rollback)

        def waiting_and_approval():
            aid = self.state['boundary_20000.01']
            _, waiting_uid, _ = self.node(aid, 'WAITING')
            waiting_actor = self.actor_for(waiting_uid)
            expect(self.req('GET', f'/applications/{aid}', actor=waiting_actor), 200)
            expect(self.req('GET', f'/applications/{aid}', actor='other'), 404)
            expect(self.req('GET', f'/applications/{aid}', actor='admin'), 404)
            waiting_tasks = expect(self.req('GET', '/tasks?pageSize=100', actor=waiting_actor), 200).data['items']
            require(all(item['id'] != aid for item in waiting_tasks), 'WAITING node leaked into current tasks')
            participants = {self.actor_for(node['approverId']) for node in self.detail(aid)['nodes']}
            while self.detail(aid)['status'] == 'IN_REVIEW':
                self.act(aid)
            require(self.detail(aid)['status'] == 'APPROVED', 'last node did not approve application')
            for actor in participants:
                tasks = expect(self.req('GET', '/tasks?pageSize=100', actor=actor), 200).data['items']
                handled = expect(self.req('GET', '/handled?pageSize=100', actor=actor), 200).data['items']
                require(all(item['id'] != aid for item in tasks), 'terminal task remains in pending list')
                require(sum(item['id'] == aid for item in handled) == 1, 'handled list must contain one distinct approved application')
            require(expect(self.req('GET', '/handled?pageSize=100', actor='owner'), 200).data['total'] == '0',
                    'submit counted as handled decision')
            count = self.h.scalar(f"SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id WHERE f.application_id={aid} AND n.status IN ('WAITING','PENDING')")
            require(count == '0', 'terminal application retains uncompleted nodes')
            return 'WAITING assignee reads frozen body; outsider/admin cannot; each node approved separately and terminal has no active/waiting nodes'
        self.h.check('waiting visibility and sequential approval', waiting_and_approval)

        def decisions():
            aid = self.state['race_application']
            nid, uid, _ = self.node(aid)
            ver = self.version(aid)
            actor = self.actor_for(uid)
            expect(self.req('POST', f'/tasks/{nid}/reject', {'expectedVersion': ver}, actor=actor, request_key=key()), 400)
            self.act(aid, 'reject')
            require(self.detail(aid)['status'] == 'REJECTED', 'rejection missing terminal status')
            withdrawn = self.state['boundary_20000.00']
            ver, request_key = self.version(withdrawn), key()
            body = {'expectedVersion': ver, 'opinion': 'Isolated withdrawal'}
            first = expect(self.req('POST', f'/applications/{withdrawn}/withdraw', body, request_key=request_key), 200)
            replay = expect(self.req('POST', f'/applications/{withdrawn}/withdraw', body, request_key=request_key), 200)
            require(first.data == replay.data and first.data['status'] == 'WITHDRAWN', 'withdraw replay/status mismatch')
            expect(self.req('POST', f'/applications/{withdrawn}/withdraw', body, request_key=key()), 409)
            return 'reject requires opinion and cancels remaining; withdraw terminal replay identical; new key stale conflict'
        self.h.check('rejection withdrawal and terminal replay', decisions)

        def approval_race():
            aid = self.create(); self.save(aid, self.travel('1.00')); self.submit(aid)
            nid, uid, _ = self.node(aid)
            ver, actor = self.version(aid), self.actor_for(uid)
            replies = parallel_calls(2, lambda _: self.req('POST', f'/tasks/{nid}/approve',
                {'expectedVersion': ver, 'opinion': 'Concurrent approval'}, actor=actor, request_key=key()))
            require(Counter(r.status for r in replies) == Counter({200: 1, 409: 1}), 'double approve must yield one200/one409')
            require(self.h.scalar(f"SELECT COUNT(*) FROM approval_record WHERE application_id={aid} AND action='APPROVE'") == '1',
                    'approval race duplicated history')
            return 'two independent keys against one node/version: exactly one200 and one409, one history record'
        self.h.check('approval optimistic concurrency', approval_race)

        def reassignment():
            aid = self.create('REIMBURSEMENT'); self.save(aid, {'description': 'Handoff fixture',
                'independentReason': 'No prior application', 'items': [{'clientKey': 'handoff1', 'type': 'OFFICE',
                'expenseDate': '2026-11-10', 'purpose': 'Equipment', 'amount': '5000.01',
                'noReceipt': True, 'noReceiptReason': 'Lost'}]}); self.submit(aid)
            nid, old_uid, assignment = self.node(aid, 'WAITING')
            body = {'expectedConfigVersion': self.config(), 'expectedVersion': self.version(aid),
                    'newApproverId': self.state['finance2_id'], 'reason': 'Isolated waiting handoff'}
            request_key = key()
            first = expect(self.req('POST', f'/admin/tasks/{nid}/reassign', body, actor='admin', request_key=request_key), 200)
            replay = expect(self.req('POST', f'/admin/tasks/{nid}/reassign', body, actor='admin', request_key=request_key), 200)
            require(first.data == replay.data, 'handoff replay rechecked stale config incorrectly')
            row = self.h.query(f'SELECT CAST(approver_id AS CHAR),CAST(original_approver_id AS CHAR),CAST(assignment_version AS CHAR),activated_at,due_at FROM instance_node WHERE id={nid}')[0]
            require(row[:3] == [self.state['finance2_id'], old_uid, str(int(assignment) + 1)] and row[3:] == ['NULL', 'NULL'],
                    'WAITING handoff changed original identity/timer or missed assignment version')
            expect(self.req('GET', f'/applications/{aid}', actor='finance'), 404)
            expect(self.req('GET', f'/applications/{aid}', actor='finance2'), 200)
            pending, old_uid, _ = self.node(aid)
            body = {'expectedConfigVersion': self.config(), 'expectedVersion': self.version(aid),
                    'newApproverId': self.state['head2_id'], 'reason': 'Isolated current handoff'}
            expect(self.req('POST', f'/admin/tasks/{pending}/reassign', body, actor='admin', request_key=key()), 200)
            denied = self.req('POST', f'/tasks/{pending}/approve', {'expectedVersion': self.version(aid),
                'opinion': 'Old assignment must fail'}, actor=self.actor_for(old_uid), request_key=key())
            require(denied.status in (403, 404), 'old assignment retained action permission')
            self.act(aid, actor='head2')
            self.act(aid, actor='finance2')
            expect(self.req('POST', f'/applications/{aid}/withdraw', {'expectedVersion': self.version(aid)}, request_key=key()), 200)
            expect(self.req('GET', f'/applications/{aid}', actor='manager'), 404)
            return 'WAITING/current handoff replay, preserved original snapshot, assignment increment and empty WAITING timers; old actor denied; cancelled future body access disappears'
        self.h.check('explicit reassignment and cancelled visibility', reassignment)

    def template_checks(self):
        definition = {'schemaVersion': 1, 'fields': [
            {'key': 'device', 'label': '设备名称', 'type': 'SINGLE_LINE', 'required': True, 'maxLength': 80},
            {'key': 'purpose', 'label': '用途说明', 'type': 'MULTI_LINE', 'required': True, 'maxLength': 2000},
            {'key': 'quantity', 'label': '数量', 'type': 'NUMBER', 'required': True, 'min': '1', 'max': '100', 'precision': 0, 'numericKind': 'NUMBER'},
            {'key': 'returnDate', 'label': '归还日期', 'type': 'DATE', 'required': True, 'minDate': '2026-01-01', 'maxDate': '2030-12-31'},
            {'key': 'location', 'label': '使用场所', 'type': 'SELECT', 'required': True, 'options': ['办公室', '外借']},
            {'key': 'proof', 'label': '外借说明附件', 'type': 'ATTACHMENT', 'required': False, 'maxCount': 3}],
            'nodes': [{'key': 'dept', 'name': '部门负责人审批', 'kind': 'DEPARTMENT_HEAD'},
                      {'key': 'asset', 'name': '资产负责人审批', 'kind': 'USER', 'userId': self.state['finance_id']}],
            'rules': [{'fieldKey': 'proof', 'conditions': [{'fieldKey': 'location', 'operator': 'EQ', 'value': '外借'}]}]}

        def template_change(tid, action, status=200):
            current = expect(self.req('GET', f'/admin/templates/{tid}', actor='admin'), 200).data
            return expect(self.req('POST', f'/admin/templates/{tid}/{action}', {
                'expectedConfigVersion': self.config(), 'expectedVersion': current['rowVersion'],
                'reason': 'Isolated verification'}, actor='admin'), status).data

        def template_create():
            expect(self.req('GET', '/admin/templates', actor='owner'), 403)
            current = expect(self.req('POST', '/admin/templates', {'code': 'DEVICE_BORROW', 'name': '设备借用',
                'description': 'Isolated six field fixture', 'departmentIds': ['1'], 'definition': definition,
                'expectedConfigVersion': self.config(), 'reason': 'Isolated verification'}, actor='admin'), 201).data
            tid = current['id']; self.state['template_id'] = tid
            require(current['currentVersionId'] is None and current['enabled'] is False, 'unpublished template unexpectedly enabled')
            published = template_change(tid, 'publish')
            vid = published['versionId']; self.state['template_version'] = vid
            old = expect(self.req('GET', f'/templates/{tid}/versions/{vid}'), 200).data
            require(old['definition'] == definition, 'published definition differs')
            for table in ('template_version',):
                denied = self.h.mysql(f'UPDATE {table} SET id=id WHERE id={vid}', user='approval_app', password=self.h.app_password)
                require(denied.returncode != 0, 'runtime can mutate immutable published template')
            return 'six field equipment template created disabled, HTTP publication enables immutable v1; employee/admin boundary and version SELECT/INSERT privilege'
        self.h.check('six-field template publication and immutability', template_create)

        def invalid_conditions():
            baseline = self.config()
            for mutate in ('reference', 'operator', 'reserved'):
                bad = json.loads(json.dumps(definition))
                if mutate == 'reference':
                    bad['rules'][0]['conditions'][0]['fieldKey'] = 'missingField'
                elif mutate == 'operator':
                    bad['rules'][0]['conditions'][0]['operator'] = 'GT'
                else:
                    bad['fields'][0]['key'] = 'status'
                expect(self.req('POST', '/admin/templates', {'code': 'BAD_' + mutate.upper(), 'name': 'Invalid fixture',
                    'description': '', 'departmentIds': ['1'], 'definition': bad, 'expectedConfigVersion': baseline,
                    'reason': 'Isolated invalid definition'}, actor='admin'), 400)
                require(self.config() == baseline, 'invalid template advanced configuration')
            return 'unknown rule source, ordered comparison on SELECT and reserved system key reject400 without config mutation'
        self.h.check('template condition definition rejection', invalid_conditions)

        def dynamic_fields():
            aid = self.create('CUSTOM', templateVersionId=self.state['template_version'])
            self.state['custom_application'] = aid
            self.save(aid, {'formValues': {}})
            reply = expect(self.req('POST', f'/applications/{aid}/preview-route', {'expectedVersion': self.version(aid)}), 400)
            require(bool(reply.data['fieldErrors']), 'incomplete custom form lacks field errors')
            values = {'device': 'Camera', 'purpose': 'Project photos', 'quantity': '2',
                      'returnDate': '2027-01-01', 'location': '外借'}
            self.state['custom_values'] = values
            for name, invalid in [('quantity', '1.5'), ('returnDate', '2026-02-30'), ('location', 'unknown'), ('unknown', 'value')]:
                broken = dict(values); broken[name] = invalid
                expect(self.req('PUT', f'/applications/{aid}/draft', {'expectedVersion': self.version(aid),
                    'title': '设备借用', 'remark': '', 'payload': {'formValues': broken}}, request_key=key()), 400)
            self.save(aid, {'formValues': values})
            missing = expect(self.req('POST', f'/applications/{aid}/preview-route', {'expectedVersion': self.version(aid)}), 400)
            require('proof' in json.dumps(missing.data['fieldErrors']), 'condition-required attachment lacks exact field path')
            return 'partial draft allowed; submit-required errors; numeric precision/impossible date/unknown select/key rejected; location condition requires proof'
        self.h.check('dynamic values and conditional exact-field errors', dynamic_fields)

        def attachment_mapping():
            aid = self.state['custom_application']
            fid = expect(upload(self.app, self.state['owner_token'], PNG + b'task0910 custom'), 201).data['fileId']
            body = {'expectedVersion': self.version(aid), 'fileId': fid, 'purpose': 'CUSTOM_FIELD', 'fieldKey': 'quantity'}
            expect(self.req('POST', f'/applications/{aid}/bindings', body, request_key=key()), 400)
            body['fieldKey'] = 'proof'
            expect(self.req('POST', f'/applications/{aid}/bindings', body, request_key=key()), 200)
            data = self.submit(aid)
            require(len(data['nodes']) == 2 and data['applicationNo'].startswith('ZD-'), 'custom route or number incorrect')
            values = json.loads(self.h.scalar(f'SELECT form_values FROM custom_form WHERE application_id={aid}'))
            require(values == self.state['custom_values'], 'custom formal values lost')
            row = self.h.query(f'SELECT field_key,draft_target_key,expense_item_id,quote_id FROM file_binding WHERE application_id={aid}')[0]
            require(row == ['proof', 'NULL', 'NULL', 'NULL'], 'custom binding polluted fixed formal mapping')
            snap = data['formSnapshot']
            require(snap['definition'] == definition and snap['payload']['formValues'] == values, 'submitted custom snapshot not frozen')
            return 'real uploaded CUSTOM_FIELD validates attachment key; formal custom values and proof field preserved; no expense/quote target; two nodes and immutable definition snapshot'
        self.h.check('custom attachment formal mapping and snapshot', attachment_mapping)

        def versions_and_disabling():
            tid, oldvid = self.state['template_id'], self.state['template_version']
            old_draft = self.create('CUSTOM', templateVersionId=oldvid)
            values = dict(self.state['custom_values'], location='办公室')
            self.save(old_draft, {'formValues': values})
            current = expect(self.req('GET', f'/admin/templates/{tid}', actor='admin'), 200).data
            changed = json.loads(json.dumps(definition)); changed['fields'][0]['label'] = '设备名称新版'
            expect(self.req('PUT', f'/admin/templates/{tid}/draft', {'name': '设备借用新版', 'description': 'new',
                'departmentIds': ['1'], 'definition': changed, 'expectedVersion': current['rowVersion'],
                'expectedConfigVersion': self.config(), 'reason': 'Isolated new version'}, actor='admin'), 200)
            newer = template_change(tid, 'publish')['versionId']
            self.state['template_version_new'] = newer
            require(newer != oldvid, 'publish mutated old version rather than adding')
            require(expect(self.req('GET', f'/templates/{tid}/versions/{oldvid}'), 200).data['definition'] == definition,
                    'publishing v2 mutated old v1')
            template_change(tid, 'disable')
            expect(self.req('POST', '/applications', {'type': 'CUSTOM', 'templateVersionId': oldvid}, request_key=key()), 400)
            self.save(old_draft, {'formValues': values})
            self.submit(old_draft, status=400)
            expect(self.req('GET', f'/templates/{tid}/versions/{oldvid}'), 200)
            template_change(tid, 'enable')
            data = self.submit(old_draft)
            require(data['formSnapshot']['definition'] == definition, 'old draft silently switched to current definition')
            return 'v2 publication keeps v1 immutable; disable rejects create/submit but allows owner old draft save/read; enable submits old v1 without implicit migration'
        self.h.check('template old versions disable and manual compatibility', versions_and_disabling)

        def explicit_copy():
            source = self.state['custom_application']
            expect(self.req('POST', f'/applications/{source}/withdraw',
                {'expectedVersion': self.version(source)}, request_key=key()), 200)
            original = self.detail(source)
            oldvid, newvid = self.state['template_version'], self.state['template_version_new']
            fingerprint = self.h.query(f'SELECT CAST(id AS CHAR),CAST(file_id AS CHAR),field_key FROM file_binding WHERE application_id={source}')
            require(len(fingerprint) == 1, 'copy source attachment fixture missing')
            body = {'type': 'CUSTOM', 'sourceApplicationId': source, 'templateVersionId': newvid}
            expect(self.req('POST', '/applications', body, request_key=key()), 409)
            copies = []
            for version_id, confirmed in ((oldvid, False), (newvid, True)):
                body = {'type': 'CUSTOM', 'sourceApplicationId': source, 'templateVersionId': version_id}
                if confirmed:
                    body['confirmTemplateChange'] = True
                request_key = key()
                copy = expect(self.req('POST', '/applications', body, request_key=request_key), 201).data
                replay = expect(self.req('POST', '/applications', body, request_key=request_key), 201).data
                require(copy == replay, 'copy same-key replay duplicated or changed result')
                cid = copy['id']; copies.append(cid)
                require(cid != source and copy['status'] == 'DRAFT' and copy['rowVersion'] == '1', 'copy must make a distinct fresh draft')
                require(copy['sourceApplicationId'] == source and copy['templateVersionId'] == version_id and
                        copy['templateId'] == self.state['template_id'], 'copy metadata missing or wrong')
                detail = self.detail(cid)
                require(detail['sourceApplicationId'] == source and detail['templateVersionId'] == version_id and
                        detail['templateId'] == self.state['template_id'], 'GET draft metadata missing')
                require(detail['payload']['formValues'] == self.state['custom_values'], 'same-key/type values not copied')
                bindings = detail['bindings']
                require(len(bindings) == 1 and bindings[0]['fileId'] == fingerprint[0][1] and
                        bindings[0]['fieldKey'] == 'proof' and bindings[0]['id'] != fingerprint[0][0],
                        'copy must make distinct binding sharing compatible original file')
            require(len(set(copies)) == 2, 'same/cross-version copies reused draft ID')
            require(self.detail(source) == original and self.h.query(f'SELECT CAST(id AS CHAR),CAST(file_id AS CHAR),field_key FROM file_binding WHERE application_id={source}') == fingerprint,
                    'copy mutated immutable source history or bindings')
            rejected_source = copies[0]
            self.submit(rejected_source)
            self.act(rejected_source, 'reject')
            require(self.detail(rejected_source)['status'] == 'REJECTED', 'copy rejection fixture not terminal')
            rejected_copy = expect(self.req('POST', '/applications', {'type': 'CUSTOM',
                'sourceApplicationId': rejected_source, 'templateVersionId': oldvid}, request_key=key()), 201).data
            require(rejected_copy['sourceApplicationId'] == rejected_source and rejected_copy['status'] == 'DRAFT' and
                    rejected_copy['payload']['formValues'] == self.state['custom_values'], 'rejected source copy lost compatible values')
            expect(self.req('POST', '/applications', {'type': 'CUSTOM', 'sourceApplicationId': source,
                'templateVersionId': oldvid}, actor='other', request_key=key()), 404)
            return 'withdrawn/rejected same-version and explicitly confirmed cross-version copies make new replay-safe drafts, preserve compatible values and new bindings sharing fileId; GET metadata; unconfirmed409/outsider404; source unchanged'
        self.h.check('explicit terminal application copy and template confirmation', explicit_copy)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--keep', action='store_true', help='retain isolated MySQL container for diagnosis')
    parser.add_argument('--json-out', type=Path, default=BACKEND / 'evidence/task0910-mysql.json')
    args = parser.parse_args()
    h = MysqlHarness(find_java(), build=False, keep=args.keep, migration_target=None)
    app = Application(h)
    result = 0
    with tempfile.TemporaryDirectory(prefix='approval-task0910-files-') as volume:
        previous = os.environ.get('APP_UPLOAD_DIR')
        os.environ['APP_UPLOAD_DIR'] = volume
        try:
            require(docker(['version']).returncode == 0, 'Docker daemon is required')
            Verification(h, app).run()
        except Exception as error:
            print(f'TASK09/10 verification FAIL: {error}', file=sys.stderr)
            result = 1
        finally:
            if len(h.checks) != 17 or any(check['status'] != 'PASS' for check in h.checks):
                result = 1
            app.close()
            # Publish evidence only after a real isolated DB was actually started.
            if h.started:
                artifact = {'task': 'TASK-09/10', 'generated_at': datetime.now(timezone.utc).isoformat(),
                    'verdict': 'PASS' if result == 0 else 'FAIL', 'checks': h.checks,
                    'passed_check_count': sum(x['status'] == 'PASS' for x in h.checks),
                    'failed_check_count': sum(x['status'] == 'FAIL' for x in h.checks),
                    'jar_sha256': app.jar_sha256,
                    'migration_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(MIGRATION_DIR.glob('V*.sql'))},
                    'mysql_image': IMAGE, 'http_requests': app.requests, 'success_envelopes_checked': app.envelopes,
                    'application_starts': app.starts, 'jvm_timezone': 'Asia/Shanghai',
                    'runtime_database_account': 'approval_app', 'credentials_recorded': False,
                    'jar_execution': 'one frozen private copy; no Maven during verification',
                    'scope': 'TASK09/10 implemented APIs only; not full system acceptance'}
                args.json_out.parent.mkdir(parents=True, exist_ok=True)
                args.json_out.write_text(json.dumps(artifact, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
            h.stop()
            if previous is None:
                os.environ.pop('APP_UPLOAD_DIR', None)
            else:
                os.environ['APP_UPLOAD_DIR'] = previous
    return result


if __name__ == '__main__':
    raise SystemExit(main())
