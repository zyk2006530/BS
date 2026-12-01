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
    parser.add_argument("--json-out", type=Path, default=BACKEND / "evidence/task13-browser.json")
    parser.add_argument("--screenshots", type=Path, default=BACKEND / "evidence/task13-browser")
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
    artifact = {"task": "TASK-13 desktop browser smoke", "checks": [], "credentials_recorded": False,
        "scope": "real Edge headless desktop UI smoke with isolated real MySQL/backend; not complete T01-T22, real devices, full accessibility/concurrency, SMTP or deployment acceptance"}
    previous_upload = os.environ.get("APP_UPLOAD_DIR")
    with tempfile.TemporaryDirectory(prefix="approval-browser-") as temp:
        os.environ["APP_UPLOAD_DIR"] = str(Path(temp) / "files")
        try:
            h.check("isolated latest migration and least privilege startup", fixture.setup)
            fixture.workflow_checks()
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
            input_data = {"origin": app.origin, "debugPort": debug_port, "password": fixture.state["password"],
                "ownerId": fixture.state["owner_id"], "taskApplicationNo": appno, "taskApplicationId": aid,
                "screenshots": str(args.screenshots.resolve())}
            run = subprocess.run([str(args.node), str(ROOT / "scripts/verify_task13_browser.cjs")], input=json.dumps(input_data),
                capture_output=True, text=True, encoding="utf-8", timeout=240, cwd=ROOT)
            # Only structured credential-free CDP evidence is accepted; raw browser/stdout logs are withheld.
            try:
                ui = json.loads(run.stdout)
            except ValueError:
                raise RuntimeError("CDP helper returned invalid evidence; raw output withheld") from None
            artifact.update(ui)
            require(run.returncode == 0 and ui.get("verdict") == "PASS", "Browser smoke failed; inspect the sanitized failed check/screenshot")
            draft = str(ui.get("draftApplicationId", ""))
            require(draft.isdecimal(), "Browser-created draft ID missing")
            row = h.scalar(f"SELECT CONCAT(type,':',status,':',title,':',row_version) FROM application WHERE id={draft} AND applicant_id={fixture.state['owner_id']}")
            require(row == "TRAVEL:DRAFT:Browser smoke travel:2", "UI-created/saved travel draft does not reconcile with SQL")
            require(h.scalar(f"SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.destination')) FROM application_draft WHERE application_id={draft}") == "Shanghai", "UI travel destination not persisted")
            require(h.scalar(f"SELECT COUNT(*) FROM notification WHERE recipient_id={fixture.state['owner_id']} AND read_at IS NOT NULL") != "0", "UI notification read did not persist")
            artifact["database_assertions"] = ["browser-created TRAVEL DRAFT title/version2/destination persisted", "owner notification read persisted"]
            outcome = 0
        except Exception as error:
            artifact["failure"] = str(error)
            print("TASK13 browser smoke FAIL: " + str(error), file=sys.stderr)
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
    print(f"TASK13 browser smoke {'PASS' if outcome == 0 else 'FAIL'}; evidence: {args.json_out}")
    return outcome


if __name__ == "__main__":
    raise SystemExit(main())
