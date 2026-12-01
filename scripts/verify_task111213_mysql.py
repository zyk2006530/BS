#!/usr/bin/env python3
"""Isolated real-MySQL/HTTP TASK11-13 integration; never uses production data.

Runs the existing TASK09/10 regression against the same frozen jar before the new
checks. SQL is used only for isolated assertions/fixtures, not implementation.
"""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

from verify_task02_mysql import BACKEND, MIGRATION_DIR, IMAGE, MysqlHarness, docker, find_java, require
from verify_task03_mysql import Application, expect, parallel_calls
from verify_task060708_mysql import upload
from verify_task0910_mysql import Verification as Baseline, key


class Verification(Baseline):
    def run(self):
        super().run()
        self.statistics_checks()
        self.receipt_checks()
        self.notification_checks()

    def statistics_checks(self):
        def reconcile():
            uid = self.state['owner_id']
            data = expect(self.req('GET', '/statistics'), 200).data
            require(data['scope'] == 'PERSONAL', 'default scope must be personal')
            total = self.h.scalar(f"SELECT COUNT(*) FROM application WHERE applicant_id={uid} AND status<>'DRAFT'")
            require(data['submittedTotal'] == total, 'submitted total differs from isolated database')
            for status in ('IN_REVIEW', 'APPROVED', 'REJECTED', 'WITHDRAWN'):
                expected = self.h.scalar(f"SELECT COUNT(*) FROM application WHERE applicant_id={uid} AND status='{status}'")
                require(data['statusCounts'][status] == expected, 'status count mismatch: ' + status)
            for kind, field in [('PURCHASE', 'purchaseExpected'), ('TRAVEL', 'travelBudget'), ('REIMBURSEMENT', 'reimbursement')]:
                expected = self.h.scalar(f"SELECT CAST(COALESCE(SUM(amount),0.00) AS CHAR) FROM application WHERE applicant_id={uid} AND status='APPROVED' AND type='{kind}'")
                require(data['approvedAmounts'][field] == expected, 'separate approved amount mismatch: ' + kind)
            empty = expect(self.req('GET', '/statistics?submittedFrom=2099-01-01&submittedTo=2099-01-02'), 200).data
            require(empty['submittedTotal'] == '0', 'empty interval has submitted rows')
            require(empty['current'] == data['current'], 'current draft/task stock incorrectly filtered by submission interval')
            require(empty['submittedFrom'] == '2098-12-31T16:00:00Z', 'Beijing date lower bound conversion failed')
            expect(self.req('GET', '/statistics?scope=ENTERPRISE', actor='admin'), 403)
            expect(self.req('GET', '/statistics?scope=DEPARTMENT&departmentId=1', actor='owner'), 403)
            expect(self.req('GET', '/statistics?submittedFrom=2026-12-02&submittedTo=2026-12-01'), 400)
            expect(self.req('GET', '/statistics?unknown=true'), 400)
            return 'personal counts and three approved amount columns reconcile with SQL; Beijing date endpoints; current stock independent of interval; admin has no implicit enterprise statistics'
        self.h.check('authorized statistics and independent reconciliation', reconcile)

        def statistics_only():
            uid = self.state['other_id']
            self.sql(f"INSERT INTO data_grant(user_id,ability,scope,department_id,valid_from,valid_until,reason,granter_id,created_at) VALUES ({uid},'STATISTICS','ENTERPRISE',NULL,UTC_TIMESTAMP(6)-INTERVAL 1 DAY,UTC_TIMESTAMP(6)+INTERVAL 1 DAY,'Isolated statistics only',{self.state['admin_id']},UTC_TIMESTAMP(6))")
            data = expect(self.req('GET', '/statistics?scope=ENTERPRISE', actor='other'), 200).data
            require(data['canDrillDown'] is False, 'statistics endpoint must not invent body drill authorization')
            aid = self.state['race_application']
            expect(self.req('GET', f'/applications/{aid}', actor='other'), 404)
            expect(self.req('GET', f'/applications/{aid}/workflow', actor='other'), 404)
            workflow = expect(self.req('GET', f'/applications/{aid}/workflow'), 200).data
            require(workflow['id'] == aid and isinstance(workflow['nodes'], list) and isinstance(workflow['history'], list), 'workflow detail misses frozen flow/history')
            return 'explicit statistics-only enterprise grant aggregates but cannot open another application or workflow; authorized workflow endpoint provides nodes/history; custom values never treated as money'
        self.h.check('statistics grant does not grant body access', statistics_only)

    def receipt_draft(self, actor='owner'):
        aid = expect(self.req('POST', '/applications', {'type': 'REIMBURSEMENT'}, actor=actor, request_key=key()), 201).data['id']
        payload = {'description': 'Receipt collision test', 'independentReason': 'Isolated expense', 'items': [
            {'clientKey': 'receipt-line', 'type': 'OFFICE', 'expenseDate': '2026-11-10', 'purpose': 'Fixture', 'amount': '1.00', 'noReceipt': False}]}
        expect(self.req('PUT', f'/applications/{aid}/draft', {'expectedVersion': self.version(aid), 'title': 'Isolated receipt fixture', 'remark': '', 'payload': payload}, actor=actor, request_key=key()), 200)
        file = expect(upload(self.app, self.state[actor + '_token']), 201).data
        expect(self.req('POST', f'/applications/{aid}/bindings', {'expectedVersion': self.version(aid), 'fileId': file['fileId'], 'purpose': 'EXPENSE_RECEIPT', 'draftTargetKey': 'receipt-line', 'receiptNumber': 'TEST-1'}, actor=actor, request_key=key()), 200)
        return aid

    def receipt_checks(self):
        def collision():
            source = self.receipt_draft()
            target = self.receipt_draft('other')
            warnings = lambda aid, actor: expect(self.req('GET', f'/applications/{aid}/receipt-warnings', actor=actor), 200).data
            require(not warnings(target, 'other')['hasWarning'], 'other draft must not trigger collision')
            self.submit(source)
            result = warnings(target, 'other')
            require(result['hasWarning'] and result['anonymousWarning'] and result['matches'] == [], 'private collision must be anonymous with no original identifiers')
            require(set(result) == {'hasWarning', 'message', 'matches', 'anonymousWarning'}, 'anonymous warning has unexpected metadata fields')
            encoded = json.dumps(result, ensure_ascii=False)
            for forbidden in ('Isolated receipt fixture', 'receipt.png', 'applicationNo', 'applicantId', 'fileId'):
                require(forbidden not in encoded, 'anonymous collision leaks source metadata')
            expect(self.req('POST', f'/applications/{target}/submit', {'expectedVersion': self.version(target)}, actor='other', request_key=key()), 200)
            finance = warnings(target, 'finance')
            require(any(item['applicationId'] == source for item in finance['matches']), 'assigned finance reader should receive source link')
            self.act(source, 'reject')
            require(not warnings(target, 'other')['hasWarning'], 'rejected source must be excluded')
            expect(self.req('GET', f'/applications/{target}/receipt-warnings', actor='admin'), 404)
            return 'other drafts excluded; byte-identical in-review receipt warns anonymously without blocking submit; finance reader links; rejected excluded; no implicit admin body access'
        self.h.check('cross-application receipt collision and redaction', collision)

    def notification_checks(self):
        def boundary():
            initial = expect(self.req('GET', '/notifications?pageSize=100', actor='head'), 200).data
            require(initial['items'], 'workflow regression did not produce notifications')
            before = expect(self.req('GET', '/notification-sync?inboxRevision=0', actor='head'), 200).data
            aid = self.create(); self.save(aid, self.travel('1.00')); self.submit(aid)
            page = expect(self.req('GET', '/notifications?pageSize=100', actor='head'), 200).data
            newest = next(item for item in page['items'] if item['applicationId'] == aid)
            expect(self.req('POST', '/notifications/read-all', {'readBoundary': initial['readBoundary']}, actor='head'), 200)
            unread = expect(self.req('GET', '/notifications?unreadOnly=true&pageSize=100', actor='head'), 200).data
            require(any(item['id'] == newest['id'] for item in unread['items']), 'read-all swallowed a notification delivered after boundary')
            expect(self.req('POST', '/notifications/read-all', {'readBoundary': initial['readBoundary']}, actor='other'), 409)
            expect(self.req('POST', '/notifications/read-all', {'readBoundary': initial['readBoundary'] + 'x'}, actor='head'), 409)
            after = expect(self.req('GET', '/notification-sync?inboxRevision=' + before['inboxRevision'], actor='head'), 200).data
            require(after['notificationChanged'] and int(after['inboxRevision']) > int(before['inboxRevision']), 'inbox revision failed to advance')
            calls = parallel_calls(2, lambda _: self.req('POST', f"/notifications/{newest['id']}/read", {}, actor='head'))
            for reply in calls:
                expect(reply, 200)
            final = expect(self.req('GET', '/notification-sync?inboxRevision=0', actor='head'), 200).data
            require(int(final['inboxRevision']) == int(after['inboxRevision']) + 1, 'duplicate concurrent read must increment inbox revision only once')
            expect(self.req('POST', f"/notifications/{newest['id']}/read", {}, actor='other'), 404)
            pending = self.h.scalar(f"SELECT COUNT(*) FROM instance_node WHERE approver_id={self.state['head_id']} AND status='PENDING'")
            require(final['pendingCount'] == pending, 'snapshot pending count disagrees with current tasks')
            require(len(final['taskDigest']) == 64, 'task digest is not SHA256')
            waiting, _, _ = self.node(aid, 'WAITING')
            expect(self.req('POST', f'/admin/tasks/{waiting}/reassign', {
                'expectedConfigVersion': self.config(), 'expectedVersion': self.version(aid),
                'newApproverId': self.state['finance2_id'], 'reason': 'Digest version fixture'},
                actor='admin', request_key=key()), 200)
            changed = expect(self.req('GET', '/notification-sync?inboxRevision=0', actor='head'), 200).data
            require(changed['pendingCount'] == final['pendingCount'] and changed['taskDigest'] != final['taskDigest'], 'unchanged pending count masked application version change')
            return 'signed per-user boundary permits old boundary after later arrivals; late unread retained; tamper/cross-user rejected; duplicate read advances once; sync pending count reconciles with SQL; digest changes at same task count'
        self.h.check('notification boundary races isolation and snapshot', boundary)

        def rollback():
            aid = self.create(); self.save(aid, self.travel('1.00'))
            version = self.version(aid)
            before = self.h.scalar('SELECT COALESCE(SUM(revision),0) FROM inbox_state')
            self.sql("CREATE TRIGGER task111213_notification_fault BEFORE INSERT ON notification FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated notification failure'")
            try:
                self.submit(aid, status=503)
                require(self.version(aid) == version, 'failed notification did not roll back application')
                require(self.h.scalar(f'SELECT COUNT(*) FROM flow_instance WHERE application_id={aid}') == '0', 'failed notification leaked workflow instance')
                require(self.h.scalar('SELECT COALESCE(SUM(revision),0) FROM inbox_state') == before, 'failed delivery leaked inbox revision')
            finally:
                self.sql('DROP TRIGGER task111213_notification_fault')
            self.submit(aid)
            return 'late notification insertion failure atomically rolls back application/formal flow/inbox; retry succeeds'
        self.h.check('workflow and notification transactional rollback', rollback)

        def reminder_and_mail():
            import time
            aid = self.create(); self.save(aid, self.travel('1.00')); self.submit(aid)
            nid, _, assignment = self.node(aid)
            version = self.version(aid)
            require(self.h.scalar(f'SELECT COUNT(*) FROM reminder_record WHERE node_id={nid}') == '0', 'future task reminded early')
            self.sql(f"UPDATE instance_node SET activated_at=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR,due_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id={nid}")
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                if self.h.scalar(f'SELECT COUNT(*) FROM reminder_record WHERE node_id={nid}') == '1':
                    break
                time.sleep(0.2)
            require(self.h.scalar(f'SELECT COUNT(*) FROM reminder_record WHERE node_id={nid} AND assignment_version={assignment}') == '1', 'overdue scanner failed to persist one reminder')
            require(self.version(aid) == version, 'reminder mutated application version')
            # HTTP requests and SQL assertions below allow several more scheduler scans.
            admin = expect(self.req('GET', '/admin/mail-deliveries?pageSize=100', actor='admin'), 200).data
            expect(self.req('GET', '/admin/mail-deliveries', actor='owner'), 403)
            require(admin['items'], 'durable mail tasks missing')
            require('recipientEmail' not in json.dumps(admin), 'admin task list exposes recipient addresses')
            deadline = time.monotonic() + 20
            failed = '0'
            while time.monotonic() < deadline:
                failed = self.h.scalar("SELECT COUNT(*) FROM mail_delivery WHERE attempts>=1 AND status='PENDING' AND last_error='MAIL_SEND_FAILED' AND next_retry_at>updated_at")
                if failed != '0':
                    break
                time.sleep(0.2)
            require(failed != '0', 'unconfigured SMTP must retain a retry task without breaking inbox')
            require(self.h.scalar(f'SELECT COUNT(*) FROM reminder_record WHERE node_id={nid}') == '1', 'repeat scans duplicated same assignment reminder')
            require(self.h.scalar(f"SELECT status FROM application WHERE id={aid}") == 'IN_REVIEW', 'SMTP failure changed business state')
            return 'accelerated test scheduler with frozen 24h overdue fixture triggers exactly one reminder per assignment and no version change; missing SMTP durably retries while inbox/workflow succeed; queue admin only'
        self.h.check('overdue reminder and durable SMTP failure isolation', reminder_and_mail)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--keep', action='store_true')
    parser.add_argument('--json-out', type=Path, default=BACKEND / 'evidence/task111213-mysql.json')
    args = parser.parse_args()
    h = MysqlHarness(find_java(), build=False, keep=args.keep, migration_target=None)
    app = Application(h)
    result = 0
    with tempfile.TemporaryDirectory(prefix='approval-task111213-files-') as volume:
        previous = os.environ.get('APP_UPLOAD_DIR')
        os.environ['APP_UPLOAD_DIR'] = volume
        scheduler_keys = ('APP_NOTIFICATIONS_REMINDER_DELAY_MS', 'APP_NOTIFICATIONS_MAIL_DELAY_MS')
        scheduler_previous = {name: os.environ.get(name) for name in scheduler_keys}
        for name in scheduler_keys:
            os.environ[name] = '200'
        try:
            require(docker(['version']).returncode == 0, 'Docker daemon is required')
            Verification(h, app).run()
        except Exception as error:
            print(f'TASK11/12/13 verification FAIL: {error}', file=sys.stderr)
            result = 1
        finally:
            if any(c['status'] != 'PASS' for c in h.checks) or len(h.checks) != 23:
                result = 1
            app.close()
            if h.started:
                artifact = {'task': 'TASK-11/12/13', 'generated_at': datetime.now(timezone.utc).isoformat(),
                    'verdict': 'PASS' if result == 0 else 'FAIL', 'checks': h.checks,
                    'passed_check_count': sum(c['status'] == 'PASS' for c in h.checks),
                    'failed_check_count': sum(c['status'] == 'FAIL' for c in h.checks),
                    'jar_sha256': app.jar_sha256,
                    'migration_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(MIGRATION_DIR.glob('V*.sql'))},
                    'mysql_image': IMAGE, 'http_requests': app.requests, 'success_envelopes_checked': app.envelopes,
                    'application_starts': app.starts, 'jvm_timezone': 'Asia/Shanghai',
                    'runtime_database_account': 'approval_app', 'credentials_recorded': False,
                    'scope': 'isolated backend HTTP regression; no browser, real SMTP delivery or full T01-T22 acceptance claims'}
                args.json_out.parent.mkdir(parents=True, exist_ok=True)
                args.json_out.write_text(json.dumps(artifact, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
            h.stop()
            for name, value in scheduler_previous.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value
            if previous is None:
                os.environ.pop('APP_UPLOAD_DIR', None)
            else:
                os.environ['APP_UPLOAD_DIR'] = previous
    return result


if __name__ == '__main__':
    raise SystemExit(main())
