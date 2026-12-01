#!/usr/bin/env python3
"""Bounded, paced 20VU attachment upload/bind benchmark on an isolated 10k DB."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import uuid
from verify_task02_mysql import BACKEND, ROOT, IMAGE, MysqlHarness, find_java, require, docker
from verify_task03_mysql import Application
from verify_task0910_mysql import Verification
from verify_task15_performance import Probe, summarize
from verify_task15_performance_supplemental import png_noise


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--warmup',type=int,default=120)
    parser.add_argument('--duration',type=int,default=300)
    parser.add_argument('--interval',type=int,default=65)
    parser.add_argument('--json-out',type=Path,default=BACKEND/'evidence/task15-performance-upload-bind.json')
    parser.add_argument('--k6',type=Path,default=ROOT/'.local/k6-task15/k6-v2.4.0-windows-amd64/k6.exe')
    args=parser.parse_args()
    require(args.warmup>0 and args.duration>0 and args.interval>=65,'timing unsafe; preserve per-account upload policy')
    require(args.k6.is_file(),'official portable k6 missing')
    data=png_noise()
    max_uploads=math.ceil((args.warmup+args.duration)/args.interval)*20
    max_bytes=max_uploads*len(data)
    require(max_bytes<=512*1024**2,'attachment physical upper bound exceeds 512MiB')
    require(shutil.disk_usage(tempfile.gettempdir()).free>=2*1024**3,'need at least 2GiB temporary free space')
    h=MysqlHarness(find_java(),build=False,keep=False,migration_target=None)
    h.container='approval-task15-performance-upload-'+uuid.uuid4().hex[:8]
    app=Application(h);v=Verification(h,app)
    artifact={'task':'TASK15 separate upload and binding','started_at':datetime.now(timezone.utc).isoformat(),
        'verdict':'PARTIAL_NOT_FULL_ACCEPTANCE','engine':'official k6 v2.4.0 constant-vus, paced closed-loop',
        'mysql_image':IMAGE,'runtime_database_account':'approval_app','credentials_recorded':False,
        'configuration':{'vus':20,'warmup_seconds':args.warmup,'measurement_seconds':args.duration,
            'iteration_interval_seconds':args.interval,'byte_size':len(data),'max_files':max_uploads,
            'max_stored_bytes':max_bytes,'disk_cap_bytes':512*1024**2,
            'rate_note':'20 independent VUs, one new draft/upload/bind cycle each 65s; <=20 uploads/account/minute, below unchanged 30/account/minute policy. Not an unpaced saturation benchmark.'},'phases':[]}
    rows=[]
    before=os.environ.get('APP_UPLOAD_DIR')
    with tempfile.TemporaryDirectory(prefix='task15-upload-private-') as folder:
        folder=Path(folder);uploads=folder/'uploads';uploads.mkdir()
        os.environ['APP_UPLOAD_DIR']=str(uploads)
        try:
            v.run();require(all(c['status']=='PASS' for c in h.checks),'baseline failed')
            artifact['seed']=Probe(v,args.json_out).fixture()
            general_bindings_before=int(h.scalar("SELECT COUNT(*) FROM file_binding WHERE purpose='GENERAL'"))
            artifact['mysql_metrics_before']=h.query("SELECT NAME,COUNT FROM information_schema.INNODB_METRICS WHERE NAME IN ('lock_deadlocks','lock_timeouts','lock_row_lock_waits','lock_row_lock_time')")
            png=folder/'noise.png';png.write_bytes(data)
            fixture=folder/'fixture.json';fixture.write_text(json.dumps({'origin':app.origin,'tokens':{'owner':v.state['owner_token']},
                'travel':v.travel('1.00'),'byte_size':len(data),'sha256':hashlib.sha256(data).hexdigest()}),encoding='utf-8')
            log=folder/'requests.log'
            env={k:value for k,value in os.environ.items() if not k.startswith('K6_')}
            env.update({'TASK15_FIXTURE':str(fixture),'TASK15_PNG':str(png),'TASK15_WARMUP':str(args.warmup),
                'TASK15_DURATION':str(args.duration),'TASK15_INTERVAL':str(args.interval),'K6_NO_USAGE_REPORT':'true'})
            result=subprocess.run([str(args.k6),'run','--quiet','--console-output',str(log),str(ROOT/'scripts/verify_task15_performance_upload_bind.js')],
                env=env,cwd=ROOT,capture_output=True,text=True,encoding='utf-8',errors='replace',timeout=args.warmup+args.duration+100)
            # Retain even partially completed request logs before reporting an execution error.
            for line in log.read_text(encoding='utf-8').splitlines():
                if 'TASK15_REQUEST ' in line:
                    message=json.JSONDecoder().raw_decode(line.split('msg=',1)[1])[0]
                    rows.append(json.loads(message[len('TASK15_REQUEST '):]))
            require(result.returncode==0,'k6 execution failed; return code '+str(result.returncode))
            require(rows,'no k6 response records')
            for phase,seconds in [('warmup',args.warmup),('measurement',args.duration)]:
                selected=[r for r in rows if r['phase']==phase]
                artifact['phases'].append({'phase':phase,'requests':len(selected),'configured_seconds':seconds,
                    'first_request_start':min(r['started_utc'] for r in selected),'last_request_start':max(r['started_utc'] for r in selected),
                    'categories':summarize(selected,seconds)})
            artifact['mysql_metrics_after']=h.query("SELECT NAME,COUNT FROM information_schema.INNODB_METRICS WHERE NAME IN ('lock_deadlocks','lock_timeouts','lock_row_lock_waits','lock_row_lock_time')")
            artifact['reconciliation']={'new_bindings':int(h.scalar("SELECT COUNT(*) FROM file_binding WHERE purpose='GENERAL'"))-general_bindings_before,
                'general_bindings_before':general_bindings_before,
                'physical_upload_bytes':sum(p.stat().st_size for p in uploads.rglob('*') if p.is_file()),
                'successful_upload_responses':sum(r['ok'] and r['category']=='attachment.upload' for r in rows),
                'successful_binding_responses':sum(r['ok'] and r['category']=='attachment.bind' for r in rows)}
            artifact['gates']='No independent attachment threshold is defined in the plan; report P50/P95/errors without substituting read or submit/approve targets.'
        except Exception as exc:
            artifact['fatal_error']={'type':type(exc).__name__,'message':str(exc) if 'SQL' not in str(exc) else 'isolated SQL failure'}
            artifact['verdict']='PROBE_FAILED'
        finally:
            artifact['baseline_checks']=h.checks;artifact['jar_sha256']=app.jar_sha256
            app.close();h.stop()
            artifact['cleanup']={'java_stopped':app.process is None,'container_removed':docker(['inspect',h.container]).returncode!=0,
                'private_fixture_and_uploads':'removed on temporary context exit'}
            artifact['finished_at']=datetime.now(timezone.utc).isoformat()
            if before is None:os.environ.pop('APP_UPLOAD_DIR',None)
            else:os.environ['APP_UPLOAD_DIR']=before
            args.json_out.write_text(json.dumps(artifact,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
            args.json_out.with_name(args.json_out.stem+'-requests.jsonl').write_text(''.join(json.dumps(r,ensure_ascii=False)+'\n' for r in rows),encoding='utf-8')
    print(json.dumps({k:value for k,value in artifact.items() if k in ('verdict','fatal_error','cleanup','phases','reconciliation')},ensure_ascii=False),flush=True)
    return int('fatal_error' in artifact)


if __name__=='__main__':raise SystemExit(main())
