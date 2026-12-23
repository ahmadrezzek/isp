"""Local ARAM monitor. No restarts, database writes or external notifications."""
import json
import os
from pathlib import Path
import pwd
import re
import shutil
import stat
import subprocess
import sys
import time

STATE = Path('/var/lib/aram-health')
SERVICE = """[Unit]
Description=ARAM local checks and incident log
After=network.target

[Service]
Type=oneshot
ExecStart=/usr/bin/python3 -I /usr/local/lib/aram-health.py run
StateDirectory=aram-health
StateDirectoryMode=0700
TimeoutStartSec=45
UMask=0077
ProtectSystem=strict
ProtectHome=read-only
ProtectKernelTunables=yes
ProtectControlGroups=yes
NoNewPrivileges=yes
PrivateTmp=yes
RestrictAddressFamilies=AF_UNIX AF_NETLINK AF_INET AF_INET6
IPAddressDeny=any
IPAddressAllow=localhost
CapabilityBoundingSet=CAP_DAC_READ_SEARCH CAP_SETUID CAP_SETGID
"""
TIMER = """[Unit]
Description=Check ARAM every minute
[Timer]
OnActiveSec=15s
OnUnitActiveSec=60s
AccuracySec=2s
[Install]
WantedBy=timers.target
"""

def output(*args):
    return subprocess.check_output(args,timeout=5,stderr=subprocess.DEVNULL,text=True)

def probe(secure):
    opts = ['--resolve','aramtek.tech:443:127.0.0.1'] if secure else []
    url = 'https://aramtek.tech/health' if secure else 'http://127.0.0.1:8080/health'
    raw = output('/usr/bin/curl','-q','--noproxy','*','-fsS','--max-time','4',
                 '--max-filesize','8192','-w','\n%{http_code}',*opts,url)
    body,code = raw.rsplit('\n',1)
    data = json.loads(body)
    return code=='200' and data.get('status')=='ok' and data.get('database')=='ok'

def tunnel():
    items = json.loads(output(shutil.which('ip') or '/usr/sbin/ip','-j','-4','address','show','dev','wg-isp'))
    return any('UP' in i['flags'] and any(a.get('local')=='10.99.0.1'
               and a.get('prefixlen')==16 for a in i['addr_info']) for i in items)

def memory():
    fields = {l.split(':')[0]:int(l.split()[1]) for l in Path('/proc/meminfo').read_text().splitlines()
              if l.startswith(('MemAvailable:', 'MemTotal:'))}
    return fields['MemAvailable'] >= fields['MemTotal']*0.10

def disk(path):
    usage = shutil.disk_usage(path)
    return usage.free >= max(5*1024**3,usage.total*0.05)

def fresh(folder,pattern,now):
    if folder.resolve()!=folder:
        return False
    for entry in folder.iterdir():
        if re.fullmatch(pattern,entry.name):
            info = entry.lstat()
            if stat.S_ISREG(info.st_mode) and info.st_size and -300 <= now-info.st_mtime <= 27*3600:
                return True
    return False

def owner():
    account=pwd.getpwnam(Path('/etc/aram-local/owner').read_text().strip())
    if account.pw_uid<1000:
        raise ValueError('Invalid local account')
    return account

def check():
    now=time.time()
    tests={'API_DB':lambda:probe(False),'HTTPS_DB':lambda:probe(True),
           'WG_ADDRESS':tunnel, 'DISK':lambda:disk('/'), 'RAM':memory,
           'DATA_DISK':lambda:disk('/opt/isp/data'),
           'BACKUP_DISK':lambda:disk('/opt/isp/backups'),
           'DB_BACKUP':lambda:fresh(Path('/opt/isp/backups'),r'server-\d{8}-\d{6}\.db\.enc',now),
           'FULL_BACKUP':lambda:fresh(Path(owner().pw_dir)/'ARAM-TEK-Backups/Full/Daily',
                                       r'aram-\d{8}-\d{6}\.gpg',now)}
    for unit in ['isp-server.service','caddy.service','aram-wg.service','wg-quick@wg-isp.service',
                 'isp-backup.timer','aram-local.timer']:
        tests[unit]=lambda u=unit:output('/usr/bin/systemctl','is-active',u).strip()=='active'
    for unit in ['isp-backup.service','aram-local.service']:
        tests[unit]=lambda u=unit:output('/usr/bin/systemctl','show',u,'-p','Result','--value').strip()=='success'
    bad=[]
    for name,test in tests.items():
        try:
            if test():
                continue
        except Exception:
            pass
        bad.append(name)
    return bad

def transition(old,bad):
    counts={k:min(3,old.get(k,0)+1) for k in bad}
    opened=[k for k,v in counts.items() if v==3 and old.get(k)!=3]
    closed=[k for k,v in old.items() if v==3 and k not in counts]
    return counts,opened,closed

def notify(message):
    try:
        user=owner()
        bus='/run/user/%d/bus'%user.pw_uid
        if not Path(bus).is_socket():
            return False
        subprocess.run(['/usr/bin/notify-send','ARAM-TEK',message],user=user.pw_uid,
                       group=user.pw_gid,extra_groups=[],timeout=3,check=True,
                       env={'DBUS_SESSION_BUS_ADDRESS':'unix:path='+bus,
                            'HOME':user.pw_dir,'LANG':'C.UTF-8'})
        return True
    except (OSError,ValueError,KeyError,subprocess.SubprocessError):
        return False

def tick():
    file=STATE/'status.json'
    old=json.loads(file.read_text())['counts'] if file.exists() else {}
    counts,opened,closed=transition(old,check())
    tmp=STATE/'status.tmp'
    tmp.write_text(json.dumps(dict(time=time.strftime('%F %T %z'),counts=counts))+'\n')
    tmp.replace(file)
    for labels,title in [(opened,'ALERT'),(closed,'RECOVERED')]:
        if labels:
            msg=title+': '+', '.join(labels)
            print(('<3>' if title=='ALERT' else '<6>')+msg,flush=True)
            if not notify(msg):
                print('Journal only: no desktop notification available')

def install():
    units=Path('/etc/systemd/system')
    files={Path('/usr/local/lib/aram-health.py'):Path(__file__).read_text(),
           units/'aram-health.service':SERVICE,units/'aram-health.timer':TIMER}
    if any(os.path.lexists(p) for p in files):
        raise SystemExit('Existing monitor found, refusing overwrite')
    for p,text in files.items():
        with p.open('x') as f:
            f.write(text)
        p.chmod(0o644)
    subprocess.run(['/usr/bin/systemctl','daemon-reload'],check=True)
    print('Installed, timer not yet enabled')

if __name__=='__main__':
    if os.geteuid()!=0:
        raise SystemExit('Use sudo')
    os.umask(0o077)
    if sys.argv[1:]==['check']:
        bad=check()
        print('CHECK FAILED: '+', '.join(bad) if bad else 'ALL 15 CHECKS OK')
        sys.exit(bool(bad))
    elif sys.argv[1:]==['install']:
        install()
    elif sys.argv[1:]==['run']:
        tick()
    else:
        raise SystemExit('Use check, install or run')
