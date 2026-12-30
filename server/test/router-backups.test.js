/**
 * Router backups: the router uploads its export, the server decides what to keep, clients and the owner
 * list / compare / download. Run: node --test test/router-backups.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { hashPassword, nowIso, sha256 } from '../src/util.js';

let server, base, cfg, db, dir, ownerCookie;
let routerA, routerB; // { id, token, client }

/** An export. `pass` is a hotspot-independent secret; `cards` are subscriber lines; `rules` are firewall rules. */
function exportText({ stamp = '2026-12-10 10:00:00', rules = ['add action=accept chain=input protocol=icmp'], cards = ['add name=card1 password=card-pass-1 profile=default'], pppPass = 'ali-pass' } = {}) {
  return `# ${stamp} by RouterOS 7.16.1
# software id = ABCD-1234
#
/interface bridge
add name=bridge1
/ip pool
add name=pool1 ranges=10.10.0.10-10.10.0.250
/ip firewall filter
${rules.join('\n')}
/ip hotspot user
${cards.join('\n')}
/ppp secret
add name=ali password=${pppPass} profile=pppoe-5m service=pppoe
/user
add group=full name=admin password=admin-secret
`;
}

function makeClient(email, phone, serial, routerTokenRaw, deviceTokenRaw) {
  const accountId = Number(db.prepare(
    'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
  ).run(email, phone, hashPassword('client-password-1'), 'Client', `Net ${serial}`, nowIso(), nowIso()).lastInsertRowid);
  db.prepare('INSERT INTO devices (account_id, client_id, name, token_hash, created_at, last_seen) VALUES (?, ?, ?, ?, ?, ?)')
    .run(accountId, 'dev-1', 'phone', sha256(deviceTokenRaw), nowIso(), nowIso());
  db.prepare("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(?,?,'paid','active',?,?,?)").run(accountId,serial,nowIso(),new Date(Date.now()+86400000).toISOString(),nowIso());
  const id = Number(db.prepare(
    'INSERT INTO routers (account_id, name, serial, tunnel_index, tunnel_ip, created_at, router_token_hash,public_key) VALUES (?, ?, ?, ?, ?, ?, ?,?)',
  ).run(accountId, 'Tower', serial, accountId + 1, `10.99.0.${accountId + 1}`, nowIso(), sha256(routerTokenRaw),Buffer.alloc(32,accountId).toString('base64')).lastInsertRowid);
  return { id, accountId, token: routerTokenRaw, client: deviceTokenRaw };
}

async function call(method, path, { body, headers = {}, raw = false } = {}) {
  const res = await fetch(base + path, { method, headers, body });
  if (raw) return res;
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* not JSON */ }
  return { status: res.status, body: json, text, headers: res.headers };
}

const routerAuth = (r) => ({ Authorization: `Bearer ${r.token}` });
const clientAuth = (r) => ({ Authorization: `Bearer ${r.client}` });
const push = (r, text, query = '') => call('PUT', `/routers/${r.id}/backups${query}`, { body: text, headers: { ...routerAuth(r), 'Content-Type': 'text/plain' } });
const filesOf = (r) => (existsSync(join(dir, String(r.id))) ? readdirSync(join(dir, String(r.id))).sort() : []);
const backdate = (id, hours) => db.prepare('UPDATE router_backups SET created_at = ? WHERE id = ?').run(new Date(Date.now() - hours * 3_600_000).toISOString(), id);

before(async () => {
  dir = mkdtempSync(join(tmpdir(), 'isp-rb-test-'));
  cfg = loadConfig({}, {
    masterKey: 'c'.repeat(64), dbPath: ':memory:', licenceKeyPath: ':memory:', loginPerMinute: 1000,
    routerBackupDir: dir, apkDir: join(dir, 'apk'), publicUrl: 'https://example.test',
    routerBackupEveryHours: 4, // these tests age copies by 5 hours; the default (24) is tested in account-file.test.js
  });
  db = openDb(':memory:');
  const { secret } = createOwner(db, cfg, 'owner@example.com', 'owner-password-123');
  routerA = makeClient('a@example.com', '963933900001', 'SERIALAAA1', 'router-token-A', 'client-token-A');
  routerB = makeClient('b@example.com', '963933900002', 'SERIALBBB2', 'router-token-B', 'client-token-B');
  server = createApp(db, cfg, new NoneAdapter());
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

describe('who may upload', () => {
  test('no token, a wrong token, a client token and another router token are all refused', async () => {
    const text = exportText();
    const none = await call('PUT', `/routers/${routerA.id}/backups`, { body: text });
    assert.equal(none.status, 401);
    // RouterOS "/tool fetch" cannot parse a 401 without this header and hides the real reason.
    assert.match(none.headers.get('www-authenticate'), /Bearer/);
    assert.equal((await call('PUT', `/routers/${routerA.id}/backups`, { body: text, headers: { Authorization: 'Bearer nope' } })).status, 401);
    assert.equal((await call('PUT', `/routers/${routerA.id}/backups`, { body: text, headers: clientAuth(routerA) })).status, 401);
    assert.equal((await call('PUT', `/routers/${routerA.id}/backups`, { body: text, headers: routerAuth(routerB) })).status, 401);
    assert.equal(db.prepare('SELECT COUNT(*) AS n FROM router_backups').get().n, 0);
  });

  test('both PUT and POST are accepted, since RouterOS may use either for an upload', async () => {
    const r = await call('POST', `/routers/${routerB.id}/backups`, { body: exportText({ rules: ['add action=drop chain=input protocol=udp'] }), headers: routerAuth(routerB) });
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.reason, 'first');
  });
});

describe('what the server keeps', () => {
  let first;

  test('the first export is stored', async () => {
    const r = await push(routerA, exportText());
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.stored, true);
    assert.equal(r.body.reason, 'first');
    first = r.body.id;
  });

  test('the same configuration with a new header time is not stored again', async () => {
    const r = await push(routerA, exportText({ stamp: '2026-12-10 14:30:00' }));
    assert.equal(r.status, 200);
    assert.deepEqual([r.body.stored, r.body.why, r.body.id], [false, 'unchanged', first]);
  });

  test('a new hotspot card or broadband customer does not make a change backup', async () => {
    const withCard = exportText({ cards: ['add name=card1 password=card-pass-1 profile=default', 'add name=card2 password=card-pass-2 profile=default'] });
    const r = await push(routerA, withCard);
    assert.equal(r.status, 200);
    assert.equal(r.body.stored, false);
    assert.equal(r.body.why, 'subscribers_only');
  });

  test('...but the scheduled copy picks the subscribers up once the last copy is old enough', async () => {
    backdate(first, 5);
    const withCard = exportText({ cards: ['add name=card1 password=card-pass-1 profile=default', 'add name=card2 password=card-pass-2 profile=default'] });
    const r = await push(routerA, withCard);
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.reason, 'scheduled');
  });

  test('a real configuration change is stored at once, with a summary of what changed', async () => {
    const r = await push(routerA, exportText({
      cards: ['add name=card1 password=card-pass-1 profile=default', 'add name=card2 password=card-pass-2 profile=default'],
      rules: ['add action=accept chain=input protocol=icmp', 'add action=accept chain=input protocol=tcp dst-port=8291'],
    }));
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.reason, 'config_change');
    const list = (await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) })).body.backups;
    assert.equal(list[0].reason, 'config_change');
    assert.equal(list[0].summary.added, 1);
    assert.equal(list[0].summary.removed, 0);
    assert.deepEqual(list[0].summary.categories.firewall, { added: 1, removed: 0, modified: 0 });
  });

  test('a manual backup is stored when it differs, with the note the user typed', async () => {
    const r = await push(routerA, exportText({ pppPass: 'new-ali-pass' }), '?trigger=manual&note=' + encodeURIComponent('قبل تغيير كلمة السر'));
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.reason, 'manual');
    const list = (await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) })).body.backups;
    assert.equal(list[0].note, 'قبل تغيير كلمة السر');
  });

  test('uploads that are not exports are refused', async () => {
    assert.equal((await push(routerA, '<html><body>502 Bad Gateway</body></html>')).status, 400);
    assert.equal((await push(routerA, '')).status, 400);
    assert.equal((await push(routerA, 'binary\u0000data\u0001')).status, 400);
    assert.equal((await push(routerA, exportText(), '?kind=zip')).status, 400);
    assert.equal((await push(routerA, exportText(), '?trigger=whenever')).status, 400);
  });

  test('a file over the size limit is refused', async () => {
    const old = cfg.rscMaxBytes;
    cfg.rscMaxBytes = 200;
    try { assert.equal((await push(routerA, exportText())).status, 413); } finally { cfg.rscMaxBytes = old; }
  });

  test('two uploads at the same moment never store the same export twice', async () => {
    const text = exportText({ rules: ['add action=accept chain=forward protocol=gre'] });
    const [x, y] = await Promise.all([push(routerB, text), push(routerB, text)]);
    assert.ok([200, 201, 409].includes(x.status) && [200, 201, 409].includes(y.status), `${x.status} ${y.status}`);
    assert.equal(db.prepare("SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ? AND full_hash = (SELECT full_hash FROM router_backups WHERE router_id = ? ORDER BY id DESC LIMIT 1)").get(routerB.id, routerB.id).n, 1);
  });
});

describe('on disk', () => {
  test('files are encrypted, gzipped, private, and hold no readable password', () => {
    const files = filesOf(routerA);
    assert.ok(files.length >= 4, files.join());
    for (const f of files) {
      const p = join(dir, String(routerA.id), f);
      assert.match(f, /^\d+\.enc$/);
      assert.equal(statSync(p).mode & 0o077, 0, 'no access for group or others');
      const content = readFileSync(p, 'utf8');
      assert.match(content, /^v1\./);
      for (const secret of ['ali-pass', 'admin-secret', 'card-pass', 'password=', 'RouterOS']) assert.ok(!content.includes(secret), `found ${secret}`);
    }
  });
});

describe('the client app', () => {
  test('needs a device token, and sees only its own router', async () => {
    assert.equal((await call('GET', `/routers/${routerA.id}/backups`)).status, 401);
    assert.equal((await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerB) })).status, 404);
    assert.equal((await call('GET', `/routers/${routerA.id}/backups/diff`, { headers: clientAuth(routerB) })).status, 404);
    const some = db.prepare('SELECT id FROM router_backups WHERE router_id = ? LIMIT 1').get(routerA.id).id;
    assert.equal((await call('GET', `/routers/${routerA.id}/backups/${some}`, { headers: clientAuth(routerB) })).status, 404);
    // the router's own token cannot read backups either
    assert.equal((await call('GET', `/routers/${routerA.id}/backups`, { headers: routerAuth(routerA) })).status, 401);
  });

  test('lists backups newest first, with no file content', async () => {
    const r = await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) });
    assert.equal(r.status, 200);
    const ids = r.body.backups.map((b) => b.id);
    assert.deepEqual(ids, [...ids].sort((a, b) => b - a));
    assert.deepEqual(r.body.backups.map((b) => b.reason), ['manual', 'config_change', 'scheduled', 'first']);
    assert.ok(r.body.categories.includes('firewall'));
    assert.doesNotMatch(r.text, /ali-pass|admin-secret|card-pass/);
  });

  test('downloads the original export, byte for byte, and the download is audited', async () => {
    const list = (await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) })).body.backups;
    const manual = list[0];
    const res = await call('GET', `/routers/${routerA.id}/backups/${manual.id}`, { headers: clientAuth(routerA), raw: true });
    assert.equal(res.status, 200);
    assert.match(res.headers.get('content-disposition'), /attachment; filename="SERIALAAA1-\d{8}-\d{6}\.rsc"/);
    assert.equal(res.headers.get('content-type'), 'text/plain; charset=utf-8');
    assert.equal(await res.text(), exportText({ pppPass: 'new-ali-pass' }));
    const a = db.prepare("SELECT * FROM audit WHERE action = 'backup.download' ORDER BY id DESC LIMIT 1").get();
    assert.equal(a.account_id, routerA.accountId);
    assert.equal(a.actor, 'a@example.com');
  });

  test('compares the last two exports by default, without showing any password', async () => {
    const r = await call('GET', `/routers/${routerA.id}/backups/diff`, { headers: clientAuth(routerA) });
    assert.equal(r.status, 200, r.text);
    assert.equal(r.body.to.reason, 'manual');
    assert.equal(r.body.from.reason, 'config_change');
    // the manual export was built from the default fixture, so against the config_change export it also
    // lacks card2 and the extra firewall rule: 2 removed, plus the changed secret
    assert.deepEqual([r.body.summary.removed, r.body.summary.modified, r.body.summary.total], [2, 1, 3]);
    const item = r.body.sections.find((s) => s.section === '/ppp secret').changes[0];
    assert.equal(item.type, 'modified');
    assert.equal(item.secret_changed, true);
    assert.deepEqual(item.categories, ['pppoe', 'passwords']);
    assert.doesNotMatch(r.text, /ali-pass|new-ali-pass|admin-secret|card-pass/);
  });

  test('compares any two exports, and can filter by category', async () => {
    const list = (await call('GET', `/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) })).body.backups;
    const first = list.find((b) => b.reason === 'first').id;
    const changed = list.find((b) => b.reason === 'config_change').id;
    const q = `from=${first}&to=${changed}`;
    // first -> config_change: one more firewall rule and one more hotspot card
    const all = await call('GET', `/routers/${routerA.id}/backups/diff?${q}`, { headers: clientAuth(routerA) });
    assert.equal(all.status, 200);
    assert.deepEqual(all.body.sections.map((s) => s.section).sort(), ['/ip firewall filter', '/ip hotspot user']);
    assert.equal(all.body.summary.total, 2);
    const fw = await call('GET', `/routers/${routerA.id}/backups/diff?${q}&category=firewall`, { headers: clientAuth(routerA) });
    assert.deepEqual(fw.body.sections.map((s) => s.section), ['/ip firewall filter']);
    assert.equal(fw.body.summary.total, 1);
    // the new card carries a password, so it matches the "passwords" filter; the firewall rule does not
    const pw = await call('GET', `/routers/${routerA.id}/backups/diff?${q}&category=passwords`, { headers: clientAuth(routerA) });
    assert.deepEqual(pw.body.sections.map((s) => s.section), ['/ip hotspot user']);
    assert.doesNotMatch(pw.text, /card-pass/);
    assert.equal((await call('GET', `/routers/${routerA.id}/backups/diff?category=nonsense`, { headers: clientAuth(routerA) })).status, 400);
    assert.equal((await call('GET', `/routers/${routerA.id}/backups/diff?from=999999`, { headers: clientAuth(routerA) })).status, 404);
  });

  test('exports the comparison as CSV for Excel, without passwords', async () => {
    const res = await call('GET', `/routers/${routerA.id}/backups/diff?format=csv`, { headers: clientAuth(routerA), raw: true });
    assert.equal(res.status, 200);
    assert.match(res.headers.get('content-type'), /text\/csv/);
    assert.match(res.headers.get('content-disposition'), /\.csv"/);
    // fetch's text() drops a leading byte order mark, so look at the raw bytes
    const bytes = Buffer.from(await res.arrayBuffer());
    assert.deepEqual([...bytes.subarray(0, 3)], [0xef, 0xbb, 0xbf]);
    const csv = bytes.toString('utf8');
    assert.match(csv, /password=\*\*\*/);
    assert.doesNotMatch(csv, /ali-pass|admin-secret/);
  });

  test('one export is not enough to compare', async () => {
    const lone = makeClient('d@example.com', '963933900004', 'SERIALDDD4', 'router-token-D', 'client-token-D');
    assert.equal((await push(lone, exportText())).status, 201);
    const r = await call('GET', `/routers/${lone.id}/backups/diff`, { headers: clientAuth(lone) });
    assert.equal(r.status, 404);
    assert.match(r.body.error, /two exports/);
  });
});

describe('the owner panel', () => {
  const ownerGet = (path, raw = false) => call('GET', `/owner/api/routers/${routerA.id}/backups${path}`, { headers: { Cookie: ownerCookie }, raw });

  test('needs an owner session', async () => {
    assert.equal((await call('GET', `/owner/api/routers/${routerA.id}/backups`)).status, 401);
    assert.equal((await call('GET', `/owner/api/routers/${routerA.id}/backups`, { headers: clientAuth(routerA) })).status, 401);
  });

  test('lists, compares and downloads any client router, and the download is audited under the owner', async () => {
    const list = await ownerGet('');
    assert.equal(list.status, 200);
    assert.equal(list.body.backups.length, 4);
    const diff = await ownerGet('/diff');
    assert.equal(diff.status, 200);
    assert.doesNotMatch(diff.text, /ali-pass|admin-secret/);
    const dl = await ownerGet(`/${list.body.backups[0].id}`, true);
    assert.equal(dl.status, 200);
    assert.match(await dl.text(), /password=new-ali-pass/);
    const a = db.prepare("SELECT * FROM audit WHERE action = 'backup.download' ORDER BY id DESC LIMIT 1").get();
    assert.match(a.actor, /^owner:/);
    assert.equal(a.account_id, routerA.accountId);
  });

  test('an unknown router or backup answers 404', async () => {
    assert.equal((await call('GET', '/owner/api/routers/99999/backups', { headers: { Cookie: ownerCookie } })).status, 404);
    assert.equal((await ownerGet('/99999')).status, 404);
    assert.equal((await ownerGet('/abc')).status, 400);
  });
});

describe('binary backups', () => {
  const bin = Buffer.concat([Buffer.from([0x88, 0xac, 0xa1, 0xb1]), Buffer.from('x'.repeat(400))]);
  const putBin = (body, query = '?kind=backup') => call('PUT', `/routers/${routerB.id}/backups${query}`, { body, headers: { ...routerAuth(routerB), 'Content-Type': 'application/octet-stream','X-RouterOS-Version':'7.24.1 (stable)' } });
  let id;

  test('a binary backup is stored, and the identical file is not stored twice', async () => {
    const r = await putBin(bin);
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.reason, 'first');
    id = r.body.id;
    const again = await putBin(bin);
    assert.deepEqual([again.status, again.body.stored, again.body.why], [200, false, 'unchanged']);
  });

  test('restore tickets require original account, original serial and tunnel',async()=>{
    const path='/routers/'+routerB.id+'/backups/'+id;
    const prep=(who,version='7.24.1 (stable)')=>call('POST',path+'/prepare',{headers:{...clientAuth(who),'Content-Type':'application/json'},body:JSON.stringify({version})});
    assert.equal((await prep(routerA)).status,404);
    assert.equal((await prep(routerB,'7.23 (stable)')).status,409);
    const r=await prep(routerB);
    assert.equal(r.status,200,r.text);
    assert.equal(r.body.sha256,sha256(bin));
    assert.equal(r.body.size,bin.length);
    assert.equal(r.body.version,'7.24.1 (stable)');
    const validate=(size,hash)=>call('POST',path+'/validate',{headers:{...clientAuth(routerB),'Content-Type':'application/json'},body:JSON.stringify({version:r.body.version,size,sha256:hash})});
    assert.equal((await validate(bin.length,'0'.repeat(64))).status,409);
    const confirmed=await validate(bin.length,sha256(bin));
    assert.equal(confirmed.status,200,confirmed.text);
    assert.equal(confirmed.body.ticket,undefined);
    assert.equal(confirmed.body.sha256,sha256(bin));
    assert.equal((await call('GET',path+'/restore',{headers:{'X-Restore':r.body.ticket}})).status,403);
    db.prepare("UPDATE backup_origin SET serial='wrong' WHERE copy=?").run(id);
    assert.equal((await prep(routerB)).status,409);
    db.prepare('UPDATE backup_origin SET serial=? WHERE copy=?').run(r.body.serial,id);
    db.prepare('UPDATE router_backups SET ros_version=NULL WHERE id=?').run(id);
    assert.equal((await prep(routerB)).status,409);
    db.prepare('UPDATE router_backups SET ros_version=? WHERE id=?').run(r.body.version,id);
  });
  test('it downloads as the same bytes with a .backup name, and cannot be compared', async () => {
    const res = await call('GET', `/routers/${routerB.id}/backups/${id}`, { headers: clientAuth(routerB), raw: true });
    assert.equal(res.status, 200);
    assert.match(res.headers.get('content-disposition'), /\.backup"/);
    assert.equal(res.headers.get('content-type'), 'application/octet-stream');
    assert.deepEqual(Buffer.from(await res.arrayBuffer()), bin);
    const cmp = await call('GET', `/routers/${routerB.id}/backups/diff?from=${id}`, { headers: clientAuth(routerB) });
    assert.equal(cmp.status, 400);
  });
});

describe('uploading in pieces (what the router schedulers really do)', () => {
  let r;
  let other;
  before(() => {
    r = makeClient('pieces@example.com', '963933900099', 'SERIALPCS9', 'router-token-P', 'client-token-P');
    other = makeClient('pieces2@example.com', '963933900098', 'SERIALPCS8', 'router-token-Q', 'client-token-Q');
  });
  const part = (q, body, who = r, extra = {}) => call('POST', `/routers/${who.id}/backups/part?${q}`, { body, headers: { ...routerAuth(who), 'Content-Type': 'text/plain', ...extra } });
  const count = (who = r) => db.prepare('SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ?').get(who.id).n;
  const rules = (tag) => Array.from({ length: 60 }, (_, i) => `add action=accept chain=forward comment="${tag} rule ${i}"`);
  const fileOf = (tag) => Buffer.from(exportText({ rules: rules(tag) }));
  /** Cut a file the way the scheduler does: pieces of `size` bytes, the last one flagged. */
  const cut = (file, size) => {
    const out = [];
    for (let off = 0, seq = 0; off < file.length; off += size, seq += 1) {
      out.push({ seq, last: off + size >= file.length ? 1 : 0, body: file.subarray(off, off + size) });
    }
    return out;
  };
  const q = (up, p, total, kind = 'rsc', more = '') => `kind=${kind}&trigger=auto&total=${total}&up=${up}&seq=${p.seq}&last=${p.last}${more}`;

  test('pieces are put together and stored; the same file again is recognised as unchanged', async () => {
    const file = fileOf('A');
    const ps = cut(file, 1000);
    assert.ok(ps.length > 3);
    let res;
    for (const p of ps) {
      res = await part(q('111', p, file.length), p.body);
      assert.equal(res.status, p.last ? 201 : 202, res.text);
    }
    assert.equal(res.body.reason, 'first');
    assert.equal(count(), 1);
    const row = db.prepare('SELECT id, size FROM router_backups WHERE router_id = ?').get(r.id);
    assert.equal(row.size, file.length);
    const dl = await call('GET', `/routers/${r.id}/backups/${row.id}`, { headers: clientAuth(r), raw: true });
    assert.ok(Buffer.from(await dl.arrayBuffer()).equals(file));

    let again;
    for (const p of ps) again = await part(q('222', p, file.length), p.body);
    assert.deepEqual([again.status, again.body.stored, again.body.why], [200, false, 'unchanged']);
    assert.equal(count(), 1);
  });

  test('a piece that never arrived is refused, and nothing is stored', async () => {
    const file = fileOf('B');
    const ps = cut(file, 1000);
    assert.equal((await part(q('333', ps[0], file.length), ps[0].body)).status, 202);
    const skipped = await part(q('333', ps[2], file.length), ps[2].body);
    assert.equal(skipped.status, 409, skipped.text);
    assert.match(skipped.body.error, /order|start again/);
    assert.equal(count(), 1, 'still only the first file');
    // After the refusal the half upload is gone: the next piece of it is refused too.
    assert.equal((await part(q('333', ps[1], file.length), ps[1].body)).status, 410);
  });

  test('a file that ends short of the announced size is refused, not stored', async () => {
    const file = fileOf('C');
    const ps = cut(file, 1000);
    assert.equal((await part(q('444', ps[0], file.length), ps[0].body)).status, 202);
    const early = await part(q('444', { seq: 1, last: 1 }, file.length), ps[1].body);
    assert.equal(early.status, 422, early.text);
    assert.match(early.body.error, /incomplete/);
    assert.equal(count(), 1);
  });

  test('more data than was announced is refused', async () => {
    const file = fileOf('D');
    const ps = cut(file, 1000);
    const res = await part(q('555', ps[0], 500), ps[0].body);
    assert.equal(res.status, 422, res.text);
    assert.equal(count(), 1);
  });

  test('two uploads of the same router at the same time do not disturb each other', async () => {
    // The scheduler and a manual run of the same script, pieces interleaved: both must get through.
    const file = fileOf('E');
    const ps = cut(file, 1000);
    const results = [];
    for (const p of ps) {
      results.push(await part(q('666', p, file.length), p.body));
      results.push(await part(q('777', p, file.length), p.body));
    }
    assert.ok(results.slice(0, -2).every((x) => x.status === 202), results.map((x) => x.status).join());
    assert.deepEqual(results.slice(-2).map((x) => x.status), [201, 200], 'the first is stored, the second is the same file');
    assert.equal(results[results.length - 1].body.why, 'unchanged');
    assert.equal(count(), 2);
  });

  test('starting the same upload again from piece 0 begins it over', async () => {
    const file = fileOf('E2');
    const ps = cut(file, 1000);
    assert.equal((await part(q('800', ps[0], file.length), ps[0].body)).status, 202);
    assert.equal((await part(q('800', ps[1], file.length), ps[1].body)).status, 202);
    assert.equal((await part(q('800', ps[0], file.length), ps[0].body)).status, 202, 'restarted');
    let res;
    for (const p of ps.slice(1)) res = await part(q('800', p, file.length), p.body);
    assert.equal(res.status, 201, res.text);
    const row = db.prepare('SELECT id, size FROM router_backups WHERE router_id = ? ORDER BY id DESC LIMIT 1').get(r.id);
    assert.equal(row.size, file.length, 'no piece counted twice');
  });

  test('a piece the router sends twice (a retry) is taken once; a different piece with the same number is refused', async () => {
    const file = fileOf('G');
    const ps = cut(file, 1000);
    assert.equal((await part(q('900', ps[0], file.length), ps[0].body)).status, 202);
    assert.equal((await part(q('900', ps[1], file.length), ps[1].body)).status, 202);
    const again = await part(q('900', ps[1], file.length), ps[1].body);
    assert.equal(again.status, 202, again.text);
    assert.equal(again.body.received, 2000, 'still two pieces counted');
    let res;
    for (const p of ps.slice(2)) res = await part(q('900', p, file.length), p.body);
    assert.equal(res.status, 201, res.text);
    const row = db.prepare('SELECT id FROM router_backups WHERE router_id = ? ORDER BY id DESC LIMIT 1').get(r.id);
    const dl = await call('GET', `/routers/${r.id}/backups/${row.id}`, { headers: clientAuth(r), raw: true });
    assert.ok(Buffer.from(await dl.arrayBuffer()).equals(file), 'the file is exactly as sent, no repeated piece');

    const f2 = fileOf('G2');
    const p2 = cut(f2, 1000);
    assert.equal((await part(q('901', p2[0], f2.length), p2[0].body)).status, 202);
    assert.equal((await part(q('901', p2[1], f2.length), p2[1].body)).status, 202);
    assert.equal((await part(q('901', p2[1], f2.length), Buffer.from('something else'))).status, 409);
  });

  test('two uploads that finish at the same moment are both answered (one stored, one unchanged), never a 409', async () => {
    const file = fileOf('K');
    const ps = cut(file, 1000);
    for (const up of ['k1', 'k2']) for (const p of ps.slice(0, -1)) assert.equal((await part(q(up, p, file.length), p.body)).status, 202);
    const lastPiece = ps[ps.length - 1];
    const n0 = count();
    const both = await Promise.all(['k1', 'k2'].map((up) => part(q(up, lastPiece, file.length), lastPiece.body)));
    assert.deepEqual(both.map((x) => x.status).sort(), [200, 201], both.map((x) => x.text).join(' | '));
    assert.equal(count(), n0 + 1, 'stored once');
  });

  test('a router keeps at most three unfinished uploads: the oldest is dropped, and says so with 410', async () => {
    const busyRouter = makeClient('pieces3@example.com', '963933900097', 'SERIALPCS7', 'router-token-R', 'client-token-R');
    const file = fileOf('H');
    const ps = cut(file, 1000);
    for (const up of ['u1', 'u2', 'u3', 'u4']) {
      assert.equal((await part(q(up, ps[0], file.length), ps[0].body, busyRouter)).status, 202);
    }
    const dropped = await part(q('u1', ps[1], file.length), ps[1].body, busyRouter);
    assert.equal(dropped.status, 410, dropped.text);
    assert.match(dropped.body.error, /expired|not started|first piece/);
    assert.equal((await part(q('u4', ps[1], file.length), ps[1].body, busyRouter)).status, 202);
    assert.equal((await part(q('u2', ps[1], file.length), ps[1].body, busyRouter)).status, 202);
  });

  test('two routers uploading at the same time never mix their pieces', async () => {
    const fa = fileOf('F1');
    const fb = Buffer.from(exportText({ rules: rules('F2') }));
    const pa = cut(fa, 900);
    const pb = cut(fb, 900);
    assert.equal(pa.length, pb.length);
    const results = [];
    for (let i = 0; i < pa.length; i += 1) {
      results.push(await part(q('888', pa[i], fa.length), pa[i].body, r));
      results.push(await part(q('888', pb[i], fb.length), pb[i].body, other));
    }
    assert.deepEqual(results.slice(-2).map((x) => x.status), [201, 201]);
    for (const [who, file] of [[r, fa], [other, fb]]) {
      const row = db.prepare('SELECT id FROM router_backups WHERE router_id = ? ORDER BY id DESC LIMIT 1').get(who.id);
      const dl = await call('GET', `/routers/${who.id}/backups/${row.id}`, { headers: clientAuth(who), raw: true });
      assert.ok(Buffer.from(await dl.arrayBuffer()).equals(file), `router ${who.id} got its own file`);
    }
  });

  test('base64 pieces of a binary backup are decoded, and a damaged piece is refused', async () => {
    const bin = Buffer.alloc(9000);
    for (let i = 0; i < bin.length; i += 1) bin[i] = (i * 7 + 3) % 256;
    const ps = cut(bin, 2997);
    let res;
    for (const p of ps) res = await part(q('999', p, bin.length, 'backup', '&enc=base64'), p.body.toString('base64'));
    assert.equal(res.status, 201, res.text);
    const row = db.prepare("SELECT id FROM router_backups WHERE router_id = ? AND kind = 'backup'").get(r.id);
    const dl = await call('GET', `/routers/${r.id}/backups/${row.id}`, { headers: clientAuth(r), raw: true });
    assert.ok(Buffer.from(await dl.arrayBuffer()).equals(bin), 'byte for byte, NUL bytes included');

    const bad = await part(q('1000', ps[0], bin.length, 'backup', '&enc=base64'), 'not base64 !!');
    assert.equal(bad.status, 400, bad.text);
    const lost = await part(q('1001', ps[0], bin.length + 5, 'backup', '&enc=base64'), ps[0].body.toString('base64'));
    assert.equal(lost.status, 202);
  });

  test('bad requests are refused', async () => {
    const p = { seq: 0, last: 0 };
    const body = Buffer.from('x');
    assert.equal((await part(q('abc', p, 10), body, r, { Authorization: 'Bearer nope' })).status, 401);
    assert.equal((await part(q('abc', p, 10), body, r, clientAuth(r))).status, 401, 'a client token is not a router token');
    assert.equal((await call('POST', `/routers/${r.id}/backups/part?${q('abc', p, 10)}`, { body })).status, 401);
    assert.equal((await part(q('abc', p, 10) + '&enc=rot13', body)).status, 400);
    assert.equal((await part(q('a b!', p, 10), body)).status, 400, 'the upload id is letters and digits only');
    assert.equal((await part(q('abc', { seq: -1, last: 0 }, 10), body)).status, 400);
    assert.equal((await part(q('abc', p, 0), body)).status, 400, 'the size must be given');
    assert.equal((await part(q('abc', p, 10, 'zip'), body)).status, 400);
    assert.equal((await part(q('abc', { seq: 3, last: 0 }, 10), body)).status, 410, 'a middle piece with no start');
    assert.equal((await part(q('abc', p, 999 * 1024 * 1024), body)).status, 413, 'announced larger than the limit');
    assert.equal((await call('PUT', `/routers/${r.id}/backups/other`, { body, headers: routerAuth(r) })).status, 404);
  });

  test('what arrives is still checked like any export', async () => {
    const junk = Buffer.from('this is not an export at all, just words in a file');
    const res = await part(q('1200', { seq: 0, last: 1 }, junk.length), junk);
    assert.equal(res.status, 400, res.text);
    assert.match(res.body.error, /export/);
  });
});

describe('keeping the newest only', () => {
  test('binary backups keep fewer copies than exports (they are much larger)', async () => {
    const r = makeClient('bin-keep@example.com', '963933900077', 'SERIALBIN77', 'router-token-bin77', 'client-token-bin77');
    const old = cfg.routerBackupKeepBinary;
    cfg.routerBackupKeepBinary = 2;
    try {
      for (let i = 0; i < 5; i++) {
        const res = await call('PUT', `/routers/${r.id}/backups?kind=backup&trigger=manual`, { body: Buffer.from(`binary backup ${i}`), headers: { ...routerAuth(r), 'Content-Type': 'application/octet-stream' } });
        assert.equal(res.status, 201, res.text);
      }
    } finally { cfg.routerBackupKeepBinary = old; }
    assert.equal(db.prepare("SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ? AND kind = 'backup'").get(r.id).n, 2);
    assert.equal(db.prepare("SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ? AND kind = 'rsc'").get(r.id).n, 0, 'exports are not affected');
  });

  test('older exports beyond the limit are deleted, rows and files', async () => {
    const r = makeClient('c@example.com', '963933900003', 'SERIALCCC3', 'router-token-C', 'client-token-C');
    const old = cfg.routerBackupKeep;
    cfg.routerBackupKeep = 3;
    try {
      for (let i = 0; i < 6; i++) {
        const res = await push(r, exportText({ rules: [`add action=accept chain=input protocol=tcp dst-port=${2000 + i}`] }));
        assert.equal(res.status, 201, res.text);
      }
    } finally { cfg.routerBackupKeep = old; }
    const rows = db.prepare('SELECT id FROM router_backups WHERE router_id = ? ORDER BY id').all(r.id);
    assert.equal(rows.length, 3);
    assert.deepEqual(filesOf(r), rows.map((x) => `${x.id}.enc`).sort());
  });
});

describe('removing a router', () => {
  test('deleting it removes its exports too, rows and files', async () => {
    assert.ok(filesOf(routerB).length > 0);
    const res = await call('DELETE', `/routers/${routerB.id}`, { body:JSON.stringify({expected_revision:(await call('GET',`/routers/${routerB.id}`,{headers:clientAuth(routerB)})).body.identity_revision}),headers: clientAuth(routerB) });
    assert.equal(res.status, 200, res.text);
    assert.equal(db.prepare('SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ?').get(routerB.id).n, 0);
    assert.equal(existsSync(join(dir, String(routerB.id))), false);
  });

  test('the owner deleting a router does the same', async () => {
    const before = filesOf(routerA).length;
    assert.ok(before > 0);
    const res = await call('DELETE', `/owner/api/routers/${routerA.id}`, { body:JSON.stringify({expected_revision:(await call('GET',`/routers/${routerA.id}`,{headers:clientAuth(routerA)})).body.identity_revision}),headers: { Cookie: ownerCookie } });
    assert.equal(res.status, 200, res.text);
    assert.equal(existsSync(join(dir, String(routerA.id))), false);
    assert.equal(db.prepare('SELECT COUNT(*) AS n FROM router_backups WHERE router_id = ?').get(routerA.id).n, 0);
  });
});

describe('backup integrity and interrupted uploads',()=>{
  test('a corrupt latest snapshot cannot suppress a new identical valid export',async()=>{
    const r=makeClient('repair-backup@example.com','963933900071','REPAIR071','rb-token-71','cb-token-71');
    const data=exportText({rules:['add chain=input action=drop']});
    const first=await push(r,data);
    assert.equal(first.status,201,first.text);
    const path=join(dir,String(r.id),first.body.id+'.enc');
    writeFileSync(path,'corrupt');
    assert.equal((await call('GET',`/routers/${r.id}/backups/${first.body.id}`,{headers:clientAuth(r)})).status,409);
    const repaired=await push(r,data);
    assert.equal(repaired.status,201,repaired.text);
    assert.notEqual(repaired.body.id,first.body.id);
    const row=db.prepare('SELECT content_hash,size FROM router_backups WHERE id=?').get(repaired.body.id);
    assert.equal(row.content_hash,sha256(Buffer.from(data)));
    assert.equal(row.size,Buffer.byteLength(data));
    assert.equal((await call('GET',`/routers/${r.id}/backups/${repaired.body.id}`,{headers:clientAuth(r),raw:true})).status,200);
    db.prepare('UPDATE router_backups SET full_hash=? WHERE id=?').run('0'.repeat(64),repaired.body.id);
    assert.equal((await call('GET',`/routers/${r.id}/backups/${repaired.body.id}`,{headers:clientAuth(r)})).status,409);
  });
  test('an orphan from a crash is never replaced by a new database row',async()=>{
    const r=makeClient('orphan-backup@example.com','963933900072','ORPHAN072','rb-token-72','cb-token-72');
    const next=db.prepare("SELECT seq FROM sqlite_sequence WHERE name='router_backups'").get().seq+1;
    const folder=join(dir,String(r.id));mkdirSync(folder);
    const orphan=join(folder,next+'.enc');writeFileSync(orphan,'previous encrypted orphan',{mode:0o600});
    const result=await push(r,exportText());
    assert.equal(result.status,201,result.text);
    assert.ok(result.body.id>next);
    assert.equal(readFileSync(orphan,'utf8'),'previous encrypted orphan');
    assert.equal(db.prepare('SELECT 1 FROM router_backups WHERE id=?').get(next),undefined);
    assert.ok(filesOf(r).every(n=>!n.startsWith('.pending-')));
  });
  test('retention preserves the older good copy if the intended retained set is corrupt',async()=>{
    const r=makeClient('retain-backup@example.com','963933900073','RETAIN073','rb-token-73','cb-token-73');
    const keep=cfg.routerBackupKeep;
    cfg.routerBackupKeep=2;
    try{
      const one=await push(r,exportText({rules:['add chain=input action=accept']}));
      const two=await push(r,exportText({rules:['add chain=input action=drop']}));
      assert.equal(one.status,201);assert.equal(two.status,201);
      writeFileSync(join(dir,String(r.id),two.body.id+'.enc'),'corrupt');
      const three=await push(r,exportText({rules:['add chain=input action=reject']}));
      assert.equal(three.status,201,three.text);
      assert.ok(existsSync(join(dir,String(r.id),one.body.id+'.enc')));
      assert.equal(db.prepare('SELECT count(*) AS n FROM router_backups WHERE router_id=?').get(r.id).n,3);
    }finally{cfg.routerBackupKeep=keep}
  });
  test('a versioned binary copy is stored immediately even if the old copy is identical',async()=>{
    const r=makeClient('version-backup@example.com','963933900074','VERSION074','rb-token-74','cb-token-74');
    const body=Buffer.from([0,1,2,3,4,5]);
    const legacy=await push(r,body,'?kind=backup');
    const prepare=id=>call('POST',`/routers/${r.id}/backups/${id}/prepare`,{
      headers:clientAuth(r),body:JSON.stringify({version:'7.24.1 (stable)'})});
    assert.equal(legacy.status,201);
    assert.equal((await prepare(legacy.body.id)).status,409);
    const versioned=await call('PUT',`/routers/${r.id}/backups?kind=backup`,{
      headers:{...routerAuth(r),'X-RouterOS-Version':'7.24.1 (stable)'},body});
    assert.equal(versioned.status,201,versioned.text);
    assert.equal((await prepare(versioned.body.id)).status,200);
    // Changing the authenticated plaintext manifest prevents new restore tickets.
    db.prepare('UPDATE router_backups SET content_hash=? WHERE id=?').run('0'.repeat(64),versioned.body.id);
    assert.equal((await prepare(versioned.body.id)).status,409);
  });
  test('piece metadata is fixed and empty or noncanonical base64 is rejected',async()=>{
    const r=makeClient('piece-backup@example.com','963933900075','PIECE075','rb-token-75','cb-token-75');
    const piece=(q,body,headers={})=>call('POST',`/routers/${r.id}/backups/part?kind=backup&up=${q}`,{headers:{...routerAuth(r),...headers},body});
    assert.equal((await piece('meta&total=4&seq=0&last=0','ab',{'X-RouterOS-Version':'7.24.1 (stable)'})).status,202);
    assert.equal((await piece('meta&total=4&seq=1&last=1','cd',{'X-RouterOS-Version':'7.25 (stable)'})).status,409);
    assert.equal((await piece('b64&total=1&seq=0&last=1&enc=base64','YQ')).status,400);
    assert.equal((await piece('empty&total=1&seq=0&last=0','')).status,400);
    assert.equal((await piece('last&total=2&seq=0&last=0','ab')).status,422);
    assert.equal(db.prepare('SELECT count(*) AS n FROM router_backups WHERE router_id=?').get(r.id).n,0);
  });
  test('a lost final-piece reply returns the original receipt without saving twice',async()=>{
    const r=makeClient('retry-backup@example.com','963933900076','RETRY076','rb-token-76','cb-token-76');
    const url=`/routers/${r.id}/backups/part?kind=backup&up=lastone&total=4&seq=0&last=1`;
    const send=()=>call('POST',url,{body:'abcd',headers:routerAuth(r)});
    const first=await send(),again=await send();
    assert.equal(first.status,201,first.text);
    assert.equal(again.status,200,again.text);
    assert.equal(again.body.id,first.body.id);
    assert.equal(again.body.why,'already_received');
    assert.equal(db.prepare('SELECT count(*) AS n FROM router_backups WHERE router_id=?').get(r.id).n,1);
  });
});

test('replacement preserves original export identity without reusing or pruning old snapshots',async()=>{
  const r=makeClient('replacement-backup@example.com','963933900078','REPLACE078','rb-token-78','cb-token-78');
  const original=exportText({rules:['add chain=input action=drop']});
  const first=await push(r,original);
  assert.equal(first.status,201,first.text);
  const row=(await call('GET','/routers/'+r.id,{headers:clientAuth(r)})).body;
  const swap=await call('POST','/routers/'+r.id+'/replace',{headers:clientAuth(r),body:JSON.stringify({serial:'REPLACE079',expected_revision:row.identity_revision})});
  assert.equal(swap.status,200,swap.text);
  db.prepare('UPDATE routers SET public_key=?,router_token_hash=? WHERE id=?').run(Buffer.alloc(32,78).toString('base64'),sha256('new-router-78'),r.id);
  r.token='new-router-78';
  const oldKeep=cfg.routerBackupKeep;
  cfg.routerBackupKeep=1;
  let fresh;
  try{
    fresh=await push(r,original);
    assert.equal(fresh.status,201,fresh.text);
    assert.notEqual(fresh.body.id,first.body.id);
    assert.equal(fresh.body.reason,'first');
    const latest=await push(r,exportText({rules:['add chain=input action=accept']}));
    assert.equal(latest.status,201,latest.text);
    const copies=(await call('GET','/routers/'+r.id+'/backups',{headers:clientAuth(r)})).body.backups;
    assert.deepEqual(copies.map(b=>b.origin_serial),['REPLACE079','REPLACE078']);
    assert.ok(filesOf(r).includes(first.body.id+'.enc'));
    const diff=await call('GET','/routers/'+r.id+'/backups/diff?from='+first.body.id+'&to='+latest.body.id,{headers:clientAuth(r)});
    assert.equal(diff.status,409,diff.text);
    const download=await call('GET','/routers/'+r.id+'/backups/'+first.body.id,{headers:clientAuth(r),raw:true});
    assert.equal(download.status,200);
    assert.ok(download.headers.get('content-disposition').includes('REPLACE078'));
  }finally{cfg.routerBackupKeep=oldKeep;}
});
