#!/usr/bin/env bash
# Standard installed layout only. No service restart, no private recovery key.
set -euo pipefail
umask 077
: "${RECIPIENT_FPR:?}"
keep=${FULL_KEEP:-7}
[[ $EUID == 0 && $RECIPIENT_FPR =~ ^[A-Fa-f0-9]{40}$ && $keep =~ ^[1-9][0-9]{0,3}$ ]] || exit 64
base=/var/lib/aram-full
export GNUPGHOME=/etc/aram-full/gnupg
tools=$(dirname "$(realpath "$0")")
cd "$base"
[[ $(stat -c '%u:%a' .) == 0:700 ]] || exit 64
exec 9>.lock
flock -n 9 || exit 75
work=$(mktemp -d .stage.XXXXXXXX)
work=$(realpath "$work")
dbdir=
trap 'rm -rf -- "$work"; if [[ -n $dbdir ]]; then rm -rf -- "$dbdir"; fi' EXIT
trap 'exit 143' TERM INT HUP
dbdir=$(mktemp -d /run/aram-db.XXXXXXXX)
chown isp:isp "$dbdir"
snap=$work/snapshot
mkdir -m700 "$snap"
mkdir -p "$snap"/{etc/isp,etc/wireguard,opt/isp/data,opt/isp/backups}
paths=(etc/isp/server.env etc/wireguard/wg-isp.conf opt/isp/data/{licence-signing.pem,apk,router-backups})
# The tutorial directory is created on the first upload, including on upgraded hosts.
if [[ -d /opt/isp/data/videos ]]; then paths+=(opt/isp/data/videos); fi
inventory() {
  (cd / && find "${paths[@]}" -printf '%p:%D:%i:%s:%T@:%C@:%y\0' | LC_ALL=C sort -z)
}
inventory > "$work/start"
[[ -z $(cd / && find "${paths[@]}" ! -type f ! -type d -print -quit) ]] || exit 65
(cd / && cp -R --no-dereference --parents -- "${paths[@]}" "$snap")
# Compare the file tree across the entire SQLite snapshot and verification window.
run=(systemd-run --wait --pipe --collect -p User=isp -p Group=isp
  -p WorkingDirectory=/opt/isp/server -p EnvironmentFile=/etc/isp/server.env
  -p PrivateNetwork=yes -p NoNewPrivileges=yes -p ProtectSystem=strict
  -p "ReadWritePaths=$dbdir" -p "Environment=RUNTIME_DIRECTORY=$dbdir"
  -p RuntimeMaxSec=900 /usr/bin/node)
"${run[@]}" --input-type=module -e '
import {loadConfig} from "./src/config.js";
import {resolve} from "node:path";
const cfg=loadConfig();
for(const [key,name] of Object.entries({dbPath:"server.db",licenceKeyPath:"licence-signing.pem",apkDir:"apk",routerBackupDir:"router-backups"})){
 if(resolve(cfg[key])!=="/opt/isp/data/"+name) throw Error("Nonstandard path: "+key);
}'
"${run[@]}" src/backup.js backup "$dbdir"
"${run[@]}" verify-backup.mjs "$dbdir" --verify-files
inventory > "$work/end"
cmp "$work/start" "$work/end"
# Fail if the first upload created the directory during the snapshot.
if [[ -d /opt/isp/data/videos ]]; then test -d "$snap/opt/isp/data/videos"; fi
cp -P "$dbdir"/server-*.db.enc "$snap/opt/isp/backups/"
id=$(date -u +aram-%Y%m%d-%H%M%S)
mkdir "$work/$id"
bash "$tools/bundle-recovery.sh" "$snap" "$work/$id/recovery.gpg" "$RECIPIENT_FPR"
(cd "$work/$id" && sha256sum recovery.gpg > SHA256SUMS && sha256sum -c SHA256SUMS)
publish() {
  local dest=$1
  [[ ! -e $base/$id && ! -L $base/$id ]] || return 1
  sync -f "$dest"
  mv -Tn "$dest" "$base/$id"
  [[ ! -e $dest ]]
  sync -f "$base"
}
publish "$work/$id"
# An optional dedicated mounted volume receives only the encrypted pair.
if [[ -n ${FULL_MOUNT:-} ]]; then
  [[ $FULL_MOUNT == /* && -d $FULL_MOUNT ]] && mountpoint -q "$FULL_MOUNT" || exit 69
  remote=$(mktemp -d "$FULL_MOUNT/.partial.XXXXXXXX")
  trap 'rm -rf -- "$work" "$dbdir" "$remote"' EXIT
  cp "$id"/{SHA256SUMS,recovery.gpg} "$remote/"
  (cd "$remote" && sha256sum -c SHA256SUMS)
  sync -f "$remote"
  mv -Tn "$remote" "$FULL_MOUNT/$id"
  [[ ! -e $remote ]]
fi
python3 - "$id" "$keep" <<'PY'
import pathlib, re, sys
current, keep = sys.argv[1:]
items = sorted(p for p in pathlib.Path('.').iterdir()
               if re.fullmatch(r'aram-\d{8}-\d{6}', p.name)
               and not p.is_symlink() and p.is_dir())
if items[-1].name != current:
    raise SystemExit("Clock regression: skipping retention")
for path in items[:-int(keep)]:
    if {p.name for p in path.iterdir()} == {'SHA256SUMS','recovery.gpg'}:
        for file in path.iterdir():
            file.unlink()
        path.rmdir()
PY
echo "Full backup ready: $id"
