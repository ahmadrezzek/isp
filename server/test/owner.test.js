/**
 * Owner panel: password + TOTP login, session cookie, protected API, audit trail.
 * Run: node --test test/owner.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt, verifyTotp, base32Encode, base32Decode } from '../src/totp.js';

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
});

after(() => new Promise((resolve) => server.close(resolve)));

describe('TOTP', () => {
  test('matches the RFC 6238 SHA-1 test vector (6 digits at t=59s)', () => {
    const rfcSecret = base32Encode(Buffer.from('12345678901234567890'));
    assert.equal(totpAt(rfcSecret, 59_000), '287082');
  });

  test('base32 round-trips', () => {
    const b = Buffer.from([0, 1, 2, 250, 251, 252, 253, 254, 255]);
    assert.deepEqual(base32Decode(base32Encode(b)), b);
  });

  test('a code from the wrong step is refused', () => {
    const now = Date.now();
    const old = totpAt(secret, now - 5 * 60_000);
    assert.equal(verifyTotp(secret, old, now), false);
  });
});

describe('owner login', () => {
  test('the panel page is served with a strict content security policy', async () => {
    const r = await call('GET', '/owner');
    assert.equal(r.status, 200);
    assert.match(r.headers.get('content-security-policy'), /script-src 'self'/);
    assert.equal(r.headers.get('x-frame-options'), 'DENY');
    assert.match(r.text, /<title>/);
  });

  test('protected endpoints refuse requests without a session', async () => {
    const r = await call('GET', '/owner/api/accounts');
    assert.equal(r.status, 401);
  });

  test('wrong password is refused even with the right code', async () => {
    const r = await call('POST', '/owner/api/login', { email: OWNER_EMAIL, password: 'nope-nope-nope', code: totpAt(secret, Date.now()) });
    assert.equal(r.status, 401);
  });

  test('right password with a wrong code is refused', async () => {
    const wrong = totpAt(secret, Date.now() - 120_000);
    const r = await call('POST', '/owner/api/login', { email: OWNER_EMAIL, password: OWNER_PASS, code: wrong });
    assert.equal(r.status, 401);
  });

  test('right password and code open a session cookie', async () => {
    const r = await call('POST', '/owner/api/login', { email: OWNER_EMAIL, password: OWNER_PASS, code: totpAt(secret, Date.now()-30000) });
    assert.equal(r.status, 200, r.text);
    const setCookie = r.headers.get('set-cookie');
    assert.match(setCookie, /owner_sid=/);
    assert.match(setCookie, /HttpOnly/);
    assert.match(setCookie, /SameSite=Strict/);
    cookie = setCookie.split(';')[0];
  });

  test('server status requires an owner and excludes credentials',async()=>{
    const path='/owner/api/server-status';
    assert.equal((await call('GET',path)).status,401);
    const r=await call('GET',path,undefined,withCookie());
    assert.equal(r.status,200);
    assert.ok(r.body.ram[1]>0 && r.body.disk[1]>0);
    assert.ok(r.body.events.some(e=>e.source==='owner'&&e.status===200));
    assert.ok(!r.text.includes(OWNER_PASS));
  });

  test("prices are owner-only, validated, published and reversible",async()=>{
    const path="/owner/api/prices", plans=[{months:3,usd:15.25}];
    assert.equal((await call("POST",path,{plans})).status,401);
    assert.equal((await call("POST",path,{plans:[...plans,...plans]},withCookie())).status,400);
    assert.equal((await call("POST",path,{plans:[{months:1,usd:0}]},withCookie())).status,400);
    assert.equal((await call("POST",path,{plans},withCookie())).status,200);
    assert.deepEqual((await call("GET",path,undefined,withCookie())).body.plans,plans);
    assert.match((await call("GET","/pricing?lang=en")).text,/15\.25 USD/);
    assert.equal((await call("POST",path,{plans:[]},withCookie())).status,200);
    assert.doesNotMatch((await call("GET","/pricing?lang=en")).text,/15\.25 USD/);
  });
  test('the session identifies the owner', async () => {
    const r = await call('GET', '/owner/api/me', undefined, withCookie());
    assert.equal(r.status, 200);
    assert.equal(r.body.email, OWNER_EMAIL);
  });
});

describe('owner actions', () => {
  let accountId, licenceId;

  test('create a client account', async () => {
    const r = await call('POST', '/owner/api/accounts', {
      full_name: 'Client One', email: 'client1@example.com', phone: '963933700001',
      network_name: 'Net One', password: 'client-pass-1',
    }, withCookie());
    assert.equal(r.status, 200, r.text);
    accountId = r.body.id;
  });

  test('add a licence to the account (no serial yet: the client attaches it to their own router)', async () => {
    const r = await call('POST', `/owner/api/accounts/${accountId}/licences`, { days: 10 }, withCookie());
    assert.equal(r.status, 200, r.text);
    licenceId = r.body.id;
  });

  test('new licences wait for first enrollment', async () => {
    const r = await call('GET', '/owner/api/accounts', undefined, withCookie());
    const acc = r.body.find((a) => a.id === accountId);
    assert.ok(acc);
    assert.equal(acc.licences.length, 1);
    assert.equal(acc.licences[0].serial, null);
    assert.equal(acc.licences[0].active, false);
    assert.equal(acc.licences[0].status,'pending');
  });

  test('extend the licence', async () => {
    const r = await call('POST', `/owner/api/licences/${licenceId}/extend`, { days: 30 }, withCookie());
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.expires_at,null); assert.ok(r.body.pending_days>=40);
  });

  test('disable and re-enable the account', async () => {
    const off = await call('POST', `/owner/api/accounts/${accountId}/disabled`, { disabled: true }, withCookie());
    assert.equal(off.body.disabled, true);
    const on = await call('POST', `/owner/api/accounts/${accountId}/disabled`, { disabled: false }, withCookie());
    assert.equal(on.body.disabled, false);
  });

  test('a password reset is accepted', async () => {
    const r = await call('POST', `/owner/api/accounts/${accountId}/password`, { password: 'client-pass-2' }, withCookie());
    assert.equal(r.status, 200, r.text);
  });

  test('the audit trail records the owner’s actions', async () => {
    const r = await call('GET', '/owner/api/audit', undefined, withCookie());
    assert.equal(r.status, 200);
    const actions = r.body.map((x) => x.action);
    for (const expected of ['owner.login', 'account.create', 'licence.create', 'licence.extend', 'account.password_reset']) {
      assert.ok(actions.includes(expected), `missing audit action ${expected}`);
    }
    assert.ok(r.body.every((x) => !x.actor || x.actor.startsWith('owner:') || x.actor === 'owner'));
  });

  test('logout ends the session', async () => {
    const out = await call('POST', '/owner/api/logout', {}, withCookie());
    assert.equal(out.status, 200);
    const after = await call('GET', '/owner/api/me', undefined, withCookie());
    assert.equal(after.status, 401);
  });
});

describe('routers and client activity', () => {
  let ownerCookie, clientToken, otherAccountId, clientAccountId;

  test('owner signs in again and creates a client with a licence and a router', async () => {
    const r = await call('POST', '/owner/api/login', { email: OWNER_EMAIL, password: OWNER_PASS, code: totpAt(secret, Date.now()) });
    assert.equal(r.status, 200);
    ownerCookie = r.headers.get('set-cookie').split(';')[0];

    const a = await call('POST', '/owner/api/accounts', {
      full_name: 'Client Two', email: 'client2@example.com', phone: '963933700002',
      network_name: 'Net Two', password: 'client-pass-2',
    }, { Cookie: ownerCookie });
    clientAccountId = a.body.id;

    const other = await call('POST', '/owner/api/accounts', {
      full_name: 'Other', email: 'other@example.com', phone: '963933700003',
      network_name: 'Net Three', password: 'other-pass-3',
    }, { Cookie: ownerCookie });
    otherAccountId = other.body.id;

    await call('POST', `/owner/api/accounts/${clientAccountId}/licences`, { serial: 'ROUTERTWO1', days: 30 }, { Cookie: ownerCookie });

    const login = await call('POST', '/auth/login', { email: 'client2@example.com', password: 'client-pass-2', client_id: 'c2', device_name: 'phone' });
    clientToken = login.body.token;
    const add = await call('POST', '/routers', { serial: 'ROUTERTWO1', name: 'Tower' }, { Authorization: `Bearer ${clientToken}` });
    assert.equal(add.status, 201, add.text);
  });

  test('setup policy is owner-only and diagnostics are bounded and scoped',async()=>{
    const phone={Authorization:'Bearer '+clientToken},staff={Cookie:ownerCookie};
    const path='/owner/api/setup-center';
    const policy={timeout:6,retries:4,revision:1};
    assert.equal((await call('POST',path,policy,phone)).status,401);
    assert.equal((await call('GET','/setup/policy')).status,401);
    assert.equal((await call('POST',path,{...policy,timeout:100},staff)).status,409);
    assert.equal((await call('POST',path,policy,staff)).status,200);
    assert.equal((await call('POST',path,policy,staff)).status,409);
    assert.equal((await call('GET','/setup/policy',undefined,phone)).body.revision,2);
    const event={run:'a'.repeat(32),seq:2,mode:0,revision:2,state:'Failed',stage:'Connect',reason:'dns',account:999,password:'private'};
    assert.equal((await call('POST','/setup/events',event)).status,401);
    assert.equal((await call('POST','/setup/events',{...event,reason:'secret'},phone)).status,400);
    for(const seq of [2,1,2])assert.equal((await call('POST','/setup/events',{...event,seq},phone)).status,200);
    const rows=(await call('GET',path,undefined,staff)).body.events;
    assert.deepEqual(rows.map(x=>x.seq),[1,2]);
    assert.equal(rows[0].account,clientAccountId);
    assert.equal(rows[0].password,undefined);
  });
  test('certificate preflight API authenticates before checking a pending router',async()=>{
    const phone={Authorization:'Bearer '+clientToken};
    const router=(await call('GET','/routers',undefined,phone)).body[0];
    const path='/routers/'+router.id+'/tls-binding';
    const b={key:router.public_key||'',fingerprint:'e'.repeat(64),checkOnly:true};
    assert.equal((await call('POST',path,b)).status,401);
    assert.equal((await call('POST',path,b,phone)).status,200);
    assert.equal((await call('POST',path,{...b,key:'wrong'},phone)).status,409);
  });
  test('script drafts, preview, pilot, publish, pinning and rollback',async()=>{
    const path='/owner/api/script-versions',staff={Cookie:ownerCookie};
    const phone={Authorization:'Bearer '+clientToken};
    const post=b=>call('POST',path,{generation:1,...b},staff);
    assert.equal((await call('GET',path,undefined,phone)).status,401);
    const target=(await call('GET',path,undefined,staff)).body.pilots[0].id;
    assert.equal((await post({action:'draft',poll:'1m;bad',binary:'1d'})).status,409);
    const {id}=(await post({action:'draft',poll:'1h',binary:'2d'})).body;
    const preview=(await post({id,action:'preview'})).body.script;
    assert.match(preview,/aramtek-backup" interval=1h/);
    assert.match(preview,/aramtek-backup-bin" interval=2d/);
    assert.match(preview,/DEMO_ONLY/);
    assert.equal((await post({id,action:'pilot',target})).status,200);
    const {createVersions}=await import('../src/script-versions.js');
    const v=createVersions(db);
    assert.equal(v.issue({id:target},'digest').id,id);
    assert.equal(v.active(target).id,1);
    v.confirm(target,'stale');
    assert.equal(v.active(target).id,1);
    v.confirm(target,'digest');
    assert.equal(v.active(target).id,id);
    assert.equal((await post({id,action:'publish'})).status,409);
    assert.equal((await post({id,action:'publish',generation:2})).status,200);
    assert.equal((await post({id:1,action:'publish',generation:3})).status,200);
    assert.equal(v.issue({id:target,public_key:'existing'},'next').id,id);
    db.prepare('DELETE FROM script_binding WHERE router=?').run(target);
  });
  test('text editor needs owner authentication and never publishes on save',async()=>{
    const path='/owner/api/script-versions',staff={Cookie:ownerCookie};
    const {channel}= (await call('GET',path,undefined,staff)).body;
    const post=(action,body={},auth=staff)=>call('POST',path,{action,id:channel.live,generation:channel.generation,...body},auth);
    assert.equal((await post('source',{}, {Authorization:'Bearer '+clientToken})).status,401);
    const {script}=(await post('source')).body;
    assert.ok(script.includes('DEMO_ONLY'));
    const text=':put "Editor check"\n'+script;
    const saved=(await post('saveText',{text})).body.saved;
    assert.equal((await post('readText',{id:saved})).body.body,text);
    assert.equal((await post('validate',{text})).body.script,text);
    assert.ok((await post('commitText',{text:text.replace('DEMO_ONLY','bad')})).body.error);
    const draft=(await post('commitText',{text})).body.id;
    assert.ok(draft>channel.live);
    assert.equal((await post('preview',{id:draft})).body.script,text);
    assert.deepEqual((await call('GET',path,undefined,staff)).body.channel,channel);
  });
  test('push registration, private send, replies and revocation',async()=>{
    const phone={Authorization:'Bearer '+clientToken},staff={Cookie:ownerCookie};
    const device={token:'A'.repeat(80),binding:'1'.repeat(36),build:2};
    const path='/owner/api/push/'+clientAccountId;
    assert.equal((await call('POST','/push-device',device)).status,401);
    assert.equal((await call('POST','/push-device',device,phone)).status,200);
    const listVersions=async()=> (await call('GET','/owner/api/accounts',undefined,staff)).body.find(a=>a.id===clientAccountId).app_versions;
    const details=async()=> (await call('GET','/owner/api/accounts/'+clientAccountId,undefined,staff)).body.devices;
    assert.ok((await details()).some(d=>d.build===2));
    db.prepare("INSERT INTO app_releases(version_name,version_code,sha256,size,signature,uploaded_by,created_at) VALUES('1.0.5',2,'fixture',1,'test','test','2026')").run();
    const versions=await listVersions();
    assert.deepEqual(versions,await details());
    assert.ok(versions.some(d=>d.version_name==='1.0.5'));
    assert.ok(versions.every(d=>!('binding' in d||'token' in d||'hash' in d)));
    db.prepare("DELETE FROM app_releases WHERE sha256='fixture'").run();
    assert.equal((await call('POST',path,{body:'private'},phone)).status,401);
    assert.equal((await call('POST',path,{body:'private'},staff)).body.count,1);
    assert.equal((await call('POST','/owner/api/push/'+otherAccountId,{body:'test'},staff)).status,409);
    await call('POST','/owner/api/support',{body:'notice'},staff);
    await call('POST','/owner/api/support/'+clientAccountId,{body:'hello'},staff);
    assert.equal(db.prepare('SELECT COUNT(*) n FROM push_queue').get().n,3);
    assert.equal((await call('DELETE','/push-device',undefined,phone)).status,200);
    assert.ok((await details()).every(d=>!d.build));
    assert.equal(db.prepare('SELECT COUNT(*) n FROM push_queue').get().n,0);
    db.exec('DELETE FROM support_chat');
  });
  test('notices, isolated account chat, waiting time and reply',async()=>{
    const staff={Cookie:ownerCookie}, phone={Authorization:'Bearer '+clientToken};
    assert.equal((await call('GET','/support')).status,401);
    assert.equal((await call('POST','/owner/api/support',{body:'hello'},phone)).status,401);
    assert.equal((await call('POST','/owner/api/support',{body:'hello'},staff)).status,200);
    const path='/support?chat=1';
    const x=await call('POST',path,{body:'question',account_id:otherAccountId},phone);
    assert.equal(x.body.notice.body,'hello');assert.equal(x.body.whatsapp,false);
    assert.equal((await call('GET','/owner/api/support/'+otherAccountId,undefined,staff)).body.messages.length,0);
    db.prepare('UPDATE support_chat SET stamp=stamp-1800001 WHERE account_id=?').run(clientAccountId);
    assert.equal((await call('POST',path,{body:'hello again'},phone)).body.whatsapp,true);
    await call('POST','/owner/api/support/'+clientAccountId,{body:'reply'},staff);
    const y=await call('GET',path,undefined,phone);
    assert.equal(y.body.whatsapp,false);assert.equal(y.body.messages.at(-1).body,'reply');
  });
  test('30 day demo once per account, multi-router offers and grants',async()=>{
    const staff={Cookie:ownerCookie}, path='/owner/api/accounts/'+otherAccountId+'/licences';
    const r=await call('POST',path,{demo:true,routers:4,days:90},staff);
    assert.equal(r.body.pending_days,30);
    assert.equal(db.prepare("SELECT count(*) n FROM licences WHERE account_id=? AND plan='demo3' AND status='pending' AND starts_at='' AND expires_at=''").get(otherAccountId).n,1);
    assert.equal((await call('POST',path,{demo:true},staff)).status,409);
    assert.equal((await call('POST',path,{routers:3,days:30},staff)).status,200);
    assert.equal(db.prepare('SELECT count(*) n FROM licences WHERE account_id=? AND pending_days=30 AND plan=\'paid\'').get(otherAccountId).n,3);
    const plans=[{months:1,usd:10},{months:1,routers:3,usd:24}];
    assert.deepEqual((await call('POST','/owner/api/prices',{plans},staff)).body.plans,plans);
    assert.match((await call('GET','/pricing?lang=en')).text,/Routers included · 3|Routers included • 3/);
  });
  test('account device caps, upgrade, reinstall, reset and scoped logout',async()=>{
    const staff={Cookie:ownerCookie}, path='/owner/api/accounts/'+otherAccountId;
    const set=limit=>call('POST',path+'/device-limit',{limit},staff);
    const login=client_id=>call('POST','/auth/login',{email:'other@example.com',password:'other-pass-3',client_id,device_name:'Identical model'});
    const info=async()=> (await call('GET',path,undefined,staff)).body;
    const key='at1_'+'a'.repeat(48);
    assert.equal((await call('POST',path+'/device-limit',{limit:1})).status,401);
    assert.equal((await set(0)).status,400);
    assert.equal((await set(1)).status,200);
    const first=await login('legacy');
    assert.equal(first.status,200);
    const previous={Authorization:'Bearer '+first.body.token,'X-Aram-Phone':key};
    assert.equal((await call('GET','/account',undefined,previous)).status,200);
    assert.equal((await login(key)).status,200);
    assert.equal((await call('GET','/account',undefined,previous)).status,401);
    assert.equal((await info()).devices.length,1);
    assert.equal((await login('second')).status,403);
    assert.equal((await set(2)).status,200);
    assert.equal((await login('second')).status,200);
    assert.equal((await set(1)).status,409);
    const {devices}=await info();
    for(const {id} of devices){
      assert.equal((await call('POST','/owner/api/accounts/'+clientAccountId+'/end-session',{device:id},staff)).status,404);
      assert.equal((await call('POST',path+'/end-session',{device:id},staff)).status,200);
    }
    assert.equal((await set(null)).status,200);
    assert.equal((await info()).account.device_limit,null);
  });
  test('the owner sees the router, marked offline because it has never reported', async () => {
    const r = await call('GET', '/owner/api/routers', undefined, { Cookie: ownerCookie });
    assert.equal(r.status, 200);
    const row = r.body.find((x) => x.serial === 'ROUTERTWO1');
    assert.ok(row, 'router listed');
    assert.equal(row.online, false);
    assert.equal(row.email, 'client2@example.com');
  });

  test('a router that reported recently is marked online', async () => {
    const enroll = await call('POST', `/routers/${(await call('GET', '/routers', undefined, { Authorization: `Bearer ${clientToken}` })).body[0].id}/enroll`, {}, { Authorization: `Bearer ${clientToken}` });
    const rid = enroll.body.tunnel_ip && (await call('GET', '/routers', undefined, { Authorization: `Bearer ${clientToken}` })).body[0].id;
    const ping = await call('POST', `/routers/${rid}/ping`, { public_key: 'BBBB'.repeat(11), latency_ms: 9 }, { Authorization: `Bearer ${enroll.body.enroll_token}` });
    assert.equal(ping.status, 200, ping.text);
    const r = await call('GET', '/owner/api/routers', undefined, { Cookie: ownerCookie });
    assert.equal(r.body.find((x) => x.serial === 'ROUTERTWO1').online, true);
  });

  test('sync requires a bound router and refuses stale writes and owner cookies',async()=>{
    const h={Authorization:'Bearer '+clientToken}, path='/connection-sync';
    const id=(await call('GET','/routers',undefined,h)).body[0].id;
    assert.equal((await call('POST',`/routers/${id}/tls-binding`,{key:'BBBB'.repeat(11),fingerprint:'a'.repeat(64)},h)).status,200);
    assert.equal((await call('GET',path,undefined,{Cookie:ownerCookie})).status,401);
    const row=(await call('GET',path,undefined,h)).body.routers[0];
    const b={id,binding:row.binding,revision:'',payload:'v1.'+'A'.repeat(100)};
    assert.equal((await call('POST',path,{...b,password:'x'},h)).status,400);
    assert.equal((await call('POST',path,{...b,id:999999},h)).status,404);
    assert.equal((await call('POST',path,b,h)).status,200);
    assert.equal((await call('POST',path,b,h)).status,409);
    const live=(await call('GET',path,undefined,h)).body.routers[0];
    assert.equal(live.payload,b.payload);
    const clear={id,binding:live.binding,forget:true,revision:live.revision};
    assert.equal((await call('POST',path,{...clear,revision:'bad'},h)).status,409);
    assert.equal((await call('POST',path,clear,h)).status,200);
    assert.equal((await call('GET',path,undefined,h)).body.routers[0].payload,'');
  });

  test('the owner can remove a router, and the client no longer sees it', async () => {
    const before = await call('GET', '/routers', undefined, { Authorization: `Bearer ${clientToken}` });
    const routerId = before.body.find((x) => x.serial === 'ROUTERTWO1').id;

    const missing = await call('DELETE', '/owner/api/routers/999999', undefined, { Cookie: ownerCookie });
    assert.equal(missing.status, 404);

    const r = await call('DELETE', `/owner/api/routers/${routerId}`, {expected_revision:before.body.find(x=>x.id===routerId).identity_revision}, { Cookie: ownerCookie });
    assert.equal(r.status, 200, r.text);

    const after = await call('GET', '/routers', undefined, { Authorization: `Bearer ${clientToken}` });
    assert.ok(!after.body.find((x) => x.id === routerId), 'router gone for the client');

    const audit = await call('GET', '/owner/api/audit', undefined, { Cookie: ownerCookie });
    assert.ok(audit.body.some((x) => x.action === 'router.remove' && x.account_id === clientAccountId));
  });

  test('deleting a router requires the owner session', async () => {
    const r = await call('DELETE', '/owner/api/routers/1');
    assert.equal(r.status, 401);
  });

  test('the client sees owner actions on its own account, not other accounts', async () => {
    const r = await call('GET', '/account/activity', undefined, { Authorization: `Bearer ${clientToken}` });
    assert.equal(r.status, 200);
    const actions = r.body.map((x) => x.action);
    assert.ok(actions.includes('account.create'), 'client sees its creation');
    assert.ok(actions.includes('licence.create'), 'client sees the licence added by the owner');
    assert.ok(r.body.every((x) => !String(x.detail).includes('Net Three')), 'no other account leaks');
    const owners = r.body.filter((x) => String(x.actor).startsWith('owner:'));
    assert.ok(owners.length >= 2, 'owner actions are visible to the client');
  });

  test('account info still works at its own path', async () => {
    const r = await call('GET', '/account', undefined, { Authorization: `Bearer ${clientToken}` });
    assert.equal(r.status, 200);
    assert.equal(r.body.email, 'client2@example.com');
  });
});
