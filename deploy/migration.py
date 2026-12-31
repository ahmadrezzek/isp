"""Ubuntu ARAM-TEK: encrypted rehearsal snapshot and offline staging only.
Run with sudo python3 -I migration.py backup /root/aram.gpg
Then verify /root/aram.gpg or restore /root/aram.gpg /root/aram-preview
Use a strong independent passphrase saved off-host. No activation or network changes.
"""
import argparse
import getpass
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import stat
import subprocess
import tarfile
import tempfile
import time

DB = 'opt/isp/data/server.db'
UNITS = 'etc/systemd/system/'
FILES = ['etc/isp/server.env', 'etc/isp/firebase.json', 'etc/wireguard/wg-isp.conf',
         'etc/caddy/Caddyfile', 'opt/isp/data/licence-signing.pem',
         'usr/local/lib/aram-wg/hub.py', 'usr/local/lib/aram-wg/stop.sh',
         'etc/default/ufw',
         'usr/lib/systemd/system/caddy.service'] + [UNITS + x for x in (
             'isp-server.service', 'isp-server.service.d/70-aram-fcm.conf',
             'aram-wg.service', 'isp-backup.service', 'isp-backup.timer')]
# Include all Netplan files without requiring a cloud-init filename on Desktop.
DIRS = ['opt/isp/server', 'opt/isp/data/apk', 'opt/isp/data/router-backups',
        'opt/isp/backups', 'etc/isp', 'etc/wireguard', 'etc/caddy', 'var/lib/caddy',
        'usr/local/lib/aram-wg', 'etc/netplan', 'etc/ufw', UNITS+'isp-server.service.d']
EXTRA = ['opt/isp/data/videos', 'etc/sysctl.conf', 'etc/sysctl.d', 'etc/default/caddy'] + [
    UNITS + x + '.d' for x in ('isp-backup.service','isp-backup.timer','aram-wg.service','caddy.service')]


# Optional desktop features, never copy machine-bound systemd credentials.
DESKTOP = [
    'etc/UPower/UPower.conf', 'etc/aram-local/owner', 'etc/aram-local/local-backup.py',
    'etc/aram-local/migration.py', 'usr/local/lib/aram-health.py',
    UNITS+'aram-health.service', UNITS+'aram-health.timer',
    UNITS+'aram-local.service', UNITS+'aram-local.timer',
]
EXTRA += DESKTOP

def check(root):
    for name in FILES + [DB]:
        p = root/name
        if not p.is_file() or not p.stat().st_size:
            raise ValueError('Missing or empty: '+name)
    for name in DIRS:
        if not (root/name).is_dir():
            raise ValueError('Missing: '+name)
    con = sqlite3.connect((root/DB).as_uri()+'?mode=ro&immutable=1', uri=True)
    try:
        if con.execute('pragma integrity_check').fetchall() != [('ok',)] or con.execute(
                'pragma foreign_key_check').fetchone():
            raise ValueError('SQLite integrity error')
        tables = con.execute("select count(*) from sqlite_master where type='table'").fetchone()[0]
        if tables < 53:
            raise ValueError('Fewer tables than observed on production')
        return tables
    finally:
        con.close()


def inventory(base):
    result = {}
    def visit(p):
        name = str(p.relative_to(base))
        if name in result:
            return
        s = p.lstat()
        if not (stat.S_ISDIR(s.st_mode) or stat.S_ISREG(s.st_mode)):
            raise ValueError('Unsupported link or special file: '+name)
        result[name] = (s.st_mode, s.st_uid, s.st_gid, s.st_ino, s.st_size, s.st_ctime_ns)
        if p.is_dir():
            for child in p.iterdir():
                visit(child)
    for name in DIRS + FILES + EXTRA:
        p = base/name
        if name in EXTRA and not os.path.lexists(p):
            continue
        # Ubuntu often links 99-sysctl.conf to the already included sysctl.conf.
        if name == 'etc/sysctl.d':
            for child in p.iterdir():
                if child.is_symlink() and child.resolve() == base/'etc/sysctl.conf':
                    continue
                visit(child)
            continue
        if p.resolve() != p:
            raise ValueError('Unexpected symlink: '+name)
        visit(p)
    return result


def hashes(root):
    result = {}
    for p in root.rglob('*'):
        if p.is_file() and p != root/'manifest.json':
            with p.open('rb') as f:
                result[str(p.relative_to(root))] = hashlib.file_digest(f,'sha256').hexdigest()
    return result


def snapshot(base, root):
    before = inventory(base)
    for name, meta in before.items():
        p = root/name
        if stat.S_ISDIR(meta[0]):
            p.mkdir(parents=True, exist_ok=True)
        else:
            p.parent.mkdir(parents=True, exist_ok=True)
            with os.fdopen(os.open(base/name, os.O_RDONLY|os.O_NOFOLLOW), 'rb') as src, p.open('xb') as dst:
                shutil.copyfileobj(src, dst)
    db = base/DB
    if db.resolve() != db or not db.is_file():
        raise ValueError('Unexpected SQLite path')
    src = sqlite3.connect(db.as_uri()+'?mode=ro', uri=True)
    dst = sqlite3.connect(root/DB)
    deadline = time.monotonic()+120
    def progress(*args):
        if time.monotonic() > deadline:
            raise TimeoutError('SQLite busy')
    try:
        src.backup(dst, pages=256, progress=progress)
    finally:
        dst.close()
        src.close()
    if inventory(base) != before:
        raise ValueError('Files changed during snapshot, retry')
    tables = check(root)
    manifest = dict(version=1, tables=tables, hashes=hashes(root), metadata=before)
    (root/'manifest.json').write_text(json.dumps(manifest, sort_keys=True))


def crypt(work, source, output, password, encrypt):
    args = ['/usr/bin/gpg','--no-options','--homedir',str(work),'--batch',
            '--no-symkey-cache','--pinentry-mode','loopback','--passphrase-fd','0',
            '--output', str(output)]
    args += ['--symmetric','--s2k-count','65011712','--cipher-algo','AES256'] if encrypt else ['--decrypt']
    subprocess.run(args+[str(source)], input=(password+'\n').encode(), check=True)


def run(action, archive, password, target=None, base=Path('/')):
    parent = (target or archive).parent
    if parent.stat().st_uid != os.geteuid() or parent.stat().st_mode & 0o077:
        raise ValueError('Use private parent directory (0700)')
    if action == 'backup' and os.path.lexists(archive):
        raise FileExistsError(archive)
    if target and os.path.lexists(target):
        raise FileExistsError(target)
    with tempfile.TemporaryDirectory(dir=parent) as tmp:
        work = Path(tmp)
        tar = work/'snapshot.tar'
        if action == 'backup':
            root = work/'source'
            root.mkdir()
            snapshot(base, root)
            with tarfile.open(tar,'w') as pack:
                for p in root.iterdir():
                    pack.add(p, arcname=p.name)
            archive_out = work/'encrypted'
            crypt(work,tar,archive_out,password,True)
            tar.unlink()
            shutil.rmtree(root)
        else:
            archive_out = archive
        crypt(work,archive_out,tar,password,False)
        preview = work/'preview'
        preview.mkdir()
        with tarfile.open(tar,'r:') as pack:
            for m in pack:
                name = Path(m.name)
                if not name.parts or name.is_absolute() or '..' in name.parts:
                    raise ValueError('Unsafe path')
                p = preview/name
                if m.isdir():
                    p.mkdir(parents=True,exist_ok=True)
                elif m.isfile():
                    p.parent.mkdir(parents=True,exist_ok=True)
                    with pack.extractfile(m) as src, p.open('xb') as dst:
                        shutil.copyfileobj(src,dst)
                else:
                    raise ValueError('Unsafe member')
        manifest = json.loads((preview/'manifest.json').read_text())
        if manifest['version'] != 1 or hashes(preview) != manifest['hashes'] or check(preview) != manifest['tables']:
            raise ValueError('Verification failed')
        if action == 'backup':
            os.link(archive_out, archive)
        if target:
            target.mkdir(mode=0o700)
            try:
                preview.rename(target)
            except BaseException:
                target.rmdir()
                raise
        print('Verified SQLite tables:',manifest['tables'],'Files:',len(manifest['hashes']))
        with archive.open('rb') as f:
            print('SHA256:',hashlib.file_digest(f,'sha256').hexdigest())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['backup','verify','restore'])
    parser.add_argument('archive',type=Path)
    parser.add_argument('target',type=Path,nargs='?')
    a = parser.parse_args()
    if (a.action == 'restore') != bool(a.target):
        parser.error('Only restore requires a fresh staging path')
    os.umask(0o077)
    if os.geteuid() or not os.isatty(0):
        parser.error('Run as root from a terminal')
    pw = getpass.getpass('Migration passphrase: ')
    if a.action == 'backup' and (len(pw)<20 or pw != getpass.getpass('Repeat passphrase: ')):
        parser.error('Use matching passphrases of at least 20 characters')
    run(a.action,a.archive.absolute(),pw,a.target.absolute() if a.target else None)
