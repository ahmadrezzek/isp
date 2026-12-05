/**
 * Public website: landing links, one login for both roles, client dashboard isolation.
 * Run: node --test test/web.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { hashPassword, nowIso } from '../src/util.js';

let server, base, db, cfg, ownerSecret;

async function call(method, path, body, headers = {}) {
  const opts = { method, headers: { ...headers }, redirect: 'manual' };
  if (body !== undefined) { opts.headers['Content-Type'] = 'application/json'; opts.body = JSON.stringify(body); }
  const res = await fetch(base + path, opts);
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* html */ }
  return { status: res.status, body: json, text, headers: res.headers };
}
const cookieOf = (r) => r.headers.get('set-cookie')?.split(';')[0];

function addAccount(email, phone, name, net, pass, disabled = 0) {
  return Number(db.prepare(
    'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, disabled, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
  ).run(email, phone, hashPassword(pass), name, net, nowIso(), disabled, nowIso()).lastInsertRowid);
}

before(async () => {
  cfg = loadConfig({}, {
    masterKey: 'f'.repeat(64), dbPath: ':memory:', minPassword: 8, licenceKeyPath: ':memory:',
    loginPerMinute: 1000, apkUrl: 'https://downloads.example.com/aramtek.apk', ownerWhatsapp: '963933111222',
  });
  db = openDb(':memory:');
  ownerSecret = createOwner(db, cfg, 'owner@example.com', 'owner-password-123').secret;
  const mine = addAccount('me@example.com', '963933800001', 'Ahmad Test', 'Test Net', 'my-password-1');
  addAccount('other@example.com', '963933800002', 'Other', 'Secret Net', 'other-password-2');
  addAccount('off@example.com', '963933800003', 'Off', 'Off Net', 'off-password-3', 1);
  db.prepare("INSERT INTO licences (account_id, serial, plan, status, starts_at, expires_at, created_at) VALUES (?, 'WEBSERIAL01', 'trial', 'active', ?, ?, ?)")
    .run(mine, nowIso(), new Date(Date.now() + 10 * 86_400_000).toISOString(), nowIso());
  const routerId = Number(db.prepare("INSERT INTO routers (account_id, name, serial, tunnel_index, tunnel_ip, created_at, last_seen) VALUES (?, 'Tower', 'WEBSERIAL01', 2, '10.99.0.2', ?, NULL)")
    .run(mine, nowIso()).lastInsertRowid);
  db.prepare('INSERT INTO metrics (router_id, at, online, cpu, mem_free_kb, mem_total_kb) VALUES (?, ?, 1, 9, 400, 1000)').run(routerId, nowIso());
  server = createApp(db, cfg, new NoneAdapter());
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});

after(() => new Promise((resolve) => server.close(resolve)));

describe('landing page', () => {
  test('serves the page with the app download and the owner WhatsApp link', async () => {
    const r = await call('GET', '/');
    assert.equal(r.status, 200);
    assert.match(r.headers.get('content-security-policy'), /script-src 'self'/);
    assert.match(r.text, /href="https:\/\/downloads\.example\.com\/aramtek\.apk"/);
    assert.match(r.text, /href="https:\/\/wa\.me\/963933111222"/);
    assert.match(r.text, /ميزات التطبيق/);
    assert.doesNotMatch(r.text, /\{\{/, 'no unfilled placeholders');
  });

  test('a non-https download link is not shown', async () => {
    const other = createApp(openDb(':memory:'), loadConfig({}, { masterKey: 'a'.repeat(64), apkUrl: 'javascript:alert(1)', ownerWhatsapp: 'abc' }), new NoneAdapter());
    await new Promise((resolve) => other.listen(0, '127.0.0.1', resolve));
    const r = await fetch(`http://127.0.0.1:${other.address().port}/`).then((x) => x.text());
    other.close();
    assert.doesNotMatch(r, /javascript:/);
    assert.doesNotMatch(r, /wa\.me/);
    assert.match(r, /قريباً/);
  });

  test('login and dashboard pages and their scripts are served', async () => {
    assert.equal((await call('GET', '/login')).status, 200);
    assert.equal((await call('GET', '/dashboard')).status, 200);
    assert.equal((await call('GET', '/web/login.js')).status, 200);
    assert.equal((await call('GET', '/web/dashboard.js')).status, 200);
    assert.equal((await call('GET', '/web/site.css')).status, 200);
  });
});

describe('one login for both roles', () => {
  test('a wrong password is refused', async () => {
    const r = await call('POST', '/web/api/login', { email: 'me@example.com', password: 'wrong-password' });
    assert.equal(r.status, 401);
  });

  test('a disabled client cannot sign in', async () => {
    const r = await call('POST', '/web/api/login', { email: 'off@example.com', password: 'off-password-3' });
    assert.equal(r.status, 401);
  });

  test('the client signs in and is told its role', async () => {
    const r = await call('POST', '/web/api/login', { email: 'me@example.com', password: 'my-password-1' });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.role, 'client');
    assert.match(r.headers.get('set-cookie'), /web_sid=.*HttpOnly.*SameSite=Strict/);
    globalThis.clientCookie = cookieOf(r);
  });

  test('the owner signs in with the authenticator code and is told its role', async () => {
    const r = await call('POST', '/web/api/login', { email: 'owner@example.com', password: 'owner-password-123', code: totpAt(ownerSecret, Date.now()) });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.role, 'owner');
    assert.match(r.headers.get('set-cookie'), /owner_sid=.*Path=\/owner/);
    globalThis.ownerCookie = cookieOf(r);
    const me = await call('GET', '/owner/api/me', undefined, { Cookie: globalThis.ownerCookie });
    assert.equal(me.status, 200);
  });

  test('the owner without the code is refused', async () => {
    const r = await call('POST', '/web/api/login', { email: 'owner@example.com', password: 'owner-password-123' });
    assert.equal(r.status, 401);
  });
});

describe('client dashboard', () => {
  test('refused without a session', async () => {
    const r = await call('GET', '/web/api/dashboard');
    assert.equal(r.status, 401);
  });

  test('shows only the client’s own network, licence, router and activity', async () => {
    const r = await call('GET', '/web/api/dashboard', undefined, { Cookie: globalThis.clientCookie });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.account.network_name, 'Test Net');
    assert.equal(r.body.licences.length, 1);
    assert.equal(r.body.licences[0].active, true);
    assert.equal(r.body.routers.length, 1);
    assert.equal(r.body.routers[0].online, false);
    // The website dashboard shows the same CPU/memory health the app and owner panel see.
    assert.equal(r.body.routers[0].cpu, 9);
    assert.equal(r.body.routers[0].mem_free_kb, 400);
    assert.equal(r.body.live, false, 'no live data while the router is offline');
    assert.ok(!JSON.stringify(r.body).includes('Secret Net'), 'no other account data');
    assert.ok(!JSON.stringify(r.body).includes('password'), 'no password fields');
  });

  test('the owner’s session cannot open the client dashboard', async () => {
    const r = await call('GET', '/web/api/dashboard', undefined, { Cookie: globalThis.ownerCookie });
    assert.equal(r.status, 401);
  });

  test('the client’s session cannot open the owner panel', async () => {
    const r = await call('GET', '/owner/api/accounts', undefined, { Cookie: globalThis.clientCookie });
    assert.equal(r.status, 401);
  });

  test('logout ends the client session', async () => {
    const out = await call('POST', '/web/api/logout', {}, { Cookie: globalThis.clientCookie });
    assert.equal(out.status, 200);
    const r = await call('GET', '/web/api/dashboard', undefined, { Cookie: globalThis.clientCookie });
    assert.equal(r.status, 401);
  });
});
