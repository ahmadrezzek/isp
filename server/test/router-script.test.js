/**
 * Router enrollment script and heartbeat: generation, one-time enroll token, long-term router token, metrics.
 * Run: node --test test/router-script.test.js
 */
import { test, describe, before, after } from 'node:test';
import {verify,createHash} from 'node:crypto';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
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
  return { status: res.status, body: json, text, headers:res.headers };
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

  test('the backup scheduler exports with passwords, then uploads the file piece by piece with the same quoted token', () => {
    const stored = storedScript(buildEnrollScript(ARGS), 'evb');
    assert.match(stored, new RegExp(`"${TOKEN}"`));
    assert.doesNotMatch(stored, new RegExp(`[^"]${TOKEN}[^"]`));
    assertWellFormed(stored, 'backup');
    const lines = stored.split('\n');
    assert.equal(lines[0], '/export show-sensitive file="aramtek-auto"');
    assert.match(lines[1], /^:delay \d+s$/, 'time for the file to be written before it is read');
    assert.ok(stored.includes(':local f "aramtek-auto.rsc"'), 'reads the file the export just wrote');
    assert.match(stored, /:local size \[\/file get \[\/file find name=\$f\] size\]/);
    assert.match(stored, /:while \(\$off < \$size\) do=\{/);
    assert.match(stored, /:local d \[\/file read file=\$f offset=\$off chunk-size=4000 as-value\]/);
    const fetches = lines.filter((l) => l.startsWith('/tool fetch'));
    assert.equal(fetches.length, 1, 'one fetch, inside the loop');
    assert.match(fetches[0], /^\/tool fetch url=\("https:\/\/aramtek\.tech\/routers\/7\/backups\/part\?kind=rsc&trigger=auto&total=" \. \$size \. "&up=" \. \$up \. "&seq=" \. \$seq \. "&last=" \. \$last\) /);
    assert.match(fetches[0], / http-method=post /);
    assert.match(fetches[0], / http-data=\(\$d->"data"\) /, 'the piece is sent as the request body');
    assert.match(fetches[0], / check-certificate=yes/);
  });

  test('no scheduler uploads with fetch upload=yes: RouterOS refuses it over HTTP, so the backup never left the router', () => {
    const s = buildEnrollScript(ARGS);
    for (const name of ['ev', 'evb', 'evbb']) {
      const stored = storedScript(s, name);
      assert.doesNotMatch(stored, /upload=|src-path=/, `${name}: only [s]ftp fetches can upload`);
      for (const f of stored.split('\n').filter((l) => l.startsWith('/tool fetch'))) {
        assert.match(f, / http-method=post /, `${name}: the data goes in the body of a POST`);
        assert.match(f, / output=none /, `${name}: a download-type fetch, where output=none is allowed`);
      }
    }
  });

  test('every piece stays under the 4096 bytes a fetch can send, and the binary pieces decode on their own', () => {
    const s = buildEnrollScript(ARGS);
    const rsc = Number(storedScript(s, 'evb').match(/chunk-size=(\d+)/)[1]);
    const bin = Number(storedScript(s, 'evbb').match(/chunk-size=(\d+)/)[1]);
    assert.ok(rsc > 0 && rsc < 4096, `export piece ${rsc}`);
    assert.equal(bin % 3, 0, 'a multiple of 3, so no piece ends in base64 padding');
    assert.ok(Math.ceil(bin / 3) * 4 < 4096, 'base64 of a binary piece fits too');
    for (const [name, size] of [['evb', rsc], ['evbb', bin]]) {
      const stored = storedScript(s, name);
      assert.ok(stored.includes(`:if (($off + ${size}) >= $size) do={:set last 1}`), `${name}: the last piece is flagged with the same size`);
      assert.ok(stored.includes(`:set off ($off + ${size})`), `${name}: the offset advances by the same size`);
    }
  });

  test('a refused piece is named in the router log, and a finished upload says so', () => {
    const s = buildEnrollScript(ARGS);
    for (const name of ['evb', 'evbb']) {
      const stored = storedScript(s, name);
      const lines = stored.split('\n');
      const at = lines.findIndex((l) => l.startsWith('/tool fetch'));
      assert.equal(lines[at - 1], ':do {', `${name}: the fetch sits alone inside a :do block`);
      assert.match(lines[at + 1], /^\} on-error=\{:log error \("aramtek backup: the server refused piece " \. \$seq /, `${name}: names the piece`);
      assert.match(lines[at + 1], /:error \("aramtek backup stopped at piece " \. \$seq\)\}$/, `${name}: and stops, so the scheduler shows a failure`);
      assert.match(stored, /:log info \("aramtek backup: " \. \$f \. " sent, " \. \$size \. " bytes in " \. \$seq \. " pieces"\)$/, `${name}: success is logged after the loop`);
      assertWellFormed(stored, name);
    }
  });

  test('the scheduler specs the app repairs from are exactly what the enrollment script stores', () => {
    const s = buildEnrollScript(ARGS);
    const specs = schedulerSpecs('https://aramtek.tech', 7);
    assert.deepEqual(specs.map((x) => x.name), ['aramtek-heartbeat', 'aramtek-backup', 'aramtek-backup-bin', 'aramtek-traffic']);
    const expr = { 'aramtek-heartbeat': 'ev', 'aramtek-backup': 'evb', 'aramtek-backup-bin': 'evbb' };
    for (const x of specs) {
      if(x.name==='aramtek-traffic'){
        assert.equal(x.interval,'10s')
        assert.ok(x.onEvent.includes('http://10.99.0.1:8080/routers/7/traffic'))
        assert.ok(s.includes(rsEscape(x.onEvent).replaceAll('\n','\\n')))
        assert.ok(!x.onEvent.includes('$RTOKEN'))
        continue
      }
      assert.equal((x.onEvent.match(/\$RTOKEN/g) ?? []).length, 1, `${x.name}: one token placeholder`);
      assert.equal(storedScript(s, expr[x.name]), x.onEvent.replace('$RTOKEN', TOKEN), `${x.name}: same text as the enrollment script`);
      assert.match(s, new RegExp(`^add name="${x.name}" interval=${x.interval} on-event=\\$${expr[x.name]}$`, 'm'), `${x.name}: same interval`);
      // The app's limited user can only create schedulers whose policy it holds itself.
      for (const p of x.policy.split(',')) assert.ok(['read', 'write', 'test', 'sensitive', 'ftp'].includes(p), `${x.name}: policy ${p} is one the app's user has`);
      assert.doesNotMatch(x.onEvent, /upload=|src-path=/, `${x.name}: no fetch upload`);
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

  test('the daily binary backup saves unencrypted, then sends the .backup file in base64 pieces with the router token', () => {
    const s = buildEnrollScript(ARGS);
    // The expression spans several lines: from ":local evbb" to the scheduler that uses it.
    const block = s.slice(s.indexOf(':local evbb '), s.indexOf('add name="aramtek-backup-bin"'));
    assert.ok(block.length > 50, 'the expression that builds the scheduler script is there');
    assert.ok(block.includes('/system backup save name=\\"aramtek-auto\\" dont-encrypt=yes'));
    assert.ok(block.includes('backups/part?kind=backup&trigger=auto&enc=base64'));
    assert.ok(block.includes(':local f \\"aramtek-auto.backup\\"'));
    assert.ok(block.includes('[:convert (\\$d->\\"data\\") from=raw to=base64]'), 'each piece is base64 before it is sent');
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
  const backupRoot=mkdtempSync(join(tmpdir(),'aram-router-'));
  after(()=>rmSync(backupRoot,{recursive:true,force:true}));
  before(async () => {
    const cfg = loadConfig({}, {
      routerBackupDir:backupRoot, masterKey: 'd'.repeat(64), dbPath: ':memory:', minPassword: 8, licenceKeyPath: ':memory:',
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

  test('enrollment response signed over exact body, challenge and router',async()=>{
    const nonce='a'.repeat(32);
    const r=await call('GET','/routers/'+routerId+'/script',undefined,{Authorization:'Bearer '+clientToken,'X-Aram-Challenge':nonce});
    const pem=(await call('GET','/licence/public-key')).body.public_key;
    const sig=Buffer.from(r.headers.get('x-aram-signature'),'base64url');
    const valid=(id,n,s)=>verify(null,Buffer.from(['ARAM-TEK/enroll/v1',id,n,createHash('sha256').update(s).digest('hex')].join('\n')),pem,sig);
    assert.ok(valid(routerId,nonce,r.text));
    assert.ok(!valid(routerId+1,nonce,r.text));
    assert.ok(!valid(routerId,'b'.repeat(32),r.text));
    assert.ok(!valid(routerId,nonce,r.text+'x'));
  });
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
    assert.deepEqual(r.body.schedulers.map((x) => x.name), ['aramtek-heartbeat', 'aramtek-backup', 'aramtek-backup-bin', 'aramtek-traffic']);
    for (const x of r.body.schedulers) {
      assert.equal((x.on_event.match(/\$RTOKEN/g) ?? []).length, x.name==='aramtek-traffic'?0:1, `${x.name}: placeholder once`);
      assert.ok(x.interval && x.policy, `${x.name}: interval and policy given`);
      assert.ok(x.on_event.includes(`/routers/${routerId}/`), `${x.name}: points at this router`);
    }
    const bak = r.body.schedulers.filter((x) => x.on_event.includes('/backups/part?'));
    assert.equal(bak.length, 2, 'both backups upload in pieces');
    for (const x of r.body.schedulers) assert.doesNotMatch(x.on_event, /upload=|src-path=/);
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

  test('PPP traffic ignores spoofed forwarding headers and protects owner reports',async()=>{
    const path='/routers/'+routerId+'/traffic'
    assert.equal((await call('POST',path,{}, {'X-Forwarded-For':'10.99.0.2'})).status,403)
    assert.equal((await call('GET',path+'?user=joe')).status,401)
    const headers={Authorization:'Bearer '+clientToken}
    const report=await call('GET',path+'?user=joe',undefined,headers)
    assert.equal(report.status,200)
    assert.equal(report.body.stale,true)
    assert.equal((await call('GET','/routers/999999/traffic?user=joe',undefined,headers)).status,404)
    assert.equal((await call('GET','/health')).body.database,'ok')
  })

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

  /**
   * Plays the stored backup script's upload loop in JavaScript: the same pieces, the same query values, the same
   * headers, read out of the script text itself. Only the RouterOS commands are replaced by their meaning.
   */
  function pieces(stored, file, { base64 }) {
    const chunk = Number(stored.match(/chunk-size=(\d+)/)[1]);
    const urlBase = stored.match(/url=\("([^"]+)&total=" \. \$size \. "&up=" \. \$up \. "&seq=" \. \$seq \. "&last=" \. \$last\)/)[1];
    const header = stored.match(/http-header-field=\("([^"]*)" \. "([^"]*)" \. "([^"]*)" \. \$ver\)/).slice(1).join('') + "7.24.1 (stable)";
    const headers = Object.fromEntries(header.split(',').map((h) => { const k = h.indexOf(':'); return [h.slice(0, k).trim(), h.slice(k + 1).trim()]; }));
    const method = stored.match(/http-method=(\w+)/)[1].toUpperCase();
    const out = [];
    let off = 0;
    let seq = 0;
    while (off < file.length) {
      const piece = file.subarray(off, off + chunk);
      const last = off + chunk >= file.length ? 1 : 0;
      const u = new URL(`${urlBase}&total=${file.length}&up=987654321&seq=${seq}&last=${last}`);
      out.push({ method, headers, path: u.pathname + u.search, body: base64 ? Buffer.from(piece.toString('base64')) : piece });
      off += chunk;
      seq += 1;
    }
    return out;
  }

  function storedFor(name) {
    const script = buildEnrollScript({
      routerId, enrollToken: 'unused-enroll-token', serverPublicKey: SERVER_KEY, endpoint: '149.50.231.168',
      endpointPort: 51820, serverTunnelIp: '10.99.0.1', tunnelIp: '10.99.0.9', baseUrl: 'https://aramtek.tech',
    });
    const m = script.match(new RegExp(`:local ${name} \\("([\\s\\S]*?)" \\. \\$rtoken \\. "([\\s\\S]*?)"\\)\\n`));
    assert.ok(m, `the expression that builds ${name} is present`);
    const unescape = (t) => t.replace(/\\(.)/g, '$1');
    return unescape(m[1]) + globalThis.routerToken + unescape(m[2]);
  }

  test('the export, sent in pieces exactly as the stored backup script sends them, is put together and stored', async () => {
    // Arabic text in comments, so that a piece boundary falls inside a multi-byte character.
    let text = '# 2026-12-10 10:00:00 by RouterOS 7.16.1\n/interface bridge\nadd name=bridge1 comment="جسر الشبكة الرئيسي"\n/ip firewall filter\n';
    for (let i = 0; i < 400; i += 1) text += `add action=accept chain=input protocol=icmp comment="قاعدة رقم ${i} للاختبار"\n`;
    const file = Buffer.from(text, 'utf8');
    assert.ok(file.length > 20_000, 'big enough for many pieces');
    const reqs = pieces(storedFor('evb'), file, { base64: false });
    assert.ok(reqs.length > 5);
    for (let i = 0; i < reqs.length; i += 1) {
      const r = await fetch(base + reqs[i].path, { method: reqs[i].method, headers: reqs[i].headers, body: reqs[i].body });
      const last = i === reqs.length - 1;
      assert.equal(r.status, last ? 201 : 202, `${i}: ${await r.text()}`);
    }
    const row = db.prepare("SELECT id, kind, reason, size FROM router_backups WHERE router_id = ? AND kind = 'rsc'").get(routerId);
    assert.deepEqual({ kind: row.kind, reason: row.reason, size: row.size }, { kind: 'rsc', reason: 'first', size: file.length });
    const dl = await fetch(`${base}/routers/${routerId}/backups/${row.id}`, { headers: { Authorization: `Bearer ${clientToken}` } });
    assert.ok(Buffer.from(await dl.arrayBuffer()).equals(file), 'the download is the original, byte for byte');
  });

  test('the binary backup, sent in base64 pieces exactly as its stored script sends them, is stored byte for byte', async () => {
    const file = Buffer.alloc(10_000);
    for (let i = 0; i < file.length; i += 1) file[i] = (i * 31 + (i >> 3)) % 256; // every byte value, NUL included
    const reqs = pieces(storedFor('evbb'), file, { base64: true });
    assert.ok(reqs.length > 3);
    for (let i = 0; i < reqs.length; i += 1) {
      const r = await fetch(base + reqs[i].path, { method: reqs[i].method, headers: reqs[i].headers, body: reqs[i].body });
      assert.equal(r.status, i === reqs.length - 1 ? 201 : 202, `${i}: ${await r.text()}`);
    }
    const row = db.prepare("SELECT id,ros_version,content_hash FROM router_backups WHERE router_id = ? AND kind = 'backup'").get(routerId);
    assert.equal(row.ros_version,'7.24.1 (stable)');
    assert.match(row.content_hash,/^[a-f0-9]{64}$/);
    const dl = await fetch(`${base}/routers/${routerId}/backups/${row.id}`, { headers: { Authorization: `Bearer ${clientToken}` } });
    assert.ok(Buffer.from(await dl.arrayBuffer()).equals(file));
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
