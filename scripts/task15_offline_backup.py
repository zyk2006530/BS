#!/usr/bin/env python3
"""Fail-closed cold-volume backup/restore for explicitly isolated TASK15 labs.

Not an online maintenance coordinator. All application and MySQL containers must
be stopped before copying. Archive files contain private data: store encrypted
outside Git. Docker administrative access is equivalent to database access.
"""
from __future__ import annotations
import hashlib, json, re, subprocess
from pathlib import Path

MYSQL_IMAGE = 'mysql:8.4.7@sha256:0426ec38c7a10aa45ba383887df7878f74ee70e2fd589c7b69207f3577901903'
HELPER = 'nginx:1.28.0-alpine3.21@sha256:30f1c0d78e0ad60901648be663a710bdadf19e4c10ac6782c235200619158284'


def command(args):
    p = subprocess.run(['docker', *args], capture_output=True, text=True, timeout=180)
    if p.returncode:
        raise RuntimeError('Docker backup operation failed; raw output withheld')
    return p.stdout.strip()


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def check_project(project):
    if not re.fullmatch(r'approval-task15-[a-f0-9]{10}', project):
        raise ValueError('Only explicit randomly named TASK15 disposable labs are supported')
    ids=command(['ps','-aq','--filter','label=com.docker.compose.project='+project]).splitlines()
    if not ids:
        raise ValueError('Project has no containers; cannot prove stopped state')
    mysql_found=False
    for cid in ids:
        # Query narrow fields only; never inspect the environment or full configuration.
        state=command(['inspect','--format','{{.State.Status}}',cid])
        if state not in ('exited', 'created'):
            raise ValueError('All project containers (including mysql and migration) must be exited')
        service=command(['inspect','--format','{{index .Config.Labels "com.docker.compose.service"}}',cid])
        if service=='mysql':
            mysql_found=True
            if command(['inspect','--format','{{.Config.Image}}',cid])!=MYSQL_IMAGE:
                raise ValueError('Cold restore requires the exact frozen MySQL image')
    if not mysql_found:
        raise ValueError('Stopped MySQL service required for cold snapshot compatibility')
    volumes={}
    for name in ('mysql-data','uploads'):
        volume=project+'_'+name
        label=command(['volume','inspect','--format','{{index .Labels "com.docker.compose.project"}}',volume])
        if label!=project:
            raise ValueError('Volume ownership label mismatch')
        if command(['ps','-q','--filter','volume='+volume]):
            raise ValueError('A running container mounts the volume; offline copy refused')
        volumes[name]=volume
    return volumes


def transfer(volume, folder, name, restore=False):
    # Neither archive is ever extracted on the host. Helper has no network and root
    # only to preserve MySQL uid/gid. Source volume is read-only during backup.
    args=['run','--rm','--network','none','--entrypoint','sh',
          '--mount',f'type=volume,src={volume},dst=/source'+('' if restore else ',readonly'),
          '--mount',f'type=bind,src={folder},dst=/backup'+(',readonly' if restore else ''),
          HELPER,'-c']
    if restore:
        script='test -z "$(ls -A /source)" && tar -xpf /backup/'+name+' -C /source'
    else:
        script='tar -cpf /backup/'+name+' -C /source .'
    command(args+[script])


def backup(project, folder, migrations):
    volumes=check_project(project)
    folder=Path(folder).resolve()
    folder.mkdir(parents=True,exist_ok=False)
    manifest={'format':1,'mode':'offline-cold-volumes','project':project,
              'mysqlImage':'mysql:8.4.7@sha256:0426ec38c7a10aa45ba383887df7878f74ee70e2fd589c7b69207f3577901903',
              'migrations':migrations,'artifacts':{}}
    for role,volume in volumes.items():
        name=role+'.tar'
        transfer(volume,str(folder),name)
        manifest['artifacts'][name]={'sha256':digest(folder/name),'bytes':(folder/name).stat().st_size}
    (folder/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
    # Complete marker is written last; its digest detects accidental manifest corruption.
    # No signature/authentication: accept backups only from a trusted protected store.
    (folder/'COMPLETE').write_text(digest(folder/'manifest.json')+'\n',encoding='ascii')
    return manifest


def validate(folder):
    folder=Path(folder).resolve()
    if (folder/'COMPLETE').read_text(encoding='ascii').strip()!=digest(folder/'manifest.json'):
        raise ValueError('Incomplete or corrupt manifest')
    manifest=json.loads((folder/'manifest.json').read_text(encoding='utf-8'))
    if manifest.get('mysqlImage')!=MYSQL_IMAGE:
        raise ValueError('Cold backup MySQL image is incompatible')
    if manifest.get('format')!=1 or manifest.get('mode')!='offline-cold-volumes' or set(manifest['artifacts'])!={'mysql-data.tar','uploads.tar'}:
        raise ValueError('Unknown backup format or missing artifact')
    for name,item in manifest['artifacts'].items():
        path=folder/name
        if path.is_symlink() or path.stat().st_size!=item['bytes'] or digest(path)!=item['sha256']:
            raise ValueError('Backup archive length/digest mismatch')
    return manifest


def restore(project, folder):
    # Validate ALL batch bytes before checking or modifying any destination.
    manifest=validate(folder)
    volumes=check_project(project)
    for volume in volumes.values():
        empty=command(['run','--rm','--network','none','--entrypoint','sh','--mount',
                       f'type=volume,src={volume},dst=/source,readonly',HELPER,'-c','test -z "$(ls -A /source)" && echo EMPTY'])
        if empty!='EMPTY':
            raise ValueError('Restore requires empty isolated destination volumes')
    for role,volume in volumes.items():
        transfer(volume,str(Path(folder).resolve()),role+'.tar',True)
    # This module NEVER starts containers, on success or failure.
    return manifest


if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('action',choices=['validate','restore'])
    p.add_argument('folder',type=Path)
    p.add_argument('--project')
    a=p.parse_args()
    if a.action=='validate': validate(a.folder)
    else: restore(a.project or '',a.folder)
    print('Backup batch validated' if a.action=='validate' else 'Restored offline; containers remain stopped')
