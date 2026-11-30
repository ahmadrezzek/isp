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
    trialDays: 14,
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
    const r = await call('POST', '/owner/api/login', { email: OWNER_EMAIL, password: OWNER_PASS, code: totpAt(secret, Date.now()) });
    assert.equal(r.status, 200, r.text);
    const setCookie = r.headers.get('set-cookie');
    assert.match(setCookie, /owner_sid=/);
    assert.match(setCookie, /HttpOnly/);
    assert.match(setCookie, /SameSite=Strict/);
    cookie = setCookie.split(';')[0];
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

  test('add a licence for a router serial', async () => {
    const r = await call('POST', `/owner/api/accounts/${accountId}/licences`, { serial: 'PANEL00001', days: 10 }, withCookie());
    assert.equal(r.status, 200, r.text);
    licenceId = r.body.id;
  });

  test('the account list shows the licence as active', async () => {
    const r = await call('GET', '/owner/api/accounts', undefined, withCookie());
    const acc = r.body.find((a) => a.id === accountId);
    assert.ok(acc);
    assert.equal(acc.licences.length, 1);
    assert.equal(acc.licences[0].serial, 'PANEL00001');
    assert.equal(acc.licences[0].active, true);
  });

  test('extend the licence', async () => {
    const r = await call('POST', `/owner/api/licences/${licenceId}/extend`, { days: 30 }, withCookie());
    assert.equal(r.status, 200, r.text);
    assert.ok(Date.parse(r.body.expires_at) > Date.now() + 39 * 86_400_000);
  });

  test('a duplicate serial is refused', async () => {
    const r = await call('POST', `/owner/api/accounts/${accountId}/licences`, { serial: 'PANEL00001', days: 5 }, withCookie());
    assert.equal(r.status, 409);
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
