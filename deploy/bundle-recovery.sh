#!/usr/bin/env bash
# Offline recovery bundle from an explicitly prepared, consistent snapshot.
# Never read the live root. Encryption recipient must be independently backed up.
set -euo pipefail
umask 077
[[ $# == 3 ]] || { echo 'Usage: bundle-recovery.sh SNAPSHOT OUTPUT.gpg RECIPIENT' >&2; exit 64; }
src=$(realpath -e -- "$1")
out=$(realpath -m -- "$2")
[[ "$src" != / && "$out" == *.gpg && "$out" != "$src" && "$out" != "$src/"* && ! -e "$out" && ! -L "$out" ]] || exit 64
# The snapshot is a private directory prepared offline by the operator.
[[ $(stat -c '%a' "$src") == 700 ]] || { echo 'Snapshot must have mode 700' >&2; exit 64; }
for p in etc/isp/server.env etc/wireguard/wg-isp.conf opt/isp/data/licence-signing.pem; do
  [[ -f "$src/$p" && ! -L "$src/$p" && -s "$src/$p" ]] || { echo "Missing required snapshot file: $p" >&2; exit 65; }
done
for p in opt/isp/data/apk opt/isp/data/router-backups opt/isp/backups; do
  [[ -d "$src/$p" && ! -L "$src/$p" ]] || exit 65
done
[[ -n $(find "$src/opt/isp/backups" -maxdepth 1 -type f -name 'server-*.db.enc' -print -quit) ]] || exit 65
[[ -z $(find "$src" ! -type f ! -type d -print -quit) ]] || { echo 'Snapshot contains unsupported file types' >&2; exit 65; }
[[ ! -e "$src/opt/isp/data/server.db" && ! -e "$src/opt/isp/data/server.db-wal" && ! -e "$src/opt/isp/data/server.db-shm" ]] || { echo 'Use encrypted database backup, not live SQLite files' >&2; exit 65; }
tmp=$(mktemp -- "$(dirname "$out")/.aram-bundle.XXXXXXXX")
trap 'rm -f -- "$tmp"' EXIT
# Stream directly into GPG; no intermediate plaintext archive.
tar -C "$src" -cf - . | gpg --batch --no-tty --trust-model always --recipient "$3" --encrypt --output - > "$tmp"
# Publish without overwriting an existing destination, even on concurrent runs.
ln -- "$tmp" "$out"
echo 'Encrypted recovery bundle created.'
