import {accountControls,clientAddress} from "../src/account-controls.js";
/**
 * Owner panel: password + TOTP login, session cookie, protected API, audit trail.
 * Run: node --test test/owner.test.js
 */
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';

const OWNER_EMAIL = 'owner@example.com';
const OWNER_PASS = 'owner-password-123';

let server, base, db, cfg, secret, cookie;

async function call(method, path, body, headers = {}) {
  const opts = { method, headers: { ...headers } };
  if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(base + path, { ...opts, redirect: 'manual' });
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* html or empty */ }
  return { status: res.status, body: json, text, headers: res.headers };
}

const withCookie = () => ({ Cookie: cookie });

before(async () => {
  cfg = loadConfig({}, {
    masterKey: 'e'.repeat(64),
    dbPath: ':memory:',
    minPassword: 8,
    licenceKeyPath: ':memory:',
    loginPerMinute: 1000,
    trialDays: 30, pushSender: async()=>"sent",
  });
  db = openDb(':memory:');
  secret = createOwner(db, cfg, OWNER_EMAIL, OWNER_PASS).secret;
  server = createApp(db, cfg, new NoneAdapter());
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
  const r=await call('POST','/owner/api/login',{email:OWNER_EMAIL,password:OWNER_PASS,code:totpAt(secret,Date.now())});
  cookie=r.headers.get('set-cookie').split(';')[0];
});
after(() => new Promise((resolve) => server.close(resolve)));
const owner=(path,body)=>call(body?'POST':'GET','/owner/api/'+path,body,withCookie());
async function customer(n){
  const email='control'+n+'@example.com',password='client-pass-1';
  const r=await owner('accounts',{email,password,phone:'96393370000'+n,full_name:'Test Name',network_name:'Test Network'});
  assert.equal(r.status,200,r.text);
  return {id:r.body.id,email,password};
}
test('fifth error locks only this account, owner unlock works and existing session survives',async()=>{
  const a=await customer(1),b=await customer(2);
  const login=x=>call('POST','/auth/login',{...x,client_id:'phone'});
  const token=(await login(a)).body.token;
  for(let i=1;i<=5;i++){
    const r=await login({...a,password:'incorrect'});
    assert.equal(r.status,i===5?429:401);
    if(i===5)assert.ok(+r.headers.get('retry-after')>=1799);
  }
  assert.equal((await login(a)).status,429);
  assert.equal((await login(b)).status,200);
  assert.ok(db.prepare('SELECT 1 FROM devices WHERE account_id=?').get(a.id)&&token);
  assert.equal((await owner('accounts/'+a.id+'/unlock',{})).status,200);
  assert.equal((await login(a)).status,200);
});
test('bulk protection is atomic, trash revokes sign-in, restore preserves prior disabled state',async()=>{
  const a=await customer(3),b=await customer(4);
  await owner('accounts/'+b.id+'/licences',{days:10});
  assert.equal((await owner('trash',{ids:[a.id,b.id]})).status,409);
  const row=async()=> (await owner('accounts')).body.find(x=>x.id===a.id);
  assert.equal((await row()).trash_until,null);
  assert.equal((await owner('trash',{ids:[a.id]})).status,200);
  assert.ok((await row()).trash_until>Date.now());
  assert.equal((await call('POST','/auth/login',a)).status,403);
  assert.equal((await owner('accounts/'+a.id+'/disabled',{disabled:false})).status,409);
  assert.equal((await owner('restore',{ids:[a.id]})).status,200);
  assert.equal((await row()).disabled,0);
  await owner('accounts/'+a.id+'/disabled',{disabled:true});
  await owner('trash',{ids:[a.id]});
  await owner('restore',{ids:[a.id]});
  assert.equal((await row()).disabled,1);
});
test('rolling window, expiry and 30-day retention',async()=>{
  const {id}=await customer(5);
  let now=Date.now();
  const c=accountControls(db,()=>now);
  for(let i=0;i<4;i++)c.wrong(id);
  now+=600001;
  for(let i=0;i<4;i++)assert.equal(c.wrong(id),0);
  assert.equal(c.wrong(id),now+1800000);
  now+=1800001;
  assert.equal(c.wrong(id),0);
  c.move([id],false,()=>{});
  const ids=[];
  await c.sweep(i=>ids.push(i));
  assert.deepEqual(ids,[]);
  now+=30*86400000;
  await c.sweep(i=>ids.push(i));
  assert.deepEqual(ids,[id]);
});
test('ignore forwarded addresses from external clients',()=>{
  const ip=remoteAddress=>clientAddress({socket:{remoteAddress},headers:{'x-forwarded-for':'1.2.3.4, 192.0.2.6'}});
  assert.equal(ip('127.0.0.1'),'192.0.2.6');
  assert.equal(ip('192.0.2.5'),'192.0.2.5');
});
test('currency sync is account-scoped and rejects malformed units',async()=>{
  const a=await customer(6);
  const r=await call('POST','/auth/login',a);
  const headers={Authorization:'Bearer '+r.body.token};
  const url='/account-cloud/settings';
  assert.equal((await call('POST',url,{value:{currency:'ل. س'}},headers)).status,200);
  assert.equal((await call('GET',url,undefined,headers)).body.value.currency,'ل. س');
  assert.equal((await call('POST',url,{value:{currency:'USD | price:1'}},headers)).status,400);
  const save = (exchange,baseRevision) => call('POST',url,{value:{exchange},base_revision:baseRevision},headers);
  for (const bad of ['USD|3','$|1','SYP|0','SYP|-5','TRY|1e5','SYP|1|3','|2','SYP|1.1234567',123,null]) {
    assert.equal((await save(bad,1)).status,400);
  }
  assert.equal((await save('ل.س|10000',1)).status,200);
  assert.equal((await save('TRY|38.5',1)).status,409);
  assert.equal((await call('GET',url,undefined,headers)).body.value.exchange,'ل.س|10000');
  assert.equal((await save('TRY|38.5',2)).status,200);
  assert.equal((await save('',3)).status,200);
});
