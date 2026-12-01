#!/usr/bin/env python3
"""TASK15 isolated 20-submit/admin competition and separate attachment probe.

This is supplemental evidence, not the full T01-T22 suite. No Maven. Existing
verification fixtures are used only on a fresh disposable MySQL container.
"""
from __future__ import annotations
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import struct
import tempfile
import threading
import time
import uuid
import zlib

from verify_task02_mysql import BACKEND, IMAGE, MysqlHarness, find_java, docker, require
from verify_task03_mysql import Application, expect
from verify_task0910_mysql import Verification, key
from verify_task060708_mysql import upload, binary_request
from verify_task15_performance import Probe, summarize


def png_noise():
    def chunk(name, data):
        return struct.pack('>I',len(data))+name+data+struct.pack('>I',zlib.crc32(name+data)&0xffffffff)
    width=height=1024
    raw=b''.join(b'\0'+os.urandom(width*3) for _ in range(height))
    return b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',width,height,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(raw))+chunk(b'IEND',b'')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--attachment-warmup',type=float,default=10)
    parser.add_argument('--attachment-duration',type=float,default=30)
    parser.add_argument('--json-out',type=Path,default=BACKEND/'evidence/task15-performance-supplemental.json')
    args=parser.parse_args()
    require(args.attachment_warmup>0 and args.attachment_duration>0,'invalid attachment timing')
    h=MysqlHarness(find_java(),build=False,keep=False,migration_target=None)
    h.container='approval-task15-performance-extra-'+uuid.uuid4().hex[:8]
    app=Application(h)
    v=Verification(h,app)
    artifact={'task':'TASK15 supplemental performance', 'started_at':datetime.now(timezone.utc).isoformat(),
        'verdict':'PARTIAL_NOT_FULL_ACCEPTANCE', 'mysql_image':IMAGE,'runtime_database_account':'approval_app',
        'scope':'real HTTP 20 submissions plus policy publication/reassignment race; independent 3MiB PNG downloads; local HTTP shared host; attachment engine Python threads not k6',
        'http_requests':[], 'credentials_recorded':False}
    previous=os.environ.get('APP_UPLOAD_DIR')
    with tempfile.TemporaryDirectory(prefix='task15-extra-files-') as folder:
        os.environ['APP_UPLOAD_DIR']=folder
        try:
            v.run()
            require(all(row['status']=='PASS' for row in h.checks),'baseline failed')
            artifact['seed']=Probe(v,args.json_out).fixture()
            drafts=[]
            for _ in range(20):
                aid=v.create();v.save(aid,v.travel('1.00'))
                drafts.append((aid,v.version(aid)))
            reassign_aid=v.create();v.save(reassign_aid,v.travel('1.00'));v.submit(reassign_aid)
            node,_,_=v.node(reassign_aid)
            candidate=expect(v.req('POST','/admin/policy-versions',{'expectedConfigVersion':v.config(),
                'reason':'Performance competition candidate','definition':v.state['policy_definition']},actor='admin'),201).data
            pid=candidate.get('id',candidate.get('policyVersionId'))
            config=v.config()
            requests=[('competition.submit','POST',f'/applications/{aid}/submit',{'expectedVersion':version},'owner',key()) for aid,version in drafts]
            requests.append(('competition.publish','POST',f'/admin/policy-versions/{pid}/publish',
                {'expectedConfigVersion':config,'reason':'Barrier performance publication'},'admin',None))
            requests.append(('competition.reassign','POST',f'/admin/tasks/{node}/reassign',
                {'expectedConfigVersion':config,'expectedVersion':v.version(reassign_aid),
                 'newApproverId':v.state['head2_id'],'reason':'Barrier performance reassignment'},'admin',key()))
            barrier=threading.Barrier(22)
            artifact['mysql_before']=h.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_deadlocks','Innodb_row_lock_waits','Innodb_row_lock_time')")
            def issue(item,wait=False,retry=False):
                category,method,path,body,actor,request_key=item
                if wait:barrier.wait(timeout=30)
                start=time.perf_counter()
                started_utc=datetime.now(timezone.utc).isoformat()
                reply=None
                error=None
                try:
                    reply=v.req(method,path,body,actor=actor,request_key=request_key)
                except Exception as exc:
                    error=type(exc).__name__
                row={'category':category,'method':method,'path':path,'status':reply.status if reply else 0,'started_utc':started_utc,
                    'ms':round((time.perf_counter()-start)*1000,3),'ok':reply is not None and reply.status==200,
                    'request_key':request_key,'requestId':reply.header('X-Request-Id') if reply else None,
                    'error_code':reply.data.get('code') if reply and isinstance(reply.data,dict) else None,'transport_error':error,
                    'expectedVersion':body.get('expectedVersion'),'expectedConfigVersion':body.get('expectedConfigVersion'),
                    'retry':retry,'retryable':reply.data.get('retryable') if reply and isinstance(reply.data,dict) else None,
                    'returnedVersion':reply.data.get('rowVersion') if reply and isinstance(reply.data,dict) else None}
                return row
            with ThreadPoolExecutor(max_workers=22) as pool:
                rows=list(pool.map(lambda item:issue(item,wait=True),requests))
            artifact['http_requests'].extend(rows)
            for item,row in zip(requests,rows):
                if row['status']==503 and row['retryable'] and item[-1] is not None:
                    artifact['http_requests'].append(issue(item,retry=True))
            artifact['competition_summary']=summarize(rows,max(row['ms'] for row in rows)/1000)
            artifact['competition_expected_conflicts']='publish and reassign use same global config version; one legitimate 409 is permitted and not automatically replayed. Submit 409 is not an expected success.'
            artifact['competition_reconciliation']=[{'application_id':aid,'status':h.scalar(f'SELECT status FROM application WHERE id={aid}'),
                'instances':h.scalar(f'SELECT COUNT(*) FROM flow_instance WHERE application_id={aid}'),
                'submit_records':h.scalar(f"SELECT COUNT(*) FROM approval_record WHERE application_id={aid} AND action='SUBMIT'")} for aid,_ in drafts]
            artifact['competition_management_reconciliation']={'initial_config_version':config,'final_config_version':v.config(),
                'node_id_approver_assignment_version':v.node(reassign_aid),'reassignment_target':v.state['head2_id']}
            artifact['mysql_after']=h.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_deadlocks','Innodb_row_lock_waits','Innodb_row_lock_time')")
            data=png_noise()
            digest=hashlib.sha256(data).hexdigest()
            file=expect(upload(app,v.state['owner_token'],data,name='performance-noise.png'),201).data
            aid=v.create();v.save(aid,v.travel('1.00'))
            expect(v.req('POST',f'/applications/{aid}/bindings',{'expectedVersion':v.version(aid),
                'fileId':file['fileId'],'purpose':'GENERAL'},request_key=key()),200)
            v.submit(aid)
            artifact['attachment']={'byte_size':len(data),'sha256':digest,'vus':20,'warmup_seconds':args.attachment_warmup,
                'measurement_seconds':args.attachment_duration,'phases':[]}
            attachment_rows=[]
            for phase,seconds in [('warmup',args.attachment_warmup),('measurement',args.attachment_duration)]:
                phase_started=datetime.now(timezone.utc).isoformat()
                deadline=time.monotonic()+seconds
                barrier=threading.Barrier(20)
                def download(vu):
                    barrier.wait(timeout=30)
                    local=[]
                    while time.monotonic()<deadline:
                        started=time.perf_counter()
                        reply=None
                        error=None
                        try:
                            reply=binary_request(app,'GET',f"/files/{file['fileId']}/download?applicationId={aid}",v.state['owner_token'])
                        except Exception as exc:
                            error=type(exc).__name__
                        matched=reply is not None and isinstance(reply.data,bytes) and hashlib.sha256(reply.data).hexdigest()==digest
                        local.append({'category':'attachment.download','phase':phase,'status':reply.status if reply else 0,'ok':reply is not None and reply.status==200 and matched,
                            'sha256_match':matched,'ms':round((time.perf_counter()-started)*1000,3),'requestId':reply.header('X-Request-Id') if reply else None,'transport_error':error})
                    return local
                with ThreadPoolExecutor(max_workers=20) as pool:
                    rows=[row for chunk in pool.map(download,range(20)) for row in chunk]
                artifact['attachment']['phases'].append({'phase':phase,'started_at':phase_started,
                    'finished_at':datetime.now(timezone.utc).isoformat(),'summary':summarize(rows,seconds)})
                attachment_rows.extend(rows)
            artifact['attachment_requests']=attachment_rows
        except Exception as exc:
            artifact['fatal_error']={'type':type(exc).__name__,'message':str(exc) if 'SQL' not in str(exc) else 'isolated SQL failure'}
            artifact['verdict']='PROBE_FAILED'
        finally:
            artifact['jar_sha256']=app.jar_sha256
            artifact['baseline_checks']=h.checks
            app.close();h.stop()
            artifact['cleanup']={'java_stopped':app.process is None,'container_removed':docker(['inspect',h.container]).returncode!=0}
            artifact['finished_at']=datetime.now(timezone.utc).isoformat()
            if previous is None:os.environ.pop('APP_UPLOAD_DIR',None)
            else:os.environ['APP_UPLOAD_DIR']=previous
            args.json_out.write_text(json.dumps(artifact,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(json.dumps({k:v for k,v in artifact.items() if k in ('verdict','fatal_error','competition_summary','cleanup')}),flush=True)
    return int('fatal_error' in artifact)


if __name__=='__main__':raise SystemExit(main())
