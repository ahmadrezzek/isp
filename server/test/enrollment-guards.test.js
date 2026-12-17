import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {enrollmentGuards} from '../src/enrollment-guards.js';
import {createVersions} from '../src/script-versions.js';
import {schedulerSpecs} from '../src/routeros-script.js';
import {createSetupCenter} from '../src/setup-center.js';

function fixture(){
  const db=new DatabaseSync(':memory:');
  db.exec(`PRAGMA foreign_keys=ON;
    CREATE TABLE accounts(id INTEGER PRIMARY KEY);
    INSERT INTO accounts VALUES(10),(20);
    CREATE TABLE routers(id INTEGER PRIMARY KEY, account_id INTEGER,public_key TEXT,enrolled_at TEXT,name TEXT);
    INSERT INTO routers VALUES(1,10,'first',1,'a'),(2,20,'second',1,'b'),(3,10,NULL,NULL,'c');`);
  return db;
}
test('TLS binding requires ownership, matching tunnel key, rejects duplicates and silent rotation',()=>{
  const db=fixture(), g=enrollmentGuards(db);
  const b={key:'first',fingerprint:'f'.repeat(64)};
  assert.equal(g.check(20,1,b),404);
  assert.equal(g.check(10,1,{...b,key:'bad'}),409);
  assert.equal(g.check(10,1,{...b,fingerprint:'invalid'}),400);
  assert.equal(g.check(10,3,{...b,key:'',checkOnly:true}),200);
  assert.equal(g.check(10,3,{...b,key:''}),400);
  assert.equal(g.check(10,1,b),200);
  assert.equal(g.check(10,1,b),200);
  assert.equal(g.check(10,1,{...b,fingerprint:'a'.repeat(64)}),409);
  assert.equal(g.check(20,2,{...b,key:'second'}),409);
  assert.equal(g.check(10,3,{...b,key:'',checkOnly:true}),409);
  assert.notEqual(db.prepare('SELECT digest FROM router_tls_binding').get().digest,b.fingerprint);
  db.exec('DELETE FROM routers WHERE id=1');
  assert.equal(g.check(20,2,{...b,key:'second'}),200);
  db.close();
});
test('existing drafts retain defaults and edited heartbeat is identical for install and repair',()=>{
  const db=fixture(),v=createVersions(db);
  assert.equal(v.active(1).beat,'1m');
  assert.equal(v.active(1).keepalive,'25s');
  const b={action:'draft',generation:1,poll:'30m',binary:'1d',beat:'30s',keepalive:'15s'};
  assert.equal(v.change({...b,beat:'10s'}),null);
  assert.equal(v.change({...b,keepalive:'5s; unexpected'}),null);
  const {id}=v.change(b);
  const {script}=v.change({action:'preview',id,generation:1});
  assert.match(script,/aramtek-heartbeat" interval=30s/);
  assert.match(script,/persistent-keepalive=15s /);
  v.change({action:'publish',generation:1,id});
  assert.equal(v.issue({id:1,public_key:'first'},'first').beat,'1m');
  assert.equal(v.issue({id:3},'third').id,id);
  v.confirm(3,'third');
  const specs=schedulerSpecs('https://example.invalid',3,'10.99.0.1',8080,v.active(3));
  assert.equal(specs[0].interval,'30s');
  assert.equal(specs[3].interval,'10s');
  db.close();
});
test('setup reasons remain constrained and associated with the account',()=>{
  const db=fixture(),center=createSetupCenter(db);
  const b={run:'b'.repeat(32),revision:1,mode:0,stage:'Connect',state:'Failed'};
  let seq=0;
  for(const reason of ['network','wgkey','wgport','tlsconflict','rest','signature','existing','licence','dns'])
    assert.equal(center.record(10,{...b,seq:++seq,reason}),200);
  assert.equal(center.record(10,{...b,seq:++seq,reason:'raw secret text'}),400);
  assert.equal(center.report().events.length,9);
  db.close();
});
