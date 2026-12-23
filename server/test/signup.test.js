/**
 * Self sign-up: the account is pending until the owner activates it.
 * Run: node --test test/signup.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';

let server, base, db, cfg, ownerSecret, ownerCookie, accountId;

async function call(method, path, body, headers = {}) {
  const opts = { method, headers: { ...headers }, redirect: 'manual' };
  if (body !== undefined) { opts.headers['Content-Type'] = 'application/json'; opts.body = JSON.stringify(body); }
  const res = await fetch(base + path, opts);
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* html */ }
  return { status: res.status, body: json, text, headers: res.headers };
}

const SIGNUP = { full_name: 'Samer Test', email: 'samer@example.com', phone: '963933555001', network_name: 'Samer Net', password: 'samer-pass-1' };

before(async () => {
  cfg = loadConfig({}, {
    masterKey: '9'.repeat(64), dbPath: ':memory:', minPassword: 8, licenceKeyPath: ':memory:',
    loginPerMinute: 1000, ownerWhatsapp: '963933111222',
  });
  db = openDb(':memory:');
  ownerSecret = createOwner(db, cfg, 'owner@example.com', 'owner-password-123').secret;
  server = createApp(db, cfg, new NoneAdapter());
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});
after(() => new Promise((resolve) => server.close(resolve)));

describe('self sign-up', () => {
  test('sign-up creates a pending account', async () => {
    const r = await call('POST', '/auth/signup', SIGNUP);
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.pending, true);
    accountId = r.body.id;
  });

  test('a pending account cannot sign in', async () => {
    const r = await call('POST', '/auth/login', { email: SIGNUP.email, password: SIGNUP.password, client_id: 'x', device_name: 'x' });
    assert.equal(r.status, 403);
    assert.equal(r.body.error, 'account pending activation');
  });

  test('a pending account cannot sign in on the website either', async () => {
    const r = await call('POST', '/web/api/login', { email: SIGNUP.email, password: SIGNUP.password });
    assert.equal(r.status, 404);
  });

  test('the same email cannot sign up twice', async () => {
    const r = await call('POST', '/auth/signup', { ...SIGNUP, phone: '963933555002' });
    assert.equal(r.status, 409);
  });

  test('a weak or incomplete sign-up is refused', async () => {
    assert.equal((await call('POST', '/auth/signup', { ...SIGNUP, email: 'b@example.com', phone: '963933555003', password: 'short' })).status, 400);
    assert.equal((await call('POST', '/auth/signup', { ...SIGNUP, email: 'c@example.com', phone: '963933555004', full_name: '' })).status, 400);
    assert.equal((await call('POST', '/auth/signup', { ...SIGNUP, email: 'd@example.com', phone: '0933555005' })).status, 400);
  });

  test('the owner sees the pending account and activates it', async () => {
    const login = await call('POST', '/owner/api/login', { email: 'owner@example.com', password: 'owner-password-123', code: totpAt(ownerSecret, Date.now()) });
    assert.equal(login.status, 200);
    ownerCookie = login.headers.get('set-cookie').split(';')[0];
    const list = await call('GET', '/owner/api/accounts', undefined, { Cookie: ownerCookie });
    const acc = list.body.find((a) => a.id === accountId);
    assert.ok(acc && !acc.activated_at, 'listed as pending');
    const act = await call('POST', `/owner/api/accounts/${accountId}/activate`, {}, { Cookie: ownerCookie });
    assert.equal(act.status, 200, act.text);
  });

  test('after activation the account signs in', async () => {
    const r = await call('POST', '/auth/login', { email: SIGNUP.email, password: SIGNUP.password, client_id: 'x', device_name: 'x' });
    assert.equal(r.status, 200, r.text);
    assert.ok(r.body.token);
  });

  test('the activation is recorded in the audit trail', async () => {
    const r = await call('GET', '/owner/api/audit', undefined, { Cookie: ownerCookie });
    const actions = r.body.map((x) => x.action);
    assert.ok(actions.includes('account.activate'));
    assert.ok(actions.includes('account.signup'));
  });
});

describe('activation continuity', () => {
  before(async()=>{
    if(ownerCookie) return;
    const login=await call('POST','/owner/api/login',{email:'owner@example.com',
      password:'owner-password-123',code:totpAt(ownerSecret,Date.now())});
    assert.equal(login.status,200);
    ownerCookie=login.headers.get('set-cookie').split(';')[0];
  });
  async function register(n) {
    const fields={...SIGNUP,email:'approval'+n+'@example.org',phone:'9639335551'+n,
      client_id:'phone-a',wait_for_activation:true};
    const {body}=await call('POST','/auth/signup',fields);
    assert.ok(body.activation_ticket);
    return {fields,id:body.id,a:{activation_ticket:body.activation_ticket,client_id:'phone-a',retry_id:'a'.repeat(32)}};
  }
  const exchange=data=>call('POST','/auth/activation',data);
  async function approve(id) {
    const result=await call('POST','/owner/api/accounts/'+id+'/activate',{}, {Cookie:ownerCookie});
    assert.equal(result.status,200);
  }
  const licences=token=>call('GET','/licence/tokens',undefined,{Authorization:'Bearer '+token});
  test('two waiting phones, dropped response, receipt acknowledged, licence added separately',async()=>{
    const {fields,id,a}=await register(11);
    const other=await call('POST','/auth/login',{...fields,client_id:'phone-b'});
    assert.equal(other.status,202);
    const b={client_id:'phone-b',activation_ticket:other.body.activation_ticket,retry_id:'b'.repeat(32)};
    for(const phone of [a,b]) assert.deepEqual((await exchange(phone)).body,{pending:true});
    await approve(id);
    const first=await exchange(a);
    assert.ok(first.body.token);
    assert.equal((await exchange({...a,retry_id:b.retry_id})).status,401);
    assert.equal((await exchange({...a,client_id:b.client_id})).status,401);
    assert.deepEqual((await exchange({...a,status_only:true})).body,{pending:false});
    assert.deepEqual((await exchange(a)).body,first.body);
    const before=await licences(first.body.token);
    assert.equal(before.body.awaiting_licence,true);
    assert.equal(before.body.setup_allowed,false);
    assert.equal((await exchange(a)).status,401);
    const second=await exchange(b);
    assert.ok(second.body.token);
    assert.notEqual(second.body.token,first.body.token);
    assert.equal(db.prepare('SELECT count(*) n FROM devices WHERE account_id=?').get(id).n,2);
    const grant=await call('POST','/owner/api/accounts/'+id+'/licences',{days:14},{Cookie:ownerCookie});
    assert.ok(grant.status===200 || grant.status===201);
    for(const phone of [first,second]){
      const r=await licences(phone.body.token);
      assert.equal(r.body.awaiting_licence,false);
      assert.equal(r.body.setup_allowed,true);
    }
  });
  test('cancelling one wait preserves the other and respects the actual device limit',async()=>{
    const {fields,id,a}=await register(12);
    const another=async()=>({client_id:'phone-b',activation_ticket:(await call('POST','/auth/login',{...fields,client_id:'phone-b'})).body.activation_ticket});
    const old=await another();
    assert.equal((await exchange({...old,cancel:true})).status,200);
    assert.equal((await exchange(old)).status,401);
    assert.equal((await exchange(a)).body.pending,true);
    const b=await another();
    db.prepare('UPDATE accounts SET device_limit=1 WHERE id=?').run(id);
    await approve(id);
    assert.equal((await exchange(a)).status,200);
    assert.equal((await exchange(b)).status,403);
    assert.equal((await exchange({...a,cancel:true})).status,200);
    assert.equal((await exchange(b)).status,200);
    assert.equal((await exchange(a)).status,401);
  });
  test('retry window is bounded and device revocation cannot be undone by retry',async()=>{
    for(const n of [13,14]){
      const {id,a}=await register(n);
      await approve(id);
      assert.equal((await exchange(a)).status,200);
      const row=db.prepare('SELECT expires FROM activation_wait WHERE account_id=?').get(id);
      assert.ok(row.expires<=Date.now()+600000);
      if(n===13) db.prepare('UPDATE activation_wait SET expires=0 WHERE account_id=?').run(id);
      else db.prepare('DELETE FROM devices WHERE account_id=?').run(id);
      assert.equal((await exchange(a)).status,401);
    }
  });
});
