#!/usr/bin/env python3
"""TASK11 real loopback SMTP protocol/retry/privacy check; no external delivery claim.

No Maven or dependency installation. A disposable MySQL and copied frozen jar are
used. All SMTP envelopes and DATA stay in memory; evidence contains assertions only.
The first test DATA receives 451, and the actual one-minute retry is awaited without
changing next_retry_at. The 200ms scheduler cadence is an explicit test fixture.
"""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
from email import policy
from email.parser import BytesParser
import json
import os
from pathlib import Path
import re
import socketserver
import tempfile
import threading
import time

from verify_task02_mysql import BACKEND, IMAGE, MysqlHarness, docker, find_java, require
from verify_task03_mysql import Application, expect
from verify_task0910_mysql import Verification, key


class LocalSMTP(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = False

    def __init__(self):
        self.lock = threading.Lock()
        self.messages = []
        self.errors = []
        self.reject_next = False
        super().__init__(("127.0.0.1", 0), SMTPHandler)

    def snapshot(self):
        with self.lock:
            return list(self.messages)

    def handle_error(self, *_):
        # Never publish protocol envelopes, DATA or arbitrary exception strings.
        with self.lock:
            self.errors.append("SMTP connection handler failed")


class SMTPHandler(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(15)
        self.wfile.write(b"220 loopback.test ESMTP fixture\r\n")
        sender_ok = False
        recipient_ok = False
        while True:
            line = self.rfile.readline(8193)
            if not line:
                return
            if len(line) > 8192:
                return
            command = line.split(b" ", 1)[0].strip().upper()
            if command in (b"EHLO", b"HELO"):
                self.wfile.write(b"250 loopback.test\r\n")
            elif command == b"MAIL":
                sender_ok = bool(re.fullmatch(rb"MAIL FROM:<[^<>\r\n ]+@example\.test>(?:\s.*)?\r\n", line, re.I))
                recipient_ok = False
                self.wfile.write(b"250 sender accepted\r\n" if sender_ok else b"550 synthetic test sender required\r\n")
            elif command == b"RCPT":
                recipient_ok = sender_ok and bool(re.fullmatch(rb"RCPT TO:<[^<>\r\n ]+@example\.test>\r\n", line, re.I))
                self.wfile.write(b"250 recipient accepted\r\n" if recipient_ok else b"550 synthetic test recipient required\r\n")
            elif command == b"DATA" and recipient_ok:
                self.wfile.write(b"354 end with dot\r\n")
                parts = []
                size = 0
                while True:
                    part = self.rfile.readline(8193)
                    if not part or len(part) > 8192:
                        return
                    if part == b".\r\n":
                        break
                    size += len(part)
                    if size > 65536:
                        return
                    parts.append(part[1:] if part.startswith(b"..") else part)
                with self.server.lock:
                    rejected = self.server.reject_next
                    self.server.reject_next = False
                    self.server.messages.append({"data": b"".join(parts), "accepted": not rejected, "time": time.monotonic()})
                self.wfile.write(b"451 temporary fixture failure\r\n" if rejected else b"250 message accepted locally\r\n")
                sender_ok = recipient_ok = False
            elif command == b"RSET":
                sender_ok = recipient_ok = False
                self.wfile.write(b"250 reset\r\n")
            elif command == b"NOOP":
                self.wfile.write(b"250 ok\r\n")
            elif command == b"QUIT":
                self.wfile.write(b"221 bye\r\n")
                return
            else:
                self.wfile.write(b"502 command unavailable\r\n")


def wait_for(predicate, seconds, message):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(.2)
    raise RuntimeError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json-out", type=Path, default=BACKEND / "evidence/task11-smtp.json")
    args = parser.parse_args()
    smtp = LocalSMTP()
    thread = threading.Thread(target=smtp.serve_forever, daemon=True)
    thread.start()
    h = MysqlHarness(find_java(), build=False, keep=False, migration_target=None)
    app = Application(h)
    fixture = Verification(h, app)
    artifact = {"task": "TASK-11 local SMTP network delivery and privacy", "credentials_recorded": False,
        "recipient_addresses_recorded": False, "raw_mail_recorded": False,
        "scope": "loopback real SMTP EHLO/MAIL/RCPT/DATA with frozen backend and disposable MySQL; NOT production STARTTLS, SMTP AUTH, external mailbox receipt, HTTPS deployment or full acceptance",
        "fixture": {"scheduler_delay_ms": 200, "smtp_starttls": False, "smtp_auth": False,
            "retry_clock_accelerated": False, "next_retry_at_modified": False,
            "synthetic_addresses_only": True, "listen_host": "127.0.0.1"}}
    settings = {"SMTP_HOST": "127.0.0.1", "SMTP_PORT": str(smtp.server_address[1]),
        "SMTP_FROM": "fixture@example.test", "SMTP_USERNAME": "", "SMTP_PASSWORD": "",
        "SMTP_STARTTLS": "false", "APP_ENTRY_URL": app.origin,
        "APP_NOTIFICATIONS_MAIL_DELAY_MS": "200", "APP_NOTIFICATIONS_REMINDER_DELAY_MS": "60000"}
    previous = {name: os.environ.get(name) for name in (*settings, "APP_UPLOAD_DIR")}
    outcome = 1
    with tempfile.TemporaryDirectory(prefix="approval-task11-smtp-files-") as volume:
        os.environ.update(settings)
        os.environ["APP_UPLOAD_DIR"] = volume
        try:
            require(docker(["version"]).returncode == 0, "Docker daemon required")
            h.check("isolated latest migration and least privilege startup", fixture.setup)
            fixture.workflow_checks()
            require(len(h.checks) == 11 and all(c["status"] == "PASS" for c in h.checks), "Eleven workflow fixture checks required")
            wait_for(lambda: h.scalar("SELECT COUNT(*) FROM mail_delivery WHERE status<>'SENT'") == "0", 30, "Fixture mail queue failed to drain")
            with smtp.lock:
                smtp.messages.clear()
                smtp.reject_next = True

            def failure_and_retry():
                aid = fixture.create()
                sensitive_title = "PRIVATE_TITLE_TASK11_7de1"
                sensitive_remark = "PRIVATE_REMARK_TASK11_7de1"
                sensitive_purpose = "PRIVATE_PURPOSE_TASK11_7de1"
                payload = fixture.travel("1234.56")
                payload["purpose"] = sensitive_purpose
                expect(fixture.req("PUT", f"/applications/{aid}/draft", {"expectedVersion": fixture.version(aid),
                    "title": sensitive_title, "remark": sensitive_remark, "payload": payload}, request_key=key()), 200)
                fixture.submit(aid)
                where = f"notification_id IN (SELECT id FROM notification WHERE application_id={aid})"
                failed_id = wait_for(lambda: next(iter(h.query(f"SELECT CAST(id AS CHAR) FROM mail_delivery WHERE {where} AND status='PENDING' AND attempts=1 AND last_error='MAIL_SEND_FAILED' AND next_retry_at>updated_at")), None), 20, "SMTP 451 did not persist retryable failure")[0]
                require(h.scalar(f"SELECT status FROM application WHERE id={aid}") == "IN_REVIEW", "451 changed business status")
                require(h.scalar(f"SELECT COUNT(*) FROM flow_instance WHERE application_id={aid}") == "1", "451 removed workflow")
                require(h.scalar(f"SELECT COUNT(*) FROM mail_delivery WHERE id={failed_id} AND lease_token IS NULL AND lease_until IS NULL") == "1", "Failure lease not cleared")
                require(any(row["applicationId"] == aid for row in expect(fixture.req("GET", "/notifications?pageSize=100", actor="head"), 200).data["items"]), "451 removed inbox notification")
                retry_seconds = int(h.scalar(f"SELECT TIMESTAMPDIFF(SECOND,updated_at,next_retry_at) FROM mail_delivery WHERE id={failed_id}"))
                require(retry_seconds == 60, "First retry backoff is not one minute")
                wait_for(lambda: h.scalar(f"SELECT COUNT(*) FROM mail_delivery WHERE {where} AND status<>'SENT'") == "0", 85, "Real one-minute SMTP retry did not become SENT")
                require(h.scalar(f"SELECT COUNT(*) FROM mail_delivery WHERE id={failed_id} AND status='SENT' AND attempts=2 AND lease_token IS NULL AND lease_until IS NULL AND next_retry_at IS NULL AND last_error IS NULL") == "1", "Success state/attempt/lease reconciliation failed")
                rows = h.query(f"SELECT a.application_no,n.type FROM notification n JOIN application a ON a.id=n.application_id WHERE a.id={aid}")
                expected_bodies = {f"编号：{appno}\n状态：{event}\n办理入口：{app.origin}" for appno, event in rows}
                captures = smtp.snapshot()
                require(len(captures) == len(rows) + 1, "SMTP DATA count does not match notification deliveries plus single retry")
                rejected = [c for c in captures if not c["accepted"]]
                require(len(rejected) == 1, "Expected exactly one 451 DATA refusal")
                rejected_body = None
                accepted_retry_time = None
                forbidden = [sensitive_title, sensitive_remark, sensitive_purpose, "1234.56", "receipt", "票据", fixture.state["password"], *[v for k, v in fixture.state.items() if k.endswith("_token")]]
                for capture in captures:
                    message = BytesParser(policy=policy.default).parsebytes(capture["data"])
                    body = message.get_content().replace("\r\n", "\n").rstrip("\n")
                    require(body in expected_bodies, "Decoded SMTP body exceeds exact applicationNo/event/entry URL allowlist")
                    decoded_message = str(message)
                    require(all(value not in body and value not in decoded_message for value in forbidden), "Sensitive marker leaked in decoded SMTP message")
                    require(message.get_content_type() == "text/plain" and not message.is_multipart(), "Unexpected attachment or MIME body")
                    require(str(message["Subject"]) == "审批状态通知", "Unexpected SMTP subject")
                    if not capture["accepted"]:
                        rejected_body = body
                    elif body == rejected_body:
                        accepted_retry_time = capture["time"]
                require(accepted_retry_time is not None, "Refused DATA was not accepted on retry")
                elapsed = accepted_retry_time - rejected[0]["time"]
                require(elapsed >= 59, "Retry occurred before genuine one-minute backoff")
                require(not smtp.errors, "SMTP handler encountered errors")
                artifact["smtp_assertions"] = {"data_received_count": len(captures), "accepted_count": len(rows), "temporary_451_count": 1,
                    "retry_backoff_seconds_from_database": retry_seconds, "measured_rejected_to_accepted_seconds": round(elapsed, 3),
                    "business_and_inbox_survived_failure": True, "sent_attempts_two_and_all_lease_retry_error_fields_cleared": True,
                    "decoded_body_exact_three_field_allowlist": True, "no_sensitive_title_amount_purpose_remark_receipt_password_or_session": True,
                    "no_attachment": True, "all_test_application_deliveries_sent": True}
                return "Real loopback SMTP DATA refused once with451; business/inbox persisted; unmodified one-minute backoff retried successfully; all target mails SENT; exact three-field decoded body and sensitive markers checked in memory"
            h.check("real SMTP 451 isolation, natural retry, DATA privacy and SENT reconciliation", failure_and_retry)
            outcome = 0
        except Exception as error:
            # Exceptions from our assertions are sanitized; do not record raw SMTP/SQL values.
            artifact["failure"] = type(error).__name__
            print("TASK11 SMTP FAIL: " + type(error).__name__)
        finally:
            app.close()
            h.stop()
            smtp.shutdown()
            smtp.server_close()
            thread.join(timeout=5)
            for name, value in previous.items():
                if value is None:
                    os.environ.pop(name, None)
                else:
                    os.environ[name] = value
            artifact.update({"verdict": "PASS" if outcome == 0 else "FAIL", "generated_at": datetime.now(timezone.utc).isoformat(),
                "jar_sha256": app.jar_sha256, "mysql_image": IMAGE, "checks": h.checks,
                "http_requests": app.requests, "success_envelopes_checked": app.envelopes,
                "cleanup": {"backend_process_stopped": app.process is None, "smtp_thread_stopped": not thread.is_alive(),
                    "own_mysql_container_removed": docker(["inspect", h.container]).returncode != 0}})
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(json.dumps(artifact, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"TASK11 SMTP {'PASS' if outcome == 0 else 'FAIL'}; evidence: {args.json_out}")
    return outcome


if __name__ == "__main__":
    raise SystemExit(main())
