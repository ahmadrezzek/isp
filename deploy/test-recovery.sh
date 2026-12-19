#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
bash deploy/stage-clean.sh "$tmp/root"
if bash deploy/stage-clean.sh "$tmp/root"; then exit 1; fi
cp deploy/verify-backup.mjs "$tmp/check.mjs"
cd "$tmp/root/opt/isp/server"
export MASTER_KEY=$(node -p "require('crypto').randomBytes(32).toString('hex')")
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
node "$tmp/check.mjs" "$tmp"
if MASTER_KEY=$(printf '%064d' 0) node "$tmp/check.mjs" "$tmp" 2>/dev/null; then exit 1; fi
test -z "$(find "$tmp" -name 'aram-check-*' -print -quit)"
echo 'Wrong key rejected. Temporary files removed.'
