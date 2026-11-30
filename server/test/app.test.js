/**
 * Integration tests for the ISP server HTTP API.
 * Uses node:test, a fake WireGuard adapter, and an in-memory SQLite database.
 * Run: node --test test/
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';

// ---- test client -------------------------------------------------------------------

function makeClient(base) {
  async function req(method, path, body, headers = {}) {
    const opts = { method, headers: { 'Content-Type': 'application/json', ...headers } };
    if (body) opts.body = JSON.stringify(body);
    const res = await fetch(base + path, opts);
    const json = await res.json().catch(() => ({}));
    return { status: res.status, body: json };
  }
  return {
    post: (path, body, h) => req('POST', path, body, h),
    get: (path, h) => req('GET', path, undefined, h),
    del: (path, h) => req('DELETE', path, undefined, h),
    auth: (token) => ({ Authorization: `Bearer ${token}` }),
  };
}

// ---- shared server setup -----------------------------------------------------------

let server, client, base;
const ADMIN_KEY = 'admin-key-for-testing-at-least-24-chars';

// Accounts are created by the app owner through the admin endpoint.
function adminPost(body) {
  return client.post('/admin/accounts', { full_name: 'Test Client', network_name: 'Test Net', ...body }, { 'x-admin-key': ADMIN_KEY });
}

before(async () => {
  const cfg = loadConfig({}, {
    masterKey: 'a'.repeat(64),
    adminKey: ADMIN_KEY,
    dbPath: ':memory:',
    maxDevices: 3,
    trialDays: 14,
    trialMaxRouters: 1,
    minPassword: 8,
    loginPerMinute: 1000,
  });
  const db = openDb(':memory:');
  const wg = new NoneAdapter();
  server = createApp(db, cfg, wg);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
  client = makeClient(base);
});

after(() => new Promise((resolve) => server.close(resolve)));

// ---- health ------------------------------------------------------------------------

describe('health', () => {
  test('GET /health returns ok', async () => {
    const r = await client.get('/health');
    assert.equal(r.status, 200);
    assert.equal(r.body.status, 'ok');
  });
});

// ---- registration ------------------------------------------------------------------

describe('register', () => {
  test('public self-registration is no longer available', async () => {
    const r = await client.post('/auth/register', {
      email: 'open@example.com', phone: '963933000009', password: 'password123',
    });
    assert.equal(r.status, 404);
  });

  test('admin creation without the admin key is refused', async () => {
    const r = await client.post('/admin/accounts', {
      email: 'x@example.com', phone: '963933000008', password: 'password123', full_name: 'X', network_name: 'X',
    });
    assert.equal(r.status, 403);
  });

  test('valid registration returns 200', async () => {
    const r = await adminPost({
      email: 'test@example.com', phone: '963933000001', password: 'password123',
    });
    assert.equal(r.status, 200, JSON.stringify(r.body));
    assert.ok(r.body.trial_expires_at);
  });

  test('duplicate email is rejected with 409', async () => {
    const r = await adminPost({
      email: 'test@example.com', phone: '963933000002', password: 'password123',
    });
    assert.equal(r.status, 409);
  });

  test('invalid email is rejected with 400', async () => {
    const r = await adminPost({
      email: 'not-an-email', phone: '963933000003', password: 'password123',
    });
    assert.equal(r.status, 400);
  });

  test('short password is rejected', async () => {
    const r = await adminPost({
      email: 'short@example.com', phone: '963933000004', password: 'short',
    });
    assert.equal(r.status, 400);
  });

  test('invalid phone (starts with 0) is rejected', async () => {
    const r = await adminPost({
      email: 'phone@example.com', phone: '0933000005', password: 'password123',
    });
    assert.equal(r.status, 400);
  });
});

// ---- login -------------------------------------------------------------------------

describe('login', () => {
  before(async () => {
    await adminPost({
      email: 'login@example.com', phone: '963933100001', password: 'correctpass',
    });
  });

  test('correct credentials return a token', async () => {
    const r = await client.post('/auth/login', {
      email: 'login@example.com', password: 'correctpass', client_id: 'dev1', device_name: 'Phone',
    });
    assert.equal(r.status, 200);
    assert.ok(typeof r.body.token === 'string' && r.body.token.length > 10);
  });

  test('wrong password returns 401', async () => {
    const r = await client.post('/auth/login', {
      email: 'login@example.com', password: 'wrong', client_id: 'dev1', device_name: 'Phone',
    });
    assert.equal(r.status, 401);
  });

  test('unknown email returns 401 (not 404)', async () => {
    const r = await client.post('/auth/login', {
      email: 'nobody@example.com', password: 'password123', client_id: 'x', device_name: 'x',
    });
    assert.equal(r.status, 401);
  });
});

// ---- account -----------------------------------------------------------------------

describe('account', () => {
  let tok;
  before(async () => {
    await adminPost({
      email: 'acct@example.com', phone: '963933200001', password: 'password123',
    });
    const r = await client.post('/auth/login', {
      email: 'acct@example.com', password: 'password123', client_id: 'acct-dev', device_name: 'Test',
    });
    tok = r.body.token;
  });

  test('GET /account returns email and licence', async () => {
    const r = await client.get('/account', client.auth(tok));
    assert.equal(r.status, 200);
    assert.equal(r.body.email, 'acct@example.com');
    assert.equal(r.body.licence.plan, 'trial');
    assert.ok(Array.isArray(r.body.devices));
  });

  test('GET /account without token returns 401', async () => {
    const r = await client.get('/account');
    assert.equal(r.status, 401);
  });
});

// ---- routers -----------------------------------------------------------------------

describe('routers', () => {
  let tok, routerId;
  before(async () => {
    await adminPost({
      email: 'rt@example.com', phone: '963933300001', password: 'password123',
    });
    const lr = await client.post('/auth/login', {
      email: 'rt@example.com', password: 'password123', client_id: 'rt-dev', device_name: 'Test',
    });
    tok = lr.body.token;
  });

  test('POST /routers creates a router', async () => {
    const r = await client.post('/routers', { name: 'HQ router' }, client.auth(tok));
    assert.equal(r.status, 201, JSON.stringify(r.body));
    assert.ok(typeof r.body.id === 'number');
    assert.ok(r.body.tunnel_ip.startsWith('10.99.'));
    // 10.99.0.1 belongs to the hub on the CCR and must never be given to a router.
    assert.notEqual(r.body.tunnel_ip, '10.99.0.1');
    routerId = r.body.id;
  });

  test('GET /routers lists the router', async () => {
    const r = await client.get('/routers', client.auth(tok));
    assert.equal(r.status, 200);
    assert.ok(r.body.some((x) => x.id === routerId));
  });

  test('GET /routers/:id returns the router', async () => {
    const r = await client.get(`/routers/${routerId}`, client.auth(tok));
    assert.equal(r.status, 200);
    assert.equal(r.body.id, routerId);
  });

  test('POST /routers fails when trial router limit reached', async () => {
    // Trial allows 1 router; a second one should fail.
    const r = await client.post('/routers', { name: 'Second router' }, client.auth(tok));
    assert.equal(r.status, 403);
  });

  test('POST /routers/:id/enroll returns a token and WireGuard config', async () => {
    const r = await client.post(`/routers/${routerId}/enroll`, {}, client.auth(tok));
    assert.equal(r.status, 200, JSON.stringify(r.body));
    assert.ok(typeof r.body.enroll_token === 'string');
    assert.ok(r.body.expires_at);
  });

  test('POST /routers/:id/ping accepts the enroll token', async () => {
    const enroll = await client.post(`/routers/${routerId}/enroll`, {}, client.auth(tok));
    const ping = await client.post(
      `/routers/${routerId}/ping`,
      { public_key: 'AAAA'.repeat(11), latency_ms: 42 },
      client.auth(enroll.body.enroll_token),
    );
    assert.equal(ping.status, 200, JSON.stringify(ping.body));
  });

  test('DELETE /routers/:id removes the router', async () => {
    const r = await client.del(`/routers/${routerId}`, client.auth(tok));
    assert.equal(r.status, 200);
    const check = await client.get(`/routers/${routerId}`, client.auth(tok));
    assert.equal(check.status, 404);
  });
});

// ---- device revocation -------------------------------------------------------------

describe('device revocation', () => {
  let tok;
  before(async () => {
    await adminPost({
      email: 'rev@example.com', phone: '963933400001', password: 'password123',
    });
    const r = await client.post('/auth/login', {
      email: 'rev@example.com', password: 'password123', client_id: 'rev-dev', device_name: 'Phone',
    });
    tok = r.body.token;
  });

  test('DELETE /auth/device revokes the token', async () => {
    const r = await client.del('/auth/device', client.auth(tok));
    assert.equal(r.status, 200);
    const r2 = await client.get('/account', client.auth(tok));
    assert.equal(r2.status, 401);
  });
});

// ---- admin -------------------------------------------------------------------------

describe('admin', () => {
  test('GET /admin/accounts with correct key returns a list', async () => {
    const r = await client.get('/admin/accounts', { 'x-admin-key': 'admin-key-for-testing-at-least-24-chars' });
    assert.equal(r.status, 200);
    assert.ok(Array.isArray(r.body));
  });

  test('GET /admin/accounts without key returns 403', async () => {
    const r = await client.get('/admin/accounts');
    assert.equal(r.status, 403);
  });
});

// ---- rate limiting -----------------------------------------------------------------

describe('rate limiting', () => {
  let limited, limitedBase;
  before(async () => {
    const cfg = loadConfig({}, {
      masterKey: 'b'.repeat(64), dbPath: ':memory:', minPassword: 8,
      loginPerMinute: 2,
    });
    limited = createApp(openDb(':memory:'), cfg, new NoneAdapter());
    await new Promise((resolve) => limited.listen(0, '127.0.0.1', resolve));
    limitedBase = `http://127.0.0.1:${limited.address().port}`;
  });
  after(() => new Promise((resolve) => limited.close(resolve)));

  test('failed logins stop after the configured limit', async () => {
    const c = makeClient(limitedBase);
    const statuses = [];
    for (let i = 0; i < 3; i++) {
      const r = await c.post('/auth/login', { email: 'nobody@example.com', password: 'x', client_id: 'c', device_name: 'd' });
      statuses.push(r.status);
    }
    assert.deepEqual(statuses, [401, 401, 429]);
  });
});
