"""Produce a compact index of the real TASK10/13 desktop verification evidence."""
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'backend/evidence/task1013-browser.json'
TARGET = ROOT / 'backend/evidence/task1013-summary.json'


def main():
    evidence = json.loads(SOURCE.read_text(encoding='utf-8'))
    assert evidence['verdict'] == 'PASS', 'Only summarize completed passing evidence'
    assert all(c['status'] == 'PASS' for c in evidence['checks'])
    definition = evidence['database_snapshots']['CUSTOM']['definition']
    summary = {
        'task': evidence['task'],
        'verdict': evidence['verdict'],
        'generated_at': evidence['generated_at'],
        'checks_passed': len(evidence['checks']),
        'checks': evidence['checks'],
        'runtime_exception_count': evidence['runtimeExceptionCount'],
        'applications': evidence['applications'],
        'template_fields': definition['fields'],
        'template_nodes': definition['nodes'],
        'template_rules': definition['rules'],
        'database_assertions': evidence['database_assertions'],
        'database_reader': evidence['database_reader'],
        'read_only_sql': evidence['read_only_sql'],
        'attachment_checks': evidence['attachment_checks'],
        'conflict_http': [{k: r.get(k) for k in ['method', 'path', 'status', 'requestId', 'idempotencyKey', 'requestBody', 'responseBody']} for r in evidence['api'] if r.get('status') == 409],
        'screenshots': evidence['screenshots'],
        'browser': evidence['browser'],
        'jar_sha256': evidence['jar_sha256'],
        'dist_sha256': evidence['dist_sha256'],
        'source_evidence': str(SOURCE),
        'source_evidence_sha256': hashlib.sha256(SOURCE.read_bytes()).hexdigest(),
        'repair': {
            'cause': 'Real backend409 fieldErrors:{} reached the UI as an object; fieldErrors.map raised TypeError and hid explicit merge controls.',
            'fix': 'Public web/src/api/client.ts normalizes supported error maps and arrays to a field-error array; seven added response-shape regressions; lead verified51/51 Web tests and built the frozen dist.',
            'before_fix_evidence': str(ROOT / 'backend/evidence/task1013-conflict-before-fix.json'),
        },
        'scope_limits': [
            'Only the enumerated real desktop scenarios; not full TASK01-22 acceptance.',
            'Independent real MySQL, real backend, real headless Edge and real cookie/CSRF; no mocked business requests.',
            'Identity and fixed policy fixtures use SQL/HTTP; UI creates/publishes the template and creates/saves/submits/approves applications.',
            'Read-only SQL and authenticated binary GET only reconcile persisted results and files.',
            'Not real-device/mobile/miniapp/HTTPS/SMTP/production deployment or full accessibility/performance acceptance.',
        ],
        'credentials_recorded': False,
    }
    TARGET.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f"PASS {summary['checks_passed']} desktop checks; summary: {TARGET}")


if __name__ == '__main__':
    main()
