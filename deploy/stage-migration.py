"""Create a private sibling tree for a migration.py restore. Never activate services."""
import hashlib
import json
import os
from pathlib import Path
import pwd
import shutil
import sys
import tempfile


def stage(src, accounts):
    if not src.is_absolute() or src.resolve() != src:
        raise ValueError('Expected absolute path without links')
    for p in (src.parent, src):
        if p.stat().st_uid != os.geteuid() or p.stat().st_mode & 0o077:
            raise ValueError('Expected private parent and restore directory')
    for p in src.rglob('*'):
        if p.is_symlink() or not (p.is_file() or p.is_dir()):
            raise ValueError('Unexpected link or special file')
    manifest = json.loads((src/'manifest.json').read_text())
    if manifest['version'] != 1:
        raise ValueError('Wrong migration version')
    dest = src.with_name(src.name+'-ready')
    if os.path.lexists(dest):
        raise FileExistsError(dest)
    with tempfile.TemporaryDirectory(dir=src.parent) as tmp:
        root = Path(tmp)/'root'
        root.mkdir(mode=0o700)
        seen = {}
        for p in src.rglob('*'):
            rel = p.relative_to(src).as_posix()
            if rel == 'manifest.json' or not rel.startswith((
                'opt/isp/', 'etc/isp/', 'etc/caddy/', 'var/lib/caddy/',
                'etc/systemd/system/', 'usr/local/lib/aram-wg/', 'etc/wireguard/')):
                continue
            target = root/rel
            if p.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(p, target)
            with target.open('rb') as f:
                seen[rel] = hashlib.file_digest(f, 'sha256').hexdigest()
        if any(Path(k).is_absolute() or ".." in Path(k).parts for k in manifest["hashes"]):
            raise ValueError("Invalid manifest path")
        for p in src.rglob("*"):
            rel = p.relative_to(src).as_posix()
            if not p.is_file() or rel in seen or rel == "manifest.json":
                continue
            with p.open("rb") as f:
                seen[rel] = hashlib.file_digest(f, "sha256").hexdigest()
        if seen != manifest['hashes']:
            raise ValueError('Hash mismatch')
        for rel in ('opt/isp/server/src/index.js','opt/isp/server/src/backup.js',
                    'opt/isp/data/server.db','opt/isp/data/licence-signing.pem',
                    'etc/isp/server.env','etc/isp/firebase.json','etc/caddy/Caddyfile',
                    'etc/wireguard/wg-isp.conf','usr/local/lib/aram-wg/hub.py',
                    'usr/local/lib/aram-wg/stop.sh','etc/systemd/system/isp-server.service',
                    'etc/systemd/system/isp-server.service.d/70-aram-fcm.conf',
                    'etc/systemd/system/aram-wg.service','etc/systemd/system/isp-backup.service',
                    'etc/systemd/system/isp-backup.timer'):
            if not (root/rel).is_file() or not (root/rel).stat().st_size:
                raise ValueError('Missing '+rel)
        for p in sorted(root.rglob('*'), reverse=True):
            name = p.relative_to(root).as_posix()
            path = name+'/'
            user = 'root'
            mode = 0o755 if p.is_dir() else 0o600
            if path.startswith(('opt/isp/data/', 'opt/isp/backups/', 'var/lib/caddy/')):
                user = 'caddy' if path.startswith('var/') else 'isp'
                mode = 0o700 if p.is_dir() else 0o600
            elif path.startswith(('opt/isp/server/', 'etc/caddy/')):
                user_group = 'isp' if path.startswith('opt/') else 'caddy'
                os.chown(p, accounts['root'][0], accounts[user_group][1])
                p.chmod(0o750 if p.is_dir() else 0o640)
                continue
            elif name == 'usr/local/lib/aram-wg/stop.sh':
                mode = 0o700
            elif name in ('etc/isp','etc/wireguard'):
                mode = 0o700
            elif not p.is_dir() and name.endswith(('.service','.timer')):
                mode = 0o644
            os.chown(p, *accounts[user])
            p.chmod(mode)
        root.rename(dest)
    print('STAGED ONLY:', dest)
    print('Verified files:', len(seen), 'Netplan and UFW excluded')


if __name__ == '__main__':
    if os.geteuid() or len(sys.argv) != 2:
        raise SystemExit('Run as root with one private restore directory')
    os.umask(0o077)
    ids = {u: (pwd.getpwnam(u).pw_uid, pwd.getpwnam(u).pw_gid)
           for u in ('root','isp','caddy')}
    stage(Path(sys.argv[1]), ids)
