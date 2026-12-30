import {test} from 'node:test';
import assert from 'node:assert/strict';
import {openDb} from '../src/db.js';
import {createApp} from '../src/app.js';
import {loadConfig} from '../src/config.js';
import {NoneAdapter} from '../src/wg.js';
import {sha256} from '../src/util.js';
import {removals} from '../src/removal.js';

const secret='a'.repeat(64);
const b={serial:'AA0011',key:'test-key',proof:'router-token',secret_hash:sha256(secret),scope:'router',owner:1,protocol:2,generation:sha256(sha256(secret))};
function fixture(t) {
  const db=openDb(':memory:');
  t.after(()=>db.close());
  db.prepare("INSERT INTO accounts(email,phone,password_hash,created_at,activated_at) VALUES('user@test.com','055','x','today','today')").run();
  db.prepare("INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen) VALUES(1,'c','d',?,'today','today')").run(sha256('user'));
  db.prepare("INSERT INTO routers(account_id,name,tunnel_index,tunnel_ip,public_key,created_at,serial,router_token_hash) VALUES(1,'r',2,'10.99.0.2',?,'today',?,?)").run(b.key,b.serial,sha256(b.proof));
  db.prepare("INSERT INTO owners(email,password_hash,totp_secret_enc,created_at) VALUES('admin@test.com','x','x','today')").run();
  db.prepare("INSERT INTO owner_sessions(owner_id,token_hash,created_at,expires_at) VALUES(1,?,'today','2099-01-01')").run(sha256('owner'));
  return db;
}
test('a grant requires the correct tenant, key, serial and heartbeat proof',t=>{
  const m=removals(fixture(t));
  assert.equal(m.grant(1,2,b),false);
  for(const k of ['key','serial','proof','scope']) assert.equal(m.grant(1,1,{...b,[k]:'wrong'}),false);
  assert.equal(m.beat(1,secret,'poll'),null);
});
test('cancel, revoke, expiry, identity rotation and replay',t=>{
  const db=fixture(t),m=removals(db);
  assert.ok(m.grant(1,1,b));
  assert.equal(m.queue(1,'a',b),false);
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.equal(m.queue(1,'a',{...b,scope:'account'}),false);
  assert.ok(m.queue(1,'a',b));
  assert.ok(m.queue(1,'a',{...b,cancel:true}));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',b));
  db.exec('UPDATE removal_grant SET expires=1');
  assert.equal(m.beat(1,secret,'poll'),'expired');
  assert.ok(m.grant(1,1,{...b,scope:'revoke'}));
  assert.equal(m.beat(1,secret,'poll'),null);
  assert.ok(m.grant(1,1,b));
  db.exec("UPDATE routers SET public_key='new'");
  assert.equal(m.beat(1,secret,'poll'),null);
});
for(const scope of ['router','account','failed']) test('HTTP removal '+scope, async t=>{
  const db=fixture(t);
  const cfg=loadConfig({},{masterKey:'e'.repeat(64),dbPath:':memory:',licenceKeyPath:':memory:'});
  const server=createApp(db,cfg,new NoneAdapter());
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  try {
    async function send(path,body,headers) {
      const res=await fetch('http://127.0.0.1:'+server.address().port+path,{method:'POST',headers:{'Content-Type':'application/json',...headers},body:JSON.stringify(body)});
      return [res.status,await res.text()];
    }
    const grant={...b,scope:scope==='failed'?'router':scope};
    const beat=phase=>send('/routers/1/heartbeat/removal',{phase},{Authorization:'Bearer '+secret});
    const queue=(email,headers={Cookie:'owner_sid=owner'})=>send('/owner/api/routers/1/removal',{serial:b.serial,owner:1,scope:grant.scope,email,generation:b.generation},headers);
    assert.equal((await send('/routers/1/removal-grant',grant,{Authorization:'Bearer user'}))[0],200);
    assert.equal((await beat('done'))[0],403);
    assert.deepEqual(await beat('poll'),[200,'idle']);
    assert.equal((await queue('user@test.com',{}))[0],401);
    if(scope==='account') assert.equal((await queue('wrong'))[0],409);
    assert.equal((await queue('user@test.com'))[0],200);
    assert.deepEqual(await beat('poll'),[200,'remove-'+grant.scope]);
    assert.deepEqual(await beat('poll'),[200,'idle']);
    assert.deepEqual(await beat(scope==='failed'?'failed':'done'),[200,'accepted']);
    await new Promise(r=>setTimeout(r,30));
    assert.equal(db.prepare('SELECT COUNT(*) n FROM accounts').get().n,scope==='account'?0:1);
    assert.equal(db.prepare('SELECT COUNT(*) n FROM routers').get().n,scope==='failed'?1:0);
    if(scope==='failed') assert.equal(removals(db).status(1).state,'review');
  } finally {await new Promise(resolve=>server.close(resolve));}
});
test('local changes invalidate pending approval without deleting anything',t=>{
  const db=fixture(t), m=removals(db);
  assert.ok(m.grant(1,1,b));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',b));
  assert.equal(m.beat(1,secret,'changed'),'expired');
  assert.equal(m.status(1).state,'changed');
  assert.equal(m.beat(1,secret,'done'),null);
  assert.equal(db.prepare('SELECT COUNT(*) n FROM routers').get().n,1);
});

test('stale confirmation, lost scheduler contact and expired request cannot start removal',t=>{
  const db=fixture(t),m=removals(db);
  assert.ok(m.grant(1,1,b));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.equal(m.queue(1,'a',{...b,generation:'stale'}),false);
  db.exec('UPDATE removal_grant SET seen=1');
  assert.equal(m.queue(1,'a',b),false);
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',b));
  db.exec('UPDATE removal_grant SET touched=1');
  assert.equal(m.beat(1,secret,'poll'),'expired');
  assert.equal(m.beat(1,secret,'done'),null);
});
test('account changes and disabled accounts invalidate pending remote cleanup',t=>{
  const db=fixture(t),m=removals(db);
  const grant={...b,scope:'account',email:'user@test.com'};
  assert.ok(m.grant(1,1,grant));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',grant));
  db.exec("UPDATE accounts SET email='different@test.com' WHERE id=1");
  assert.equal(m.beat(1,secret,'poll'),'expired');
  assert.ok(m.grant(1,1,b));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',b));
  db.exec('UPDATE accounts SET disabled=1 WHERE id=1');
  assert.equal(m.beat(1,secret,'poll'),'expired');
  assert.equal(m.beat(1,secret,'done'),null);
  assert.equal(db.prepare('SELECT COUNT(*) n FROM routers').get().n,1);
});
test('outstanding removal after restart requires review and cannot be replayed',t=>{
  const db=fixture(t),m=removals(db);
  assert.ok(m.grant(1,1,b));
  assert.equal(m.beat(1,secret,'poll'),'idle');
  assert.ok(m.queue(1,'a',b));
  assert.equal(m.beat(1,secret,'poll'),'remove-router');
  m.recoverInterrupted();
  assert.equal(m.status(1).state,'review');
  assert.equal(m.beat(1,secret,'done'),'accepted');
  assert.equal(m.claim(1),null);
});
