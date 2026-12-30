/**
 * Phone VPN access: who may be on the hub, and what each phone may reach.
 * Run: node --test test/vpn.test.js
 */
import { test, describe, before, after, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter, RouterOsAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { createVpnAccess } from '../src/vpn.js';
import { nowIso } from '../src/util.js';

// ---- a pretend hub: the parts of RouterOS REST the adapter uses -------------------------------

function fakeHub() {
  const state = { peers: [], rules: [], log: [], auth: new Set(), next: 1 };
  const server = createServer((req, res) => {
    let raw = '';
    req.on('data', (c) => { raw += c; });
    req.on('end', () => {
      const u = new URL(req.url, 'http://hub');
      state.auth.add(req.headers.authorization);
      const body = raw ? JSON.parse(raw) : {};
      const path = decodeURIComponent(u.pathname.replace('/rest', ''));
      const table = path.startsWith('/interface/wireguard/peers') ? state.peers : path.startsWith('/ip/firewall/filter') ? state.rules : null;
      state.log.push({ method: req.method, path, query: u.search, body });
      const reply = (code, json) => { res.writeHead(code, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(json)); };
      if (!table) return reply(404, { error: 404 });
      const id = path.split('/').length > 4 + (table === state.peers ? 0 : 0) ? path.split('/').pop() : null;
      const isItem = id && id.startsWith('*');
      if (req.method === 'GET') {
        const q = Object.fromEntries(u.searchParams);
        return reply(200, table.filter((r) => Object.entries(q).every(([k, v]) => r[k] === v)));
      }
      if (req.method === 'PUT') { const row = { '.id': `*${state.next++}`, ...body }; table.push(row); return reply(201, row); }
      const at = table.findIndex((r) => r['.id'] === id);
      if (!isItem || at < 0) return reply(404, { error: 404 });
      if (req.method === 'PATCH') { Object.assign(table[at], body); return reply(200, table[at]); }
      if (req.method === 'DELETE') { table.splice(at, 1); return reply(204, {}); }
      return reply(405, {});
    });
  });
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({ server, state, url: `http://127.0.0.1:${server.address().port}` })));
}

const key = (n) => Buffer.alloc(32, n).toString('base64');
const writes = (log) => log.filter((e) => e.method !== 'GET');

describe('RouterOS adapter against a pretend hub', () => {
  let hub, wg;
  before(async () => {
    hub = await fakeHub();
    wg = new RouterOsAdapter({ wgRouterosUrl: hub.url, wgRouterosUser: 'api', wgRouterosPassword: 'pw', wgRouterosFingerprint: '', wgRouterosAllowHttp:true, wgInterface: 'wg-isp' });
  });
  after(() => new Promise((resolve) => hub.server.close(resolve)));
  beforeEach(() => { hub.state.peers.length = 0; hub.state.rules.length = 0; hub.state.log.length = 0; });

  test('addPeer adds a /32 peer once and corrects it when called again', async () => {
    await wg.addPeer({ publicKey: key(1), tunnelIp: '10.99.200.2', comment: 'phone a' });
    assert.equal(hub.state.peers.length, 1);
    assert.deepEqual(
      { i: hub.state.peers[0].interface, k: hub.state.peers[0]['public-key'], a: hub.state.peers[0]['allowed-address'], c: hub.state.peers[0].comment },
      { i: 'wg-isp', k: key(1), a: '10.99.200.2/32', c: 'phone a' },
    );
    await wg.addPeer({ publicKey: key(1), tunnelIp: '10.99.200.2', comment: 'phone a (renamed)' });
    assert.equal(hub.state.peers.length, 1, 'not added twice');
    assert.equal(hub.state.peers[0].comment, 'phone a (renamed)');
    assert.ok([...hub.state.auth].every((a) => a === `Basic ${Buffer.from('api:pw').toString('base64')}`));
  });

  test('removePeer removes only that peer, and does nothing when it is not there', async () => {
    await wg.addPeer({ publicKey: key(1), tunnelIp: '10.99.200.2', comment: 'a' });
    await wg.addPeer({ publicKey: key(2), tunnelIp: '10.99.200.3', comment: 'b' });
    await wg.removePeer({ publicKey: key(1) });
    assert.deepEqual(hub.state.peers.map((p) => p['public-key']), [key(2)]);
    await wg.removePeer({ publicKey: key(9) });
    assert.equal(hub.state.peers.length, 1);
  });

  test('setAccess writes one accept rule per router in the aramtek-vpn chain', async () => {
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5', '10.99.0.6'] });
    assert.deepEqual(hub.state.rules.map(({ chain, action, comment, ...r }) => ({ chain, action, comment, src: r['src-address'], dst: r['dst-address'] })), [
      { chain: 'aramtek-vpn', action: 'accept', comment: 'aramtek-vpn:10.99.200.2>10.99.0.5', src: '10.99.200.2', dst: '10.99.0.5' },
      { chain: 'aramtek-vpn', action: 'accept', comment: 'aramtek-vpn:10.99.200.2>10.99.0.6', src: '10.99.200.2', dst: '10.99.0.6' },
    ]);
  });

  test('repeating the same setAccess changes nothing on the hub', async () => {
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5'] });
    hub.state.log.length = 0;
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5'] });
    assert.deepEqual(writes(hub.state.log), []);
  });

  test('setAccess removes only the pairs that are no longer wanted', async () => {
    hub.state.rules.push({ '.id': '*900', chain: 'aramtek-vpn', action: 'accept', comment: 'by hand', 'src-address': '10.99.200.9', 'dst-address': '10.99.0.9' });
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5', '10.99.0.6'] });
    await wg.setAccess({ from: '10.99.200.20', to: ['10.99.0.7'] }); // 10.99.200.2 is a prefix of this one
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.6'] });
    const comments = hub.state.rules.map((r) => r.comment).sort();
    assert.deepEqual(comments, ['aramtek-vpn:10.99.200.2>10.99.0.6', 'aramtek-vpn:10.99.200.20>10.99.0.7', 'by hand'].sort());
  });

  test('an empty list takes away everything of that phone and nothing else', async () => {
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5'] });
    await wg.setAccess({ from: '10.99.200.3', to: ['10.99.0.6'] });
    await wg.setAccess({ from: '10.99.200.2', to: [] });
    assert.deepEqual(hub.state.rules.map((r) => r.comment), ['aramtek-vpn:10.99.200.3>10.99.0.6']);
  });

  test('duplicate rules left by an earlier failure are cleaned up', async () => {
    const dup = { chain: 'aramtek-vpn', action: 'accept', comment: 'aramtek-vpn:10.99.200.2>10.99.0.5', 'src-address': '10.99.200.2', 'dst-address': '10.99.0.5' };
    hub.state.rules.push({ '.id': '*801', ...dup }, { '.id': '*802', ...dup });
    await wg.setAccess({ from: '10.99.200.2', to: ['10.99.0.5'] });
    assert.equal(hub.state.rules.length, 1);
  });
});

// ---- the server ----------------------------------------------------------------------------------

const ADMIN_KEY = 'admin-key-for-testing-at-least-24-chars';
const ADMIN = { 'x-admin-key': ADMIN_KEY };
let server, base, db, cfg, wg, vpn;
let n = 0;

async function call(method, path, body, headers = {}) {
  const opts = { method, headers: { 'Content-Type': 'application/json', ...headers } };
  if (body !== undefined) opts.body = JSON.stringify(body);
  const res = await fetch(base + path, opts);
  return { status: res.status, body: await res.json().catch(() => ({})), headers: res.headers };
}

/** An account with a licence, a device token and (optionally) one router. */
async function client({ licence = 30, router = true } = {}) {
  n++;
  const email = `vpn${n}@example.com`;
  const made = await call('POST', '/admin/accounts', { full_name: 'T', network_name: 'N', email, phone: `96393300${String(n).padStart(4, '0')}`, password: 'password123' }, ADMIN);
  assert.equal(made.status, 200, JSON.stringify(made.body));
  const id = made.body.id;
  let licenceId = null;
  if (licence) licenceId = (await call('POST', `/admin/accounts/${id}/licences`, { days: licence }, ADMIN)).body.id;
  // These VPN tests model accounts with already-running paid time.
  if(licenceId) db.prepare("UPDATE licences SET status='active',starts_at=?,expires_at=?,pending_days=0 WHERE id=?").run(nowIso(),new Date(Date.now()+licence*86400000).toISOString(),licenceId);
  const token = (await call('POST', '/auth/login', { email, password: 'password123', client_id: 'd', device_name: 'T' })).body.token;
  const auth = { Authorization: `Bearer ${token}` };
  let r = null;
  if (router) r = (await call('POST', '/routers', { serial: `VPNRTR${String(n).padStart(4, '0')}`, name: 'r' }, auth)).body;
  const device=db.prepare("SELECT * FROM devices WHERE account_id=?").get(id);
  return { id, email, auth, device, router: r, licenceId, register: (k) => call('POST', '/account/vpn', { public_key: k }, auth) };
}

const peers = (accountId) => db.prepare('SELECT * FROM vpn_peers WHERE account_id = ? ORDER BY id').all(accountId);
const actions = (accountId) => db.prepare('SELECT action FROM audit WHERE account_id = ? ORDER BY id').all(accountId).map((r) => r.action);
const expire = (licenceId) => db.prepare("UPDATE licences SET expires_at = ? WHERE id = ?").run(new Date(Date.now() - 1000).toISOString(), licenceId);

before(async () => {
  cfg = loadConfig({}, { masterKey: 'a'.repeat(64), adminKey: ADMIN_KEY, dbPath: ':memory:', licenceKeyPath: ':memory:', loginPerMinute: 1000, minPassword: 8, wgFirewall: true });
  db = openDb(':memory:');
  wg = new NoneAdapter();
  server = createApp(db, cfg, wg);
  vpn = server.vpnAccess;
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
});
after(() => new Promise((resolve) => server.close(resolve)));

describe('registering a phone', () => {
  test('needs an active licence', async () => {
    const c = await client({ licence: 0, router: false });
    const r = await c.register(key(10));
    assert.equal(r.status, 403);
    assert.equal(peers(c.id).length, 0);
    assert.ok(!wg.peers.has(key(10)));
  });

  test('refuses an invalid key and an unauthenticated call', async () => {
    const c = await client({ router: false });
    assert.equal((await c.register('not-a-key')).status, 400);
    assert.equal((await call('POST', '/account/vpn', { public_key: key(11) })).status, 401);
  });

  test('gives the phone an address, puts it on the hub, and returns the same address next time', async () => {
    const c = await client();
    const first = await c.register(key(12));
    assert.equal(first.status, 200, JSON.stringify(first.body));
    assert.match(first.body.tunnel_ip, /^10\.99\.200\.\d+$/);
    assert.equal(first.body.allowed_ips, '10.99.0.0/16');
    assert.equal(wg.peers.get(key(12)).tunnelIp, first.body.tunnel_ip);
    const again = await c.register(key(12));
    assert.equal(again.body.tunnel_ip, first.body.tunnel_ip);
    assert.equal(peers(c.id).length, 1);
    assert.ok(actions(c.id).includes('vpn.register'));
  });

  test('concurrent registration of the same phone serializes the hub write', async () => {
    const c = await client({ router: false });
    const hub = new NoneAdapter();
    const originalAdd = hub.addPeer.bind(hub);
    let calls = 0;
    let release;
    let started;
    const gate = new Promise(resolve => { release = resolve; });
    const entered = new Promise(resolve => { started = resolve; });
    hub.addPeer = async (peer) => {
      calls++;
      started();
      await gate;
      return originalAdd(peer);
    };
    const v = createVpnAccess(db, cfg, hub, { error() {} });
    const account = { id: c.id, email: c.email };
    const first = v.register(account, key(15), c.device);
    await entered;
    const second = v.register(account, key(15), c.device);
    await new Promise(resolve => setImmediate(resolve));
    const overlappingCalls = calls;
    release();
    const results = await Promise.all([first, second]);
    assert.equal(overlappingCalls, 1);
    assert.equal(calls, 1);
    assert.deepEqual(results.map(r => r.status), [200, 200]);
    assert.equal(results[0].tunnelIp, results[1].tunnelIp);
    assert.equal(peers(c.id).length, 1);
  });

  test('a key registered by another account is refused', async () => {
    const a = await client(); const b = await client();
    assert.equal((await a.register(key(13))).status, 200);
    assert.equal((await b.register(key(13))).status, 409);
  });

  test('if the hub cannot add the phone nothing is left behind, and the address is free again', async () => {
    const c = await client({ router: false });
    const broken = new NoneAdapter();
    broken.addPeer = async () => { throw new Error('hub down'); };
    const v = createVpnAccess(db, cfg, broken, { error() {} });
    const r = await v.register({ id: c.id, email: c.email }, key(14), c.device);
    assert.equal(r.status, 502);
    assert.equal(peers(c.id).length, 0);
    const ok = await vpn.register({ id: c.id, email: c.email }, key(14), c.device);
    assert.equal(ok.status, 200);
  });
});

describe('device-bound VPN entitlement', () => {
  const secondDevice = async c => {
    const login=await call('POST','/auth/login',{email:c.email,password:'password123',client_id:'second',device_name:'Second'});
    assert.equal(login.status,200);
    const auth={Authorization:`Bearer ${login.body.token}`};
    return {auth,device:db.prepare("SELECT * FROM devices WHERE account_id=? AND client_id='second'").get(c.id),register:k=>call('POST','/account/vpn',{public_key:k},auth)};
  };
  test('logging out one phone immediately revokes only its tunnel and frees its address',async()=>{
    const c=await client(), d=await secondDevice(c);
    const first=await c.register(key(60)), second=await d.register(key(61));
    assert.equal(first.status,200); assert.equal(second.status,200);
    assert.notEqual(first.body.tunnel_ip,second.body.tunnel_ip);
    assert.equal((await call('DELETE','/auth/device',undefined,c.auth)).status,200);
    assert.ok(!wg.peers.has(key(60)) && wg.peers.has(key(61)));
    assert.ok(!wg.access.has(first.body.tunnel_ip));
    assert.equal(peers(c.id).length,1);
    assert.equal((await c.register(key(60))).status,401);
    await vpn.reconcile(); assert.ok(!wg.peers.has(key(60)));
  });
  test('owner termination and password reset revoke device keys without affecting another account',async()=>{
    const email='vpn-device-owner@example.com';
    const secret=createOwner(db,cfg,email,'owner-password-123').secret;
    const login=await call('POST','/owner/api/login',{email,password:'owner-password-123',code:totpAt(secret,Date.now())});
    const auth={Cookie:login.headers.get('set-cookie').split(';')[0]};
    const c=await client(), d=await secondDevice(c), other=await client();
    await c.register(key(62)); await d.register(key(63)); await other.register(key(64));
    assert.equal((await call('POST',`/owner/api/accounts/${c.id}/end-session`,{device:c.device.id},auth)).status,200);
    assert.ok(!wg.peers.has(key(62)) && wg.peers.has(key(63)));
    assert.equal((await call('POST',`/owner/api/accounts/${c.id}/password`,{password:'new-password-123'},auth)).status,200);
    assert.ok(!wg.peers.has(key(63)) && wg.peers.has(key(64)));
    assert.equal((await d.register(key(63))).status,401);
  });
  test('token rotation invalidates previous VPN, and the new session can re-register the existing key',async()=>{
    const c=await client(); await c.register(key(65));
    const login=await call('POST','/auth/login',{email:c.email,password:'password123',client_id:'d',device_name:'T'});
    assert.equal(login.status,200); await vpn.idle();
    assert.ok(!wg.peers.has(key(65)));
    assert.equal((await c.register(key(65))).status,401);
    const r=await call('POST','/account/vpn',{public_key:key(65)},{Authorization:`Bearer ${login.body.token}`});
    assert.equal(r.status,200); assert.ok(wg.peers.has(key(65)));
  });
  test('one peer per device; rotation reclaims the old key and never shares a live key with another device',async()=>{
    const c=await client(), d=await secondDevice(c);
    const first=await c.register(key(66)); assert.equal(first.status,200);
    assert.equal((await d.register(key(66))).status,409);
    const second=await c.register(key(67)); assert.equal(second.status,200);
    assert.equal(first.body.tunnel_ip,second.body.tunnel_ip);
    assert.ok(!wg.peers.has(key(66)) && wg.peers.has(key(67)));
    assert.equal(peers(c.id).length,1);
  });
  test('failed revocation retains the address until the hub confirms removal',async()=>{
    const c=await client({router:false}); const hub=new NoneAdapter();
    const v=createVpnAccess(db,cfg,hub,{error(){}});
    await v.register({id:c.id},key(68),c.device);
    const address=peers(c.id)[0].tunnel_ip;
    const remove=hub.removePeer.bind(hub); let fail=true;
    hub.removePeer=async args=>{if(fail)throw Error('offline');return remove(args)};
    db.prepare('DELETE FROM devices WHERE id=?').run(c.device.id);
    await v.sweep(); assert.equal(peers(c.id)[0].tunnel_ip,address);
    assert.ok(hub.peers.has(key(68))); assert.notEqual(v.allocate(),address);
    assert.equal((await v.register({id:c.id},key(68),c.device)).status,401);
    fail=false; await v.sweep(); assert.equal(peers(c.id).length,0);
    assert.ok(!hub.peers.has(key(68)));
  });
  test('logout reports pending hub revocation, and a queued sweep finishes it',async()=>{
    const c=await client(); const registered=await c.register(key(71));assert.equal(registered.status,200);
    const remove=wg.removePeer.bind(wg);wg.removePeer=async args=>{if(args.publicKey===key(71))throw Error('hub temporarily unavailable');return remove(args)};
    try {
      const r=await call('DELETE','/auth/device',undefined,c.auth);
      assert.equal(r.status,200);assert.equal(r.body.vpn_pending,true);
      assert.ok(wg.peers.has(key(71)));assert.ok(!wg.access.has(registered.body.tunnel_ip));
      assert.equal((await c.register(key(71))).status,401);
    } finally {wg.removePeer=remove;}
    await vpn.sweep();assert.ok(!wg.peers.has(key(71)));assert.equal(peers(c.id).length,0);
  });
  test('key rotation cannot reserve another address while previous removal fails',async()=>{
    const c=await client(), hub=new NoneAdapter(),v=createVpnAccess(db,cfg,hub,{error(){}});
    const first=await v.register({id:c.id},key(72),c.device);assert.equal(first.status,200);
    const remove=hub.removePeer.bind(hub);hub.removePeer=async()=>{throw Error('down')};
    assert.equal((await v.register({id:c.id},key(73),c.device)).status,502);
    assert.equal(peers(c.id).length,1);assert.ok(!hub.peers.has(key(73)));
    hub.removePeer=remove;
    const next=await v.register({id:c.id},key(73),c.device);assert.equal(next.status,200);
    assert.equal(next.tunnelIp,first.tunnelIp);assert.ok(!hub.peers.has(key(72)));
  });
  test('logout during a delayed hub grant does not leave the key authorized',async()=>{
    const c=await client({router:false}), hub=new NoneAdapter();
    let resume, entered; const wait=new Promise(r=>resume=r), started=new Promise(r=>entered=r);
    const add=hub.addPeer.bind(hub);hub.addPeer=async p=>{entered();await wait;return add(p)};
    const v=createVpnAccess(db,cfg,hub,{error(){}});
    const reg=v.register({id:c.id},key(69),c.device);await started;
    db.prepare('DELETE FROM devices WHERE id=?').run(c.device.id);
    resume();assert.equal((await reg).status,401);
    assert.ok(!hub.peers.has(key(69)));assert.equal(peers(c.id).length,0);
  });
  test('legacy unbound keys are removed, then the authenticated app may register its key again',async()=>{
    const c=await client({router:false});const k=key(70),ip=vpn.allocate();
    db.prepare('INSERT INTO vpn_peers(account_id,public_key,tunnel_ip,created_at,on_hub) VALUES(?,?,?,?,1)').run(c.id,k,ip,nowIso());
    wg.peers.set(k,{tunnelIp:ip});await vpn.sweep();
    assert.ok(!wg.peers.has(k));assert.equal(peers(c.id).length,0);
    assert.equal((await c.register(k)).status,200);assert.equal(peers(c.id)[0].device_id,c.device.id);
  });
});

describe('a phone reaches only its own routers', () => {
  test('rules name the phone and the routers of the same account only', async () => {
    const a = await client(); const b = await client();
    const pa = (await a.register(key(20))).body.tunnel_ip;
    const pb = (await b.register(key(21))).body.tunnel_ip;
    await vpn.idle();
    assert.deepEqual([...wg.access.get(pa)], [a.router.tunnel_ip]);
    assert.deepEqual([...wg.access.get(pb)], [b.router.tunnel_ip]);
    assert.ok(!wg.access.get(pa).has(b.router.tunnel_ip), 'A cannot reach B’s router');
  });

  test('adding a router opens it to the phone and removing it closes it again', async () => {
    const c = await client({ router: false });
    const phone = (await c.register(key(22))).body.tunnel_ip;
    assert.equal(wg.access.get(phone), undefined, 'no router yet: nothing to reach');
    const r = (await call('POST', '/routers', { serial: 'VPNLATE0001', name: 'late' }, c.auth)).body;
    await vpn.idle();
    assert.deepEqual([...wg.access.get(phone)], [r.tunnel_ip]);
    await call('DELETE', `/routers/${r.id}`, {expected_revision:(await call('GET',`/routers/${r.id}`,undefined,c.auth)).body.identity_revision}, c.auth);
    await vpn.idle();
    assert.equal(wg.access.get(phone), undefined);
  });

  test('without WG_FIREWALL the server writes no rules', async () => {
    const quiet = new NoneAdapter();
    const v = createVpnAccess(db, { ...cfg, wgFirewall: false }, quiet);
    const c = await client();
    await v.register({ id: c.id, email: c.email }, key(23), c.device);
    await v.sync(c.id);
    assert.equal(quiet.access.size, 0);
    assert.equal(quiet.peers.size, 1);
  });
});

describe('access ends with the licence and comes back with it', () => {
  test('an expired licence removes the phone from the hub within a sweep', async () => {
    const c = await client();
    const phone = (await c.register(key(30))).body.tunnel_ip;
    await vpn.idle();
    expire(c.licenceId);
    assert.equal(wg.peers.has(key(30)), true, 'still there until the sweep runs');
    await vpn.sweep();
    assert.equal(wg.peers.has(key(30)), false);
    assert.equal(wg.access.get(phone), undefined);
    assert.equal(peers(c.id)[0].on_hub, 0);
    assert.ok(actions(c.id).includes('vpn.revoke'));
    assert.equal((await c.register(key(30))).status, 403, 'and it cannot come back by registering again');
  });

  test('renewing the licence restores the same phone with the same address', async () => {
    const c = await client();
    const phone = (await c.register(key(31))).body.tunnel_ip;
    expire(c.licenceId);
    await vpn.sweep();
    assert.equal(wg.peers.has(key(31)), false);
    const ext = await call('POST', `/admin/licences/${c.licenceId}/extend`, { days: 30 }, ADMIN);
    assert.equal(ext.status, 200);
    await vpn.idle();
    assert.equal(wg.peers.get(key(31)).tunnelIp, phone);
    assert.deepEqual([...wg.access.get(phone)], [c.router.tunnel_ip]);
    assert.ok(actions(c.id).includes('vpn.grant'));
    assert.equal((await c.register(key(31))).body.tunnel_ip, phone);
  });

  test('disabling the account revokes the phone; enabling requires a fresh sign-in', async () => {
    const ownerCfg = cfg;
    const secret = createOwner(db, ownerCfg, 'vpn-owner@example.com', 'owner-password-123').secret;
    const login = await call('POST', '/owner/api/login', { email: 'vpn-owner@example.com', password: 'owner-password-123', code: totpAt(secret, Date.now()) });
    assert.equal(login.status, 200, JSON.stringify(login.body));
    const cookie = login.headers.get('set-cookie').split(';')[0];
    const c = await client();
    await c.register(key(32));
    const off = await call('POST', `/owner/api/accounts/${c.id}/disabled`, { disabled: true }, { Cookie: cookie });
    assert.equal(off.status, 200);
    await vpn.idle();
    assert.equal(wg.peers.has(key(32)), false);
    const on = await call('POST', `/owner/api/accounts/${c.id}/disabled`, { disabled: false }, { Cookie: cookie });
    assert.equal(on.status, 200);
    await vpn.idle();
    assert.equal(wg.peers.has(key(32)), false);
    assert.equal(db.prepare("SELECT count(*) n FROM devices WHERE account_id=?").get(c.id).n,0);
  });

  test('a sweep with nothing to do makes no calls to the hub', async () => {
    const counted = new NoneAdapter();
    const calls = [];
    for (const m of ['addPeer', 'removePeer', 'setAccess']) { const f = counted[m].bind(counted); counted[m] = (...a) => { calls.push(m); return f(...a); }; }
    const v = createVpnAccess(db, cfg, counted);
    const c = await client();
    await v.register({ id: c.id, email: c.email }, key(33), c.device);
    calls.length = 0;
    await v.sweep(); await v.sweep();
    assert.deepEqual(calls, []);
  });

  test('a router added in a way that has no hook is still picked up by the sweep', async () => {
    const c = await client({ router: false });
    const phone = (await c.register(key(34))).body.tunnel_ip;
    db.prepare("INSERT INTO routers (account_id, name, serial, tunnel_index, tunnel_ip, created_at) VALUES (?, 'x', 'VPNHAND0001', 900, '10.99.3.132', ?)").run(c.id, nowIso());
    await vpn.sweep();
    assert.ok(!wg.access.get(phone)?.has('10.99.3.132'));
    db.prepare("UPDATE licences SET serial='VPNHAND0001' WHERE id=?").run(c.licenceId);
    await vpn.sweep();
    assert.deepEqual([...wg.access.get(phone)], ['10.99.3.132']);
  });
});

describe('when the hub fails', () => {
  test('a failed removal is kept and retried, and the firewall rules go first', async () => {
    const flaky = new NoneAdapter();
    const order = [];
    let failRemove = true;
    const addPeer = flaky.addPeer.bind(flaky); const setAccess = flaky.setAccess.bind(flaky);
    flaky.addPeer = async (a) => { order.push('add'); return addPeer(a); };
    flaky.setAccess = async (a) => { order.push(`access:${a.to.length}`); return setAccess(a); };
    flaky.removePeer = async ({ publicKey }) => { order.push('remove'); if (failRemove) throw new Error('hub down'); flaky.peers.delete(publicKey); };
    const errors = [];
    const v = createVpnAccess(db, cfg, flaky, { error: (m) => errors.push(m) });
    const c = await client();
    const phone = (await v.register({ id: c.id, email: c.email }, key(40), c.device)).tunnelIp;
    expire(c.licenceId);
    order.length = 0;
    await v.sweep();
    assert.deepEqual(order, ['access:0', 'remove'], 'rules are taken away before the peer');
    assert.equal(flaky.access.get(phone), undefined);
    assert.equal(peers(c.id)[0].on_hub, 1, 'still counted as on the hub, so it is tried again');
    assert.match(errors[0], /could not update the hub/);
    failRemove = false;
    await v.sweep();
    assert.equal(flaky.peers.has(key(40)), false);
    assert.equal(peers(c.id)[0].on_hub, 0);
  });

  test('a failed grant is retried by the next sweep', async () => {
    const flaky = new NoneAdapter();
    let fail = false;
    const addPeer = flaky.addPeer.bind(flaky);
    flaky.addPeer = async (a) => { if (fail) throw new Error('hub down'); return addPeer(a); };
    const v = createVpnAccess(db, cfg, flaky, { error() {} });
    const c = await client();
    await v.register({ id: c.id, email: c.email }, key(41), c.device);
    expire(c.licenceId); await v.sweep();
    // Renewed directly in the database, so only this test's own instance reacts to it.
    db.prepare('UPDATE licences SET expires_at = ? WHERE id = ?').run(new Date(Date.now() + 30 * 86_400_000).toISOString(), c.licenceId);
    fail = true; await v.sweep();
    assert.equal(flaky.peers.has(key(41)), false);
    fail = false; await v.sweep();
    assert.equal(flaky.peers.has(key(41)), true);
  });

  test('reconcile puts a rebuilt hub back as the database says, and removes phones that have lost access', async () => {
    const fresh = new NoneAdapter();
    const v = createVpnAccess(db, cfg, fresh);
    const good = await client(); const lapsed = await client();
    await v.register({ id: good.id, email: good.email }, key(42), good.device);
    await v.register({ id: lapsed.id, email: lapsed.email }, key(43), lapsed.device);
    expire(lapsed.licenceId);
    const rebuilt = new NoneAdapter();
    rebuilt.peers.set(key(43), { tunnelIp: 'x', comment: 'left over' });
    const v2 = createVpnAccess(db, cfg, rebuilt);
    await v2.reconcile();
    assert.equal(rebuilt.peers.has(key(42)), true);
    assert.equal(rebuilt.peers.has(key(43)), false, 'a lapsed phone does not survive a rebuild');
    assert.ok(rebuilt.access.has(peers(good.id)[0].tunnel_ip));
  });
});

describe('addresses', () => {
  test('the lowest free address is used and an address in use is never handed out twice', async () => {
    const c = await client({ router: false });
    const d = await client({ router: false });
    const a = (await c.register(key(50))).body.tunnel_ip;
    const b = (await d.register(key(51))).body.tunnel_ip;
    assert.notEqual(a, b);
    assert.equal((await call('DELETE','/auth/device',undefined,c.auth)).status,200);
    const e = await client({ router: false });
    const next = (await e.register(key(52))).body.tunnel_ip;
    assert.equal(next, a, 'the freed address is reused after confirmed removal');
    assert.notEqual(next, b, 'and the one still in use is not');
  });

  test('when the range is full the answer is 503', async () => {
    const small = loadConfig({}, { ...cfg, vpnBase: '10.98.200.0' });
    const v = createVpnAccess(db, small, new NoneAdapter());
    const c = await client({ router: false });
    for (let i = 2; i <= 251; i++) {
      db.prepare('INSERT INTO vpn_peers (account_id, public_key, tunnel_ip, created_at) VALUES (?, ?, ?, ?)').run(c.id, `fill${i}`, `10.98.200.${i}`, nowIso());
    }
    const r = await v.register({ id: c.id, email: c.email }, key(53), c.device);
    assert.equal(r.status, 503);
  });
});

describe('older databases', () => {
  test('peers recorded before the new columns existed are treated as being on the hub', () => {
    const dir = mkdtempSync(join(tmpdir(), 'vpn-db-'));
    try {
      const path = join(dir, 'old.db');
      const old = new DatabaseSync(path);
      old.exec(`CREATE TABLE accounts (id INTEGER PRIMARY KEY AUTOINCREMENT, email TEXT UNIQUE NOT NULL, phone TEXT, password_hash TEXT NOT NULL, created_at TEXT NOT NULL, disabled INTEGER NOT NULL DEFAULT 0);
        INSERT INTO accounts (email, password_hash, created_at) VALUES ('o@x.io', 'x', 'now');
        CREATE TABLE vpn_peers (id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, public_key TEXT NOT NULL UNIQUE, tunnel_ip TEXT NOT NULL UNIQUE, created_at TEXT NOT NULL);
        INSERT INTO vpn_peers (account_id, public_key, tunnel_ip, created_at) VALUES (1, 'k', '10.99.200.2', 'now');`);
      old.close();
      const upgraded = openDb(path);
      const row = upgraded.prepare('SELECT on_hub, access_sig, device_id, session_hash FROM vpn_peers').get();
      assert.equal(row.on_hub, 1);
      assert.equal(row.access_sig, null);
      assert.equal(row.device_id,null); assert.equal(row.session_hash,null);
      assert.equal(upgraded.prepare("SELECT count(*) n FROM vpn_bound_peers").get().n,0);
      upgraded.close();
    } finally { rmSync(dir, { recursive: true, force: true }); }
  });
});
