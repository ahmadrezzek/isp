/**
 * Backup round trip: snapshot a live database, encrypt, restore, and compare contents.
 * Run: node --test test/backup.test.js
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readdirSync, readFileSync, rmSync, existsSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { encrypt } from '../src/util.js';
import { openDb } from '../src/db.js';
import { backupDatabase, restoreBackup, prune } from '../src/backup.js';

const KEY = 'c'.repeat(64);

function seed(path) {
  const db = openDb(path);
  db.prepare("INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES ('a@x.com', '963933000001', 'h', 'A', 'N', '2026-11-30T00:00:00Z', '2026-11-30T00:00:00Z')").run();
  return db;
}

test('backup is encrypted, restores to identical data, and leaves no plaintext behind', () => {
  const dir = mkdtempSync(join(tmpdir(), 'bk-'));
  try {
    const dbPath = join(dir, 'live.db');
    const db = seed(dbPath);
    const file = backupDatabase(db, KEY, join(dir, 'bk'));
    db.close();

    const raw = readFileSync(file, 'utf8');
    assert.ok(!raw.includes('SQLite format'), 'backup must not contain plaintext database bytes');
    assert.ok(!raw.includes('a@x.com'), 'backup must not contain plaintext data');
    assert.ok(!readdirSync(join(dir, 'bk')).some((f) => f.startsWith('.tmp')), 'temporary snapshot must be removed');

    const out = join(dir, 'restored.db');
    restoreBackup(KEY, file, out);
    const r = new DatabaseSync(out);
    const row = r.prepare('SELECT email FROM accounts').get();
    r.close();
    assert.equal(row.email, 'a@x.com');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('restore with the wrong key fails', () => {
  const dir = mkdtempSync(join(tmpdir(), 'bk-'));
  try {
    const db = seed(join(dir, 'live.db'));
    const file = backupDatabase(db, KEY, join(dir, 'bk'));
    db.close();
    assert.throws(() => restoreBackup('d'.repeat(64), file, join(dir, 'x.db')));
    assert.equal(existsSync(join(dir, 'x.db')), false);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('restore refuses to overwrite an existing file', () => {
  const dir = mkdtempSync(join(tmpdir(), 'bk-'));
  try {
    const db = seed(join(dir, 'live.db'));
    const file = backupDatabase(db, KEY, join(dir, 'bk'));
    db.close();
    assert.throws(() => restoreBackup(KEY, file, join(dir, 'live.db')), /refusing to overwrite/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('prune keeps only the newest backups', () => {
  const dir = mkdtempSync(join(tmpdir(), 'bk-'));
  try {
    const names = ['20261101-000000', '20261102-000000', '20261103-000000', '20261104-000000'];
    for (const n of names) writeFileSync(join(dir, `server-${n}.db.enc`), 'x');
    const removed = prune(dir, 2);
    assert.equal(removed, 2);
    assert.deepEqual(readdirSync(dir).sort(), ['server-20261103-000000.db.enc', 'server-20261104-000000.db.enc']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('invalid retention preserves snapshots and pruning ignores manual copies', () => {
  const dir = mkdtempSync(join(tmpdir(), 'retention-'));
  try {
    const names = ['server-manual.db.enc','server-20261201-000000.db.enc','server-20261202-000000.db.enc'];
    for (const name of names) writeFileSync(join(dir,name),'original');
    for (const keep of [0,-1,NaN,Infinity,1.5]) {
      assert.throws(() => prune(dir,keep), /BACKUP_KEEP/);
      assert.throws(() => backupDatabase(null,KEY,dir,keep), /BACKUP_KEEP/);
    }
    assert.equal(readdirSync(dir).length,3);
    assert.equal(prune(dir,1),1);
    assert.equal(prune(dir,14),0);
    for (const name of [names[0],names[2]]) assert.equal(readFileSync(join(dir,name),'utf8'),'original');
  } finally { rmSync(dir,{recursive:true,force:true}); }
});

test('failed restores leave no database or staging files and allow retry', () => {
  const dir = mkdtempSync(join(tmpdir(), 'retry-'));
  const out = join(dir,'target.db');
  try {
    const invalid = join(dir,'bad.enc');
    writeFileSync(invalid, encrypt(KEY, Buffer.alloc(0).toString('base64')));
    assert.throws(() => restoreBackup(KEY,invalid,out), /Invalid ISP/);
    assert.equal(existsSync(out),false);
    const db = seed(join(dir,'original.db'));
    const file = backupDatabase(db,KEY,join(dir,'good'));
    db.close();
    writeFileSync(out+'-wal','preserve');
    assert.throws(() => restoreBackup(KEY,file,out), /sidecar/);
    assert.equal(readFileSync(out+'-wal','utf8'),'preserve');
    assert.equal(existsSync(out),false);
    rmSync(out+'-wal');
    restoreBackup(KEY,file,out);
    assert.ok(existsSync(out));
    assert.ok(!readdirSync(dir).some(name=>name.startsWith('.restore-')));
  } finally { rmSync(dir,{recursive:true,force:true}); }
});

test('an invalid snapshot cannot evict the last good backup', () => {
  const dir = mkdtempSync(join(tmpdir(), 'preserve-'));
  const db = new DatabaseSync(':memory:');
  try {
    const old = 'server-20200101-000000.db.enc';
    writeFileSync(join(dir, old), 'previous');
    db.exec('CREATE TABLE accounts(id INTEGER PRIMARY KEY)');
    assert.throws(() => backupDatabase(db, KEY, dir, 1), /Invalid ISP/);
    assert.deepEqual(readdirSync(dir), [old]);
    assert.equal(readFileSync(join(dir, old), 'utf8'), 'previous');
  } finally { db.close(); rmSync(dir, {recursive:true, force:true}); }
});

test('clock regression retains the verified new snapshot and existing recovery points',()=>{
  const dir=mkdtempSync(join(tmpdir(),'clock-backup-'));
  const db=seed(join(dir,'live.db'));
  try{
    const folder=join(dir,'backups');
    const first=backupDatabase(db,KEY,folder,2);
    const future=join(folder,'server-99991231-235959.db.enc');
    writeFileSync(future,readFileSync(first));
    // Force a distinct timestamp for a second local backup, without changing the machine clock.
    rmSync(first);
    const latest=backupDatabase(db,KEY,folder,1);
    assert.ok(existsSync(latest));
    assert.ok(existsSync(future));
    assert.equal(readdirSync(folder).length,2);
    restoreBackup(KEY,latest,join(dir,'restored.db'));
  }finally{db.close();rmSync(dir,{recursive:true,force:true});}
});
