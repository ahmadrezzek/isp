#!/usr/bin/env bash
# Build a new offline staging directory only. Never target the live root.
set -euo pipefail
[[ $# == 1 && "$1" == /* && ! -e "$1" && ! -L "$1" ]] || { echo 'Use a new absolute directory' >&2; exit 64; }
umask 022
mkdir -m700 -- "$1"
root=$(realpath "$1")
cd "$(dirname "$0")/.."
server="$root/opt/isp/server"
units="$root/etc/systemd/system"
hub="$root/usr/local/lib/aram-wg"
install -d "$server" "$units" "$hub"
install -d -m700 "$root/etc/isp" "$root/opt/isp/data/"{apk,router-backups} "$root/opt/isp/backups"
revision=$(git rev-parse HEAD)
snapshot=$(mktemp -d)
trap 'rm -rf -- "$snapshot"' EXIT
git archive "$revision" server/src server/package.json deploy | tar -x -C "$snapshot"
cp -a "$snapshot/server/." "$server/"
cd "$snapshot"
install -m644 deploy/{isp-server.service,isp-backup.service,isp-backup.timer,aram-wg.service} "$units/"
install -m644 deploy/hub.py "$hub/"
install -m755 deploy/stop.sh "$hub/"
install -m600 deploy/server.env.example "$root/etc/isp/"
install -m644 deploy/verify-backup.mjs "$server/verify-backup.mjs"
install -d "$root/examples"
install -m644 deploy/{70-aram-fcm.conf,Caddyfile} "$root/examples/"
echo 'Staged only. No configuration, secrets, data or service activation.'
