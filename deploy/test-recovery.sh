#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

bash deploy/stage-clean.sh "$tmp/root"
status=0
bash deploy/stage-clean.sh "$tmp/root" >"$tmp/stage-error" 2>&1 || status=$?
test "$status" = 64
grep -Fx 'Use a new absolute directory' "$tmp/stage-error"
# A dirty checkout must not change the committed staging inputs.
git clone --quiet --local . "$tmp/checkout"
git -C "$tmp/checkout" checkout --quiet --detach "$(git rev-parse HEAD)"
printf '\n# dirty test marker\n' >> "$tmp/checkout/deploy/hub.py"
printf '\n// dirty test marker\n' >> "$tmp/checkout/server/src/index.js"
bash "$tmp/checkout/deploy/stage-clean.sh" "$tmp/dirty-root"
cmp "$tmp/root/usr/local/lib/aram-wg/hub.py" "$tmp/dirty-root/usr/local/lib/aram-wg/hub.py"
cmp "$tmp/root/opt/isp/server/src/index.js" "$tmp/dirty-root/opt/isp/server/src/index.js"

# Check that the actual paths required by the systemd units exist in the
# staged filesystem. This does not install or start anything on the host.
root="$tmp/root"
for f in \
  opt/isp/server/src/index.js \
  opt/isp/server/src/backup.js \
  opt/isp/server/verify-backup.mjs \
  opt/isp/server/package.json \
  usr/local/lib/aram-wg/hub.py \
  usr/local/lib/aram-wg/stop.sh \
  etc/systemd/system/isp-server.service \
  etc/systemd/system/aram-wg.service \
  etc/systemd/system/isp-backup.service \
  etc/systemd/system/isp-backup.timer \
  etc/isp/server.env.example; do
  test -f "$root/$f" || { echo "Missing staged file: $f" >&2; exit 1; }
done
test -x "$root/usr/local/lib/aram-wg/stop.sh"
test "$(stat -c '%a' "$root/etc/isp")" = 700
test "$(stat -c '%a' "$root/etc/isp/server.env.example")" = 600
test ! -e "$root/etc/isp/server.env"
test ! -e "$root/opt/isp/data/server.db"

cp deploy/verify-backup.mjs "$tmp/check.mjs"
cd "$root/opt/isp/server"
export MASTER_KEY
MASTER_KEY=$(node -p "require('crypto').randomBytes(32).toString('hex')")
export RUNTIME_DIRECTORY="$tmp"
node --input-type=module <<'JS'
import {openDb} from './src/db.js';
import {loadConfig} from './src/config.js';
import {createApp} from './src/app.js';
import {NoneAdapter} from './src/wg.js';
import {backupDatabase} from './src/backup.js';
const db=openDb(':memory:');
createApp(db,loadConfig({},{masterKey:process.env.MASTER_KEY,licenceKeyPath:':memory:',dbPath:':memory:'}),new NoneAdapter());
backupDatabase(db,process.env.MASTER_KEY,process.env.RUNTIME_DIRECTORY);
db.close();
process.exit(0);
JS

# Verify encrypted backup and then test the documented command-line restore.
node "$tmp/check.mjs" "$tmp"
test -z "$(find "$tmp" -name 'aram-check-*' -print -quit)"
touch "$tmp/server-2025-9.db.enc"
status=0
node "$tmp/check.mjs" "$tmp" >"$tmp/name-error" 2>&1 || status=$?
test "$status" != 0
grep -F 'Noncanonical backup filename: server-2025-9.db.enc' "$tmp/name-error"
rm "$tmp/server-2025-9.db.enc"
backup=$(find "$tmp" -maxdepth 1 -type f -name 'server-*.db.enc' -print -quit)
test -n "$backup"
node src/backup.js restore "$backup" "$tmp/restored.db"
test -s "$tmp/restored.db"
# Refuse overwriting a restored database.
if node src/backup.js restore "$backup" "$tmp/restored.db" 2>/dev/null; then
  echo 'ERROR: restore overwrote an existing database' >&2
  exit 1
fi
# Reject a wrong master key without creating a plaintext database.
status=0
MASTER_KEY=$(node -p 'Buffer.from(process.env.MASTER_KEY,"hex").map(x=>x^255).toString("hex")') node "$tmp/check.mjs" "$tmp" >"$tmp/key-error" 2>&1 || status=$?
test "$status" != 0
grep -F 'Unsupported state or unable to authenticate data' "$tmp/key-error"
grep -F 'Decipheriv.final' "$tmp/key-error"
test -z "$(find "$tmp" -name 'aram-check-*' -print -quit)"
echo 'Staged files, CLI restore, wrong key, overwrite guard and cleanup OK.'
