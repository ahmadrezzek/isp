/**
 * The client's file in the owner panel: what the client did in the app, the note beside each backup,
 * daily backups, and deleting an account for good.
 * Run: node --test test/account-file.test.js
 */
import { test, describe, before, after, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, existsSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { hashPassword, nowIso, sha256 } from '../src/util.js';

/** A hub that can be switched off, to see what happens when it cannot be reached. */
class FlakyHub extends NoneAdapter {
  down = false;
  async removePeer(p) { if (this.down) throw new Error('hub unreachable'); return super.removePeer(p); }
  async setAccess(a) { if (this.down) throw new Error('hub unreachable'); return super.setAccess(a); }
}

let server, base, cfg, db, dir, hub, ownerCookie;
let seq = 0;

const exportText = ({ rules = ['add action=accept chain=input protocol=icmp'], cards = ['add name=card1 password=card-pass-1 profile=default'] } = {}) => [
  '# 2026-12-10 10:00:00 by RouterOS 7.16', '# model = CCR1009', '/ip firewall filter', ...rules,
  '/ip hotspot user', ...cards, '',
].join('\n');

/** An account with a device token, a router (with a router token and a public key on the hub) and optionally a phone. */
function makeClient({ phone = false } = {}) {
  const n = ++seq;
  const email = `client${n}@example.com`;
  const accountId = Number(db.prepare(
    'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
  ).run(email, `96393390${String(n).padStart(4, '0')}`, hashPassword('client-password-1'), 'Client', `Net ${n}`, nowIso(), nowIso()).lastInsertRowid);
  const client = `client-token-${n}`;
  db.prepare('INSERT INTO devices (account_id, client_id, name, token_hash, created_at, last_seen) VALUES (?, ?, ?, ?, ?, ?)')
    .run(accountId, 'dev-1', 'Samsung A54', sha256(client), nowIso(), nowIso());
  db.prepare("INSERT INTO licences (account_id, serial, plan, status, starts_at, expires_at, created_at) VALUES (?, ?, 'trial', 'active', ?, ?, ?)")
    .run(accountId, `SERIAL${String(n).padStart(4, '0')}`, nowIso(), new Date(Date.now() + 30 * 86_400_000).toISOString(), nowIso());
  const routerKey = Buffer.alloc(32, n).toString('base64');
  const routerToken = `router-token-${n}`;
  const routerId = Number(db.prepare(
    'INSERT INTO routers (account_id, name, serial, tunnel_index, tunnel_ip, public_key, created_at, router_token_hash, last_seen) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
  ).run(accountId, 'Tower', `SERIAL${String(n).padStart(4, '0')}`, 100 + n, `10.99.0.${100 + n}`, routerKey, nowIso(), sha256(routerToken), nowIso()).lastInsertRowid);
  hub.peers.set(routerKey, { tunnelIp: `10.99.0.${100 + n}`, comment: email });
  const out = { n, email, accountId, client, routerId, routerKey, routerToken };
  if (phone) {
    out.phoneKey = Buffer.alloc(32, 200 + n).toString('base64');
    out.phoneIp = `10.99.200.${n + 1}`;
    db.prepare('INSERT INTO vpn_peers (account_id, public_key, tunnel_ip, created_at, on_hub, access_sig, device_id, session_hash) VALUES (?, ?, ?, ?, 1, ?, ?, ?)')
      .run(accountId, out.phoneKey, out.phoneIp, nowIso(), `10.99.0.${100 + n}`, db.prepare('SELECT id FROM devices WHERE account_id=?').get(accountId).id, sha256(client));
    hub.peers.set(out.phoneKey, { tunnelIp: out.phoneIp, comment: `phone ${email}` });
    hub.access.set(out.phoneIp, new Set([`10.99.0.${100 + n}`]));
  }
  return out;
}

async function call(method, path, { body, headers = {} } = {}) {
  const opts = { method, headers: { ...headers } };
  if (body !== undefined) {
    if (typeof body === 'object' && !(body instanceof Uint8Array)) { opts.body = JSON.stringify(body); opts.headers['Content-Type'] = 'application/json'; } else opts.body = body;
  }
  const res = await fetch(base + path, opts);
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* not JSON */ }
  return { status: res.status, body: json, text, headers: res.headers };
}

const asClient = (c) => ({ Authorization: `Bearer ${c.client}` });
const asRouter = (c) => ({ Authorization: `Bearer ${c.routerToken}` });
const asOwner = () => ({ Cookie: ownerCookie });
const send = (c, events) => call('POST', '/account/actions', { body: {
  events:events.map(e=>e&&typeof e==='object'?{router_serial:'SERIAL'+String(c.n).padStart(4,'0'),...e}:e)
}, headers: asClient(c) });
const ev = (tag, n, extra = {}) => ({ id: `evt_${tag}_${n}_abcdefgh`, at: new Date().toISOString(), action: 'speed.update', label: `Changed speed ${n}`, router: true, ...extra });
const pushRsc = (c, text) => call('PUT', `/routers/${c.routerId}/backups`, { body: text, headers: { ...asRouter(c), 'Content-Type': 'text/plain' } });
const pushBin = (c, bytes) => call('PUT', `/routers/${c.routerId}/backups?kind=backup&trigger=auto`, { body: bytes, headers: { ...asRouter(c), 'Content-Type': 'application/octet-stream' } });
const backdateAll = (routerId, hours) => db.prepare('UPDATE router_backups SET created_at = ? WHERE router_id = ?').run(new Date(Date.now() - hours * 3_600_000).toISOString(), routerId);
const listBackups = async (c) => (await call('GET', `/routers/${c.routerId}/backups`, { headers: asClient(c) })).body;
const filesOf = (routerId) => (existsSync(join(dir, String(routerId))) ? readdirSync(join(dir, String(routerId))).sort() : []);
const count = (sql, ...args) => db.prepare(sql).get(...args).n;

before(async () => {
  dir = mkdtempSync(join(tmpdir(), 'isp-af-test-'));
  cfg = loadConfig({}, {
    masterKey: 'd'.repeat(64), dbPath: ':memory:', licenceKeyPath: ':memory:', loginPerMinute: 1000,
    routerBackupDir: dir, apkDir: join(dir, 'apk'), publicUrl: 'https://example.test', wgFirewall: true,
  });
  db = openDb(':memory:');
  const { secret } = createOwner(db, cfg, 'owner@example.com', 'owner-password-123');
  hub = new FlakyHub();
  server = createApp(db, cfg, hub);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;
  const r = await fetch(`${base}/owner/api/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email: 'owner@example.com', password: 'owner-password-123', code: totpAt(secret, Date.now()) }),
  });
  ownerCookie = r.headers.get('set-cookie').split(';')[0];
});

after(async () => {
  await new Promise((resolve) => server.close(resolve));
  rmSync(dir, { recursive: true, force: true });
});

beforeEach(() => { hub.down = false; });

// ---------------------------------------------------------------------------------------------------------

describe('what the app reports', () => {
  test('needs a device token', async () => {
    assert.equal((await call('POST', '/account/actions', { body: { events: [] } })).status, 401);
    assert.equal((await call('GET', '/account/actions')).status, 401);
    assert.equal((await call('POST', '/account/actions', { body: { events: [] }, headers: { Authorization: 'Bearer nope' } })).status, 401);
  });

  test('a batch is stored once even when the app sends it again', async () => {
    const c = makeClient();
    const batch = [ev('a', 1), ev('a', 2, { router: false, action: 'card.create', label: 'Made 50 cards' })];
    assert.deepEqual((await send(c, batch)).body, { accepted: 2, duplicates: 0, rejected: 0 });
    assert.deepEqual((await send(c, batch)).body, { accepted: 0, duplicates: 2, rejected: 0 });
    assert.equal(count('SELECT COUNT(*) AS n FROM client_actions WHERE account_id = ?', c.accountId), 2);
  });

  test('malformed events are skipped and counted, the good ones are kept', async () => {
    const c = makeClient();
    const r = await send(c, [
      ev('b', 1),
      { id: 'short', action: 'x.y' },                       // id too short
      { ...ev('b', 2), action: 'Bad Action!' },             // not a code
      { ...ev('b', 3), action: 'a'.repeat(61) },            // too long
      { ...ev('b', 4), id: 'has spaces in it' },
      null,
    ]);
    assert.equal(r.status, 200);
    assert.deepEqual(r.body, { accepted: 1, duplicates: 0, rejected: 5 });
  });

  test('more than 100 events in one call, or events that are not a list, are refused', async () => {
    const c = makeClient();
    const many = Array.from({ length: 101 }, (_, i) => ev('c', i));
    assert.equal((await send(c, many)).status, 400);
    assert.equal((await call('POST', '/account/actions', { body: { events: 'nope' }, headers: asClient(c) })).status, 400);
    assert.equal(count('SELECT COUNT(*) AS n FROM client_actions WHERE account_id = ?', c.accountId), 0);
    assert.equal((await send(c, many.slice(0, 100))).body.accepted, 100);
  });

  test('the label is cleaned and cut, and a wrong clock cannot put an event in the far future', async () => {
    const c = makeClient();
    const future = new Date(Date.now() + 5 * 86_400_000).toISOString();
    await send(c, [ev('d', 1, { label: `  line one\n\tline\u0000 two  ${'x'.repeat(400)}`, at: future }), ev('d', 2, { at: 'not a date' })]);
    const rows = (await call('GET', '/account/actions', { headers: asClient(c) })).body.actions;
    const first = rows.find((r) => r.event_id.includes('_d_1_'));
    assert.match(first.label, /^line one line two x+$/);
    assert.equal(first.label.length, 200);
    assert.ok(Date.parse(first.at) <= Date.now() + 5 * 60_000 + 1000, 'future time pulled back');
    assert.ok(Math.abs(Date.parse(rows.find((r) => r.event_id.includes('_d_2_')).at) - Date.now()) < 5000, 'unreadable time becomes now');
    assert.equal(first.device, 'Samsung A54');
  });

  test('it comes back newest first, in pages, and each account sees only its own', async () => {
    const a = makeClient(); const b = makeClient();
    await send(a, Array.from({ length: 5 }, (_, i) => ev('e', i, { label: `A${i}` })));
    await send(b, [ev('e', 99, { label: 'B only' })]);
    const p1 = (await call('GET', '/account/actions?limit=2', { headers: asClient(a) })).body;
    assert.deepEqual(p1.actions.map((r) => r.label), ['A4', 'A3']);
    assert.ok(p1.next_before);
    const p2 = (await call('GET', `/account/actions?limit=2&before=${p1.next_before}`, { headers: asClient(a) })).body;
    assert.deepEqual(p2.actions.map((r) => r.label), ['A2', 'A1']);
    const p3 = (await call('GET', `/account/actions?limit=2&before=${p2.next_before}`, { headers: asClient(a) })).body;
    assert.deepEqual(p3.actions.map((r) => r.label), ['A0']);
    assert.equal(p3.next_before, null);
    assert.ok((await call('GET', '/account/actions?limit=500', { headers: asClient(b) })).body.actions.every((r) => r.label === 'B only'));
  });

  test('only the newest ones are kept', async () => {
    const c = makeClient();
    for (let batch = 0; batch < 3; batch++) await send(c, Array.from({ length: 50 }, (_, i) => ev('f', batch * 50 + i, { label: `n${batch * 50 + i}` })));
    // The default keeps 5000, so make the cap small for this account with the real cleanup path.
    const keep = 100;
    cfg.clientActionsKeep = keep;
    await send(c, [ev('f', 999, { label: 'last' })]);
    assert.equal(count('SELECT COUNT(*) AS n FROM client_actions WHERE account_id = ?', c.accountId), keep);
    const newest = (await call('GET', '/account/actions?limit=1', { headers: asClient(c) })).body.actions[0];
    assert.equal(newest.label, 'last');
    cfg.clientActionsKeep = 5000;
  });

  test('a flood of requests is slowed down', async () => {
    const c = makeClient();
    let last;
    for (let i = 0; i < 121; i++) last = await send(c, []);
    assert.equal(last.status, 429);
  });
});

describe('the note beside each backup', () => {
  test('the default is one copy a day', () => {
    assert.equal(cfg.routerBackupEveryHours, 24);
  });

  test('what the client changed in the app since the last copy becomes the note, and the list says where it came from', async () => {
    const c = makeClient();
    assert.equal((await pushRsc(c, exportText())).status, 201);
    backdateAll(c.routerId, 1);
    await send(c, [
      ev('g', 1, { label: 'Changed speed of package Gold to 10M' }),
      ev('g', 2, { action: 'card.create', label: 'Made 50 hotspot cards', router: false }),
      ev('g', 3, { action: 'firewall.add', label: 'Blocked WhatsApp calls' }),
    ]);
    const r = await pushRsc(c, exportText({ rules: ['add action=accept chain=input protocol=icmp', 'add action=drop chain=forward protocol=udp'] }));
    assert.equal(r.status, 201, r.text);
    const list = await listBackups(c);
    const newest = list.backups[0];
    assert.equal(newest.reason, 'config_change');
    assert.equal(newest.source, 'app');
    assert.equal(newest.note, 'Changed speed of package Gold to 10M · Blocked WhatsApp calls');
    assert.ok(!newest.note.includes('hotspot cards'), 'an action that did not touch the router is not in the note');
    assert.equal(list.backups[1].source, 'first');
  });

  test('a configuration change nobody reported is marked as made outside the app', async () => {
    const c = makeClient();
    await pushRsc(c, exportText());
    backdateAll(c.routerId, 1);
    await pushRsc(c, exportText({ rules: ['add action=accept chain=input protocol=icmp', 'add action=accept chain=input protocol=tcp dst-port=8291'] }));
    const newest = (await listBackups(c)).backups[0];
    assert.deepEqual([newest.reason, newest.note, newest.source], ['config_change', '', 'external']);
  });

  test('an action is used for one copy only', async () => {
    const c = makeClient();
    await pushRsc(c, exportText());
    backdateAll(c.routerId, 1);
    await send(c, [ev('h', 1, { label: 'Added queue' })]);
    await pushRsc(c, exportText({ rules: ['add action=accept chain=input protocol=icmp', 'add action=drop chain=input protocol=udp'] }));
    await pushRsc(c, exportText({ rules: ['add action=accept chain=input protocol=icmp', 'add action=drop chain=input protocol=udp', 'add action=drop chain=input protocol=gre'] }));
    const [second, first] = (await listBackups(c)).backups;
    assert.equal(first.note, 'Added queue');
    assert.equal(second.note, '');
    assert.equal(second.source, 'external');
  });

  test('a note given by the caller wins over the app log', async () => {
    const c = makeClient();
    await pushRsc(c, exportText());
    backdateAll(c.routerId, 1);
    await send(c, [ev('i', 1, { label: 'from the app' })]);
    const r = await call('PUT', `/routers/${c.routerId}/backups?trigger=manual&note=${encodeURIComponent('before the move')}`, {
      body: exportText({ rules: ['add action=drop chain=input protocol=icmp'] }), headers: { ...asRouter(c), 'Content-Type': 'text/plain' },
    });
    assert.equal(r.status, 201, r.text);
    assert.equal((await listBackups(c)).backups[0].note, 'before the move');
  });

  test('a long list of changes is shortened with a count', async () => {
    const c = makeClient();
    await pushRsc(c, exportText());
    backdateAll(c.routerId, 1);
    await send(c, Array.from({ length: 30 }, (_, i) => ev('j', i, { label: `Changed setting number ${i} of the router` })));
    await pushRsc(c, exportText({ rules: ['add action=drop chain=input protocol=icmp'] }));
    const note = (await listBackups(c)).backups[0].note;
    assert.ok(note.length <= 200, `note is ${note.length} long`);
    assert.match(note, /\(\+\d+\)$/);
    assert.ok(note.startsWith('Changed setting number 0 of the router'));
  });
});

describe('daily copies', () => {
  test('subscribers alone do not make a copy within the day, but do after it', async () => {
    const c = makeClient();
    await pushRsc(c, exportText());
    const moreCards = exportText({ cards: ['add name=card1 password=card-pass-1 profile=default', 'add name=card2 password=card-pass-2 profile=default'] });
    backdateAll(c.routerId, 20);
    const early = await pushRsc(c, moreCards);
    assert.deepEqual([early.status, early.body.stored, early.body.why], [200, false, 'subscribers_only']);
    backdateAll(c.routerId, 25);
    const late = await pushRsc(c, moreCards);
    assert.deepEqual([late.status, late.body.stored, late.body.reason], [201, true, 'scheduled']);
    assert.equal((await listBackups(c)).backups[0].source, 'schedule');
  });

  test('the binary backup is kept once a day, and a few minutes of drift do not lose a day', async () => {
    const c = makeClient();
    const bin = (tag) => Buffer.from(`binary backup ${tag} ${'x'.repeat(2000)}`);
    const first = await pushBin(c, bin('one'));
    assert.deepEqual([first.status, first.body.reason], [201, 'first']);
    backdateAll(c.routerId, 10);
    const early = await pushBin(c, bin('two'));
    assert.deepEqual([early.status, early.body.stored, early.body.why], [200, false, 'waiting']);
    backdateAll(c.routerId, 23.5); // the router's clock and the upload time never match to the second
    const daily = await pushBin(c, bin('three'));
    assert.deepEqual([daily.status, daily.body.reason], [201, 'scheduled']);
    assert.equal((await listBackups(c)).backups.filter((b) => b.kind === 'backup').length, 2);
  });

  test('the list tells when the router last offered a copy, even when nothing needed storing', async () => {
    const c = makeClient();
    assert.equal((await listBackups(c)).checked_at, null);
    await pushRsc(c, exportText());
    db.prepare('UPDATE routers SET backup_checked_at = ? WHERE id = ?').run('2020-01-01T00:00:00.000Z', c.routerId);
    const same = await pushRsc(c, exportText());
    assert.equal(same.body.stored, false);
    const checked = (await listBackups(c)).checked_at;
    assert.ok(Date.now() - Date.parse(checked) < 10_000, 'updated by an upload that stored nothing');
  });

  test('a router with a wrong token does not move the last-checked time', async () => {
    const c = makeClient();
    const r = await call('PUT', `/routers/${c.routerId}/backups`, { body: exportText(), headers: { Authorization: 'Bearer wrong' } });
    assert.equal(r.status, 401);
    assert.equal((await listBackups(c)).checked_at, null);
  });
});

describe("the client's file in the owner panel", () => {
  test('needs an owner session', async () => {
    const c = makeClient();
    for (const path of [`/owner/api/accounts/${c.accountId}`, `/owner/api/accounts/${c.accountId}/actions`, `/owner/api/accounts/${c.accountId}/audit`]) {
      assert.equal((await call('GET', path)).status, 401, path);
      assert.equal((await call('GET', path, { headers: asClient(c) })).status, 401, `${path} with a client token`);
    }
    assert.equal((await call('DELETE', `/owner/api/accounts/${c.accountId}`, { body: { confirm_email: c.email } })).status, 401);
    assert.equal(count('SELECT COUNT(*) AS n FROM accounts WHERE id = ?', c.accountId), 1);
  });

  test('shows the account, licences, router with its copies, phones and devices, and no secret', async () => {
    const c = makeClient({ phone: true });
    await pushRsc(c, exportText());
    await pushBin(c, Buffer.from('binary one'));
    const r = await call('GET', `/owner/api/accounts/${c.accountId}`, { headers: asOwner() });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.account.email, c.email);
    assert.equal(r.body.licences.length, 1);
    assert.equal(r.body.licences[0].active, true);
    assert.equal(r.body.routers.length, 1);
    assert.deepEqual([r.body.routers[0].rsc_copies, r.body.routers[0].binary_copies, r.body.routers[0].online], [1, 1, true]);
    assert.ok(r.body.routers[0].backup_checked_at);
    assert.deepEqual(r.body.phones.map((p) => [p.tunnel_ip, p.on_hub]), [[c.phoneIp, true]]);
    assert.equal(r.body.devices[0].name, 'Samsung A54');
    assert.equal(r.body.vpn_allowed, true);
    for (const secret of [c.client, c.routerToken, c.routerKey, c.phoneKey, 'token_hash', 'password_hash', 'public_key']) {
      assert.ok(!r.text.includes(secret), `the file must not contain ${secret}`);
    }
  });

  test('shows what the client did, newest first, and the server trail of the account', async () => {
    const c = makeClient();
    await send(c, [ev('k', 1, { label: 'first thing' }), ev('k', 2, { label: 'second thing' })]);
    db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), c.accountId, c.email, 'login', 'Samsung A54');
    const actions = await call('GET', `/owner/api/accounts/${c.accountId}/actions`, { headers: asOwner() });
    assert.deepEqual(actions.body.actions.map((a) => a.label), ['second thing', 'first thing']);
    const audit = await call('GET', `/owner/api/accounts/${c.accountId}/audit`, { headers: asOwner() });
    assert.ok(audit.body.some((a) => a.action === 'login'));
    assert.equal((await call('GET', '/owner/api/accounts/999999', { headers: asOwner() })).status, 404);
    assert.equal((await call('GET', '/owner/api/accounts/999999/actions', { headers: asOwner() })).status, 404);
  });
});

describe('deleting an account for good', () => {
  test('refuses without the account email, and changes nothing', async () => {
    const c = makeClient();
    for (const body of [{}, { confirm_email: '' }, { confirm_email: 'someone@else.com' }, { confirm_email: String(c.accountId) }]) {
      const r = await call('DELETE', `/owner/api/accounts/${c.accountId}`, { body, headers: asOwner() });
      assert.equal(r.status, 400, JSON.stringify(body));
    }
    assert.equal(count('SELECT COUNT(*) AS n FROM accounts WHERE id = ? AND disabled = 0', c.accountId), 1);
    assert.equal((await call('GET', '/account', { headers: asClient(c) })).status, 200, 'the client still signs in');
    assert.ok(hub.peers.has(c.routerKey));
  });

  test('removes the account and everything that belongs to it, and only that', async () => {
    const gone = makeClient({ phone: true });
    const stays = makeClient({ phone: true });
    for (const c of [gone, stays]) {
      await pushRsc(c, exportText({ cards: [`add name=card-${c.n} password=secret-${c.n} profile=default`] }));
      await pushBin(c, Buffer.from(`binary ${c.n}`));
      await send(c, [ev(`del${c.n}`, 1)]);
      db.prepare('INSERT INTO metrics (router_id, at, online, cpu) VALUES (?, ?, 1, 5)').run(c.routerId, nowIso());
      db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), c.accountId, c.email, 'login', 'phone');
    }
    assert.equal(filesOf(gone.routerId).length, 2);

    const r = await call('DELETE', `/owner/api/accounts/${gone.accountId}`, { body: { confirm_email: gone.email.toUpperCase() }, headers: asOwner() });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.deleted, gone.accountId);
    assert.match(r.body.router_cleanup, /aramtek/);
    assert.match(r.body.router_cleanup, /wg-isp/);

    // the rows
    for (const [table, col, val] of [
      ['accounts', 'id', gone.accountId], ['devices', 'account_id', gone.accountId], ['licences', 'account_id', gone.accountId],
      ['routers', 'account_id', gone.accountId], ['vpn_peers', 'account_id', gone.accountId], ['client_actions', 'account_id', gone.accountId],
      ['router_backups', 'router_id', gone.routerId], ['metrics', 'router_id', gone.routerId], ['audit', 'account_id', gone.accountId],
    ]) assert.equal(count(`SELECT COUNT(*) AS n FROM ${table} WHERE ${col} = ?`, val), 0, `${table} is empty for the deleted account`);
    // the files
    assert.deepEqual(filesOf(gone.routerId), []);
    assert.ok(!existsSync(join(dir, String(gone.routerId))), 'the router folder is gone');
    // the hub
    assert.ok(!hub.peers.has(gone.routerKey) && !hub.peers.has(gone.phoneKey), 'router and phone are off the hub');
    assert.ok(!hub.access.has(gone.phoneIp), "the phone's firewall rules are gone");
    // the client is signed out
    assert.equal((await call('GET', '/account', { headers: asClient(gone) })).status, 401);
    assert.equal((await pushRsc(gone, exportText())).status, 401, 'the router is no longer accepted');

    // the other account is untouched
    assert.equal(count('SELECT COUNT(*) AS n FROM accounts WHERE id = ?', stays.accountId), 1);
    assert.ok(hub.peers.has(stays.routerKey) && hub.peers.has(stays.phoneKey) && hub.access.has(stays.phoneIp));
    assert.equal(filesOf(stays.routerId).length, 2);
    assert.equal(count('SELECT COUNT(*) AS n FROM client_actions WHERE account_id = ?', stays.accountId), 1);
    assert.equal(count('SELECT COUNT(*) AS n FROM audit WHERE account_id = ?', stays.accountId), 1);
    assert.equal((await call('GET', '/account', { headers: asClient(stays) })).status, 200);

    // one anonymous line is left
    const tomb = db.prepare("SELECT * FROM audit WHERE action = 'account.delete' AND detail LIKE ?").all(`%#${gone.accountId} %`);
    assert.equal(tomb.length, 1);
    assert.equal(tomb[0].account_id, null);
    assert.equal(tomb[0].actor, 'owner:owner@example.com');
    assert.ok(!JSON.stringify(tomb).includes(gone.email) && !JSON.stringify(tomb).includes('Net '), 'no personal data in what is left');
  });

  test('when the hub cannot be reached nothing is deleted, the account is locked, and a second try finishes the job', async () => {
    const c = makeClient({ phone: true });
    await pushRsc(c, exportText());
    hub.down = true;
    const r = await call('DELETE', `/owner/api/accounts/${c.accountId}`, { body: { confirm_email: c.email }, headers: asOwner() });
    assert.equal(r.status, 502, r.text);
    assert.equal(count('SELECT COUNT(*) AS n FROM accounts WHERE id = ? AND disabled = 1', c.accountId), 1, 'locked');
    assert.equal(count('SELECT COUNT(*) AS n FROM devices WHERE account_id = ?', c.accountId), 0, 'signed out');
    assert.equal(count('SELECT COUNT(*) AS n FROM routers WHERE account_id = ?', c.accountId), 1, 'router row kept');
    assert.equal(count('SELECT COUNT(*) AS n FROM vpn_peers WHERE account_id = ?', c.accountId), 1, 'phone row kept, so a sweep can retry it');
    assert.equal(filesOf(c.routerId).length, 1, 'backups kept');
    assert.equal(count("SELECT COUNT(*) AS n FROM audit WHERE action = 'account.delete' AND detail LIKE ?", `%#${c.accountId} %`), 0, 'not recorded as deleted');
    assert.equal((await call('GET', '/account', { headers: asClient(c) })).status, 401);

    hub.down = false;
    const again = await call('DELETE', `/owner/api/accounts/${c.accountId}`, { body: { confirm_email: c.email }, headers: asOwner() });
    assert.equal(again.status, 200, again.text);
    assert.equal(count('SELECT COUNT(*) AS n FROM accounts WHERE id = ?', c.accountId), 0);
    assert.ok(!hub.peers.has(c.routerKey) && !hub.peers.has(c.phoneKey));
    assert.deepEqual(filesOf(c.routerId), []);
  });

  test('an account that never had a router or a phone is deleted too, and an unknown one is a 404', async () => {
    const n = ++seq;
    const id = Number(db.prepare('INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at) VALUES (?, ?, ?, ?, ?, ?)')
      .run(`bare${n}@example.com`, `9639000${n}`, hashPassword('x'.repeat(10)), 'Bare', 'Bare net', nowIso()).lastInsertRowid);
    const r = await call('DELETE', `/owner/api/accounts/${id}`, { body: { confirm_email: `bare${n}@example.com` }, headers: asOwner() });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.routers, 0);
    assert.equal((await call('DELETE', `/owner/api/accounts/${id}`, { body: { confirm_email: `bare${n}@example.com` }, headers: asOwner() })).status, 404);
  });

  test('the same email can register again afterwards', async () => {
    const c = makeClient();
    assert.equal((await call('DELETE', `/owner/api/accounts/${c.accountId}`, { body: { confirm_email: c.email }, headers: asOwner() })).status, 200);
    const r = await call('POST', '/owner/api/accounts', {
      body: { email: c.email, phone: '963944000111', full_name: 'Again Client', network_name: 'Again', password: 'a-long-password-1' }, headers: asOwner(),
    });
    assert.equal(r.status, 200, r.text);
  });
});

test('rejected app logins are owner-only, do not expose passwords and are cleared on account deletion',async()=>{
  const c=makeClient({phone:true});
  const failed='/owner/api/login-failures', path='/owner/api/accounts/'+c.accountId+'/delete';
  const login=(email,password)=>call('POST','/auth/login',{body:{email,password,client_id:'sensitive-client',device_name:'sensitive-device'}});
  const example='sensitive-wrong';
  assert.equal((await login(c.email.toUpperCase(),example)).status,401);
  assert.equal((await login('unregistered@example.test',example)).status,401);
  assert.equal((await login('not-an-email',example)).status,400);
  assert.equal((await call('GET',failed)).status,401);
  assert.equal((await call('GET',failed,{headers:asClient(c)})).status,401);
  const r=await call('GET',failed,{headers:asOwner()});
  assert.equal(r.status,200);
  assert.deepEqual(r.body.rows.slice(0,3).map(x=>x.reason),['invalid','unknown','wrong']);
  assert.equal(r.body.rows[2].email,c.email.toUpperCase());
  assert.ok(!r.text.includes('sensitive-')&&!r.text.includes('not-an-email'));
  const body={confirm_email:c.email};
  assert.equal((await call('POST',path,{body,headers:asClient(c)})).status,401);
  assert.equal((await call('POST',path,{body:{confirm_email:'wrong@example.com'},headers:asOwner()})).status,400);
  assert.equal((await call('POST',path,{body,headers:asOwner()})).status,200);
  assert.equal(count('SELECT count(*) n FROM app_login_failures WHERE account=?',c.accountId),0);
  assert.equal(count('SELECT count(*) n FROM accounts WHERE id=?',c.accountId),0);
});

test('protocol 2 acknowledges exact action IDs and never invents router attribution', async()=>{
  const c=makeClient(),other=makeClient();
  const serial='SERIAL'+String(c.n).padStart(4,'0');
  const foreign='SERIAL'+String(other.n).padStart(4,'0');
  const evt=ev('v2',1,{router_serial:serial});
  const post=events=>call('POST','/account/actions',{headers:asClient(c),body:{protocol:2,events}});
  let result=(await post([evt,ev('v2',2,{router_serial:foreign}),ev('v2',3,{router_serial:null})])).body;
  assert.deepEqual(result.receipts.map(x=>x.status),['accepted','accepted','accepted']);
  result=(await post([evt,{...evt,label:'a different action'}])).body;
  assert.deepEqual(result.receipts.map(x=>x.status),['duplicate','conflict']);
  assert.equal(result.rejected,1);
  const rows=db.prepare('SELECT event_id,router_id,router_serial FROM client_actions WHERE account_id=? ORDER BY id').all(c.accountId);
  assert.deepEqual(rows.map(x=>x.router_id),[c.routerId,null,null]);
  assert.deepEqual(rows.map(x=>x.router_serial),[serial,null,null]);
});

test('backup note is tied to one router, not another router in the account or an offline historical action', async()=>{
  const c=makeClient();
  const own='SERIAL'+String(c.n).padStart(4,'0'), second='OTHER'+String(c.n).padStart(4,'0');
  const secondId=Number(db.prepare(`INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,created_at,router_token_hash,last_seen)
    VALUES(?,?,?,?,?,?,?,?,?)`).run(c.accountId,'Other',second,1000+c.n,'10.88.0.'+c.n,Buffer.alloc(32,77).toString('base64'),
      nowIso(),sha256('second-token-'+c.n),nowIso()).lastInsertRowid);
  db.prepare("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(?,?,'paid','active',?,?,?)")
    .run(c.accountId,second,nowIso(),new Date(Date.now()+86400000).toISOString(),nowIso());
  const other={...c,routerId:secondId,routerToken:'second-token-'+c.n};
  await pushRsc(c,exportText());await pushRsc(other,exportText());
  backdateAll(c.routerId,1);backdateAll(other.routerId,1);
  await send(c,[
    ev('scoped',1,{router_serial:own,label:'first only'}),
    ev('scoped',2,{router_serial:second,label:'second only'}),
    ev('scoped',3,{router_serial:null,label:'legacy unscoped'}),
    ev('scoped',4,{router_serial:own,at:new Date(Date.now()-7200000).toISOString(),label:'old offline action'})
  ]);
  const changed=exportText({rules:['add action=drop chain=input protocol=icmp']});
  assert.equal((await pushRsc(c,changed)).status,201);
  assert.equal((await pushRsc(other,changed)).status,201);
  assert.equal((await listBackups(c)).backups[0].note,'first only');
  assert.equal((await listBackups(other)).backups[0].note,'second only');
});
