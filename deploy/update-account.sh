#!/bin/bash
set -Eeuo pipefail
umask 077
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
[[ $EUID == 0 ]]
exec 9>/run/aram-update.lock
flock -n 9
cd /opt/isp/server
db=/opt/isp/data/server.db
rev=2b1cc94efc8f2c15d770f1ae710880bee0e45b54
old=7dbdad15cdc5ffdd5ecec7456948a5fc976024326029e34428a96567930d9670
new=fa1cb0045671212e7221c10e930f87e4d7675a791105dadb9c1c4992ba11f48a
digest(){ (cd "$1"; find src -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum | cut -d' ' -f1); }
health(){ curl -fsS --max-time 4 http://127.0.0.1:8080/health | python3 -c 'import json,sys; d=json.load(sys.stdin); sys.exit(0 if d.get("status")==d.get("database")=="ok" else 1)'; }
trap 'echo "Stopped at line $LINENO" >&2' ERR
systemctl is-active --quiet isp-server
test "$(systemctl show isp-server -p User --value)" = isp
test "$(systemctl show isp-server -p WorkingDirectory --value)" = "$PWD"
grep -qx 'DB_PATH=/opt/isp/data/server.db' /etc/isp/server.env
test -s "$db"
test ! -L "$db"
test ! -L src
test -z "$(find src -type l -print -quit)"
test "$(digest .)" = "$old"
echo "e5c2401821642bf5b1cce2331ae2ba2e60b79ac503907bf873642a9a9de26ff2  package.json" | sha256sum -c -
health
work=$(mktemp -d "$PWD/.update-XXXXXXXX")
echo "Recovery directory: $work"
curl -q -fsSL --proto '=https' --max-time 120 --retry 2 "https://codeload.github.com/ahmadrezzek/isp/tar.gz/$rev" -o "$work/source.tar.gz"
python3 - "$work" "$rev" <<'PY'
import tarfile,sys,pathlib
w=pathlib.Path(sys.argv[1])
prefix='isp-'+sys.argv[2]+'/server/src/'
with tarfile.open(w/'source.tar.gz') as t:
 for f in t:
  if not f.name.startswith(prefix) or f.isdir():continue
  rel=pathlib.PurePosixPath(f.name[len(prefix):])
  if not f.isfile() or rel.is_absolute() or '..' in rel.parts:raise ValueError('invalid archive')
  out=w/'src'/rel
  out.parent.mkdir(parents=True,exist_ok=True)
  with out.open('xb') as dst:dst.write(t.extractfile(f).read())
PY
test "$(digest "$work")" = "$new"
find "$work/src" -type d -exec chmod 755 {} +
find "$work/src" -type f -exec chmod 644 {} +
find "$work/src" -name '*.js' -print0 | xargs -0 -n1 node --check
snapshot(){
python3 - "$db" "$1" <<'PY'
import sqlite3,sys
a=sqlite3.connect('file:'+sys.argv[1]+'?mode=ro',uri=True)
b=sqlite3.connect(sys.argv[2])
a.backup(b)
if b.execute('pragma integrity_check').fetchall()!=[('ok',)] or b.execute('pragma foreign_key_check').fetchone():raise RuntimeError('Database check failed')
b.close();a.close()
PY
}
snapshot "$work/trial.db"
(cd "$work"; node --input-type=module <<'JS'
import {openDb} from './src/db.js';
import {initCloud} from './src/account-cloud.js';
import './src/app.js';
const db=openDb('trial.db');
initCloud(db);
if(db.prepare('pragma integrity_check').get().integrity_check!=='ok'||db.prepare('pragma foreign_key_check').get())throw Error('Migration failed');
db.close();
JS
)
echo 'Trial migration OK'
if systemctl is-active --quiet isp-backup.service; then echo 'Backup active. Retry later.'; exit 1; fi
recover(){
 trap - ERR INT TERM HUP
 set -e
 echo "Update interrupted. Recovery: $work"
 systemctl stop isp-server
 if test -d "$work/previous"; then
   if test -d src; then mv src "$work/failed-src"; fi
   mv "$work/previous" src
 fi
 if test -f "$work/starting"; then
   for suffix in '' -wal -shm -journal; do
     if test -e "$db$suffix"; then mv "$db$suffix" "$work/attempt.db$suffix"; fi
   done
   install -o isp -g isp -m 600 "$work/before.db" "$db"
 fi
 systemctl start isp-server
 echo 'Previous service restarted. Verify health and reconcile any writes in attempt.db.'
 exit 1
}
trap recover ERR INT TERM HUP
systemctl stop isp-server
snapshot "$work/before.db"
mv src "$work/previous"
mv "$work/src" src
touch "$work/starting"
systemctl start isp-server
for i in {1..20}; do
 sleep 1
 if health 2>/dev/null; then
   trap - ERR INT TERM HUP
   echo "UPDATE OK $rev"
   curl -fsS --max-time 5 http://127.0.0.1:8080/health
   echo
   exit 0
 fi
done
recover
