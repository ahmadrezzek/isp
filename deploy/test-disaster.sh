#!/usr/bin/env bash
# CI only. The destination is a disposable Ubuntu runner.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]] || exit 64
cd "$(dirname "$0")/.."
umask 077
tmp=$(mktemp -d)
export GNUPGHOME="$tmp/gpg"
trap 'gpgconf --kill gpg-agent || true; rm -rf -- "$tmp"' EXIT
src="$tmp/source"
mkdir -p "$GNUPGHOME" "$src"/{etc/isp,etc/wireguard,opt/isp/data/apk,opt/isp/data/router-backups,opt/isp/backups}
gpg --batch --passphrase '' --quick-generate-key 'Drill <drill@example.invalid>' rsa2048 encr 1d
printf 'NODE_ENV=production\nMASTER_KEY=%s\nADMIN_KEY=%s\nDB_PATH=/opt/isp/data/server.db\nLICENCE_KEY_PATH=/opt/isp/data/licence-signing.pem\nAPK_DIR=/opt/isp/data/apk\nROUTER_BACKUP_DIR=/opt/isp/data/router-backups\nWG_ADAPTER=none\nHOST=127.0.0.1\nPORT=18080\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > "$src/etc/isp/server.env"
printf '[Interface]\nPrivateKey = %s\n' "$(wg genkey)" > "$src/etc/wireguard/wg-isp.conf"
awk '/^PrivateKey/ {print $3}' "$src/etc/wireguard/wg-isp.conf" | wg pubkey > "$tmp/public"
printf 'synthetic APK bytes for recovery only\n' > "$src/opt/isp/data/apk/test.apk"
apk_sha=$(sha256sum "$src/opt/isp/data/apk/test.apk" | cut -d' ' -f1)
apk_name="$apk_sha.apk"
mv "$src/opt/isp/data/apk/test.apk" "$src/opt/isp/data/apk/$apk_name"
echo router > "$src/opt/isp/data/router-backups/test.enc"
(
cd server
node --env-file="$src/etc/isp/server.env" --input-type=module - "$src/opt/isp" > "$tmp/token" <<'JS'
import {openDb} from './src/db.js';
import {readFileSync,readdirSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {backupDatabase} from './src/backup.js';
import {loadSigningKeys,signLicence} from './src/licence.js';
import {createApp} from './src/app.js';
import {loadConfig} from './src/config.js';
import {NoneAdapter} from './src/wg.js';
const root=process.argv[2];
const db=openDb(root+'/original.db');
createApp(db,loadConfig(process.env,{licenceKeyPath:root+'/data/licence-signing.pem',dbPath:root+'/original.db'}),new NoneAdapter());
db.exec(`INSERT INTO accounts(id,email,phone,password_hash,created_at)
 VALUES(1,'fixture@example.invalid','000001','disabled-fixture',CURRENT_TIMESTAMP);
 INSERT INTO routers(account_id,name,tunnel_index,tunnel_ip,created_at,serial)
 VALUES(1,'fixture',7,'10.88.0.7',CURRENT_TIMESTAMP,'TEST-7');
 INSERT INTO licences(account_id,serial,plan,starts_at,expires_at,created_at)
 VALUES(1,'TEST-7','test',CURRENT_TIMESTAMP,'2099-01-01',CURRENT_TIMESTAMP);`);
const apkName=readdirSync(root+'/data/apk').find(name=>name.endsWith('.apk'));
const bytes=readFileSync(root+'/data/apk/'+apkName),digest=createHash('sha256').update(bytes).digest('hex');
if(apkName!==digest+'.apk')throw Error('fixture filename mismatch');
db.prepare(`INSERT INTO app_releases(version_name,version_code,sha256,size,signature,status,uploaded_by,created_at)
  VALUES('drill',118,?,?,'synthetic-recovery','active','fixture',CURRENT_TIMESTAMP)`).run(digest,bytes.length);
const keys=loadSigningKeys(root+'/data/licence-signing.pem');
console.log(signLicence({serial:'TEST-7'},keys.privateKey));
backupDatabase(db,process.env.MASTER_KEY,root+'/backups');
db.close();
process.exit(0);
JS
)
rm -f "$src/opt/isp/original.db"{,-wal,-shm}
bash deploy/bundle-recovery.sh "$src" "$tmp/drill.gpg" drill@example.invalid
rm -rf -- "$src"
sudo bash deploy/install-clean.sh --new-host
dst="$tmp/restored"
bash deploy/restore-bundle.sh "$tmp/drill.gpg" "$dst"
awk '/^PrivateKey/ {print $3}' "$dst/etc/wireguard/wg-isp.conf" | wg pubkey | cmp - "$tmp/public"
sudo install -m600 "$dst/etc/isp/server.env" /etc/isp/server.env
sudo install -m600 "$dst/etc/wireguard/wg-isp.conf" /etc/wireguard/wg-isp.conf
for item in "$dst/opt/isp/"{data/licence-signing.pem,data/apk/"$apk_name",data/router-backups/test.enc,backups/server-*.db.enc}; do
    sudo install -o isp -g isp -m600 "$item" "/opt/isp/${item#"$dst/opt/isp/"}"
done
run=(sudo systemd-run --wait --pipe --collect -p User=isp -p Group=isp
  -p WorkingDirectory=/opt/isp/server -p EnvironmentFile=/etc/isp/server.env
  -p PrivateNetwork=yes -p NoNewPrivileges=yes -p RuntimeMaxSec=60)
backup=$(sudo find /opt/isp/backups -name 'server-*.db.enc' -print -quit)
restore=("${run[@]}" /usr/bin/node verify-backup.mjs /opt/isp/backups --restore-new "$(basename "$backup")")
# Same-sized corrupt APK must fail before the restored DB is installed.
sudo python3 - "/opt/isp/data/apk/$apk_name" <<'PYAPK'
from pathlib import Path
import sys
p=Path(sys.argv[1]); data=bytearray(p.read_bytes()); data[0]^=1; p.write_bytes(data)
PYAPK
if "${restore[@]}"; then exit 1; fi
sudo test ! -e /opt/isp/data/server.db
sudo install -o isp -g isp -m600 "$dst/opt/isp/data/apk/$apk_name" "/opt/isp/data/apk/$apk_name"
"${restore[@]}"
before=$(sudo sha256sum /opt/isp/data/server.db)
if "${restore[@]}"; then exit 1; fi
test "$before" = "$(sudo sha256sum /opt/isp/data/server.db)"
test "$(sudo stat -c '%a %U:%G' /opt/isp/data/server.db)" = '600 isp:isp'
"${run[@]}" /usr/bin/node --input-type=module - "$(cat "$tmp/token")" <<'JS'
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {spawn} from 'node:child_process';
import {setTimeout as delay} from 'node:timers/promises';
import {loadSigningKeys,verifyLicence} from './src/licence.js';
const db=new DatabaseSync(process.env.DB_PATH,{readOnly:true});
assert.equal(db.prepare('PRAGMA integrity_check').get().integrity_check,'ok');
assert.equal(db.prepare('PRAGMA foreign_key_check').all().length,0);
const row=db.prepare(`SELECT r.serial FROM accounts a JOIN routers r ON a.id=r.account_id
 JOIN licences l ON l.account_id=a.id AND l.serial=r.serial WHERE a.email='fixture@example.invalid'
 AND r.tunnel_ip='10.88.0.7' AND l.status='active'`).get();
assert.equal(row.serial,'TEST-7');
db.close();
assert.equal(verifyLicence(process.argv[2],loadSigningKeys(process.env.LICENCE_KEY_PATH).publicKey).serial,row.serial);
const child=spawn(process.execPath,['src/index.js'],{stdio:'inherit'});
try {
  let response;
  for(let i=0;i<50 && child.exitCode===null;i++){
    response=await fetch('http://127.0.0.1:18080/health').catch(()=>null);
    if(response) break;
    await delay(200);
  }
  assert.equal(response?.status,200);
  assert.equal((await response.json()).database,'ok');
  const latest=await fetch('http://127.0.0.1:18080/download/latest.json');
  assert.equal(latest.status,200);
  assert.equal((await latest.json()).version_code,118);
} finally { child.kill('SIGTERM'); }
JS
echo 'Offline disaster recovery drill passed'

# Validate the installed nightly job while the restored service holds WAL open.
sudo systemctl start isp-server.service
trap 'sudo systemctl stop isp-server.service; gpgconf --kill gpg-agent || true; rm -rf -- "$tmp"' EXIT
curl -fsS --retry 8 --retry-connrefused --retry-delay 1 http://127.0.0.1:18080/health
base=/var/lib/aram-full
sudo install -d -m700 "$base" /etc/aram-full/gnupg /usr/local/lib/aram-full
sudo install -m700 deploy/{full-backup,bundle-recovery}.sh /usr/local/lib/aram-full/
sudo install -m644 deploy/aram-full.{service,timer} /etc/systemd/system/
sudo systemctl daemon-reload
fingerprint=$(gpg --with-colons --list-keys | awk -F: '$1=="fpr"{print $10;exit}')
gpg --export "$fingerprint" | sudo gpg --homedir /etc/aram-full/gnupg --batch --import
settings() {
  printf 'RECIPIENT_FPR=%s\nFULL_KEEP=%s\n' "$1" "$2" | sudo tee /etc/aram-full/settings >/dev/null
}
settings "$fingerprint" 1
sudo systemctl start aram-full.service || { sudo journalctl -u aram-full.service -n 40; exit 1; }
first=$(sudo find "$base" -name recovery.gpg)
sudo cat "$first" > "$tmp/automatic.gpg"
bash deploy/restore-bundle.sh "$tmp/automatic.gpg" "$tmp/automatic"
cmp "$tmp/automatic/etc/isp/server.env" "$dst/etc/isp/server.env"
diff -r "$tmp/automatic/opt/isp/data" "$dst/opt/isp/data"
test "$(find "$tmp/automatic/opt/isp/backups" -name '*.db.enc' | wc -l)" = 1
# A broken referenced file may not publish a new full backup or evict the last good one.
sudo python3 - "/opt/isp/data/apk/$apk_name" <<'PYAPK'
from pathlib import Path
import sys
p=Path(sys.argv[1]); data=bytearray(p.read_bytes()); data[-1]^=1; p.write_bytes(data)
PYAPK
if sudo systemctl start aram-full.service; then exit 1; fi
sudo cmp "$first" "$tmp/automatic.gpg"
test "$(sudo find "$base" -name recovery.gpg | wc -l)" = 1
sudo install -o isp -g isp -m600 "$dst/opt/isp/data/apk/$apk_name" "/opt/isp/data/apk/$apk_name"
settings "$fingerprint" 0
if sudo systemctl start aram-full.service; then exit 1; fi
settings 0000000000000000000000000000000000000000 1
if sudo systemctl start aram-full.service; then exit 1; fi
sudo cmp "$first" "$tmp/automatic.gpg"
test -z "$(sudo find "$base" -name '.stage.*')"
settings "$fingerprint" 1
# Pause at the packaging boundary on this disposable runner, then interrupt.
sudo tee /usr/local/lib/aram-full/bundle-recovery.sh >/dev/null <<'PAUSE'
touch /run/aram-ci-paused
sleep 90
PAUSE
sudo systemctl start --no-block aram-full.service
for i in {1..100}; do
  [[ -f /run/aram-ci-paused ]] && break
  sleep 0.2
done
test -f /run/aram-ci-paused
sudo systemctl stop aram-full.service
sudo install -m700 deploy/bundle-recovery.sh /usr/local/lib/aram-full/
sudo cmp "$first" "$tmp/automatic.gpg"
test -z "$(sudo find "$base" -name '.stage.*')"
sudo systemctl reset-failed aram-full.service
sudo mkdir /mnt/aram-ci
sudo mount -t tmpfs -o size=4k tmpfs /mnt/aram-ci
echo FULL_MOUNT=/mnt/aram-ci | sudo tee -a /etc/aram-full/settings >/dev/null
sleep 2
if sudo systemctl start aram-full.service; then exit 1; fi
sudo journalctl -u aram-full.service --no-pager | grep -F 'No space left on device'
sudo cmp "$first" "$tmp/automatic.gpg"
test -z "$(sudo find /mnt/aram-ci -mindepth 1)"
test "$(sudo find "$base" -name recovery.gpg | wc -l)" = 2
sudo mount -o remount,size=16m /mnt/aram-ci
sleep 2
sudo systemctl start aram-full.service
remote=$(sudo find /mnt/aram-ci -name recovery.gpg)
sudo cmp "$remote" "$(sudo find "$base" -name recovery.gpg)"
sudo umount /mnt/aram-ci
sudo test ! -e "$first"
test "$(sudo find "$base" -name recovery.gpg | wc -l)" = 1
sudo systemctl start isp-backup.service
test "$(sudo find /opt/isp/backups -name 'server-*.db.enc' | wc -l)" -eq 2
sudo systemctl stop isp-server.service
test "$(systemctl is-active isp-server.service || true)" = inactive
"${run[@]}" /usr/bin/node verify-backup.mjs
echo 'Installed backup service created a second snapshot'
