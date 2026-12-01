#!/usr/bin/env python3
"""Real Docker cold-backup test independent of unavailable backend image.

This is NOT an HTTP attachment or complete Compose acceptance test.
"""
import hashlib, json, secrets, tempfile
from pathlib import Path
from verify_task15_compose import Lab, run, ROOT
from task15_offline_backup import backup, restore, validate, HELPER, command


def main():
    evidence={'scope':'real MySQL/volume cold archive roundtrip only; NOT full Compose or HTTP attachment acceptance','checks':[]}
    with tempfile.TemporaryDirectory(prefix='approval-task15-cold-') as directory:
        root=Path(directory); source=Lab(root)
        destdir=root/'dest'; destdir.mkdir(); dest=Lab(destdir)
        # Same disposable credentials are required for restored MySQL data files.
        dest.env.write_bytes(source.env.read_bytes())
        def volume(lab):
            name=lab.project+'_uploads'
            command(['volume','create','--label','com.docker.compose.project='+lab.project,name])
            return name
        try:
            source.compose('up','-d','mysql',timeout=180)
            # No application containers exist in this restricted lower-level test.
            import time
            deadline=time.monotonic()+120
            while True:
                try:
                    source.sql('SELECT 1'); break
                except Exception:
                    if time.monotonic()>deadline: raise
                    time.sleep(1)
            source.sql('CREATE TABLE cold_fixture(id INT PRIMARY KEY, note VARCHAR(80)); INSERT INTO cold_fixture VALUES (1,"TASK15 independent cold restore")')
            vol=volume(source)
            command(['run','--rm','--network','none','--entrypoint','sh','--mount',f'type=volume,src={vol},dst=/files',
                     HELPER,'-c','printf "TASK15 exact private file bytes\\n" > /files/fixture.bin; chown 10001:10001 /files/fixture.bin'])
            source.compose('stop','mysql',timeout=180)
            folder=root/'batch'; manifest=backup(source.project,folder,'lower-level test; no Flyway migration claim')
            evidence['manifest']=manifest
            def rejects(callback):
                try: callback()
                except (ValueError,OSError): return
                raise RuntimeError('invalid backup accepted')
            marker=(folder/'COMPLETE').read_bytes(); (folder/'COMPLETE').unlink()
            rejects(lambda:validate(folder)); (folder/'COMPLETE').write_bytes(marker)
            archive=folder/'uploads.tar'
            with archive.open('r+b') as f:
                byte=f.read(1); f.seek(0); f.write(bytes([byte[0]^1]))
            rejects(lambda:validate(folder))
            with archive.open('r+b') as f: f.write(byte)
            evidence['checks'].append('missing completion marker and corrupted attachment archive rejected')
            dest.compose('create','mysql',timeout=120); volume(dest)
            restore(dest.project,folder)
            dest.compose('up','-d','mysql',timeout=180)
            deadline=time.monotonic()+120
            while True:
                try: value=dest.sql('SELECT note FROM cold_fixture WHERE id=1'); break
                except Exception:
                    if time.monotonic()>deadline: raise
                    time.sleep(1)
            if value!='TASK15 independent cold restore': raise RuntimeError('cold restored SQL row mismatch')
            data=run(['docker','run','--rm','--network','none','--entrypoint','sh','--mount',
                      f'type=volume,src={dest.project}_uploads,dst=/files,readonly',HELPER,'-c','cat /files/fixture.bin'],binary=True)
            expected=b'TASK15 exact private file bytes\n'
            if data!=expected: raise RuntimeError('restored private bytes mismatch')
            evidence['fileBytes']=len(data); evidence['fileSha256']=hashlib.sha256(data).hexdigest()
            evidence['checks'].append('new empty project restores MySQL SQL row and exact private file bytes')
            rejects(lambda:restore(dest.project,folder))
            evidence['checks'].append('running destination refused without writes')
            evidence['status']='PASS_LOWER_LEVEL_COLD_ROUNDTRIP'
        except Exception as ex:
            evidence['status']='INCOMPLETE'; evidence['error']=str(ex)
        finally:
            errors=[]
            for lab in (source,dest):
                try:
                    lab.cleanup()
                    # uploads is independently created, so not in a mysql-only Compose down graph.
                    name=lab.project+'_uploads'
                    remaining=command(['volume','ls','--filter','label=com.docker.compose.project='+lab.project,'--format','{{.Name}}']).splitlines()
                    if name in remaining:
                        check=command(['volume','inspect','--format','{{index .Labels "com.docker.compose.project"}}',name])
                        if check!=lab.project: raise RuntimeError('unsafe volume cleanup refused')
                        command(['volume','rm',name])
                except Exception: errors.append(lab.project)
            evidence['cleanup']='all isolated resources removed' if not errors else {'failedProjects':errors}
            if errors: evidence['status']='INCOMPLETE_CLEANUP'
        path=ROOT/'backend/evidence/task15-cold-volumes.json'
        path.write_text(json.dumps(evidence,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
        print(json.dumps(evidence,ensure_ascii=False,indent=2))
        return 0 if evidence['status']=='PASS_LOWER_LEVEL_COLD_ROUNDTRIP' else 1


if __name__=='__main__': raise SystemExit(main())
