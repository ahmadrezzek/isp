/**
 * Encrypted nightly backup of the server database.
 *
 * backup:  VACUUM INTO a consistent snapshot (safe while the server is writing),
 *          encrypt it with MASTER_KEY (AES-256-GCM), write it with mode 600, keep the newest N.
 * restore: decrypt a backup file back into a database file.
 *
 * CLI:
 *   node src/backup.js backup  <dir>
 *   node src/backup.js restore <backup.enc> <out.db>
 *
 * Note: the whole file is held in memory. Fine while the database is small;
 * switch to streamed encryption before it grows past a few hundred MB.
 */
import { DatabaseSync } from 'node:sqlite';
import { readFileSync, writeFileSync, mkdirSync, readdirSync, rmSync, statSync, mkdtempSync, linkSync, lstatSync, existsSync, openSync, fsyncSync, closeSync } from 'node:fs';
import { basename, dirname, join } from 'node:path';
import { encrypt, decrypt } from './util.js';

const PREFIX = 'server-';
const SUFFIX = '.db.enc';

function stamp(date = new Date()) {
  return date.toISOString().replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-'); // 20261130-232500
}

function validateKeep(keep) {
  if (!Number.isSafeInteger(keep) || keep < 1) throw new RangeError('Invalid BACKUP_KEEP');
}

function syncDirectory(path){
  const fd=openSync(path,'r');
  try{fsyncSync(fd);}finally{closeSync(fd);}
}
function orderedBackups(dir){
  return readdirSync(dir,{withFileTypes:true})
    .filter(f=>f.isFile()&&/^server-\d{8}-\d{6}\.db\.enc$/.test(f.name))
    .map(f=>f.name).sort();
}

/** Write an encrypted snapshot of the database into dir. Returns the file path. */
export function backupDatabase(db, masterKeyHex, dir, keep = 14) {
  validateKeep(keep);
  mkdirSync(dir, { recursive: true });
  const stage = mkdtempSync(join(dir, '.backup-'));
  const tmp = join(stage, 'snapshot.db');
  try {
    db.exec(`VACUUM INTO '${tmp.replace(/'/g, "''")}'`);
    const packed = encrypt(masterKeyHex, readFileSync(tmp).toString('base64'));
    const out = join(dir, `${PREFIX}${stamp()}${SUFFIX}`);
    const pending = join(stage, 'pending');
    writeFileSync(pending, packed, { mode: 0o600, flag: 'wx', flush: true });
    // Exercise the actual restore path before publishing or rotating any previous files.
    rmSync(tmp);
    restoreBackup(masterKeyHex, pending, join(stage, 'roundtrip.db'));
    linkSync(pending, out); // never replace another backup stamped in the same second
    syncDirectory(dir);
    // A regressed clock must not cause the newly verified backup or older
    // recovery points to be deleted as if this were the newest snapshot.
    if(orderedBackups(dir).at(-1)===basename(out))prune(dir,keep);
    else console.warn('Backup clock regression: retention skipped');
    return out;
  } finally {
    rmSync(stage, { recursive: true, force: true });
  }
}

/** Keep only the newest `keep` backup files. */
export function prune(dir, keep) {
  validateKeep(keep);
  const files=orderedBackups(dir);
  for (const f of files.slice(0,Math.max(0,files.length-keep)))rmSync(join(dir,f));
  if(files.length>keep)syncDirectory(dir);
  return Math.max(0, files.length - keep);
}

/** Decrypt a backup file into a database file. Refuses to overwrite an existing file. */
export function restoreBackup(masterKeyHex, encPath, outPath) {
  if (existsSync(outPath)) throw new Error(`refusing to overwrite ${outPath}`);
  const plain = Buffer.from(decrypt(masterKeyHex, readFileSync(encPath, 'utf8')), 'base64');
  const stage = mkdtempSync(join(dirname(outPath), '.restore-'));
  const pending = join(stage, 'verified.db');
  try {
    writeFileSync(pending, plain, { mode: 0o600, flag: 'wx', flush: true });
    const check = new DatabaseSync(pending, { readOnly: true });
    try {
      if (check.prepare('PRAGMA integrity_check').get().integrity_check !== 'ok' ||
          check.prepare('PRAGMA foreign_key_check').get() ||
          check.prepare("SELECT count(*) AS n FROM sqlite_master WHERE type='table' AND name IN ('accounts','routers','licences','devices')").get().n !== 4) {
        throw new Error('Invalid ISP database');
      }
    } finally { check.close(); }
    for (const suffix of ['-wal','-shm','-journal']) {
      if (lstatSync(outPath + suffix, {throwIfNoEntry:false})) throw new Error('Existing SQLite sidecar');
    }
    linkSync(pending, outPath);
    syncDirectory(dirname(outPath));
    return outPath;
  } finally {
    rmSync(stage, { recursive:true, force:true });
  }
}

// ---- CLI ---------------------------------------------------------------------------

if (process.argv[1] && process.argv[1].endsWith('backup.js')) {
  const [cmd, a, b] = process.argv.slice(2);
  const { loadConfig } = await import('./config.js');
  const cfg = loadConfig();
  if (cmd === 'backup') {
    const db = new DatabaseSync(cfg.dbPath, {readOnly:true});
    const out = backupDatabase(db, cfg.masterKey, a, Number(process.env.BACKUP_KEEP ?? 14));
    db.close();
    console.log(`backup written: ${out} (${statSync(out).size} bytes)`);
  } else if (cmd === 'restore') {
    console.log(`restored to: ${restoreBackup(cfg.masterKey, a, b)}`);
  } else {
    console.error('usage: backup.js backup <dir> | restore <backup.enc> <out.db>');
    process.exit(2);
  }
}
