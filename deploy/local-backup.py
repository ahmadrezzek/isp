"""Local Ubuntu snapshots. Run with python3 -I; no network or cloud access."""
import datetime as dt
import getpass
import hashlib
import importlib.util
import os
from pathlib import Path
import pwd
import re
import shutil
import stat
import subprocess
import sys
import tempfile

SOURCE = Path('/root/aram-migration/migration.py')
PIN = '7a68631b98d443b23d1f6388448368d7a46325bbf9094ce5901886cd10a63524'
PRE_VIDEO_PIN = 'd5b1f7145a74aa30420ae24709a51b52af38ab772409d380de04db4f58399ceb'
PREVIOUS_PIN = 'e090327282808f78c50b3a96db5f6066c4131018b8e181be826dfc8776ae926b'
LEGACY_PIN = '8ab8673625edbdb1835441bcf11b7984588777dd89ccd4c9c73e507c72bfec27'
BASE = Path('/etc/aram-local')
PROGRAM = BASE/'local-backup.py'
UNIT = Path('/etc/systemd/system/aram-local.service')
TIMER = UNIT.with_suffix('.timer')
SERVICE = """[Unit]
Description=Verify and publish local ARAM backups
After=local-fs.target isp-backup.service

[Service]
Type=oneshot
UMask=0077
PrivateNetwork=yes
PrivateTmp=yes
NoNewPrivileges=yes
Nice=10
TimeoutStartSec=30min
StateDirectory=aram-local
StateDirectoryMode=0700
LoadCredentialEncrypted=backup:/etc/aram-local/backup.cred
ExecStart=/usr/bin/python3 -I /etc/aram-local/local-backup.py run
"""
SCHEDULE = """[Unit]
Description=Daily ARAM backup with Friday retention
[Timer]
OnCalendar=*-*-* 03:00:00 Asia/Damascus
AccuracySec=1min
Persistent=true
[Install]
WantedBy=timers.target
"""

def require(ok, msg):
    if not ok:
        raise SystemExit(msg)

def engine(src):
    require(hashlib.sha256(src.read_bytes()).hexdigest() in (PIN,PRE_VIDEO_PIN,PREVIOUS_PIN,LEGACY_PIN),'Unexpected migration.py')
    spec = importlib.util.spec_from_file_location('migration',src)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    # DIRS still captures all Netplan files. Desktop need not have cloud-init.
    if 'etc/netplan/50-cloud-init.yaml' in m.FILES:
        m.FILES.remove('etc/netplan/50-cloud-init.yaml')
    return m

def digest(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()

def publish(stream, folder, name, expected):
    folder.mkdir(mode=0o700,parents=True,exist_ok=True)
    require(not folder.is_symlink() and folder.stat().st_uid==os.getuid(),'Invalid destination')
    dest = folder/name
    if os.path.lexists(dest):
        require(not dest.is_symlink() and dest.is_file() and digest(dest)==expected,'Name conflict')
        return
    with tempfile.TemporaryDirectory(dir=folder) as tmp:
        temp = Path(tmp)/'new'
        with temp.open('xb') as out:
            shutil.copyfileobj(stream,out)
            out.flush()
            os.fsync(out.fileno())
        require(digest(temp)==expected,'Copy mismatch')
        os.link(temp,dest)

def trim(folder,pattern,count):
    paths = sorted(p for p in folder.iterdir() if re.fullmatch(pattern,p.name)
                   and not p.is_symlink() and p.is_file())
    for p in paths[:-count]:
        p.unlink()

def send(stream, account, folder, name, checksum, pattern, keep):
    # Never write into a home directory with root privileges.
    pid = os.fork()
    if not pid:
        try:
            os.setgroups([])
            os.setgid(account.pw_gid)
            os.setuid(account.pw_uid)
            os.chdir(account.pw_dir)
            dst = Path('ARAM-TEK-Backups')/folder
            publish(stream,dst,name,checksum)
            trim(dst,pattern,keep)
        except BaseException as exc:
            print('Publication failed:',exc,file=sys.stderr,flush=True)
            os._exit(1)
        os._exit(0)
    require(os.waitpid(pid,0)[1]==0,'Delivery failed')

def run():
    account = pwd.getpwnam((BASE/'owner').read_text().strip())
    require(account.pw_uid>=1000,'Invalid account')
    now = dt.datetime.now()
    dbpattern = r'server-\d{8}-\d{6}\.db\.enc'
    dbs = sorted(p for p in Path('/opt/isp/backups').iterdir() if re.fullmatch(dbpattern,p.name))
    require(dbs,'No encrypted database backups')
    for db in dbs[-14:]:
        with os.fdopen(os.open(db,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK),'rb') as stream:
            s = os.fstat(stream.fileno())
            require(stat.S_ISREG(s.st_mode) and s.st_size>0,'Bad database file')
            checksum = hashlib.file_digest(stream,'sha256').hexdigest()
            stream.seek(0)
            send(stream,account,'Database/Auto',db.name,checksum,dbpattern,14)
    print('Latest mirrored database:',dbs[-1].name,flush=True)
    m = engine(BASE/'migration.py')
    pw = (Path(os.environ['CREDENTIALS_DIRECTORY'])/'backup').read_text()
    require(len(pw)>=20,'Invalid credential')
    with tempfile.TemporaryDirectory(dir='/var/lib/aram-local') as work:
        archive = Path(work)/'verified.gpg'
        m.run('backup',archive,pw)
        checksum = digest(archive)
        for group,keep in [('Daily',7),('Friday',4)]:
            if group=='Friday' and now.weekday()!=4:
                continue
            with archive.open('rb') as stream:
                send(stream,account,'Full/'+group,'aram-'+now.strftime('%Y%m%d-%H%M%S')+'.gpg',
                     checksum,r'aram-\d{8}-\d{6}\.gpg',keep)
            print('Published',group,flush=True)

def install():
    owner = pwd.getpwnam(os.environ.get('SUDO_USER','root'))
    require(owner.pw_uid>=1000 and sys.stdin.isatty(),'Use sudo from your desktop terminal')
    require(not any(os.path.lexists(p) for p in [BASE,UNIT,TIMER]),'Already installed or conflicting files')
    engine(SOURCE)
    require(SOURCE.parent.stat().st_uid==0 and SOURCE.parent.stat().st_mode & 0o077==0,"Private source directory required")
    pw = getpass.getpass('New separate LOCAL backup passphrase (20+): ')
    require(len(pw)>=20 and pw==getpass.getpass('Repeat: '),'Passphrases do not match or too short')
    secret = subprocess.run(['/usr/bin/systemd-creds','encrypt','--with-key=host','--name=backup','-','-'],
                            input=pw.encode(),stdout=subprocess.PIPE,check=True).stdout
    BASE.mkdir(mode=0o700)
    (BASE/'backup.cred').write_bytes(secret)
    (BASE/'owner').write_text(owner.pw_name)
    shutil.copyfile(SOURCE,BASE/'migration.py')
    shutil.copyfile(__file__,PROGRAM)
    for path,contents in [(UNIT,SERVICE),(TIMER,SCHEDULE)]:
        with path.open('x') as f:
            f.write(contents)
        path.chmod(0o644)
    subprocess.run(['systemctl','daemon-reload'],check=True)
    print('Installed. Timer not enabled. Test aram-local.service first.')

if __name__=='__main__':
    os.umask(0o077)
    require(os.geteuid()==0,'Use sudo')
    if sys.argv[1:]==['install']:
        install()
    elif sys.argv[1:]==['run']:
        run()
    elif len(sys.argv) in (3,4) and sys.argv[1]=='verify':
        src=BASE/'migration.py' if BASE.exists() else SOURCE
        engine(src).run('restore' if len(sys.argv)==4 else 'verify',Path(sys.argv[2]).absolute(),
                        getpass.getpass('Local backup passphrase: '),
                        Path(sys.argv[3]).absolute() if len(sys.argv)==4 else None)
    else:
        raise SystemExit('install | run | verify PRIVATE_ARCHIVE [NEW_PRIVATE_DIRECTORY]')
