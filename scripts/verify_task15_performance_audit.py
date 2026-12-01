#!/usr/bin/env python3
"""Read-only measurement reconciliation, plus a separate derived audit JSON."""
from collections import Counter
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
from verify_task02_mysql import BACKEND
from verify_task15_performance import summarize


def main():
    folder=BACKEND/'evidence'
    source=folder/'task15-performance.json'
    raw=folder/'task15-performance-requests.jsonl'
    doc=json.loads(source.read_text(encoding='utf-8'))
    rows=[json.loads(line) for line in raw.read_text(encoding='utf-8').splitlines()]
    phase_checks=[]
    for phase in doc['phases']:
        selected=[r for r in rows if r['phase']==phase['phase']]
        assert len(selected)==phase['requests']
        assert summarize(selected,phase['configured_seconds'])==phase['categories']
        times=sorted(r['started_utc'] for r in selected)
        phase_checks.append({'phase':phase['phase'],'recorded_requests':len(selected),
            'first_request_start':times[0],'last_request_start':times[-1],'statistics_recomputed_match':True})
    nonempty_keys=[r['request_key'] for r in rows if r['request_key']]
    assert len(nonempty_keys)==len(set(nonempty_keys))
    assert all(r['requestId'] for r in rows)
    forbidden=re.compile(r'Bearer\s|Authorization|Set-Cookie|X-CSRF|accessToken|refreshToken|nativeToken|password',re.I)
    assert not forbidden.search(raw.read_text(encoding='utf-8'))
    before=dict(doc['mysql_status_before']);after=dict(doc['mysql_status_after'])
    samples=[x for x in doc['resource_samples'] if x.get('jvm_process') and x.get('mysql_container')]
    cpu=[]
    for old,new in zip(samples,samples[1:]):
        dt=(datetime.fromisoformat(new['utc'])-datetime.fromisoformat(old['utc'])).total_seconds()
        cpu.append((new['jvm_process']['CPU']-old['jvm_process']['CPU'])/dt*100)
    output={'source_sha256':hashlib.sha256(source.read_bytes()).hexdigest(),
        'raw_sha256':hashlib.sha256(raw.read_bytes()).hexdigest(),'total_k6_requests':len(rows),
        'total_statuses':dict(Counter(str(r['status']) for r in rows)),'total_errors':sum(not r['ok'] for r in rows),
        'total_409':sum(r['status']==409 for r in rows),'total_503':sum(r['status']==503 for r in rows),
        'request_id_all_present':True,'write_keys_unique':True,'credential_pattern_scan_pass':True,'phases':phase_checks,
        'host_additional_facts':{'cpu':'AMD Ryzen 7 H 255 W/ Radeon 780M','physical_cores':8,'logical_processors':16,
            'physical_ram_bytes':33565618176,'source':'Get-CimInstance Win32_Processor / Win32_ComputerSystem'},
        'shared_host_build_interference_local_utc_plus_8':['14:53:35–14:54:30','14:55:29–14:56:17','14:57 started, approximately one minute; exact third end not recorded'],
        'shared_host_build_interference_source':'lead reported contemporaneous Maven runs; not independently profiled',
        'mysql_row_lock_waits_delta':int(after['Innodb_row_lock_waits'])-int(before['Innodb_row_lock_waits']),
        'mysql_row_lock_time_ms_delta':int(after['Innodb_row_lock_time'])-int(before['Innodb_row_lock_time']),
        'deadlock_counter':'NOT_OBSERVED: SHOW GLOBAL STATUS did not return Innodb_deadlocks on this MySQL; absence is not zero',
        'resource_summary':{'valid_samples':len(samples),
            'jvm_peak_working_set_bytes':max(x['jvm_process']['WorkingSet64'] for x in samples),
            'jvm_peak_private_bytes':max(x['jvm_process']['PrivateMemorySize64'] for x in samples),
            'jvm_peak_cpu_percent_one_core_100_derived_between_samples':round(max(cpu),2),
            'mysql_peak_cpu_percent_one_core_100':max(float(x['mysql_container']['CPUPerc'].rstrip('%')) for x in samples),
            'mysql_memory_samples':sorted(set(x['mysql_container']['MemUsage'] for x in samples))},
        'counter_note':'original request_count_including_setup counts Python fixture harness requests only, not k6. total_k6_requests above is reconciled from all raw records.'}
    extra_path=folder/'task15-performance-supplemental.json'
    if extra_path.exists():
        extra=json.loads(extra_path.read_text(encoding='utf-8'))
        for phase in extra['attachment']['phases']:
            selected=[r for r in extra['attachment_requests'] if r['phase']==phase['phase']]
            seconds=extra['attachment']['warmup_seconds'] if phase['phase']=='warmup' else extra['attachment']['measurement_seconds']
            assert summarize(selected,seconds)==phase['summary']
        assert all(r['sha256_match'] for r in extra['attachment_requests'])
        assert all(r['instances']=='1' and r['submit_records']=='1' and r['status']=='IN_REVIEW' for r in extra['competition_reconciliation'])
        assert not forbidden.search(json.dumps(extra['http_requests']+extra['attachment_requests']))
        download_measurement=next(p for p in extra['attachment']['phases'] if p['phase']=='measurement')['summary']['attachment.download']
        output['supplemental_audit']={'source_sha256':hashlib.sha256(extra_path.read_bytes()).hexdigest(),
            'download_generic_read_gate':{'target_p95_ms':1000,'observed_p95_ms':download_measurement['p95_ms_all_responses'],
                'met':download_measurement['p95_ms_all_responses']<=1000,
                'scope':'generic read gate comparison; plan has no separately stated attachment numeric target'},
            'download_statistics_recomputed_match':True,'download_all_sha256_match':True,
            'competition_instances_and_submit_records_exactly_one':True,'credential_pattern_scan_pass':True,
            'competition_requests':len(extra['http_requests']),
            'competition_errors_including_expected_conflict':sum(not r['ok'] for r in extra['http_requests']),
            'competition_http_409':sum(r['status']==409 for r in extra['http_requests']),
            'competition_http_503':sum(r['status']==503 for r in extra['http_requests'])}
    upload_path=folder/'task15-performance-upload-bind.json'
    if upload_path.exists():
        upload=json.loads(upload_path.read_text(encoding='utf-8'))
        upload_raw=folder/'task15-performance-upload-bind-requests.jsonl'
        upload_rows=[json.loads(line) for line in upload_raw.read_text(encoding='utf-8').splitlines()]
        for phase in upload['phases']:
            selected=[r for r in upload_rows if r['phase']==phase['phase']]
            assert len(selected)==phase['requests']
            assert summarize(selected,phase['configured_seconds'])==phase['categories']
        assert upload['reconciliation']['new_bindings']==upload['reconciliation']['successful_binding_responses']
        assert upload['reconciliation']['physical_upload_bytes']<=upload['configuration']['disk_cap_bytes']
        assert not forbidden.search(upload_raw.read_text(encoding='utf-8'))
        metric_before=dict(upload['mysql_metrics_before']);metric_after=dict(upload['mysql_metrics_after'])
        output['upload_bind_audit']={'source_sha256':hashlib.sha256(upload_path.read_bytes()).hexdigest(),
            'raw_sha256':hashlib.sha256(upload_raw.read_bytes()).hexdigest(),'statistics_recomputed_match':True,
            'new_bindings_match_successful_http_responses':True,'disk_cap_preserved':True,'credential_pattern_scan_pass':True,
            'total_requests':len(upload_rows),'total_errors':sum(not r['ok'] for r in upload_rows),
            'total_409':sum(r['status']==409 for r in upload_rows),'total_503':sum(r['status']==503 for r in upload_rows),
            'deadlocks_delta':int(metric_after['lock_deadlocks'])-int(metric_before['lock_deadlocks']),
            'lock_timeouts_delta':int(metric_after['lock_timeouts'])-int(metric_before['lock_timeouts'])}
    dest=folder/'task15-performance-audit.json'
    dest.write_text(json.dumps(output,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(json.dumps({k:v for k,v in output.items() if k not in ('phases','resource_summary')},ensure_ascii=False))
    print(json.dumps(output['resource_summary'],ensure_ascii=False))


if __name__=='__main__':main()
