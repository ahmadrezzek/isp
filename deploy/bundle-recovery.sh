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
[[ -n $(find "$src/opt/isp/backups" -maxdepth 1 -type f -size +0c -name 'server-*.db.enc' -print -quit) ]] || exit 65
[[ -z $(find "$src" ! -type f ! -type d -print -quit) ]] || { echo 'Snapshot contains unsupported file types' >&2; exit 65; }
[[ ! -e "$src/opt/isp/data/server.db" && ! -e "$src/opt/isp/data/server.db-wal" && ! -e "$src/opt/isp/data/server.db-shm" ]] || { echo 'Use encrypted database backup, not live SQLite files' >&2; exit 65; }
tmp=$(mktemp -- "$(dirname "$out")/.aram-bundle.XXXXXXXX")
trap 'rm -f -- "$tmp"' EXIT
meta=$(mktemp -d -- "$(dirname "$out")/.aram-meta.XXXXXXXX")
trap 'rm -f -- "$tmp"; rm -rf -- "$meta"' EXIT
[[ ! -e "$src/.recovery-sha256.json" ]] || exit 65
python3 - "$src" > "$meta/.recovery-sha256.json" <<'PY'
import hashlib, json, sys
from pathlib import Path
root = Path(sys.argv[1])
hashes = {}
for path in root.rglob("*"):
    if path.is_file():
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            while chunk := stream.read(1048576):
                digest.update(chunk)
        hashes[str(path.relative_to(root))] = digest.hexdigest()
json.dump(hashes, sys.stdout, sort_keys=True)
PY
# Stream directly into GPG; no intermediate plaintext archive.
tar -C "$src" --hard-dereference -cf - . -C "$meta" .recovery-sha256.json | gpg --batch --no-tty --trust-model always --recipient "$3" --encrypt --output - > "$tmp"
# Publish without overwriting an existing destination, even on concurrent runs.
ln -T -- "$tmp" "$out"
echo 'Encrypted recovery bundle created.'
