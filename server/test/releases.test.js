/**
 * App releases: upload checks, the fixed download link (with Range), rollback, deletion.
 * Run: node --test test/releases.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { crc32 } from 'node:zlib';
import { existsSync, mkdtempSync, readdirSync, rmSync, statSync, writeFileSync, renameSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { createOwner } from '../src/owner.js';
import { totpAt } from '../src/totp.js';
import { parseRange } from '../src/releases.js';

// ---- a tiny APK maker: a stored (uncompressed) ZIP with the entries an APK needs ---------------

const u64 = (n) => { const b = Buffer.alloc(8); b.writeBigUInt64LE(BigInt(n)); return b; };

function makeZip(files, { v2Block = false } = {}) {
  const locals = [];
  const central = [];
  let offset = 0;
  for (const [name, content] of files) {
    const nameBuf = Buffer.from(name);
    const data = Buffer.from(content);
    const crc = crc32(data);
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(0x21, 12);
    lh.writeUInt32LE(crc, 14); lh.writeUInt32LE(data.length, 18); lh.writeUInt32LE(data.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6); ch.writeUInt16LE(0x21, 14);
    ch.writeUInt32LE(crc, 16); ch.writeUInt32LE(data.length, 20); ch.writeUInt32LE(data.length, 24);
    ch.writeUInt16LE(nameBuf.length, 28); ch.writeUInt32LE(offset, 42);
    locals.push(lh, nameBuf, data);
    central.push(ch, nameBuf);
    offset += lh.length + nameBuf.length + data.length;
  }
  if (v2Block) {
    // size | (no pairs) | size | magic: enough for the "APK Signing Block" to be recognised.
    const block = Buffer.concat([u64(24), u64(24), Buffer.from('APK Sig Block 42')]);
    locals.push(block);
    offset += block.length;
  }
  const cd = Buffer.concat(central);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0); eocd.writeUInt16LE(files.length, 8); eocd.writeUInt16LE(files.length, 10);
  eocd.writeUInt32LE(cd.length, 12); eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, cd, eocd]);
}

/** A valid signed APK. `seed` makes every file different, so each has its own SHA-256. */
function makeApk(seed, { sign = 'v1', manifest = true } = {}) {
  const files = [['classes.dex', `dex-${seed}-${'x'.repeat(500)}`]];
  if (manifest) files.unshift(['AndroidManifest.xml', `manifest-${seed}`]);
  if (sign === 'v1') files.push(['META-INF/CERT.RSA', `cert-${seed}`]);
  return makeZip(files, { v2Block: sign === 'v2' });
}

// ---- test server --------------------------------------------------------------------------------

const OWNER_EMAIL = 'owner@example.com';
const OWNER_PASS = 'owner-password-123';
let server, base, cfg, db, apkDir, cookie;

const sha = (buf) => createHash('sha256').update(buf).digest('hex');

async function api(method, path, { body, headers = {}, auth = true } = {}) {
  const res = await fetch(base + path, {
    method,
    headers: { ...(auth ? { Cookie: cookie } : {}), ...headers },
    body,
  });
  const text = await res.text();
  let json = {};
  try { json = JSON.parse(text); } catch { /* not JSON */ }
  return { status: res.status, body: json, text, headers: res.headers };
}

const upload = (bytes, query, opts = {}) => api('POST', `/owner/api/releases?${new URLSearchParams(query)}`, {
  body: bytes, headers: { 'Content-Type': 'application/vnd.android.package-archive' }, ...opts,
});

before(async () => {
  apkDir = mkdtempSync(join(tmpdir(), 'isp-apk-test-'));
  cfg = loadConfig({}, {
    masterKey: 'd'.repeat(64), dbPath: ':memory:', licenceKeyPath: ':memory:', loginPerMinute: 1000,
    verifyApkIdentity: async () => {}, // synthetic ZIP fixtures only
    apkDir, apkMaxBytes: 5 * 1024 * 1024, publicUrl: 'https://example.test', ownerWhatsapp: '963933111222',
  });
  db = openDb(':memory:');
  const { secret } = createOwner(db, cfg, OWNER_EMAIL, OWNER_PASS);
  server = createApp(db, cfg, new NoneAdapter());
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${server.address().port}`;

  const r = await fetch(`${base}/owner/api/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email: OWNER_EMAIL, password: OWNER_PASS, code: totpAt(secret, Date.now()) }),
  });
  assert.equal(r.status, 200);
  cookie = r.headers.get('set-cookie').split(';')[0];
});

after(async () => {
  await new Promise((resolve) => server.close(resolve));
  rmSync(apkDir, { recursive: true, force: true });
});

const filesOnDisk = () => readdirSync(apkDir).sort();

// ---- tests --------------------------------------------------------------------------------------

describe('before any release', () => {
  test('browser hash mismatch cannot publish a release',async()=>{
    const res=await upload(makeApk('checksum',{sign:'v2'}),{version_name:'1.0.0',version_code:1},
      {headers:{'Content-Type':'application/vnd.android.package-archive','X-Apk-Sha256':'0'.repeat(64)}});
    assert.equal(res.status,400);
    assert.match(res.text,/checksum mismatch/);
    assert.equal(filesOnDisk().length,0);
  });
  test('the download link and the version file answer 404', async () => {
    assert.equal((await api('GET', '/download/app.apk', { auth: false })).status, 404);
    assert.equal((await api('GET', '/download/latest.json', { auth: false })).status, 404);
  });

  test('the owner list is empty and states the size limit', async () => {
    const r = await api('GET', '/owner/api/releases');
    assert.equal(r.status, 200);
    assert.deepEqual(r.body.releases, []);
    assert.equal(r.body.max_bytes, 5 * 1024 * 1024);
  });

  test('the landing page says the app is coming soon', async () => {
    const r = await api('GET', '/', { auth: false });
    assert.match(r.text, /قريباً/);
    assert.doesNotMatch(r.text, /\{\{/);
  });
});

describe('who may upload', () => {
  test('the owner API refuses an upload and a list without a session', async () => {
    assert.equal((await upload(makeApk('anon'), { version_name: '0.0.1', version_code: 1 }, { auth: false })).status, 401);
    assert.equal((await api('GET', '/owner/api/releases', { auth: false })).status, 401);
    assert.equal(filesOnDisk().length, 0);
  });
});

describe('upload checks', () => {
  test('a file that is not a ZIP is refused (magic bytes)', async () => {
    const r = await upload(Buffer.from('MZ this is a Windows program, not an APK'.repeat(10)), { version_name: '1.0.0', version_code: 1 });
    assert.equal(r.status, 400);
    assert.match(r.body.error, /not a ZIP/);
  });

  test('a cut-off APK is refused', async () => {
    const apk = makeApk('cut');
    const r = await upload(apk.subarray(0, apk.length - 10), { version_name: '1.0.0', version_code: 1 });
    assert.equal(r.status, 400);
    assert.match(r.body.error, /directory/);
  });

  test('a ZIP without AndroidManifest.xml is refused', async () => {
    const r = await upload(makeApk('nomanifest', { manifest: false }), { version_name: '1.0.0', version_code: 1 });
    assert.equal(r.status, 400);
    assert.match(r.body.error, /AndroidManifest\.xml/);
  });

  test('an unsigned APK is refused', async () => {
    const r = await upload(makeApk('unsigned', { sign: 'none' }), { version_name: '1.0.0', version_code: 1 });
    assert.equal(r.status, 400);
    assert.match(r.body.error, /not signed/);
  });

  test('an empty upload is refused', async () => {
    const r = await upload(Buffer.alloc(0), { version_name: '1.0.0', version_code: 1 });
    assert.equal(r.status, 400);
  });

  test('bad version details are refused', async () => {
    const apk = makeApk('badver');
    assert.equal((await upload(apk, { version_name: '../etc', version_code: 1 })).status, 400);
    assert.equal((await upload(apk, { version_name: '1.0.0', version_code: 0 })).status, 400);
    assert.equal((await upload(apk, { version_name: '1.0.0', version_code: 'abc' })).status, 400);
    assert.equal((await upload(apk, { version_name: '', version_code: 3 })).status, 400);
  });

  test('a file over the size limit is refused before it is read', async () => {
    const old = cfg.apkMaxBytes;
    cfg.apkMaxBytes = 100;
    try {
      const r = await upload(makeApk('big'), { version_name: '1.0.0', version_code: 1 });
      assert.equal(r.status, 413);
    } finally { cfg.apkMaxBytes = old; }
  });

  test('a body that grows past the limit without a declared length is cut off', async () => {
    const old = cfg.apkMaxBytes;
    cfg.apkMaxBytes = 400;
    try {
      const big = makeApk('stream');
      assert.ok(big.length > 400, `the test file must be over the limit (${big.length} bytes)`);
      const stream = new ReadableStream({ start(c) { c.enqueue(big.subarray(0, 300)); c.enqueue(big.subarray(300)); c.close(); } });
      let status = 'dropped';
      try {
        const res = await fetch(`${base}/owner/api/releases?${new URLSearchParams({ version_name: '1.0.0', version_code: 1 })}`, {
          method: 'POST', headers: { Cookie: cookie }, body: stream, duplex: 'half',
        });
        status = res.status;
      } catch { /* the server closed the connection, which is also a refusal */ }
      assert.ok(status === 'dropped' || status === 413, `unexpected status ${status}`);
    } finally { cfg.apkMaxBytes = old; }
  });

  test('refused uploads leave no file and no row behind', () => {
    assert.deepEqual(filesOnDisk(), []);
    assert.equal(db.prepare('SELECT COUNT(*) AS n FROM app_releases').get().n, 0);
  });
});

describe('publishing and downloading', () => {
  const apk1 = makeApk('one', { sign: 'v1' });
  let rel1;

  test('concurrent duplicate uploads publish exactly one intact release', async () => {
    const publish = () => upload(apk1, { version_name: '1.0.0', version_code: 10, notes: 'First release' });
    const [r,duplicate] = (await Promise.all([publish(),publish()])).sort((a,b)=>a.status-b.status);
    assert.equal(duplicate.status,409);
    assert.equal(r.status, 201, r.text);
    rel1 = r.body;
    assert.equal(rel1.version_name, '1.0.0');
    assert.equal(rel1.version_code, 10);
    assert.equal(rel1.size, apk1.length);
    assert.equal(rel1.sha256, sha(apk1));
    assert.equal(rel1.signature, 'v1');
    assert.equal(rel1.active, true);
    assert.equal(rel1.notes, 'First release');
    assert.deepEqual(filesOnDisk(), [`${sha(apk1)}.apk`]);
  });

  test('the fixed link serves exactly the uploaded bytes with install-friendly headers', async () => {
    const res = await fetch(`${base}/download/app.apk`);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get('content-type'), 'application/vnd.android.package-archive');
    assert.match(res.headers.get('content-disposition'), /attachment; filename="ARAM-TEK-1\.0\.0\.apk"/);
    assert.equal(res.headers.get('x-content-type-options'), 'nosniff');
    assert.equal(res.headers.get('accept-ranges'), 'bytes');
    assert.equal(res.headers.get('x-checksum-sha256'), sha(apk1));
    assert.equal(res.headers.get('etag'), `"${sha(apk1)}"`);
    assert.equal(sha(Buffer.from(await res.arrayBuffer())), sha(apk1));
  });

  test('a Range request resumes in the middle of the file', async () => {
    const res = await fetch(`${base}/download/app.apk`, { headers: { Range: 'bytes=100-199' } });
    assert.equal(res.status, 206);
    assert.equal(res.headers.get('content-range'), `bytes 100-199/${apk1.length}`);
    assert.deepEqual(Buffer.from(await res.arrayBuffer()), apk1.subarray(100, 200));

    const tail = await fetch(`${base}/download/app.apk`, { headers: { Range: 'bytes=-50' } });
    assert.equal(tail.status, 206);
    assert.deepEqual(Buffer.from(await tail.arrayBuffer()), apk1.subarray(apk1.length - 50));

    const open = await fetch(`${base}/download/app.apk`, { headers: { Range: `bytes=${apk1.length - 5}-` } });
    assert.equal(open.status, 206);
    assert.deepEqual(Buffer.from(await open.arrayBuffer()), apk1.subarray(apk1.length - 5));
  });

  test('a Range past the end is answered 416', async () => {
    const res = await fetch(`${base}/download/app.apk`, { headers: { Range: `bytes=${apk1.length + 10}-` } });
    assert.equal(res.status, 416);
    assert.equal(res.headers.get('content-range'), `bytes */${apk1.length}`);
    await res.arrayBuffer();
  });

  test('HEAD gives the size without a body', async () => {
    const res = await fetch(`${base}/download/app.apk`, { method: 'HEAD' });
    assert.equal(res.status, 200);
    assert.equal(Number(res.headers.get('content-length')), apk1.length);
    assert.equal((await res.arrayBuffer()).byteLength, 0);
  });

  test('only downloads that start at the beginning are counted', async () => {
    const list = await api('GET', '/owner/api/releases');
    // one full GET above; the ranges that began later and the HEAD request are not counted.
    // (the range starting at byte 0 is not used in these tests)
    assert.equal(list.body.releases[0].downloads, 1);
  });

  test('site analytics require owner and exclude HEAD, resumed ranges, invalid ranges and health', async () => {
    assert.equal((await api('GET','/owner/api/analytics',{auth:false})).status,401);
    const before=(await api('GET','/owner/api/analytics')).body.totals.view||0;
    await api('GET','/health');
    await api('GET','/?ref=whatsapp2',{headers:{'user-agent':'browser B'}});
    await api('GET','/pricing');
    await api('GET','/guide',{headers:{'user-agent':'WhatsApp/2.1'}});
    const result=await api('GET','/owner/api/analytics');
    assert.equal(result.status,200);
    assert.equal(result.body.totals.start,1);
    assert.equal(result.body.totals.full,1);
    assert.equal(result.body.totals.view-before,2);
    assert.equal(result.body.sources.whatsapp2.visit,1);
  });

  test('latest.json describes the live release', async () => {
    const r = await api('GET', '/download/latest.json', { auth: false });
    assert.equal(r.status, 200);
    assert.equal(r.body.version_name, '1.0.0');
    assert.equal(r.body.version_code, 10);
    assert.equal(r.body.sha256, sha(apk1));
    assert.equal(r.body.size, apk1.length);
    assert.equal(r.body.url, 'https://example.test/download/app.apk');
  });

  test('same-size corruption or symlinks cannot pass the warm APK integrity cache',async()=>{
    const file=join(apkDir,sha(apk1)+'.apk');
    const corrupted=Buffer.from(apk1);corrupted[10]^=1;
    writeFileSync(file,corrupted);
    try{
      for(const [method,path,headers] of [
        ['GET','/download/latest.json',{}],['HEAD','/download/app.apk',{}],
        ['GET','/download/app.apk',{Range:'bytes=0-20'}],['GET','/download/app.apk',{}]
      ])assert.equal((await api(method,path,{headers,auth:false})).status,503);
    }finally{writeFileSync(file,apk1);}
    assert.equal((await api('GET','/download/latest.json',{auth:false})).status,200);
    const original=join(apkDir,'temporary-original');
    renameSync(file,original);
    symlinkSync(original,file);
    try{assert.equal((await api('HEAD','/download/app.apk',{auth:false})).status,503);}
    finally{rmSync(file);renameSync(original,file);}
    assert.equal((await api('HEAD','/download/app.apk',{auth:false})).status,200);
  });

  test('the landing page links the fixed URL and shows version and SHA-256', async () => {
    const r = await api('GET', '/', { auth: false });
    assert.match(r.text, /href="\/download\/app\.apk"/);
    assert.match(r.text, /1\.0\.0/);
    assert.ok(r.text.includes(sha(apk1)));
    assert.doesNotMatch(r.text, /\{\{/);
  });

  test('the same file cannot be uploaded twice, even under a newer version code', async () => {
    const r = await upload(apk1, { version_name: '1.0.1', version_code: 11 });
    assert.equal(r.status, 409);
    assert.match(r.body.error, /already uploaded/);
  });

  test('missing verification config preserves the existing download and cleans staging', async () => {
    const stub=cfg.verifyApkIdentity;
    try {
      delete cfg.verifyApkIdentity;
      const r=await upload(makeApk('unverified'),{version_name:'1.0.1',version_code:11});
      assert.equal(r.status,503);
      assert.deepEqual(filesOnDisk(),[sha(apk1)+'.apk']);
      assert.equal((await api('GET','/download/latest.json',{auth:false})).body.sha256,sha(apk1));
    } finally { cfg.verifyApkIdentity=stub; }
  });

  test('a version code that is not newer is refused', async () => {
    for (const code of [10, 9]) {
      const r = await upload(makeApk(`old${code}`), { version_name: '0.9.0', version_code: code });
      assert.equal(r.status, 409);
      assert.match(r.body.error, /newer/);
    }
  });

  test('a newer release takes over; the old one is archived, not deleted', async () => {
    const apk2 = makeApk('two', { sign: 'v2' });
    const r = await upload(apk2, { version_name: '1.1.0', version_code: 11 });
    assert.equal(r.status, 201, r.text);
    assert.equal(r.body.signature, 'v2+');

    const list = (await api('GET', '/owner/api/releases')).body.releases;
    assert.deepEqual(list.map((x) => [x.version_code, x.status]), [[11, 'active'], [10, 'archived']]);
    assert.equal(sha(Buffer.from(await (await fetch(`${base}/download/app.apk`)).arrayBuffer())), sha(apk2));
    const resumed=await fetch(`${base}/download/app.apk`,{headers:{Range:'bytes=100-','If-Range':'"'+sha(apk1)+'"'}});
    assert.equal(resumed.status,200);
    assert.equal(sha(Buffer.from(await resumed.arrayBuffer())),sha(apk2));
    assert.equal((await fetch(`${base}/download/app.apk?sha256=${sha(apk1)}`)).status,409);
    assert.equal(filesOnDisk().length, 2);
  });

  test('rollback: an older release can be made live again', async () => {
    const r = await api('POST', `/owner/api/releases/${rel1.id}/activate`);
    assert.equal(r.status, 200);
    assert.equal(r.body.active, true);
    const list = (await api('GET', '/owner/api/releases')).body.releases;
    assert.deepEqual(list.map((x) => [x.version_code, x.status]), [[11, 'archived'], [10, 'active']]);
    assert.equal(sha(Buffer.from(await (await fetch(`${base}/download/app.apk`)).arrayBuffer())), sha(apk1));
    assert.equal(db.prepare("SELECT COUNT(*) AS n FROM app_releases WHERE status = 'active'").get().n, 1);
  });

  test('the live release cannot be deleted', async () => {
    const r = await api('DELETE', `/owner/api/releases/${rel1.id}`);
    assert.equal(r.status, 409);
    assert.ok(existsSync(join(apkDir, `${sha(apk1)}.apk`)));
  });

  test('an archived release is deleted together with its file', async () => {
    const archived = (await api('GET', '/owner/api/releases')).body.releases.find((x) => x.status === 'archived');
    const r = await api('DELETE', `/owner/api/releases/${archived.id}`);
    assert.equal(r.status, 200);
    assert.equal(filesOnDisk().length, 1);
    assert.equal((await api('DELETE', `/owner/api/releases/${archived.id}`)).status, 404);
    assert.equal((await api('POST', '/owner/api/releases/999/activate')).status, 404);
  });

  test('rollback and deletion do not lower the reserved version code',async()=>{
    const list=(await api('GET','/owner/api/releases')).body;
    assert.equal(list.highest_version_code,11);
    assert.equal(list.releases[0].version_code,10);
    const reused=await upload(makeApk('reused',{sign:'v2'}),{version_name:'1.1.1',version_code:11});
    assert.equal(reused.status,409);
    assert.equal(db.prepare('SELECT max_code FROM release_sequence').get().max_code,11);
    assert.equal(filesOnDisk().length,1);
  });

  test('the stored file is plain data: no execute permission', () => {
    const [file, ...rest] = readdirSync(apkDir);
    assert.equal(rest.length, 0);
    const mode = statSync(join(apkDir, file)).mode & 0o777;
    assert.equal(mode & 0o111, 0, `file mode is ${mode.toString(8)}`);
  });

  test('an archived activation cannot overwrite a concurrent publication',async()=>{
    const second=await upload(makeApk('second-new',{sign:'v2'}),{version_name:'1.2.0',version_code:12});
    assert.equal(second.status,201);
    let started,resume;
    const gate=new Promise(r=>resume=r),entered=new Promise(r=>started=r);
    const stub=cfg.verifyApkIdentity;
    cfg.verifyApkIdentity=async (_file,meta)=>{
      if(meta.code===10){started();await gate;}
    };
    const activation=api('POST',`/owner/api/releases/${rel1.id}/activate`);
    try{
      await Promise.race([entered,activation.then(()=>{throw Error('activation finished too early')})]);
      const newest=await upload(makeApk('third-new',{sign:'v2'}),{version_name:'1.3.0',version_code:13});
      assert.equal(newest.status,201,newest.text);
    }finally{resume();cfg.verifyApkIdentity=stub;}
    assert.equal((await activation).status,409);
    assert.equal((await api('GET','/download/latest.json',{auth:false})).body.version_code,13);
  });

  test('uploads, rollbacks and deletions are written to the audit log', async () => {
    const r = await api('GET', '/owner/api/audit');
    const actions = r.body.map((x) => x.action);
    for (const a of ['release.upload', 'release.activate', 'release.delete']) assert.ok(actions.includes(a), `missing ${a}`);
    const up = r.body.find((x) => x.action === 'release.upload');
    assert.match(up.actor, /^owner:/);
    assert.match(up.detail, /sha256 [0-9a-f]{16}/);
  });
});

describe('parseRange', () => {
  test('understands the three forms and rejects nonsense', () => {
    assert.deepEqual(parseRange('bytes=0-99', 1000), { start: 0, end: 99 });
    assert.deepEqual(parseRange('bytes=900-', 1000), { start: 900, end: 999 });
    assert.deepEqual(parseRange('bytes=-100', 1000), { start: 900, end: 999 });
    assert.deepEqual(parseRange('bytes=990-5000', 1000), { start: 990, end: 999 });
    assert.deepEqual(parseRange('bytes=-5000', 1000), { start: 0, end: 999 });
    assert.equal(parseRange('bytes=1000-', 1000).invalid, true);
    assert.equal(parseRange('bytes=-0', 1000).invalid, true);
    assert.equal(parseRange('bytes=500-100', 1000), null);
    assert.equal(parseRange('items=0-5', 1000), null);
    assert.equal(parseRange('bytes=0-5,10-15', 1000), null);
    assert.equal(parseRange(undefined, 1000), null);
  });
});

test('legacy release watermark recovers historical codes and survives reopening',()=>{
  const dir=mkdtempSync(join(tmpdir(),'release-watermark-'));
  const path=join(dir,'server.db');
  let d=openDb(path);
  try{
    d.exec("DROP TRIGGER release_sequence_insert; DROP TRIGGER release_sequence_update; DROP TABLE release_sequence");
    d.exec(`INSERT INTO app_releases(version_name,version_code,sha256,size,signature,uploaded_by,created_at)
      VALUES('1.0.0',108,'fixture',1,'test','fixture','now');
      INSERT INTO audit(at,actor,action,detail) VALUES
      ('now','owner:fixture','release.delete','1.0.9 (117)'),
      ('now','owner:fixture','release.upload','1.1.0 (118) sha256 0123456789abcdef 100 bytes'),
      ('now','other','release.delete','not a valid record (99999)');`);
    d.close();d=openDb(path);
    assert.equal(d.prepare('SELECT max_code FROM release_sequence').get().max_code,118);
    d.exec('DELETE FROM app_releases; DELETE FROM audit;');
    d.close();d=openDb(path);
    assert.equal(d.prepare('SELECT max_code FROM release_sequence').get().max_code,118);
  }finally{d.close();rmSync(dir,{recursive:true,force:true});}
});
