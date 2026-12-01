#!/usr/bin/env python3
"""Real Edge desktop smoke on disposable MySQL, frozen backend jar and built Web dist.

No dependency installation/builds. Fixtures use the existing isolated HTTP harness;
UI actions use Edge CDP through Node's built-in WebSocket. This is not T01-T22,
mobile/real-device, accessibility, full E2E, SMTP or production deployment acceptance.
Credentials are transferred only through anonymous stdin and never enter evidence.
"""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
import hashlib
import http.client
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request

from verify_task02_mysql import BACKEND, ROOT, IMAGE, MysqlHarness, docker, find_java, free_port, require
from verify_task03_mysql import Application
from verify_task0910_mysql import Verification as Baseline


class WebProxy(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, dist, backend_port):
        self.dist = str(dist)
        self.backend_port = backend_port
        super().__init__(("127.0.0.1", 0), ProxyHandler)


class ProxyHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=args[2].dist, **kwargs)

    def log_message(self, *_):
        pass  # Access logs must not record credentials or CSRF tokens.

    def proxy(self):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.backend_port, timeout=45)
        try:
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            headers = {k: v for k, v in self.headers.items() if k.lower() not in ("host", "connection", "transfer-encoding")}
            connection.request(self.command, self.path, body=body, headers=headers)
            response = connection.getresponse()
            payload = response.read()
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() not in ("content-length", "connection", "transfer-encoding", "server", "date"):
                    self.send_header(key, value)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(payload)
        except (OSError, http.client.HTTPException):
            self.send_error(502, "Isolated backend unavailable")
        finally:
            connection.close()

    def do_GET(self):
        return self.proxy() if self.path.startswith("/api/") else super().do_GET()

    def do_HEAD(self):
        return self.proxy() if self.path.startswith("/api/") else super().do_HEAD()

    do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = proxy


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", type=Path, default=ROOT / "web/dist")
    parser.add_argument("--edge", type=Path, default=Path(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"))
    parser.add_argument("--node", default=shutil.which("node"))
    parser.add_argument("--json-out", type=Path, default=BACKEND / "evidence/task1013-browser.json")
    parser.add_argument("--screenshots", type=Path, default=BACKEND / "evidence/task1013-browser")
    args = parser.parse_args()
    require((args.dist / "index.html").is_file(), "Build the final Web dist before browser verification")
    require(args.edge.is_file() and args.node, "Existing Edge and Node with built-in WebSocket required")
    require(docker(["version"]).returncode == 0, "Docker daemon is required")
    args.screenshots.mkdir(parents=True, exist_ok=True)
    frozen = tempfile.TemporaryDirectory(prefix="approval-browser-dist-")
    frozen_dist = Path(frozen.name) / "dist"
    shutil.copytree(args.dist, frozen_dist)
    h = MysqlHarness(find_java(), build=False, keep=False, migration_target=None)
    # This harness assigns a fresh random container name; no shared database is used.
    app = Application(h)
    proxy = WebProxy(frozen_dist, app.port)
    app.origin = f"http://127.0.0.1:{proxy.server_port}"
    thread = threading.Thread(target=proxy.serve_forever, daemon=True)
    thread.start()
    outcome, browser = 1, None
    edge = None
    fixture = Baseline(h, app)
    artifact = {"task": "TASK-10/13 real desktop UI business loops and conflict", "checks": [], "credentials_recorded": False,
        "scope": "real Edge headless desktop UI smoke with isolated real MySQL/backend; not complete T01-T22, real devices, full accessibility/concurrency, SMTP or deployment acceptance"}
    previous_upload = os.environ.get("APP_UPLOAD_DIR")
    with tempfile.TemporaryDirectory(prefix="approval-browser-") as temp:
        os.environ["APP_UPLOAD_DIR"] = str(Path(temp) / "files")
        try:
            h.check("isolated latest migration and least privilege startup", fixture.setup)
            from verify_task03_mysql import expect
            policy = {'schemaVersion': 1, 'purchaseThreshold': '5000.00', 'travelThreshold': '20000.00',
                'reimbursementThreshold': '5000.00', 'timeoutHours': 24, 'maxFileBytes': '10485760',
                'maxFiles': 20, 'maxTotalBytes': '104857600',
                'finance': {'primaryUserId': fixture.state['finance_id'], 'backupUserId': fixture.state['finance2_id']},
                'enterprise': {'primaryUserId': fixture.state['manager_id'], 'backupUserId': fixture.state['manager2_id']},
                'departments': [{'departmentId': '1', 'backupUserId': fixture.state['head2_id']}]}
            candidate = expect(fixture.req('POST', '/admin/policy-versions', {'expectedConfigVersion': fixture.config(),
                'reason': 'Independent browser fixture', 'definition': policy}, actor='admin'),201).data
            pid = candidate.get('id',candidate.get('policyVersionId'))
            expect(fixture.req('POST',f'/admin/policy-versions/{pid}/publish',{'expectedConfigVersion': fixture.config(),
                'reason': 'Independent browser fixture'},actor='admin'),200)
            require(all(c["status"] == "PASS" for c in h.checks), "Isolated workflow fixture setup failed")
            # A known owner application with a current head task for browser opening.
            aid = fixture.create()
            fixture.save(aid, fixture.travel("1.00"))
            fixture.submit(aid)
            appno = h.scalar(f"SELECT application_no FROM application WHERE id={aid}")
            debug_port = free_port()
            edge = subprocess.Popen([str(args.edge), "--headless=new", "--disable-gpu", "--no-first-run", "--no-default-browser-check",
                f"--user-data-dir={Path(temp) / 'edge'}", "--remote-debugging-address=127.0.0.1", f"--remote-debugging-port={debug_port}",
                "--window-size=1440,1100", "about:blank"], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            deadline = time.monotonic() + 30
            while True:
                require(edge.poll() is None, "Edge exited before CDP readiness")
                try:
                    with urllib.request.urlopen(f"http://127.0.0.1:{debug_port}/json/version", timeout=1) as response:
                        browser = json.load(response).get("Browser")
                    break
                except OSError:
                    require(time.monotonic() < deadline, "Edge CDP readiness timed out")
                    time.sleep(.2)
            from verify_task060708_mysql import PNG
            (Path(temp) / "fixture.png").write_bytes(PNG)
            input_data = {"origin": app.origin, "debugPort": debug_port, "password": fixture.state["password"],
                "ownerId": fixture.state["owner_id"], "taskApplicationNo": appno, "taskApplicationId": aid,
                "screenshots": str(args.screenshots.resolve()), "financeId": fixture.state["finance_id"], "attachment": str((Path(temp) / "fixture.png").resolve())}
            run = subprocess.run([str(args.node), str(ROOT / "scripts/verify_task1013_browser.cjs")], input=json.dumps(input_data),
                capture_output=True, text=True, encoding="utf-8", timeout=540, cwd=ROOT)
            # Only structured credential-free CDP evidence is accepted; raw browser/stdout logs are withheld.
            try:
                ui = json.loads(run.stdout)
            except ValueError:
                raise RuntimeError("CDP helper returned invalid evidence; raw output withheld") from None
            artifact.update(ui)
            require(run.returncode == 0 and ui.get("verdict") == "PASS", "Browser smoke failed; inspect the sanitized failed check/screenshot")
            ids = ui.get("applications", {})
            require(set(ids) == {"CUSTOM", "PURCHASE", "REIMBURSEMENT"}, "Missing browser-created application identities")
            reader_password = fixture.state['password']
            fixture.sql(f"CREATE USER 'browser_evidence'@'%' IDENTIFIED BY '{reader_password}'")
            fixture.sql("GRANT SELECT ON approval.* TO 'browser_evidence'@'%'")
            artifact['read_only_sql'] = []
            def read_scalar(sql):
                artifact['read_only_sql'].append(sql)
                return h.scalar(sql, user='browser_evidence', password=reader_password)
            artifact["database_reader"] = "browser_evidence; SELECT only on isolated approval.*"
            artifact["database_assertions"] = []
            artifact["database_snapshots"] = {}
            for kind, aid in ids.items():
                require(str(aid).isdecimal(), "Invalid browser application ID")
                require(read_scalar(f"SELECT CONCAT(type,':',status) FROM application WHERE id={aid}") == kind + ':APPROVED', "Browser application did not reconcile as approved")
                require(read_scalar(f"SELECT COUNT(*) FROM approval_record WHERE application_id={aid} AND action='APPROVE'") == '2', "Two browser approvals missing")
                snapshot = json.loads(read_scalar(f"SELECT form_snapshot FROM flow_instance WHERE application_id={aid}"))
                artifact["database_snapshots"][kind] = snapshot
                artifact["database_assertions"].append(kind + " browser-created, submitted and approved through two nodes")
            purchase_id, expense_id = ids['PURCHASE'], ids['REIMBURSEMENT']
            require(read_scalar(f"SELECT COUNT(*) FROM purchase_item WHERE application_id={purchase_id}") == '2', 'Purchase must have two formal items')
            require(read_scalar(f"SELECT COUNT(*) FROM supplier_quote WHERE application_id={purchase_id}") == '2', 'Purchase must have two formal quotes')
            require(read_scalar(f"SELECT COUNT(*) FROM expense_item WHERE application_id={expense_id}") == '3', 'Expense must have three formal items')
            require(read_scalar(f"SELECT CAST(amount AS CHAR) FROM application WHERE id={purchase_id}") == '50.00', 'Purchase total differs')
            require(read_scalar(f"SELECT CAST(amount AS CHAR) FROM application WHERE id={expense_id}") == '30.00', 'Expense total differs')
            require(read_scalar(f"SELECT COUNT(*) FROM file_binding WHERE application_id={expense_id} AND expense_item_id IS NOT NULL AND draft_target_key IS NULL") == '1', 'Receipt did not map to formal expense item')
            conflict_id = str(ui.get('conflictDraftId', ''))
            require(conflict_id.isdecimal(), 'Conflict draft ID missing')
            require(read_scalar(f"SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.destination')) FROM application_draft WHERE application_id={conflict_id}") == 'Shenzhen', 'Explicit local merge not persisted')
            from verify_task060708_mysql import binary_request
            artifact['attachment_checks'] = []
            for kind in ['CUSTOM', 'REIMBURSEMENT']:
                app_id = ids[kind]
                expected_purpose = 'CUSTOM_FIELD' if kind == 'CUSTOM' else 'EXPENSE_RECEIPT'
                require(read_scalar(f"SELECT COUNT(*) FROM file_binding WHERE application_id={app_id} AND purpose='{expected_purpose}'") == '1', 'Expected exactly one real uploaded binding')
                file_id = read_scalar(f"SELECT file_id FROM file_binding WHERE application_id={app_id}")
                require(file_id.isdecimal(), 'Invalid uploaded file ID')
                for operation in ['preview', 'download']:
                    response = expect(binary_request(app, 'GET', f'/files/{file_id}/{operation}?applicationId={app_id}', fixture.state['owner_token']), 200)
                    require(response.data == PNG, 'Stored attachment bytes differ from uploaded PNG')
                artifact['attachment_checks'].append(kind + ': one real UI upload bound; owner preview/download200 with exact PNG bytes')
            require(read_scalar(f"SELECT receipt_number FROM file_binding WHERE application_id={expense_id}") == 'BROWSER-001', 'Receipt number lost')
            artifact['database_assertions'].extend(['purchase 2 formal items and 2 formal quotes', 'reimbursement 3 formal items', 'two-session stale409 explicit local choice persisted Shenzhen'])
            outcome = 0
        except Exception as error:
            artifact["failure"] = str(error)
            print("TASK1013 browser validation FAIL: " + str(error), file=sys.stderr)
        finally:
            if edge is not None and edge.poll() is None:
                edge.terminate()
                try:
                    edge.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    edge.kill(); edge.wait(timeout=10)
            app.close()
            proxy.shutdown(); proxy.server_close(); thread.join(timeout=5)
            h.stop()
            if previous_upload is None:
                os.environ.pop("APP_UPLOAD_DIR", None)
            else:
                os.environ["APP_UPLOAD_DIR"] = previous_upload
            artifact.update({"verdict": "PASS" if outcome == 0 else "FAIL", "generated_at": datetime.now(timezone.utc).isoformat(),
                "browser": browser, "jar_sha256": app.jar_sha256, "mysql_image": IMAGE,
                "dist_sha256": {str(p.relative_to(frozen_dist)): hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(frozen_dist.rglob("*")) if p.is_file()},
                "fixture_checks": h.checks, "fixture_http_requests": app.requests, "fixture_success_envelopes_checked": app.envelopes,
                "scope": "real Edge headless desktop UI smoke with isolated real MySQL/backend; not complete T01-T22, real devices, full accessibility/concurrency, SMTP or deployment acceptance", "credentials_recorded": False})
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(json.dumps(artifact, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            frozen.cleanup()
    print(f"TASK1013 browser validation {'PASS' if outcome == 0 else 'FAIL'}; evidence: {args.json_out}")
    return outcome


if __name__ == "__main__":
    raise SystemExit(main())
