/**
 * Router enrollment script and heartbeat: generation, one-time enroll token, long-term router token, metrics.
 * Run: node --test test/router-script.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { buildEnrollScript, rsEscape, schedulerSpecs } from '../src/routeros-script.js';
import { hashPassword, nowIso } from '../src/util.js';

const SERVER_KEY = 'aP3syXaeKgXOJnduePREpXCVG3eRKLxoETXgYctSOiA=';
let server, base, db, clientToken, routerId, wg;

async function call(method, path, body, headers = {}) {
  const opts = { method, headers: { ...headers } };
  if (body !== undefined) { opts.headers['Content-Type'] = 'application/json'; opts.body = JSON.stringify(body); }
  const res = await fetch(base + path, opts);
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* script */ }
  return { status: res.status, body: json, text };
}

describe('script generation', () => {
  test('rsEscape protects quotes, backslashes and dollar signs', () => {
    assert.equal(rsEscape('a"b$c\\d'), 'a\\"b\\$c\\\\d');
  });

  test('the script carries the router id, the enroll token and the server key, and nothing unsafe', () => {
    const s = buildEnrollScript({
      routerId: 7, enrollToken: 'abc_DEF-123', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168',
      endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.9', baseUrl: 'https://aramtek.tech',
    });
    assert.match(s, /:local rid 7/);
    assert.match(s, /:local enrollToken "abc_DEF-123"/);
    assert.match(s, new RegExp(`public-key="${SERVER_KEY.replace(/[+/=]/g, '\\$&')}"`));
    assert.match(s, /allowed-address=10\.99\.0\.0\/16/);
    assert.match(s, /address=10\.99\.0\.9\/32/);
    assert.match(s, /check-certificate=yes/);
    assert.match(s, /heartbeat/);
  });

  const ARGS = {
    routerId: 7, enrollToken: 'abc_DEF-123', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168',
    endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.9', baseUrl: 'https://aramtek.tech',
  };
  const TOKEN = 'FAKE-ROUTER-TOKEN-VALUE-0001';

  /**
   * What the router stores for a scheduler once it has its token: the literal pieces with RouterOS's own
   * string escaping undone, and the token between them.
   */
  function storedScript(script, name, token = TOKEN) {
    const m = script.match(new RegExp(`:local ${name} \\("([\\s\\S]*?)" \\. \\$rtoken \\. "([\\s\\S]*?)"\\)\\n`));
    assert.ok(m, `the expression that builds ${name} is present`);
    const unescape = (t) => t.replace(/\\(.)/g, '$1');
    return unescape(m[1]) + token + unescape(m[2]);
  }

  /** Quotes must pair up and brackets must balance outside quotes, or RouterOS reads a bare word later. */
  function assertWellFormed(text, label) {
    let inQuote = false;
    let depth = 0;
    for (let i = 0; i < text.length; i++) {
      const c = text[i];
      if (c === '\\') { i++; continue; }
      if (c === '"') inQuote = !inQuote;
      else if (!inQuote && c === '(') depth++;
      else if (!inQuote && c === ')') depth--;
      assert.ok(depth >= 0, `${label}: a closing bracket without an opening one`);
    }
    assert.equal(inQuote, false, `${label}: an unclosed string literal`);
    assert.equal(depth, 0, `${label}: unbalanced brackets`);
  }

  test('the heartbeat token is embedded as a quoted literal, not a bare word RouterOS would try to parse', () => {
    const stored = storedScript(buildEnrollScript(ARGS), 'ev');
    assert.match(stored, new RegExp(`"${TOKEN}"`), 'the token must sit inside its own quoted literal');
    assert.doesNotMatch(stored, new RegExp(`[^"]${TOKEN}[^"]`), 'the token must not appear as a bare, unquoted word');
    // $c/$f/$t must stay as real variable references in the stored script, not be spliced in early.
    assert.match(stored, /\$c|\$f|\$t/);
    assertWellFormed(stored, 'heartbeat');
  });

  test('the backup scheduler exports with passwords, then uploads the file with the same quoted token', () => {
    const stored = storedScript(buildEnrollScript(ARGS), 'evb');
    assert.match(stored, new RegExp(`"${TOKEN}"`));
    assert.doesNotMatch(stored, new RegExp(`[^"]${TOKEN}[^"]`));
    assertWellFormed(stored, 'backup');
    const lines = stored.split('\n');
    assert.equal(lines[0], '/export show-sensitive file="aramtek-auto"');
    assert.match(lines[1], /^:delay \d+s$/, 'time for the file to be written before it is read');
    const fetch = lines[2];
    assert.match(fetch, /^\/tool fetch url="https:\/\/aramtek\.tech\/routers\/7\/backups\?kind=rsc&trigger=auto" /);
    assert.match(fetch, / http-method=put /);
    assert.match(fetch, / upload=yes /);
    assert.match(fetch, / src-path="aramtek-auto\.rsc" /, 'uploads the file the export just wrote');
    assert.match(fetch, / check-certificate=yes/);
    assert.doesNotMatch(fetch, /output=user/);
    assert.equal(lines.length, 3);
  });

  test('no upload fetch carries output=none: RouterOS 7 refuses it with upload=yes, so the backup never left the router', () => {
    const s = buildEnrollScript(ARGS);
    for (const name of ['evb', 'evbb']) {
      const fetches = storedScript(s, name).split('\n').filter((l) => l.startsWith('/tool fetch'));
      assert.equal(fetches.length, 1, `${name}: exactly one fetch`);
      assert.match(fetches[0], / upload=yes /);
      assert.doesNotMatch(fetches[0], /\boutput=/, `${name}: an upload fetch must not set output`);
    }
    // The heartbeat reads the server's answer (a download-type fetch), where output=none is allowed and kept.
    assert.match(storedScript(s, 'ev'), / output=none /);
  });

  test('the scheduler specs the app repairs from are exactly what the enrollment script stores', () => {
    const s = buildEnrollScript(ARGS);
    const specs = schedulerSpecs('https://aramtek.tech', 7);
    assert.deepEqual(specs.map((x) => x.name), ['aramtek-heartbeat', 'aramtek-backup', 'aramtek-backup-bin']);
    const expr = { 'aramtek-heartbeat': 'ev', 'aramtek-backup': 'evb', 'aramtek-backup-bin': 'evbb' };
    for (const x of specs) {
      assert.equal((x.onEvent.match(/\$RTOKEN/g) ?? []).length, 1, `${x.name}: one token placeholder`);
      assert.equal(storedScript(s, expr[x.name]), x.onEvent.replace('$RTOKEN', TOKEN), `${x.name}: same text as the enrollment script`);
      assert.match(s, new RegExp(`^add name="${x.name}" interval=${x.interval} on-event=\\$${expr[x.name]}$`, 'm'), `${x.name}: same interval`);
      // The app's limited user can only create schedulers whose policy it holds itself.
      for (const p of x.policy.split(',')) assert.ok(['read', 'write', 'test', 'sensitive', 'ftp'].includes(p), `${x.name}: policy ${p} is one the app's user has`);
      if (x.onEvent.includes('upload=yes')) assert.doesNotMatch(x.onEvent, /\boutput=/, `${x.name}: no output with upload`);
    }
  });

  test('the enrollment script finds the router token by text search first and shows what the server said when it cannot', () => {
    const s = buildEnrollScript(ARGS);
    const find = s.indexOf(':local at [:find $raw $tag]');
    const deser = s.indexOf(':deserialize from=json value=$raw');
    const fail = s.indexOf(':error ("enrollment failed: the server answer had no router token.');
    assert.ok(find > 0 && deser > find && fail > deser, 'search, then :deserialize as a fallback, then the explained error');
    assert.ok(s.includes(':local tag "\\"router_token\\":\\""'), 'looks for "router_token":" as plain text');
    assert.match(s, /:error \("enrollment failed: the server answer had no router token\. It said: \[" \. \$shown \. "\]/);
    assert.ok(!/:deserialize from=json value=\(\$res/.test(s), ':deserialize is no longer the only way, and no longer reads $res directly');
  });

  test('the enrollment ping saves the server\'s answer to a file and reads it back, because output=user returns nothing over REST', () => {
    const s = buildEnrollScript(ARGS);
    const ping = s.split('\n').find((l) => l.startsWith('/tool fetch') && l.includes('/ping'));
    assert.ok(ping, 'the ping fetch is its own command');
    assert.match(ping, / dst-path=\$file /);
    assert.doesNotMatch(ping, /output=user|as-value/, 'the answer must not depend on console output');
    assert.match(s, /:local file "aramtek-enroll\.txt"/);
    const read = s.indexOf(':set raw [/file get [/file find name=$file] contents]');
    const clean = s.lastIndexOf(':do {/file remove [/file find name=$file]} on-error={}');
    const parse = s.indexOf(':local at [:find $raw $tag]');
    assert.ok(s.indexOf(ping) < read && read < clean && clean < parse, 'fetch, read, delete the file (it holds the token), then parse');
    assert.ok(s.indexOf(':do {/file remove [/file find name=$file]} on-error={}') < s.indexOf(ping), 'a leftover file from an earlier run is removed first');
    assert.match(s, /:while \(\[:len \$raw\] = 0 && \$tries < 8\) do=\{[^\n]*:delay 1s/, 'waits for the file instead of failing on the first look');
    assert.ok(!s.includes('$res'), 'no variable is left over from the old way');
  });

  test('the three schedulers are created under their own names and intervals', () => {
    const s = buildEnrollScript(ARGS);
    assert.match(s, /^add name="aramtek-heartbeat" interval=1m on-event=\$ev$/m);
    assert.match(s, /^add name="aramtek-backup" interval=30m on-event=\$evb$/m);
    assert.match(s, /^add name="aramtek-backup-bin" interval=1d on-event=\$evbb$/m);
    // each one is built from its own expression, so the greedy-match trap cannot mix them
    assert.equal((s.match(/\. \$rtoken \. /g) ?? []).length, 3);
  });

  test('the daily binary backup saves unencrypted, then uploads the .backup file with the router token', () => {
    const s = buildEnrollScript(ARGS);
    // The expression spans several lines: from ":local evbb" to the scheduler that uses it.
    const block = s.slice(s.indexOf(':local evbb '), s.indexOf('add name="aramtek-backup-bin"'));
    assert.ok(block.length > 50, 'the expression that builds the scheduler script is there');
    assert.ok(block.includes('/system backup save name=\\"aramtek-auto\\" dont-encrypt=yes'));
    assert.ok(block.includes('backups?kind=backup&trigger=auto'));
    assert.ok(block.includes('src-path=\\"aramtek-auto.backup\\"'));
    assert.equal((block.match(/\. \$rtoken \. /g) ?? []).length, 1, 'the token is spliced in once, as its own literal');
    assert.ok(!block.includes('.rsc') && !block.includes('/export'), 'nothing of the text export in the binary one');
  });

  test('a re-run removes the old binary backup scheduler too', () => {
    const s = buildEnrollScript(ARGS);
    const cleanup = s.indexOf(':if ([:len [find name="aramtek-backup-bin"]] > 0) do={remove [find name="aramtek-backup-bin"]}');
    assert.ok(cleanup > 0 && cleanup < s.indexOf('# --- fresh setup'));
  });

  test('a re-run removes the old backup scheduler too, before building anything', () => {
    const s = buildEnrollScript(ARGS);
    const cleanup = s.indexOf(':if ([:len [find name="aramtek-backup"]] > 0) do={remove [find name="aramtek-backup"]}');
    assert.ok(cleanup > 0, 'cleanup line present');
    assert.ok(cleanup < s.indexOf('# --- fresh setup'), 'cleanup comes first');
  });

  test('the script removes any previous ARAM-TEK setup before recreating it', () => {
    const s = buildEnrollScript({
      routerId: 7, enrollToken: 'abc_DEF-123', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168',
      endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.9', baseUrl: 'https://aramtek.tech',
    });
    // The scheduler, tunnel address, peer and wg-isp interface are each removed before being added again.
    assert.match(s, /find name="aramtek-heartbeat"\]\] > 0\) do=\{remove/);
    assert.match(s, /find interface="wg-isp"\]\] > 0\) do=\{remove/);
    assert.match(s, /find name="wg-isp"\]\] > 0\) do=\{remove/);
    // The cleanup must run before the fresh `add` lines, not after.
    const cleanupEnd = s.indexOf('# --- fresh setup');
    const firstAdd = s.indexOf('add name="wg-isp"');
    assert.ok(cleanupEnd > 0 && cleanupEnd < firstAdd, 'cleanup happens before the interface is recreated');
  });

  test('unsafe input is refused rather than written into the script', () => {
    assert.throws(() => buildEnrollScript({
      routerId: 1, enrollToken: 'x"; /system reset-configuration; "', serverPublicKey: SERVER_KEY,
      endpoint: '149.50.231.168', endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.2', baseUrl: 'https://aramtek.tech',
    }));
    assert.throws(() => buildEnrollScript({
      routerId: 1, enrollToken: 'abc', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168; evil',
      endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.2', baseUrl: 'https://aramtek.tech',
    }));
  });
});

describe('enrollment and heartbeat over HTTP', () => {
  before(async () => {
    const cfg = loadConfig({}, {
      masterKey: 'd'.repeat(64), dbPath: ':memory:', minPassword: 8, licenceKeyPath: ':memory:',
      loginPerMinute: 1000, publicUrl: 'https://aramtek.tech', wgServerPublicKey: SERVER_KEY,
      wgEndpoint: '149.50.231.168', wgPort: 51820,
    });
    db = openDb(':memory:');
    const acc = Number(db.prepare(
      'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
    ).run('rs@example.com', '963933900001', hashPassword('router-pass-1'), 'RS', 'RS Net', nowIso(), nowIso()).lastInsertRowid);
    db.prepare("INSERT INTO licences (account_id, serial, plan, status, starts_at, expires_at, created_at) VALUES (?, 'SCRIPTSN01', 'trial', 'active', ?, ?, ?)")
      .run(acc, nowIso(), new Date(Date.now() + 86_400_000).toISOString(), nowIso());
    wg = new NoneAdapter();
    server = createApp(db, cfg, wg);
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    base = `http://127.0.0.1:${server.address().port}`;
    const login = await call('POST', '/auth/login', { email: 'rs@example.com', password: 'router-pass-1', client_id: 'rs', device_name: 'rs' });
    clientToken = login.body.token;
    const add = await call('POST', '/routers', { serial: 'SCRIPTSN01', name: 'Mast' }, { Authorization: `Bearer ${clientToken}` });
    routerId = add.body.id;
  });
  after(() => new Promise((resolve) => server.close(resolve)));

  let enrollToken;
  test('the client gets a script with a fresh enroll token', async () => {
    const r = await call('GET', `/routers/${routerId}/script`, undefined, { Authorization: `Bearer ${clientToken}` });
    assert.equal(r.status, 200, r.text);
    const m = r.text.match(/:local enrollToken "([^"]+)"/);
    assert.ok(m, 'token present');
    enrollToken = m[1];
    assert.ok(!r.text.includes('PRIVATE'), 'no private key material');
  });

  test('the script is refused without a session', async () => {
    const r = await call('GET', `/routers/${routerId}/script`);
    assert.equal(r.status, 401);
  });

  test('the scheduler texts are refused without a session, and for a router that is not the account\'s', async () => {
    const none = await call('GET', `/routers/${routerId}/schedulers`);
    assert.equal(none.status, 401);
    const other = await call('GET', `/routers/${routerId + 999}/schedulers`, undefined, { Authorization: `Bearer ${clientToken}` });
    assert.equal(other.status, 404);
  });

  test('the client gets the scheduler texts with a token placeholder and no secret in them', async () => {
    const r = await call('GET', `/routers/${routerId}/schedulers`, undefined, { Authorization: `Bearer ${clientToken}` });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.token_placeholder, '$RTOKEN');
    assert.deepEqual(r.body.schedulers.map((x) => x.name), ['aramtek-heartbeat', 'aramtek-backup', 'aramtek-backup-bin']);
    for (const x of r.body.schedulers) {
      assert.equal((x.on_event.match(/\$RTOKEN/g) ?? []).length, 1, `${x.name}: placeholder once`);
      assert.ok(x.interval && x.policy, `${x.name}: interval and policy given`);
      assert.ok(x.on_event.includes(`/routers/${routerId}/`), `${x.name}: points at this router`);
    }
    const bak = r.body.schedulers.filter((x) => x.on_event.includes('upload=yes'));
    assert.equal(bak.length, 2);
    for (const x of bak) assert.doesNotMatch(x.on_event, /output=/);
    assert.ok(!r.text.includes('PRIVATE') && !r.text.includes('enroll'), 'nothing secret in the answer');
  });

  test('the router enrolls with its public key and receives a long-term token', async () => {
    const r = await call('POST', `/routers/${routerId}/ping`, { public_key: 'PUBKEYROUTER0000000000000000000000000001=' }, { Authorization: `Bearer ${enrollToken}` });
    assert.equal(r.status, 200, r.text);
    assert.ok(typeof r.body.router_token === 'string' && r.body.router_token.length > 20);
    // The script reads the token by plain text search: from after `"router_token":"` up to the next quote.
    const tag = '"router_token":"';
    const at = r.text.indexOf(tag);
    assert.ok(at >= 0, 'the answer carries the tag exactly as the script looks for it');
    const from = at + tag.length;
    assert.equal(r.text.slice(from, r.text.indexOf('"', from)), r.body.router_token);
    globalThis.routerToken = r.body.router_token;
  });

  test('the enroll token cannot be used a second time', async () => {
    const r = await call('POST', `/routers/${routerId}/ping`, { public_key: 'PUBKEYROUTER0000000000000000000000000001=' }, { Authorization: `Bearer ${enrollToken}` });
    assert.equal(r.status, 401);
  });

  test('heartbeats with the long-term token store CPU and memory', async () => {
    const r = await call('POST', `/routers/${routerId}/heartbeat`, { cpu: 12, mem_free: 500000, mem_total: 1000000 }, { Authorization: `Bearer ${globalThis.routerToken}` });
    assert.equal(r.status, 200, r.text);
    const row = db.prepare('SELECT cpu, mem_free_kb, mem_total_kb FROM metrics WHERE router_id = ? ORDER BY id DESC LIMIT 1').get(routerId);
    // 500000 bytes and 1000000 bytes, stored as kilobytes
    assert.deepEqual({ ...row }, { cpu: 12, mem_free_kb: 488, mem_total_kb: 977 });
  });

  test('a heartbeat with a wrong token is refused', async () => {
    const r = await call('POST', `/routers/${routerId}/heartbeat`, { cpu: 1 }, { Authorization: 'Bearer nope' });
    assert.equal(r.status, 401);
  });

  test('the upload exactly as the stored backup script would send it is accepted by the server', async () => {
    const script = buildEnrollScript({
      routerId, enrollToken: 'unused-enroll-token', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168',
      endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.9', baseUrl: 'https://aramtek.tech',
    });
    const m = script.match(/:local evb \("([\s\S]*?)" \. \$rtoken \. "([\s\S]*?)"\)\n/);
    const unescape = (t) => t.replace(/\\(.)/g, '$1');
    const stored = unescape(m[1]) + globalThis.routerToken + unescape(m[2]);
    const fetchLine = stored.split('\n')[2];

    // Read the url and the header field the way RouterOS would evaluate them.
    const url = fetchLine.match(/url="([^"]+)"/)[1];
    const header = fetchLine.match(/http-header-field=\("([^"]*)" \. "([^"]*)" \. "([^"]*)"\)/).slice(1).join('');
    const headers = Object.fromEntries(header.split(',').map((h) => { const k = h.indexOf(':'); return [h.slice(0, k).trim(), h.slice(k + 1).trim()]; }));
    const method = fetchLine.match(/http-method=(\w+)/)[1].toUpperCase();

    const path = new URL(url).pathname + new URL(url).search;
    const body = '# 2026-12-10 10:00:00 by RouterOS 7.16.1\n/interface bridge\nadd name=bridge1\n/ip firewall filter\nadd action=accept chain=input protocol=icmp\n';
    const r = await fetch(base + path, { method, headers, body });
    assert.equal(r.status, 201, await r.text());
    const row = db.prepare('SELECT kind, reason FROM router_backups WHERE router_id = ?').get(routerId);
    assert.deepEqual({ ...row }, { kind: 'rsc', reason: 'first' });
  });

  test('a heartbeat with out-of-range values is clamped, not trusted', async () => {
    await call('POST', `/routers/${routerId}/heartbeat`, { cpu: 9999, mem_free: -5 }, { Authorization: `Bearer ${globalThis.routerToken}` });
    const row = db.prepare('SELECT cpu, mem_free_kb FROM metrics WHERE router_id = ? ORDER BY id DESC LIMIT 1').get(routerId);
    assert.equal(row.cpu, 100);
    assert.equal(row.mem_free_kb, null);
  });

  test('the router is marked online after a heartbeat', async () => {
    const r = await call('GET', '/routers', undefined, { Authorization: `Bearer ${clientToken}` });
    const row = r.body.find((x) => x.id === routerId);
    assert.ok(row.last_seen);
    // The client sees its router's latest CPU/memory too, not just the owner panel.
    assert.equal(row.cpu, 100);
    assert.equal(row.mem_free_kb, null);
  });

  test('a fresh script run (new key pair) replaces the old hub peer instead of being rejected', async () => {
    assert.ok(wg.peers.has('PUBKEYROUTER0000000000000000000000000001='), 'old peer present before re-enroll');

    const s = await call('GET', `/routers/${routerId}/script`, undefined, { Authorization: `Bearer ${clientToken}` });
    const token2 = s.text.match(/:local enrollToken "([^"]+)"/)[1];

    const r = await call('POST', `/routers/${routerId}/ping`, { public_key: 'PUBKEYROUTER0000000000000000000000000002=' }, { Authorization: `Bearer ${token2}` });
    assert.equal(r.status, 200, r.text);

    assert.ok(!wg.peers.has('PUBKEYROUTER0000000000000000000000000001='), 'stale hub peer removed');
    assert.ok(wg.peers.has('PUBKEYROUTER0000000000000000000000000002='), 'new hub peer added');

    const row = db.prepare('SELECT public_key FROM routers WHERE id = ?').get(routerId);
    assert.equal(row.public_key, 'PUBKEYROUTER0000000000000000000000000002=');
  });
});
