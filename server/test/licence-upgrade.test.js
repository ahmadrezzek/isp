import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {DatabaseSync} from 'node:sqlite';
import {openDb} from '../src/db.js';
import {activate,extend,expiredAccount,deadline} from '../src/slots.js';

function fixture(t) {
  const dir=mkdtempSync(join(tmpdir(),'upgrade-'));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  const path=join(dir,'db');
  const db=openDb(path);
  db.exec(`
    INSERT INTO accounts(id,email,phone,password_hash,created_at,activated_at)
      VALUES(1,'test@example.invalid','123','fixture','2025-01-01','2025-01-01');
    INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen)
      VALUES(1,'phone','device','fixture','2025-01-01','2025-01-01');
    CREATE TABLE licenses(account_id INTEGER, note TEXT);
    INSERT INTO licenses VALUES(1,'retain');
    DROP TABLE licences;
    CREATE TABLE licences(id INTEGER PRIMARY KEY AUTOINCREMENT,
      account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
      serial TEXT UNIQUE NOT NULL,plan TEXT,status TEXT,starts_at TEXT,
      expires_at TEXT,created_at TEXT,pending_days INTEGER DEFAULT 0);
    INSERT INTO licences VALUES(5,1,'R1','paid','pending','','','2025-01-01',12);
    CREATE INDEX old_plan ON licences(plan);
    UPDATE sqlite_sequence SET seq=50 WHERE name='licences';
  `);
  db.close();
  return path;
}

test('upgrade twice preserves old grants, devices, pending renewal and sequence',t=>{
  const path=fixture(t);
  openDb(path).close();
  const db=openDb(path);
  try {
    assert.equal(db.prepare('SELECT note FROM licenses').get().note,'retain');
    assert.equal(db.prepare('SELECT token_hash FROM devices').get().token_hash,'fixture');
    assert.equal(db.prepare("SELECT seq FROM sqlite_sequence WHERE name='licences'").get().seq,50);
    assert.ok(db.prepare("SELECT 1 FROM sqlite_master WHERE name='old_plan'").get());
    assert.equal(extend(db,5,3).pending_days,15);
    activate(db,{account_id:1,serial:'R1'},'2026-01-01T00:00:00.000Z');
    const row=db.prepare('SELECT * FROM licences WHERE id=5').get();
    assert.equal(row.expires_at,'2026-01-16T00:00:00.000Z');
    assert.equal(deadline({...row,plan:'demo3'}),Date.parse(row.expires_at));
    const end=Date.parse('2026-01-19T00:00:00Z');
    assert.equal(expiredAccount(db,1,end-1),false);
    assert.equal(expiredAccount(db,1,end),true);
    db.exec('UPDATE licences SET serial=NULL');
  } finally { db.close(); }
});

test('late migration failure rolls back the original licence table and allows retry',t=>{
  const path=fixture(t);
  let db=new DatabaseSync(path);
  db.exec("DROP INDEX routers_serial; CREATE TABLE routers_serial(x)");
  db.close();
  assert.throws(()=>openDb(path),/routers_serial/);
  db=new DatabaseSync(path);
  assert.equal(db.prepare("SELECT [notnull] AS required FROM pragma_table_info('licences') WHERE name='serial'").get().required,1);
  assert.equal(db.prepare('SELECT pending_days FROM licences').get().pending_days,12);
  assert.equal(db.prepare("SELECT 1 FROM sqlite_master WHERE name='licences_new'").get(),undefined);
  db.exec('DROP TABLE routers_serial');
  db.close();
  openDb(path).close();
});

test('pre-renewal schema gets zero pending days without changing serial',t=>{
  const path=fixture(t);
  let db=new DatabaseSync(path);
  db.exec("ALTER TABLE licences DROP COLUMN pending_days");
  db.close();
  db=openDb(path);
  try {
    const row=db.prepare('SELECT * FROM licences').get();
    assert.equal(row.pending_days,0);
    assert.equal(row.serial,'R1');
  } finally { db.close(); }
});

test('refuse an unexpected cascading dependency without deleting history',t=>{
  const path=fixture(t);
  let db=new DatabaseSync(path);
  db.exec('CREATE TABLE history(lic INTEGER REFERENCES licences(id) ON DELETE CASCADE); INSERT INTO history VALUES(5)');
  db.close();
  assert.throws(()=>openDb(path),/foreign keys referencing licences/);
  db=new DatabaseSync(path);
  try { assert.equal(db.prepare('SELECT lic FROM history').get().lic,5); }
  finally { db.close(); }
});
