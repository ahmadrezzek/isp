import test from 'node:test';
import assert from 'node:assert/strict';
import {openDb} from '../src/db.js';
import {pushService,googleSender} from '../src/push.js';
import {generateKeyPairSync,randomUUID} from 'node:crypto';
import {mkdtempSync,writeFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

function setup(t,send){
  const db=openDb(':memory:');
  t.after(()=>db.close());
  const sent=[];
  let release=null;
  const p=pushService(db,{masterKey:'b'.repeat(64)},()=>release,send||((token,data)=>{sent.push({token,...data});return 'sent'}));
  for(let i=1;i<=2;i++){
    db.prepare("INSERT INTO accounts(email,phone,password_hash,created_at,activated_at) VALUES(?,?,'p','2024','2024')").run(i+'@example.com',String(i));
    db.prepare("INSERT INTO devices(account_id,name,client_id,token_hash,created_at,last_seen) VALUES(?,'a','a',?,'2024','2024')").run(i,String(i));
    assert.ok(p.register(i,{token:String(i).repeat(50),binding:randomUUID(),build:i}));
  }
  return {db,sent,p,activate:r=>{release=r}};
}

test('private push is isolated, tokens encrypted, broadcast targets all and logout drops pending jobs',async t=>{
  const {db,p,sent}=setup(t);
  assert.ok(!db.prepare('SELECT token FROM push_devices WHERE device=1').get().token.includes('1'.repeat(50)));
  assert.equal(p.queue(1,'direct','private'),1);
  assert.equal(p.queue(null,'announcement','all'),2);
  await p.flush();
  assert.deepEqual(sent.filter(x=>x.token.startsWith('2')).map(x=>x.text),['all']);
  p.queue(1,'support','reply');
  db.exec('DELETE FROM devices WHERE id=1');
  await p.flush();assert.equal(sent.length,3);
  assert.equal(p.status().devices,1);
});

test('new build only, down transitions, repeat down ignored, recovery rearms',async t=>{
  const {p,sent,db,activate}=setup(t);
  db.exec("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,created_at) VALUES(1,'Test','ABC',2,'10.99.0.2','pub','2025')");
  const r=db.prepare('SELECT * FROM routers').get();
  activate({version_code:2,version_name:'2.0'});
  p.scan();p.scan();
  p.watch(r,'S*1,D*2,');p.watch(r,'S*1,D*2,');p.watch(r,'unknown');p.watch(r,'');p.watch(r,'D*2,');
  await p.flush();
  assert.equal(sent.filter(x=>x.kind==='update').length,1);
  assert.equal(sent.filter(x=>x.kind==='watch').length,3);
  assert.ok(sent.every(x=>x.token.startsWith('1')));
});

test('missing heartbeat and expiry reminders are per account and deduplicated',async t=>{
  const {p,sent,db}=setup(t);
  db.exec("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,last_seen,created_at) VALUES(1,'Test','ABC',2,'10.99.0.2','pub',datetime('now','-4 minute'),'2025')");
  db.exec("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(1,'ABC','paid','active','2025-01-01',strftime('%Y-%m-%dT%H:%M:%SZ','now','+2 days','+3 hours'),'2025')");
  const ready=Date.now()+91000;
  t.mock.method(Date,'now',()=>ready);
  p.scan();p.scan();await p.flush();
  assert.deepEqual(sent.map(x=>x.kind).sort(),['licence','router']);
  db.exec("UPDATE licences SET expires_at=strftime('%Y-%m-%dT%H:%M:%SZ','now','+2 hours')");
  p.scan();await p.flush();
  assert.equal(sent.length,3);
  assert.ok(sent.every(x=>x.token.startsWith('1')));
});

test('transient failure retries, invalid registration is removed',async t=>{
  let count=0;
  const {p,db}=setup(t,()=>++count===1?'http_503':'gone');
  p.queue(1,'support','test');await p.flush();
  assert.equal(db.prepare('SELECT attempts FROM push_queue').get().attempts,1);
  db.exec('UPDATE push_queue SET due=0');await p.flush();
  assert.equal(p.status().devices,1);
});
test('HTTP v1 mock signs OAuth assertion and reuses bearer without logging registration',async t=>{
  const dir=mkdtempSync(join(tmpdir(),'push-'));t.after(()=>rmSync(dir,{recursive:true}));
  const key=generateKeyPairSync('rsa',{modulusLength:2048}).privateKey.export({type:'pkcs8',format:'pem'});
  const path=join(dir,'test.json');
  writeFileSync(path,JSON.stringify({type:'service_account',project_id:'demo-test',private_key:key,client_email:'test@example.org'}));
  let auth=0;
  const send=googleSender(path,async(url,options)=>{
    if(url.includes('oauth2.')){auth++;assert.equal(options.body.get('assertion').split('.').length,3);return Response.json({access_token:'mock',expires_in:3600})}
    assert.equal(options.headers.Authorization,'Bearer mock');
    assert.equal(JSON.parse(options.body).message.token,'abc');
    return Response.json({name:'ok'});
  });
  assert.equal(await send('abc',{},60),'sent');await send('abc',{},60);assert.equal(auth,1);
});

test('server restart allows a heartbeat before notifying, including queued retries', async t=>{
  const {db,p,sent}=setup(t);
  db.exec("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,last_seen,created_at) VALUES(1,'Test','ABC',2,'10.99.0.2','pub',datetime('now','-10 minutes'),'2025')");
  db.exec("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(1,'ABC','paid','active','2025-01-01','2099-01-01','2025')");
  const old=db.prepare('SELECT id,last_seen FROM routers').get();
  p.scan();
  assert.equal(db.prepare("SELECT count(*) n FROM push_queue WHERE event LIKE 'router:%'").get().n,0);
  p.queue(1,'router','queued before maintenance','router:'+old.id+':'+old.last_seen);
  p.queue(1,'support','other messages still work');
  await p.flush();
  assert.deepEqual(sent.map(x=>x.kind),['support']);
  db.exec("UPDATE routers SET last_seen=datetime('now')");
  const later=Date.now()+91000;
  t.mock.method(Date,'now',()=>later);
  await p.flush();
  p.scan();
  await p.flush();
  assert.deepEqual(sent.map(x=>x.kind),['support']);
  db.exec("UPDATE routers SET last_seen=datetime('now','-5 minutes')");
  p.scan();p.scan();await p.flush();
  assert.deepEqual(sent.map(x=>x.kind),['support','router']);
});

test('router still missing after restart receives one alert, then recovery rearms it',async t=>{
  const {db,p,sent}=setup(t);
  db.exec("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,last_seen,created_at) VALUES(1,'Test','ABC',2,'10.99.0.2','pub',datetime('now','-10 minutes'),'2025')");
  db.exec("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(1,'ABC','paid','active','2025-01-01','2099-01-01','2025')");
  let now=Date.now()+30000;
  t.mock.method(Date,'now',()=>now);
  p.scan();await p.flush();
  assert.equal(sent.length,0);
  now+=61000;
  p.scan();await p.flush();p.scan();await p.flush();
  assert.equal(sent.length,1);
  db.exec("UPDATE routers SET last_seen=datetime('now')");
  p.scan();
  db.exec("UPDATE routers SET last_seen=datetime('now','-4 minutes')");
  p.scan();await p.flush();
  assert.equal(sent.length,2);
});

test('pending update becomes obsolete after the phone updates or the release changes',async t=>{
  const {p,sent,db,activate}=setup(t);
  activate({version_code:2,version_name:'2.0'});
  p.scan();
  const binding=db.prepare('SELECT binding FROM push_devices WHERE device=1').get().binding;
  assert.ok(p.register(1,{token:'1'.repeat(50),binding,build:2}));
  await p.flush();
  assert.equal(sent.length,0);
  activate({version_code:3,version_name:'3.0'});
  p.scan();
  activate({version_code:2,version_name:'2.0'});
  await p.flush();
  assert.equal(sent.length,0);
  assert.equal(db.prepare("SELECT COUNT(*) n FROM push_queue WHERE due IS NOT NULL").get().n,0);
});

test('a queued outage is dropped if the router licence ends before delivery',async t=>{
  const {p,sent,db}=setup(t);
  db.exec("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,last_seen,created_at) VALUES(1,'Test','ABC',2,'10.99.0.2','pub',datetime('now','-4 minute'),'2025')");
  db.exec("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(1,'ABC','paid','active','2025-01-01',datetime('now','+10 days'),'2025')");
  const ready=Date.now()+91000;
  t.mock.method(Date,'now',()=>ready);
  p.scan();
  assert.equal(db.prepare("SELECT COUNT(*) n FROM push_queue WHERE event LIKE 'router:%'").get().n,1);
  db.exec("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(1,'OTHER','paid','active','2025-01-01',datetime('now','+10 days'),'2025')");
  db.exec("UPDATE licences SET expires_at=datetime('now','-7 days')");
  await p.flush();
  assert.equal(sent.length,0);
  assert.equal(db.prepare("SELECT COUNT(*) n FROM push_queue WHERE event LIKE 'router:%'").get().n,0);
});
