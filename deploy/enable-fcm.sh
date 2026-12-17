#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
[[ $EUID == 0 && $# == 1 ]] || { echo 'sudo bash deploy/enable-fcm.sh "$HOME/firebase.json"'; exit 2; }
test -s /opt/isp/server/src/push.js
systemctl is-active --quiet isp-server
key=/etc/isp/firebase.json
drop=/etc/systemd/system/isp-server.service.d/70-aram-fcm.conf
sourcefile=$(realpath "$1")
test -s "$sourcefile"
test "$sourcefile" != "$key"
node --input-type=module - "$sourcefile" <<'JS'
import {googleSender} from '/opt/isp/server/src/push.js';
import {readFileSync} from 'node:fs';
import {createPrivateKey} from 'node:crypto';
try{
  googleSender(process.argv[2]);
  const data=JSON.parse(readFileSync(process.argv[2],'utf8'));
  if(createPrivateKey(data.private_key).asymmetricKeyType!=='rsa')throw Error();
  console.log('Firebase project:',data.project_id);
}catch{console.error('Invalid service account JSON');process.exit(1)}
JS
backup=$(mktemp -d /root/aram-fcm-XXXXXXXX)
[[ ! -e $key ]] || cp -a "$key" "$backup/key"
[[ ! -e $drop ]] || cp -a "$drop" "$backup/drop"
rollback(){
  trap - ERR
  if [[ -f $backup/key ]]; then cp -a "$backup/key" "$key";else rm -f -- "$key";fi
  if [[ -f $backup/drop ]]; then cp -a "$backup/drop" "$drop";else rm -f -- "$drop";fi
  systemctl daemon-reload
  systemctl restart isp-server
  exit 1
}
trap rollback ERR
install -d -m755 "$(dirname "$drop")"
install -o root -g root -m600 "$sourcefile" "$key"
cat >"$drop" <<'UNIT'
[Service]
LoadCredential=firebase.json:/etc/isp/firebase.json
Environment=ARAM_FCM=1
UNIT
systemctl daemon-reload
systemctl restart isp-server
curl -fsS --retry 8 --retry-connrefused --retry-delay 1 --max-time 5 http://10.99.0.1:8080/health | python3 -c 'import sys,json;assert json.load(sys.stdin)["database"]=="ok"'
trap - ERR
echo "Service restarted. Check Firebase status and send a test from the owner page. Backup: $backup"
