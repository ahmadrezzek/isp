import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readdirSync, rmSync, symlinkSync, unlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { once } from 'node:events';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { NoneAdapter } from '../src/wg.js';

// Minimal ISO BMFF fixture for the upload parser. No encoder needed in CI.
function box(type, ...parts) {
  const data = Buffer.concat([Buffer.alloc(8), ...parts]);
  data.writeUInt32BE(data.length);
  data.write(type, 4);
  return data;
}
function media(handler = 'vide') {
  return Buffer.concat([
    box('ftyp', Buffer.from('isom0000')),
    box('mdat', Buffer.from('video-data')),
    box('moov', box('trak', box('mdia', box('hdlr', Buffer.alloc(8), Buffer.from(handler))))),
  ]);
}

async function fixture(t) {
  const dir = mkdtempSync(join(tmpdir(), 'isp-videos-'));
  const cfg = loadConfig({}, { dbPath: join(dir, 'server.db'), licenceKeyPath: ':memory:',
    masterKey: 'b'.repeat(64), publicUrl: 'https://site.test', videoMaxBytes: 256 });
  let server, db, base;
  async function start() {
    db = openDb(cfg.dbPath);
    server = createApp(db, cfg, new NoneAdapter());
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    base = 'http://127.0.0.1:' + server.address().port;
  }
  async function stop() {
    server.closeAllConnections();
    await new Promise(done => server.close(done));
    db.close();
  }
  await start();
  t.after(async () => { await stop(); rmSync(dir, { recursive: true, force: true }); });
  const email = 'owner@example.com', password = 'video-test-1234';
  const { secret } = createOwner(db, cfg, email, password);
  const json = { 'Content-Type': 'application/json' };
  const res = await fetch(base + '/owner/api/login', { method: 'POST', headers: json,
    body: JSON.stringify({ email, password, code: totpAt(secret, Date.now()) }) });
  assert.equal(res.status, 200);
  const cookie = res.headers.get('set-cookie').split(';')[0];
  const get = (path, options) => fetch(base + path, options);
  const owner = (path = '', method = 'GET', body, headers = {}) =>
    get('/owner/api/videos' + path, { method, body, headers: { cookie, ...json, ...headers } });
  return {
    get, owner, dir, cookie, get db() { return db; },
    files: () => readdirSync(join(dir, 'videos')),
    restart: async () => { await stop(); await start(); },
    upload: (title, bytes = media(), headers = {}) => owner('', 'POST', bytes,
      { 'Content-Type': 'video/mp4', 'X-Video-Title': encodeURIComponent(title), ...headers }),
  };
}

test('tutorials are public only after a valid owner upload, with safe titles and stable links', async t => {
  const f = await fixture(t);
  assert.match(await (await f.get('/videos')).text(), /لم تُنشر فيديوهات/);
  assert.match(await (await f.get('/owner')).text(), /data-tab="videos"/);
  const first = await f.upload('  شرح <img> & "1"  ');
  assert.equal(first.status, 201);
  assert.equal((await first.json()).title, 'شرح <img> & "1"');
  assert.equal((await f.upload('ثانٍ')).status, 201);
  await f.restart();
  const list = await (await f.owner()).json();
  assert.deepEqual(list.videos.map(v => v.id), [2, 1]);
  assert.equal(list.max_bytes, 256);
  assert.equal(list.videos[0].file_key, undefined);
  const home = await (await f.get('/videos')).text();
  assert.match(home, /<video src="\/videos\/2.mp4"/);
  assert.equal(home.match(/<video /g).length, 1);
  assert.match(home, /شرح &lt;img&gt; &amp; &quot;1&quot;/);
  assert.doesNotMatch(home, /<img>|owner@example/);
  const selected = await (await f.get('/videos/1?lang=en')).text();
  assert.match(selected, /<video src="\/videos\/1.mp4"/);
  assert.match(selected, /href="\/videos\/1\?lang=ar"/);
  assert.equal((await f.owner('/1', 'PATCH', '{"title":"  "}')).status, 400);
  assert.equal((await f.owner('/1', 'PATCH', '{"title":"شرح جديد"}')).status, 200);
  assert.match(await (await f.get('/videos/1')).text(), /شرح جديد/);
  assert.equal((await f.owner('/1', 'DELETE')).status, 200);
  assert.equal((await f.get('/videos/1.mp4')).status, 404);
  assert.equal((await f.get('/videos/1')).status, 404);
  assert.equal((await f.owner('/1', 'DELETE')).status, 404);
  assert.equal(f.files().length, 1);
  assert.deepEqual(f.db.prepare("SELECT action FROM audit WHERE action LIKE 'video.%' ORDER BY id").all()
    .map(r => r.action), ['video.upload', 'video.upload', 'video.rename', 'video.delete']);
});

test('player supports GET, HEAD, seeking, invalid ranges and missing or replaced files', async t => {
  const f = await fixture(t);
  const bytes = media();
  assert.equal((await f.upload('Test', bytes)).status, 201);
  const path = '/videos/1.mp4';
  const head = await f.get(path, { method: 'HEAD' });
  assert.equal(head.status, 200);
  assert.equal(head.headers.get('content-type'), 'video/mp4');
  assert.equal(head.headers.get('accept-ranges'), 'bytes');
  assert.equal(head.headers.get('content-length'), String(bytes.length));
  assert.equal((await head.arrayBuffer()).byteLength, 0);
  assert.deepEqual(Buffer.from(await (await f.get(path)).arrayBuffer()), bytes);
  const part = await f.get(path, { headers: { Range: 'bytes=11-24' } });
  assert.equal(part.status, 206);
  assert.equal(part.headers.get('content-range'), 'bytes 11-24/' + bytes.length);
  assert.deepEqual(Buffer.from(await part.arrayBuffer()), bytes.subarray(11, 25));
  const tail = await f.get(path, { headers: { Range: 'bytes=-8' } });
  assert.deepEqual(Buffer.from(await tail.arrayBuffer()), bytes.subarray(-8));
  assert.equal((await f.get(path, { headers: { Range: 'bytes=9999-' } })).status, 416);
  assert.equal((await f.get('/videos/01.mp4')).status, 404);
  const target = join(f.dir, 'videos', f.files()[0]);
  unlinkSync(target);
  assert.equal((await f.get(path)).status, 404);
  symlinkSync(join(f.dir, 'server.db'), target);
  assert.equal((await f.get(path)).status, 404);
});

test('owner session, origin, upload limits, file structure and cleanup are enforced', async t => {
  const f = await fixture(t);
  for (const method of ['GET', 'POST', 'PATCH', 'DELETE'])
    assert.equal((await f.get('/owner/api/videos', { method })).status, 401);
  assert.equal((await f.upload('Bad origin', media(), { origin: 'https://other.test' })).status, 403);
  assert.equal((await f.upload('Bad type', media(), { 'content-type': 'text/plain' })).status, 415);
  assert.equal((await f.upload(' ')).status, 400);
  assert.equal((await f.upload('a'.repeat(121))).status, 400);
  assert.equal((await f.upload('Test', Buffer.alloc(257))).status, 413);
  async function* oversized() { yield Buffer.alloc(150); yield Buffer.alloc(120); }
  const chunked = await f.get('/owner/api/videos', { method: 'POST', duplex: 'half', body: oversized(),
    headers: { cookie: f.cookie, 'Content-Type': 'video/mp4', 'X-Video-Title': 'test' } });
  assert.equal(chunked.status, 413);
  for (const bytes of [Buffer.from('not an mp4'), media('soun'), media().subarray(0, 65), Buffer.alloc(140)])
    assert.equal((await f.upload('Test', bytes)).status, 415);
  assert.equal((await f.upload('Test', Buffer.alloc(0))).status, 400);
  assert.deepEqual(f.files(), []);
  assert.deepEqual((await (await f.owner()).json()).videos, []);
});

test('revoking the owner session mid-upload cancels publication and removes the partial file', async t => {
  const f = await fixture(t);
  const bytes = media();
  async function* body() {
    yield bytes.subarray(0, 10);
    // Wait until the server has accepted the session and opened the destination.
    for (let i = 0; i < 100; i++) {
      try { if (f.files().length === 1) break; } catch (error) { if (error.code !== 'ENOENT') throw error; }
      await new Promise(resolve => setTimeout(resolve, 10));
    }
    assert.equal(f.files().length, 1);
    f.db.exec('DELETE FROM owner_sessions');
    yield bytes.subarray(10);
  }
  const res = await f.get('/owner/api/videos', { method: 'POST', duplex: 'half', body: body(),
    headers: { cookie: f.cookie, 'Content-Type': 'video/mp4', 'X-Video-Title': 'test' } });
  assert.equal(res.status, 401);
  assert.deepEqual(f.files(), []);
  assert.equal((await f.get('/videos/1.mp4')).status, 404);
});
