#!/usr/bin/env python3
"""TASK14 backend PUT/profile alias: frozen-jar real HTTP and disposable MySQL.

Run only after the integrating agent confirms the rebuilt jar. No Maven, mobile
build, real WeChat/network-domain or HTTPS acceptance is performed here. Credentials,
profile addresses, bodies and session cookies never enter evidence.
"""
from __future__ import annotations
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import tempfile

from verify_task02_mysql import BACKEND, IMAGE, MysqlHarness, docker, find_java, require
from verify_task03_mysql import Application, Browser, expect
from verify_task0910_mysql import Verification


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json-out", type=Path, default=BACKEND / "evidence/task14-profile.json")
    parser.add_argument("--expected-jar-sha256", required=True, help="Integrating agent's confirmed rebuilt jar hash")
    args = parser.parse_args()
    h = MysqlHarness(find_java(), build=False, keep=False, migration_target=None)
    app = Application(h)
    fixture = Verification(h, app)
    artifact = {"task": "TASK-14 backend PUT/profile compatibility", "credentials_recorded": False,
        "profile_addresses_recorded": False, "response_bodies_recorded": False,
        "scope": "real backend Bearer PUT/profile plus PATCH compatibility and authorization on disposable MySQL; not real WeChat device, wx.request, HTTPS domain, TLS or full mobile E2E acceptance"}
    result = 1
    previous = os.environ.get("APP_UPLOAD_DIR")
    with tempfile.TemporaryDirectory(prefix="approval-task14-profile-files-") as volume:
        os.environ["APP_UPLOAD_DIR"] = volume
        try:
            require(docker(["version"]).returncode == 0, "Docker daemon required")
            # Check the actual frozen copy before creating/running any service, not just
            # a live target that another build could replace between checks and startup.
            original_prepare = app.prepare_jar
            def prepare_confirmed_jar():
                original_prepare()
                require(app.jar_sha256 == args.expected_jar_sha256, "Frozen jar differs from integrating agent's confirmed build")
            app.prepare_jar = prepare_confirmed_jar
            h.check("confirmed rebuilt jar, isolated migration and runtime least privilege", fixture.setup)
            uid = fixture.state["owner_id"]
            token = fixture.state["owner_token"]
            before = expect(fixture.req("GET", "/profile"), 200).data
            initial_version = before["rowVersion"]
            before_roles = h.query(f"SELECT CAST(role_id AS CHAR) FROM user_role WHERE user_id={uid} ORDER BY role_id")
            before_department = h.scalar(f"SELECT CAST(department_id AS CHAR) FROM user WHERE id={uid}")

            def put_and_persist():
                body = {"name": "Profile PUT Fixture", "email": "profile-put@example.test", "expectedVersion": initial_version}
                changed = expect(fixture.req("PUT", "/profile", body), 200).data
                require(int(changed["rowVersion"]) == int(initial_version) + 1, "PUT did not increment profile version once")
                fetched = expect(fixture.req("GET", "/profile"), 200).data
                require(fetched["name"] == body["name"] and fetched["email"] == body["email"] and fetched["rowVersion"] == changed["rowVersion"], "GET does not reflect PUT profile values/version")
                require(h.query(f"SELECT name,email,CAST(row_version AS CHAR) FROM user WHERE id={uid}") == [[body["name"], body["email"], changed["rowVersion"]]], "SQL profile values/version differ from PUT response")
                expect(fixture.req("PUT", "/profile", body), 409, "IDENTITY_CONFLICT")
                require(h.scalar(f"SELECT CAST(row_version AS CHAR) FROM user WHERE id={uid}") == changed["rowVersion"], "Stale PUT changed SQL version")
                fixture.state["profile_version"] = changed["rowVersion"]
                return "Bearer PUT accepts name/email/expectedVersion; GET and SQL persist exact values and one version increment; replayed old version409 leaves state unchanged"
            h.check("PUT profile persistence and optimistic version", put_and_persist)

            def field_boundary():
                version = fixture.state["profile_version"]
                for extra in ({"departmentId": "2"}, {"roles": ["SYS_ADMIN"]}, {"unexpected": True}):
                    body = {"name": "Forbidden mutation", "email": "blocked-profile@example.test", "expectedVersion": version, **extra}
                    expect(fixture.req("PUT", "/profile", body), 400)
                require(h.scalar(f"SELECT CAST(row_version AS CHAR) FROM user WHERE id={uid}") == version, "Unknown field400 mutated profile version")
                require(h.scalar(f"SELECT CAST(department_id AS CHAR) FROM user WHERE id={uid}") == before_department, "PUT modified department")
                require(h.query(f"SELECT CAST(role_id AS CHAR) FROM user_role WHERE user_id={uid} ORDER BY role_id") == before_roles, "PUT modified roles")
                require(h.scalar(f"SELECT name FROM user WHERE id={uid}") == "Profile PUT Fixture", "Unknown field400 changed name")
                return "departmentId/roles/arbitrary unknown fields400; profile version, name, department and role rows unchanged"
            h.check("PUT profile strict allowlist and privilege boundary", field_boundary)

            def authorization_boundary():
                version = fixture.state["profile_version"]
                body = {"name": "Denied mutation", "email": "denied-profile@example.test", "expectedVersion": version}
                # No credentials and no Origin/CSRF fails the web write gate first.
                expect(app.request("PUT", "/profile", body), 403, "UNTRUSTED_ORIGIN")
                anonymous = Browser(app)
                anonymous.issue()
                expect(anonymous.request("PUT", "/profile", body), 401, "UNAUTHENTICATED")
                # Use an actual WEB login/cookie, not an invented cookie, to show two
                # individually valid credential transports are rejected when combined.
                web = Browser(app)
                web.issue()
                fixture.sql("DELETE FROM rate_limit_bucket")
                expect(web.request("POST", "/auth/login", {"username": "fixture_owner", "password": fixture.state["password"]}), 200)
                expect(app.request("PUT", "/profile", body, token=token, cookies=web.cookies, csrf=web.csrf, origin=app.origin), 400, "AMBIGUOUS_CREDENTIALS")
                fixture.sql(f"UPDATE user SET must_change_password=1 WHERE id={uid}")
                try:
                    expect(fixture.req("PUT", "/profile", body), 403, "PASSWORD_CHANGE_REQUIRED")
                finally:
                    fixture.sql(f"UPDATE user SET must_change_password=0 WHERE id={uid}")
                require(h.scalar(f"SELECT CAST(row_version AS CHAR) FROM user WHERE id={uid}") == version, "Rejected authorization changed version")
                return "anonymous rejected with or without valid pre-auth CSRF; valid Cookie+Bearer400; forced-password Bearer403; denied writes do not change profile version (forced flag is SQL fixture)"
            h.check("PUT authentication transport and forced-password gates", authorization_boundary)

            def patch_compatible():
                version = fixture.state["profile_version"]
                body = {"name": "Profile PATCH Fixture", "email": "profile-patch@example.test", "expectedVersion": version}
                changed = expect(fixture.req("PATCH", "/profile", body), 200).data
                require(int(changed["rowVersion"]) == int(version) + 1, "PATCH compatibility version increment failed")
                require(h.query(f"SELECT name,email,CAST(row_version AS CHAR) FROM user WHERE id={uid}") == [[body["name"], body["email"], changed["rowVersion"]]], "PATCH SQL persistence mismatch")
                expect(fixture.req("PATCH", "/profile", body), 409, "IDENTITY_CONFLICT")
                return "existing Bearer PATCH remains successful with the same versioned persistence and stale409 semantics"
            h.check("PATCH profile backwards compatibility", patch_compatible)
            result = 0
        except Exception as error:
            artifact["failure_type"] = type(error).__name__
            print("TASK14 profile FAIL: " + type(error).__name__)
        finally:
            app.close()
            h.stop()
            if previous is None:
                os.environ.pop("APP_UPLOAD_DIR", None)
            else:
                os.environ["APP_UPLOAD_DIR"] = previous
            artifact.update({"verdict": "PASS" if result == 0 else "FAIL", "generated_at": datetime.now(timezone.utc).isoformat(),
                "jar_sha256": app.jar_sha256, "confirmed_expected_jar_sha256": args.expected_jar_sha256,
                "mysql_image": IMAGE, "checks": h.checks, "http_requests": app.requests,
                "success_envelopes_checked": app.envelopes,
                "cleanup": {"backend_process_stopped": app.process is None,
                    "own_mysql_container_removed": docker(["inspect", h.container]).returncode != 0}})
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(json.dumps(artifact, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"TASK14 profile {'PASS' if result == 0 else 'FAIL'}; evidence: {args.json_out}")
    return result


if __name__ == "__main__":
    raise SystemExit(main())
