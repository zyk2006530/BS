#!/usr/bin/env python3
"""Disposable real-MySQL HTTP performance probe; never runs Maven.

Official checksum-verified portable k6 drives the 20 closed-loop VUs. SQL
clones are historical load fixtures ONLY, never counted as successful HTTP work.
All measured writes create their own application and use the real workflow API.
"""
from __future__ import annotations
import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import threading
import time
import uuid

from verify_task02_mysql import BACKEND, ROOT, IMAGE, MIGRATION_DIR, MysqlHarness, find_java, require, docker
from verify_task03_mysql import Application, expect
from verify_task0910_mysql import Verification, key
from verify_task060708_mysql import binary_request, PNG


def percentile(values, p):
    values = sorted(values)
    return round(values[max(0, math.ceil(len(values) * p) - 1)], 3) if values else None


def summarize(rows, seconds):
    groups = defaultdict(list)
    for row in rows:
        groups[row['category']].append(row)
    result = {}
    for category, samples in sorted(groups.items()):
        durations = [x['ms'] for x in samples]
        errors = sum(not x['ok'] for x in samples)
        result[category] = {'requests': len(samples), 'errors': errors,
            'error_rate': errors / len(samples), 'statuses': dict(Counter(str(x['status']) for x in samples)),
            'p50_ms_all_responses': percentile(durations, .5), 'p95_ms_all_responses': percentile(durations, .95),
            'max_ms': max(durations), 'requests_per_second': len(samples) / seconds,
            'http_409': sum(x['status'] == 409 for x in samples),
            'http_503': sum(x['status'] == 503 for x in samples)}
    return result


class Probe:
    def __init__(self, v, out):
        self.v, self.app, self.h, self.out = v, v.app, v.h, out
        self.lock = threading.Lock()
        self.samples = []
        self.phase = 'setup'
        self.deadline = 0
        self.file = None
        self.seed_ids = []

    def call(self, category, method, path, body=None, actor='owner', expected=200, request_key=None):
        started = time.perf_counter()
        status, code, request_id, value, error = 0, None, None, None, None
        try:
            reply = self.v.req(method, path, body, actor=actor, request_key=request_key)
            status, value = reply.status, reply.data
            request_id = reply.header('X-Request-Id')
            if isinstance(value, dict):
                code = value.get('code')
        except Exception as exc:
            error = type(exc).__name__  # no credential/body/exception text in evidence
        row = {'phase': self.phase, 'category': category, 'method': method,
            'path': path, 'status': status, 'ok': status == expected,
            'ms': round((time.perf_counter() - started) * 1000, 3),
            'requestId': request_id, 'error_code': code, 'transport_error': error,
            'request_key': request_key, 'started_utc': datetime.now(timezone.utc).isoformat()}
        with self.lock:
            self.samples.append(row)
        return value if status == expected else None

    def fixture(self):
        """Clone real HTTP baseline bodies/flows, with explicit synthetic identity mapping."""
        v = self.v
        v.sql('UPDATE department SET enabled=1')
        source_ids = self.h.query("SELECT id FROM application WHERE status<>'DRAFT' ORDER BY id")
        require(source_ids, 'baseline has no submitted sources')
        existing = int(self.h.scalar('SELECT COUNT(*) FROM application'))
        count = 10000 - existing
        v.sql('CREATE TABLE task15_fixture_map(new_id BIGINT UNSIGNED PRIMARY KEY,old_id BIGINT UNSIGNED NOT NULL,dept BIGINT UNSIGNED NOT NULL)')
        for offset in range(0, count, 500):
            values = ','.join(f'({10000000+i},{source_ids[i % len(source_ids)][0]},{i % 3 + 1})' for i in range(offset, min(count, offset+500)))
            v.sql('INSERT INTO task15_fixture_map VALUES ' + values)
        def clone(table, join, replacements, skip=()):
            cols = [r[0] for r in self.h.query(f"SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='approval' AND TABLE_NAME='{table}' AND EXTRA NOT LIKE '%GENERATED%' ORDER BY ORDINAL_POSITION") if r[0] not in skip]
            require(cols, 'clone table missing')
            targets = ','.join('`'+c+'`' for c in cols)
            expr = ','.join(replacements.get(c, 's.`'+c+'`') for c in cols)
            v.sql(f'INSERT INTO `{table}` ({targets}) SELECT {expr} FROM `{table}` s JOIN task15_fixture_map m ON {join}')
        clone('application', 's.id=m.old_id', {'id':'m.new_id', 'application_no':"CONCAT('PERF-',m.new_id)", 'dept_id':'m.dept', 'title':"CONCAT('Synthetic performance history ',m.new_id)", 'applicant_department_name_snapshot':"CONCAT('Synthetic department ',m.dept)"})
        clone('flow_instance', 's.application_id=m.old_id', {'id':'m.new_id','application_id':'m.new_id'})
        clone('instance_node', 's.instance_id=(SELECT f.id FROM flow_instance f WHERE f.application_id=m.old_id)', {'id':'m.new_id*1000+s.id','instance_id':'m.new_id'})
        for table in ('travel','reimbursement','custom_form','purchase'):
            replacements = {'application_id':'m.new_id'}
            if table == 'purchase':
                replacements['selected_quote_id'] = 'NULL'
            clone(table, 's.application_id=m.old_id', replacements)
        for table in ('purchase_item','supplier_quote','expense_item'):
            clone(table, 's.application_id=m.old_id', {'id':'m.new_id*1000+s.id','application_id':'m.new_id'})
        v.sql('UPDATE purchase p JOIN task15_fixture_map m ON p.application_id=m.new_id JOIN purchase src ON src.application_id=m.old_id SET p.selected_quote_id=m.new_id*1000+src.selected_quote_id')
        clone('approval_record', 's.application_id=m.old_id', {'application_id':'m.new_id','node_id':'IF(s.node_id IS NULL,NULL,m.new_id*1000+s.node_id)','request_key':'UUID()'}, skip=('id',))
        clone('file_binding', 's.application_id=m.old_id', {'application_id':'m.new_id', 'expense_item_id':'IF(s.expense_item_id IS NULL,NULL,m.new_id*1000+s.expense_item_id)', 'quote_id':'IF(s.quote_id IS NULL,NULL,m.new_id*1000+s.quote_id)'}, skip=('id',))
        self.seed_ids = [r[0] for r in self.h.query(f"SELECT m.new_id FROM task15_fixture_map m JOIN application a ON a.id=m.new_id WHERE a.applicant_id={v.state['owner_id']} ORDER BY m.new_id")]
        require(self.h.scalar('SELECT COUNT(*) FROM application') == '10000', 'fixed seed count differs')
        return {'applications': 10000, 'distribution': self.h.query('SELECT dept_id,type,status,COUNT(*) FROM application GROUP BY dept_id,type,status ORDER BY dept_id,type,status'),
            'flow_instances': self.h.scalar('SELECT COUNT(*) FROM flow_instance'),
            'instance_nodes': self.h.scalar('SELECT COUNT(*) FROM instance_node'),
            'provenance':'Synthetic SQL clones of actual HTTP-created regression samples; rows retain source JSON snapshot identities, same owner and assigned approvers. Department snapshots redistributed across three departments. Not 10,000 successful submissions and not full production demographics.'}

    def read_iteration(self, i):
        aid = self.seed_ids[i % len(self.seed_ids)]
        routes = [('read.mine','/applications?page=1&pageSize=20','owner'),
            ('read.authorized','/applications?view=authorized&page=1&pageSize=20','finance'),
            ('read.detail','/applications/'+aid,'owner'),
            ('read.workflow','/applications/'+aid+'/workflow','owner'),
            ('read.tasks','/tasks?pageSize=20','head'),
            ('read.handled','/handled?pageSize=20','head'),
            ('read.notifications','/notifications?pageSize=20','head'),
            ('read.sync','/notification-sync','head'),
            ('read.statistics','/statistics','owner')]
        category, path, actor = routes[i % len(routes)]
        self.call(category, 'GET', path, actor=actor)

    def write_iteration(self, mode, i):
        # Each VU owns a fresh draft; no same-version contention is manufactured.
        created = self.call('setup.create', 'POST','/applications', {'type':'TRAVEL'}, expected=201, request_key=key())
        if not created:
            return
        aid = created['id']
        saved = self.call('setup.save','PUT',f'/applications/{aid}/draft', {'expectedVersion':created['rowVersion'],
            'title':'Independent performance travel', 'remark':'', 'payload':self.v.travel('1.00')}, request_key=key())
        if not saved:
            return
        if self.phase.endswith('measurement') and time.monotonic() >= self.deadline:
            return
        submitted = self.call('submit' if mode=='submit' else 'setup.submit','POST',f'/applications/{aid}/submit',
            {'expectedVersion':saved['rowVersion']}, request_key=key())
        if not submitted or mode != 'approve':
            return
        # Submission response provides real node IDs; no SQL read in hot path.
        for n, node in enumerate(submitted['nodes']):
            if time.monotonic() >= self.deadline:
                return
            actor = self.v.actor_for(node['approverId'])
            result = self.call('approve.first' if n==0 else 'approve.final','POST',f"/tasks/{node['id']}/approve",
                {'expectedVersion':submitted['rowVersion'],'opinion':'Performance real HTTP approval'}, actor=actor, request_key=key())
            if result is None:
                return
            submitted = dict(submitted, rowVersion=result['rowVersion'])

    def k6_run(self, mode, warmup, duration, vus, executable):
        with tempfile.TemporaryDirectory(prefix='task15-k6-private-') as folder:
            folder = Path(folder)
            fixture = {'origin': self.app.origin, 'tokens': {k[:-6]: value for k, value in self.v.state.items() if k.endswith('_token')},
                'actors': {value:k[:-3] for k,value in self.v.state.items() if k.endswith('_id')},
                'ids': self.seed_ids, 'travel':self.v.travel('1.00')}
            fixture_path=folder/'fixture.json'
            fixture_path.write_text(json.dumps(fixture),encoding='utf-8')
            console_path=folder/'requests.log'
            env={k:v for k,v in os.environ.items() if not k.startswith('K6_')}
            env.update({'TASK15_FIXTURE':str(fixture_path),'TASK15_MODE':mode,'TASK15_WARMUP':str(warmup),
                'TASK15_DURATION':str(duration),'TASK15_VUS':str(vus), 'K6_NO_USAGE_REPORT':'true'})
            result=subprocess.run([str(executable),'run','--quiet','--console-output',str(console_path),
                str(ROOT/'scripts/verify_task15_performance.js')], env=env,cwd=ROOT,capture_output=True,text=True,
                encoding='utf-8',errors='replace',timeout=warmup+duration+100)
            require(result.returncode==0, 'k6 execution failed: '+result.stderr[-1500:])
            rows=[]
            for line in console_path.read_text(encoding='utf-8').splitlines():
                # k6 console file uses logfmt; parse the JSON console string without credentials.
                marker='TASK15_REQUEST '
                if marker not in line:
                    continue
                message=json.JSONDecoder().raw_decode(line.split('msg=',1)[1])[0]
                text=message[len(marker):]
                rows.append(json.loads(text))
            require(rows,'k6 produced no recorded HTTP responses')
            self.samples.extend(rows)
            phases=[]
            for phase,seconds in [('warmup',warmup),('measurement',duration)]:
                selected=[row for row in rows if row['phase']==mode+'.'+phase]
                phase_result={'phase':mode+'.'+phase,'configured_seconds':seconds,'vus':vus,'requests':len(selected),
                    'categories':summarize(selected,seconds)}
                print(json.dumps(phase_result),flush=True)
                phases.append(phase_result)
            return phases

    def phase_run(self, mode, phase, seconds, vus):
        self.phase = mode+'.'+phase
        start_index = len(self.samples)
        self.deadline = time.monotonic() + seconds
        start = time.monotonic()
        barrier = threading.Barrier(vus)
        def worker(vu):
            barrier.wait()
            i = vu
            while time.monotonic() < self.deadline:
                if mode == 'read':
                    self.read_iteration(i)
                else:
                    self.write_iteration(mode, i)
                i += vus
        with ThreadPoolExecutor(max_workers=vus) as pool:
            list(pool.map(worker, range(vus)))
        elapsed = time.monotonic()-start
        rows = self.samples[start_index:]
        result = {'phase':self.phase, 'configured_seconds':seconds, 'elapsed_seconds':elapsed, 'vus':vus,
            'categories':summarize(rows, elapsed), 'requests':len(rows)}
        print(json.dumps(result, ensure_ascii=False), flush=True)
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--warmup', type=float, default=120)
    parser.add_argument('--duration', type=float, default=300)
    parser.add_argument('--vus', type=int, default=20)
    parser.add_argument('--modes', nargs='+', choices=['read','submit','approve'], default=['read','submit','approve'])
    parser.add_argument('--k6', type=Path, default=ROOT/'.local/k6-task15/k6-v2.4.0-windows-amd64/k6.exe')
    parser.add_argument('--json-out',type=Path,default=BACKEND/'evidence/task15-performance.json')
    args=parser.parse_args()
    require(args.warmup>0 and args.duration>0 and 0<args.vus<=20, 'unsafe timing/VU arguments')
    h=MysqlHarness(find_java(),build=False,keep=False,migration_target=None)
    h.container='approval-task15-performance-'+uuid.uuid4().hex[:8]
    app=Application(h)
    v=Verification(h,app)
    probe=Probe(v,args.json_out)
    artifact={'task':'TASK-15 performance', 'generated_at':datetime.now(timezone.utc).isoformat(),
        'verdict':'PARTIAL_NOT_FULL_ACCEPTANCE', 'engine':'official k6 v2.4.0 constant-vus closed-loop',
        'k6_provenance':{'release':'https://github.com/grafana/k6/releases/tag/v2.4.0',
            'archive_sha256':'aaa90b3afc336faf90172c7addf45c4f41305f6f188e3d564f79466e80ac68e3',
            'official_checksums':'https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-checksums.txt'},
        'configuration':vars(args)|{'json_out':str(args.json_out),'k6':str(args.k6)}, 'mysql_image':IMAGE,
        'runtime_database_account':'approval_app','credentials_recorded':False,
        'environment':{'os':platform.platform(),'architecture':platform.machine(),'logical_cpu_count':os.cpu_count(),
            'network':'127.0.0.1 native Java HTTP; Docker published MySQL port; no TLS/frontend/reverse-proxy',
            'host_is_shared':True, 'contention_note':'Other agents may run containers/JVM/builds concurrently; not a dedicated acceptance machine'},
        'gaps':['synthetic historical snapshot IDs/demographics; not full production data fidelity',
            'only TRAVEL measured submit/approve, not four-type write acceptance','attachment latency independent test not run',
            '20 submissions with configuration publication/reassignment competition not run',
            'no three-service HTTPS deployment performance claim'], 'phases':[]}
    stop_sampling=threading.Event()
    resource_thread=None
    artifact['resource_samples']=[]
    def sample_resources():
        while not stop_sampling.is_set():
            try:
                ps=subprocess.run(['pwsh','-NoProfile','-Command',f'Get-Process -Id {app.process.pid} | Select-Object Id,CPU,WorkingSet64,PrivateMemorySize64 | ConvertTo-Json -Compress'],capture_output=True,text=True,timeout=15)
                stats=docker(['stats','--no-stream','--format','{{json .}}',h.container],timeout=20)
                artifact['resource_samples'].append({'utc':datetime.now(timezone.utc).isoformat(),
                    'jvm_process':json.loads(ps.stdout) if ps.returncode==0 else None,
                    'mysql_container':json.loads(stats.stdout) if stats.returncode==0 else None})
            except Exception as error:
                artifact['resource_samples'].append({'error_type':type(error).__name__})
            stop_sampling.wait(30)
    env_before=os.environ.get('APP_UPLOAD_DIR')
    with tempfile.TemporaryDirectory(prefix='approval-task15-performance-files-') as volume:
        os.environ['APP_UPLOAD_DIR']=volume
        try:
            v.run()
            require(all(c['status']=='PASS' for c in h.checks), 'baseline regression failed; refusing performance results')
            artifact['seed']=probe.fixture()
            artifact['migration_history']=h.query('SELECT version,success FROM flyway_schema_history ORDER BY installed_rank')
            artifact['database_parameters']=h.query("SHOW VARIABLES WHERE Variable_name IN ('innodb_buffer_pool_size','innodb_lock_wait_timeout','max_connections','transaction_isolation','version')")
            artifact['host_concurrent_containers_at_start']=docker(['ps','--format','{{.Names}}']).stdout.splitlines()
            artifact['mysql_status_before']=h.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_deadlocks','Innodb_row_lock_waits','Innodb_row_lock_time','Threads_connected')")
            require(args.k6.is_file(),'official portable k6 is missing')
            artifact['k6_version']=subprocess.run([str(args.k6),'version'],capture_output=True,text=True,check=True).stdout.strip()
            artifact['git_head']=subprocess.run(['git','rev-parse','HEAD'],cwd=ROOT,capture_output=True,text=True,check=True).stdout.strip()
            resource_thread=threading.Thread(target=sample_resources,daemon=True)
            resource_thread.start()
            for mode in args.modes:
                artifact['phases'].extend(probe.k6_run(mode,args.warmup,args.duration,args.vus,args.k6))
            artifact['mysql_status_after']=h.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_deadlocks','Innodb_row_lock_waits','Innodb_row_lock_time','Threads_connected')")
            artifact['final_counts']=h.query('SELECT status,COUNT(*) FROM application GROUP BY status')
            # Actual representative SQL plan, not the full application's mapper plan.
            artifact['representative_explain']=h.query(f"EXPLAIN SELECT id FROM application WHERE applicant_id={v.state['owner_id']} ORDER BY submitted_at DESC,id DESC LIMIT 20")
            artifact['threshold_results']={}
            for phase in artifact['phases']:
                if not phase['phase'].endswith('.measurement'):
                    continue
                for name, stats in phase['categories'].items():
                    if name.startswith('setup.'):
                        continue
                    target=1000 if name.startswith('read.') else 2000
                    artifact['threshold_results'][name]={'target_p95_ms':target,
                        'latency_target_met':stats['p95_ms_all_responses']<=target,
                        'zero_errors':stats['errors']==0,
                        'local_endpoint_pass':stats['p95_ms_all_responses']<=target and stats['errors']==0}
        except Exception as exc:
            artifact['fatal_error']={'type':type(exc).__name__,'message':str(exc) if 'SQL' not in str(exc) else 'isolated SQL failure; raw details withheld'}
            artifact['verdict']='PROBE_FAILED'
            print(json.dumps(artifact['fatal_error']),flush=True)
        finally:
            stop_sampling.set()
            if resource_thread is not None:
                resource_thread.join(timeout=40)
            artifact['baseline_checks']=h.checks
            artifact['jar_sha256']=app.jar_sha256
            artifact['migration_sha256']={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(MIGRATION_DIR.glob('V*.sql'))}
            artifact['request_count_including_setup']=app.requests
            artifact['finished_at']=datetime.now(timezone.utc).isoformat()
            app.close()
            h.stop()
            artifact['cleanup']={'java_stopped':app.process is None,'container_removed':docker(['inspect',h.container]).returncode!=0,'temporary_upload_directory':'removed on context exit'}
            if env_before is None:
                os.environ.pop('APP_UPLOAD_DIR',None)
            else:
                os.environ['APP_UPLOAD_DIR']=env_before
            args.json_out.parent.mkdir(parents=True,exist_ok=True)
            args.json_out.write_text(json.dumps(artifact,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
            raw=args.json_out.with_name(args.json_out.stem+'-requests.jsonl')
            raw.write_text(''.join(json.dumps(x,ensure_ascii=False)+'\n' for x in probe.samples),encoding='utf-8')
    return 1 if 'fatal_error' in artifact else 0


if __name__=='__main__':
    raise SystemExit(main())
