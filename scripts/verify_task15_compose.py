#!/usr/bin/env python3
"""TASK15 isolated Compose lab. Never prints credentials or resolved environments."""
from __future__ import annotations
import hashlib, json, os, secrets, subprocess, tempfile, time
from pathlib import Path
from verify_task02_mysql import ROOT, JAR, free_port, require


def run(args, *, timeout=300, binary=False, input=None):
    try:
        p = subprocess.run(args, cwd=ROOT, capture_output=True, input=input,
                           text=not binary, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise RuntimeError('command timed out; raw command/output withheld') from None
    require(p.returncode == 0, 'command failed; raw command/output withheld')
    return p.stdout


def sha(path):
    with open(path, 'rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


class Lab:
    def __init__(self, directory):
        self.directory = Path(directory).resolve()
        self.project = 'approval-task15-' + secrets.token_hex(5)
        self.port = free_port()
        self.env = self.directory / '.env'
        self.env.write_text('\n'.join(k+'='+secrets.token_hex(32) for k in [
            'MYSQL_ROOT_PASSWORD','MYSQL_APP_PASSWORD','MYSQL_MIGRATION_PASSWORD',
            'APP_CSRF_SECRET','APP_NOTIFICATION_SIGNING_KEY']) +
            f'\nAPP_WEB_ORIGIN=http://127.0.0.1:{self.port}\nAPP_COOKIE_SECURE=false\n', encoding='utf-8')
        self.override = self.directory / 'override.json'
        # Compose !override is used to replace, not append, the default published port.
        self.override.write_text('services:\n  frontend:\n    image: '+self.project+'-frontend:lab\n    ports: !override\n      - "127.0.0.1:'+str(self.port)+':80"\n  backend:\n    image: '+self.project+'-backend:lab\n  migrate:\n    image: '+self.project+'-backend:lab\n', encoding='utf-8')
        self.base = ['docker','compose','--project-name',self.project,'--env-file',str(self.env),
                     '-f',str(ROOT/'deploy/compose.yaml'),'-f',str(self.override)]

    def compose(self, *args, timeout=300):
        return run(self.base + list(args), timeout=timeout)

    def container(self, service):
        cid = self.compose('ps','-a','-q',service).strip()
        require(bool(cid), 'missing isolated service')
        return cid

    def sql(self, query):
        # Shell expands only the container environment; passwords are not command arguments.
        return run(['docker','exec',self.container('mysql'),'sh','-c',
                    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --batch --raw --skip-column-names approval -e "$1"',
                    'sh',query]).strip()

    def wait(self):
        import http.client
        deadline = time.monotonic()+180
        while time.monotonic()<deadline:
            try:
                conn=http.client.HTTPConnection('127.0.0.1',self.port,timeout=3)
                conn.request('GET','/api/v1/health'); reply=conn.getresponse()
                body=json.loads(reply.read()); conn.close()
                if reply.status==200:
                    return body
            except (OSError, ValueError, http.client.HTTPException):
                pass
            time.sleep(1)
        raise RuntimeError('Compose frontend readiness timed out')

    def cleanup(self):
        require(self.project.startswith('approval-task15-'), 'unsafe cleanup target')
        self.compose('down','--volumes','--remove-orphans',timeout=180)
        for role in ('backend','frontend'):
            tag=self.project+'-'+role+':lab'
            found=run(['docker','image','ls','--filter','reference='+tag,'--format','{{.Repository}}:{{.Tag}}']).splitlines()
            if tag in found:
                run(['docker','image','rm',tag],timeout=120)


def main():
    evidence={'scope':'isolated local HTTP Compose; not production HTTPS or online maintenance',
              'jarSha256':sha(JAR),'checks':[]}
    target=ROOT/'backend/evidence/task15-compose.json'
    with tempfile.TemporaryDirectory(prefix='approval-task15-') as directory:
        lab=Lab(directory)
        evidence['project']=lab.project
        try:
            lab.compose('config','--quiet'); evidence['checks'].append('nonempty temporary environment config accepted')
            lab.compose('build',timeout=300); evidence['checks'].append('locked backend/frontend artifact images built')
            lab.compose('up','-d',timeout=300)
            evidence['health']=lab.wait()
            evidence['checks'].append('frontend same-origin health reached after migration gate')
            evidence['migrationRows']=lab.sql('SELECT version,success FROM flyway_schema_history ORDER BY installed_rank')
            evidence['checks'].append('fresh database migrated')
            exercise(lab,evidence)
            evidence['status']='PASS_LOCAL_OFFLINE_SCOPE'
        except Exception as ex:
            evidence['status']='INCOMPLETE'
            evidence['error']=str(ex)
        finally:
            try:
                lab.cleanup(); evidence['cleanup']='isolated project containers/networks/volumes removed'
            except Exception:
                evidence['cleanup']='FAILED: isolated project requires manual cleanup'
                evidence['status']='INCOMPLETE_CLEANUP'
            target.write_text(json.dumps(evidence,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
    print(json.dumps(evidence,indent=2,ensure_ascii=False))
    return 0 if evidence['status']=='PASS_LOCAL_OFFLINE_SCOPE' else 1


def exercise(lab,evidence):
    from verify_task03_mysql import Application, expect
    from verify_task111213_mysql import Verification
    from verify_task0910_mysql import key
    from verify_task060708_mysql import binary_request, PNG
    from task15_offline_backup import backup, restore, validate
    import shutil
    # Existing black-box HTTP client targets Nginx, never the backend container.
    app=Application(lab); app.port=lab.port; app.origin=f'http://127.0.0.1:{lab.port}'
    class Harness:
        def mysql(self, statement):
            lab.sql(statement)
            return subprocess.CompletedProcess([],0)
        def scalar(self, statement): return lab.sql(statement).splitlines()[-1]
        def query(self, statement): return [line.split('\t') for line in lab.sql(statement).splitlines()]
        def check(self, name, callback):
            result=callback(); evidence['checks'].append({'name':name,'detail':result})
    h=Harness(); v=Verification(h,app)
    require(h.scalar('SELECT COUNT(*) FROM user')=='0','production migration created demo users')
    for who,role in [('owner','EMPLOYEE'),('other','EMPLOYEE'),('head','DEPT_HEAD'),
        ('finance','FINANCE_APPROVER'),('manager','ENTERPRISE_HEAD'),('admin','SYS_ADMIN'),
        ('head2','EMPLOYEE'),('finance2','FINANCE_APPROVER'),('manager2','ENTERPRISE_HEAD')]:
        lab.sql('DELETE FROM rate_limit_bucket')
        uid=expect(app.request('POST','/native-auth/register',{'username':'fixture_'+who,
            'name':'Isolated '+who,'email':who+'@example.test','password':v.state['password'],
            'requestedDepartmentId':'1'}),201).data['userId']
        v.state[who+'_id']=uid
        lab.sql(f"UPDATE user SET status='ACTIVE',department_id=1 WHERE id={uid}")
        lab.sql(f"INSERT INTO user_role(user_id,role_id,created_at) SELECT {uid},id,UTC_TIMESTAMP(6) FROM role WHERE code IN ('EMPLOYEE','{role}')")
        v.state[who+'_token']=expect(app.request('POST','/native-auth/login',{
            'username':'fixture_'+who,'password':v.state['password']}),200).data['token']
    lab.sql(f"UPDATE department SET manager_user_id={v.state['head_id']} WHERE id=1")
    lab.sql('UPDATE department SET enabled=0 WHERE id<>1')
    v.workflow_checks()
    aid=v.receipt_draft(); v.submit(aid)
    v.act(aid); v.act(aid)
    detail=v.detail(aid)
    require(detail['status']=='APPROVED','receipt approval not complete')
    fid=h.scalar(f'SELECT file_id FROM file_binding WHERE application_id={aid} LIMIT 1')
    path=f'/files/{fid}/download?applicationId={aid}'
    def download():
        data=expect(binary_request(app,'GET',path,v.state['owner_token']),200).data
        require(data==PNG,'download differs from actual uploaded PNG')
        return {'bytes':len(data),'sha256':hashlib.sha256(data).hexdigest()}
    evidence['downloadBefore']=download()
    history=expect(v.req('GET',f'/applications/{aid}/workflow'),200).data['history']
    inbox=expect(v.req('GET','/notifications',actor='head'),200).data['total']
    require(bool(history) and int(inbox)>0,'missing approval history or notification')
    seeds=lab.sql('SELECT (SELECT COUNT(*) FROM department),(SELECT COUNT(*) FROM role)')
    lab.compose('stop','frontend','backend',timeout=180)
    require(lab.sql("SELECT COUNT(*) FROM mail_delivery WHERE status='PROCESSING'")=='0',
            'in-flight mail task blocks backup; lease age is not accepted')
    evidence['checks'].append('all local frontend/backend processes stopped; zero PROCESSING mail tasks')
    lab.compose('run','--rm','migrate',timeout=180)
    require(lab.sql('SELECT (SELECT COUNT(*) FROM department),(SELECT COUNT(*) FROM role)')==seeds,'repeat migration changed baseline seed counts')
    migrations=lab.sql('SELECT version,success FROM flyway_schema_history ORDER BY installed_rank')
    lab.compose('stop','mysql',timeout=180)
    folder=lab.directory/'batch'
    manifest=backup(lab.project,folder,migrations)
    evidence['backupManifest']=manifest
    # Corrupt/incomplete batches fail before any restore-side writes or starts.
    complete=(folder/'COMPLETE').read_bytes(); (folder/'COMPLETE').unlink()
    try:
        try: validate(folder)
        except (OSError,ValueError): pass
        else: raise RuntimeError('missing complete marker accepted')
    finally: (folder/'COMPLETE').write_bytes(complete)
    archive=folder/'uploads.tar'
    with archive.open('r+b') as f:
        first=f.read(1); f.seek(0); f.write(bytes([first[0]^1]))
    try:
        try: validate(folder)
        except ValueError: pass
        else: raise RuntimeError('corrupt archive accepted')
    finally:
        with archive.open('r+b') as f: f.write(first)
    evidence['checks'].append('missing COMPLETE and corrupt uploads archive rejected before restore')
    # New project and genuinely empty volumes; share only disposable credentials.
    destination=lab.directory/'restore'; destination.mkdir()
    restored=Lab(destination)
    restored.env.write_bytes(lab.env.read_bytes())
    restored.override.write_text(restored.override.read_text(encoding='utf-8').replace(
        restored.project+'-frontend:lab',lab.project+'-frontend:lab').replace(
        restored.project+'-backend:lab',lab.project+'-backend:lab'),encoding='utf-8')
    try:
        restored.compose('create',timeout=180)
        restore(restored.project,folder)
        restored.compose('up','-d',timeout=240); restored.wait()
        app.port=restored.port
        require(v.detail(aid)['status']=='APPROVED','restored body state differs')
        require(expect(v.req('GET',f'/applications/{aid}/workflow'),200).data['history']==history,
                'restored approval history differs')
        require(expect(v.req('GET','/notifications',actor='head'),200).data['total']==inbox,
                'restored notification count differs')
        evidence['downloadAfterRestore']=download()
        restored.compose('restart','backend','frontend',timeout=180); restored.wait()
        evidence['downloadAfterRestart']=download()
        evidence['checks'].append('new clean project cold restore preserves body/history/inbox and exact authenticated receipt bytes; restart preserves download')
    finally:
        restored.cleanup()
    evidence['checks'].append('repeat migrate preserves department/role seed counts: '+seeds)
    evidence['httpRequests']=app.requests



if __name__=='__main__':
    raise SystemExit(main())
