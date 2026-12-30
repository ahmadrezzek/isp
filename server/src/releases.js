/**
 * Android app releases: the owner uploads an APK, the server checks it and keeps it as plain data.
 *
 * Public
 *   GET|HEAD /download/app.apk     the live release (supports Range, so a weak connection can resume)
 *   GET      /download/latest.json version, size, SHA-256 and notes of the live release
 * Owner panel (session required, wired in owner.js)
 *   GET    /owner/api/releases               list, plus the size limit
 *   POST   /owner/api/releases?version_name=&version_code=&notes=   body = the raw APK bytes
 *   POST   /owner/api/releases/:id/activate  make an older release the live one again (rollback)
 *   DELETE /owner/api/releases/:id           remove an archived release and its file
 *
 * Checks on upload: size limit, ZIP magic bytes, a readable central directory, AndroidManifest.xml
 * inside, a verified v2 signature, pinned signer, matching app ID and version, and a version code newer than every earlier one.
 * The file is stored as <sha256>.apk with no execute bit and is never run or unpacked by the server.
 */
import { createReadStream, createWriteStream } from 'node:fs';
import { chmod, mkdir, open, link, rm } from 'node:fs/promises';
import { createHash, randomBytes } from 'node:crypto';
import { Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { join } from 'node:path';
import { verifyApkIdentity, ApkCheckError } from './apk-identity.js';
import { nowIso } from './util.js';
import {openVerifiedApk} from './apk-storage.js';

const EOCD_SIG = 0x06054b50;
const CEN_SIG = 0x02014b50;
const LOCAL_SIG = 0x04034b50;
const SIG_BLOCK_MAGIC = Buffer.from('APK Sig Block 42');
const MAX_CENTRAL_DIR = 16 * 1024 * 1024;
const APK_TYPE = 'application/vnd.android.package-archive';

/** A problem with the uploaded file or its details; `status` is the HTTP status to answer with. */
export class ReleaseError extends Error {
  constructor(message, status = 400) { super(message); this.status = status; }
}

/**
 * Look inside an APK without unpacking it. Reads only the ZIP directory at the end of the file.
 * Returns { entries, signature } where signature is 'v2+' (APK Signing Block), 'v1' (META-INF) or 'none'.
 * This detects that a signature is present; it does not verify it. Android does that when installing.
 */
export async function inspectApk(path) {
  const fh = await open(path, 'r');
  try {
    const { size } = await fh.stat();
    if (size < 22) throw new ReleaseError('the file is too small to be an APK');

    const head = Buffer.alloc(4);
    await fh.read(head, 0, 4, 0);
    if (head.readUInt32LE(0) !== LOCAL_SIG) throw new ReleaseError('the file is not an APK: it is not a ZIP archive (wrong magic bytes)');

    // The end-of-central-directory record sits in the last 22 + 65535 bytes (a comment may follow it).
    const tailLen = Math.min(size, 22 + 65535);
    const tail = Buffer.alloc(tailLen);
    await fh.read(tail, 0, tailLen, size - tailLen);
    let e = -1;
    for (let i = tailLen - 22; i >= 0; i--) {
      if (tail.readUInt32LE(i) === EOCD_SIG) { e = i; break; }
    }
    if (e < 0) throw new ReleaseError('the ZIP directory is missing or the file is cut short');

    const entries = tail.readUInt16LE(e + 10);
    const cdSize = tail.readUInt32LE(e + 12);
    const cdOffset = tail.readUInt32LE(e + 16);
    if (entries === 0xffff || cdSize === 0xffffffff || cdOffset === 0xffffffff) throw new ReleaseError('ZIP64 archives are not supported');
    if (cdSize > MAX_CENTRAL_DIR || cdOffset + cdSize > size) throw new ReleaseError('the ZIP directory is damaged');

    const cd = Buffer.alloc(cdSize);
    await fh.read(cd, 0, cdSize, cdOffset);
    const names = [];
    let p = 0;
    for (let n = 0; n < entries; n++) {
      if (p + 46 > cd.length || cd.readUInt32LE(p) !== CEN_SIG) throw new ReleaseError('the ZIP directory is damaged');
      const nameLen = cd.readUInt16LE(p + 28);
      const extraLen = cd.readUInt16LE(p + 30);
      const commentLen = cd.readUInt16LE(p + 32);
      if (p + 46 + nameLen > cd.length) throw new ReleaseError('the ZIP directory is damaged');
      names.push(cd.toString('utf8', p + 46, p + 46 + nameLen));
      p += 46 + nameLen + extraLen + commentLen;
    }

    if (!names.includes('AndroidManifest.xml')) throw new ReleaseError('AndroidManifest.xml is missing: this ZIP is not an Android app');

    let signature = 'none';
    if (cdOffset >= 24) {
      const magic = Buffer.alloc(16);
      await fh.read(magic, 0, 16, cdOffset - 16);
      if (magic.equals(SIG_BLOCK_MAGIC)) signature = 'v2+';
    }
    if (signature === 'none' && names.some((n) => /^META-INF\/[^/]+\.(RSA|DSA|EC)$/i.test(n))) signature = 'v1';
    return { entries: names.length, signature };
  } finally {
    await fh.close();
  }
}

/** Parse "bytes=a-b", "bytes=a-" or "bytes=-n" for a file of `size` bytes. null = no usable single range. */
export function parseRange(header, size) {
  const m = /^bytes=(\d*)-(\d*)$/.exec(String(header ?? '').trim());
  if (!m || (m[1] === '' && m[2] === '')) return null;
  // "bytes=500-100" is not a valid range: the spec says to ignore it and send the whole file.
  if (m[1] !== '' && m[2] !== '' && Number(m[2]) < Number(m[1])) return null;
  let start; let end;
  if (m[1] === '') {
    const n = Number(m[2]);
    if (n === 0) return { invalid: true };
    start = Math.max(0, size - n);
    end = size - 1;
  } else {
    start = Number(m[1]);
    end = m[2] === '' ? size - 1 : Math.min(Number(m[2]), size - 1);
  }
  if (start >= size || start > end) return { invalid: true };
  return { start, end };
}

function send(res, status, body, headers = {}) {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload), 'Cache-Control': 'no-store', ...headers });
  res.end(payload);
}

const publicRow = (r) => ({
  id: r.id,
  version_name: r.version_name,
  version_code: r.version_code,
  notes: r.notes,
  sha256: r.sha256,
  size: r.size,
  signature: r.signature,
  status: r.status,
  active: r.status === 'active',
  downloads: r.downloads,
  uploaded_by: r.uploaded_by,
  created_at: r.created_at,
  activated_at: r.activated_at,
});

export function createReleases(db, cfg, analytics) {
  const fileOf = (sha) => join(cfg.apkDir, `${sha}.apk`);
  const activeRow = () => db.prepare("SELECT * FROM app_releases WHERE status = 'active'").get();
  const verified=new Map();
  const currentCode=()=>db.prepare('SELECT max_code FROM release_sequence WHERE id=1').get().max_code;
  const sameActive=rel=>activeRow()?.id===rel.id;
  // A signed APK is published only after both the file and directory entry
  // have been flushed, before SQLite commits the active pointer.
  async function syncPath(path){
    const fd=await open(path,'r');
    try{await fd.sync();}finally{await fd.close();}
  }

  /** The live release as { version_name, version_code, sha256, size } or null. Used by the public pages. */
  function active() {
    const r = activeRow();
    return r ? publicRow(r) : null;
  }

  // ---- public download ------------------------------------------------------------

  async function serveApk(req, res, method) {
    const rel = activeRow();
    if (!rel) return send(res, 404, { error: 'no app release has been published yet' });
    const params=new URL(req.url,'http://localhost').searchParams;
    if(params.has('sha256') && params.get('sha256')!==rel.sha256)
      return send(res,409,{error:'release changed, refresh the download page'});
    let file;
    try{file=await openVerifiedApk(cfg.apkDir,rel,verified);}
    catch{return send(res,503,{error:'published APK failed integrity verification'});}
    try{
    if(!sameActive(rel))return send(res,409,{error:'release changed, refresh the download page'});
    const st={size:rel.size};
    const headers = {
      'Content-Type': APK_TYPE,
      'Content-Disposition': `attachment; filename="ARAM-TEK-${rel.version_name}.apk"`,
      'Accept-Ranges': 'bytes',
      ETag: `"${rel.sha256}"`,
      'X-Checksum-Sha256': rel.sha256,
      'X-Content-Type-Options': 'nosniff',
      'Cache-Control': 'private, no-store, no-transform',
    };

    const validator=req.headers['if-range'];
    const wantsRange = req.headers.range !== undefined && (!validator || validator===headers.ETag);
    const range = wantsRange ? parseRange(req.headers.range, st.size) : null;
    if (range?.invalid) {
      res.writeHead(416, { ...headers, 'Content-Range': `bytes */${st.size}`, 'Content-Length': 0 });
      return res.end();
    }

    const start = range ? range.start : 0;
    const end = range ? range.end : st.size - 1;
    const status = range ? 206 : 200;
    res.writeHead(status, {
      ...headers,
      'Content-Length': end - start + 1,
      ...(range ? { 'Content-Range': `bytes ${start}-${end}/${st.size}` } : {}),
    });
    if (method === 'HEAD') return res.end();

    // Count a download when it starts from the beginning, so a resumed transfer is not counted twice.
    if (start === 0) db.prepare('UPDATE app_releases SET downloads = downloads + 1 WHERE id = ?').run(rel.id);
    const completed = start === 0 && analytics?.download(req, rel, end === st.size-1 && st.size === rel.size);
    try {
      await pipeline(file.createReadStream({ start, end, autoClose:false }), res);
      if (completed && res.writableFinished) completed();
    } catch { /* the phone dropped the connection; it can resume with a Range request */ }
    }finally{await file.close().catch(()=>{});}
  }

  async function serveLatest(req, res) {
    const rel = activeRow();
    if (!rel) return send(res, 404, { error: 'no app release has been published yet' });
    try{
      const file=await openVerifiedApk(cfg.apkDir,rel,verified);
      await file.close();
    }catch{return send(res,503,{error:'published APK failed integrity verification'});}
    if(!sameActive(rel))return send(res,409,{error:'release changed, refresh the download page'});
    send(res, 200, {
      version_name: rel.version_name,
      version_code: rel.version_code,
      sha256: rel.sha256,
      size: rel.size,
      notes: rel.notes,
      published_at: rel.activated_at,
      url: `${cfg.publicUrl.replace(/\/$/, '')}/download/app.apk`,
    }, { 'Cache-Control': 'no-cache' });
  }

  /** Returns true when the request was handled. */
  async function handleDownload(req, res, parts, method) {
    if (parts[0] !== 'download' || parts.length !== 2) return false;
    if (parts[1] === 'app.apk' && (method === 'GET' || method === 'HEAD')) { await serveApk(req, res, method); return true; }
    if (parts[1] === 'latest.json' && method === 'GET') { await serveLatest(req, res); return true; }
    return false;
  }

  // ---- owner panel ----------------------------------------------------------------

  function readQuery(req) {
    const q = new URL(req.url, 'http://x').searchParams;
    const versionName = String(q.get('version_name') ?? '').trim();
    if (!/^[0-9A-Za-z][0-9A-Za-z._+-]{0,39}$/.test(versionName)) {
      throw new ReleaseError('version name must be 1 to 40 letters, digits, dots, dashes or underscores (for example 1.4.0)');
    }
    const code = Number(q.get('version_code'));
    if (!Number.isInteger(code) || code < 1 || code > 2_100_000_000) throw new ReleaseError('version code must be a whole number from 1 to 2100000000');
    const notes = String(q.get('notes') ?? '').replace(/[\u0000-\u0009\u000b-\u001f]/g, '').trim().slice(0, 500); // travels in the URL, so keep it short
    return { versionName, code, notes };
  }

  function requireNewerCode(code) {
    const top = currentCode();
    if (code <= top) throw new ReleaseError(`version code must be newer than the latest one (${top})`, 409);
  }

  async function verifyIdentity(path, meta) {
    try { await (cfg.verifyApkIdentity ?? verifyApkIdentity)(path,meta,cfg); }
    catch(e) {
      if (e instanceof ApkCheckError) throw new ReleaseError(e.message,e.status);
      throw e;
    }
  }

  async function upload(req, res, actor, audit, authorize) {
    const { versionName, code, notes } = readQuery(req);
    requireNewerCode(code);

    const declared = Number(req.headers['content-length']);
    if (Number.isFinite(declared) && declared > cfg.apkMaxBytes) {
      res.setHeader('Connection', 'close');
      throw new ReleaseError(`the file is larger than the ${Math.round(cfg.apkMaxBytes / 1048576)} MB limit`, 413);
    }

    await mkdir(cfg.apkDir, { recursive: true });
    const tmp = join(cfg.apkDir, `.upload-${randomBytes(8).toString('hex')}.tmp`);
    const hash = createHash('sha256');
    let size = 0;
    const meter = new Transform({
      transform(chunk, _enc, cb) {
        size += chunk.length;
        if (size > cfg.apkMaxBytes) return cb(new ReleaseError(`the file is larger than the ${Math.round(cfg.apkMaxBytes / 1048576)} MB limit`, 413));
        hash.update(chunk);
        cb(null, chunk);
      },
    });

    let finalPath = null;
    try {
      try {
        await pipeline(req, meter, createWriteStream(tmp, { flags: 'wx', mode: 0o644 }));
      } catch (e) {
        if (e instanceof ReleaseError) res.setHeader('Connection', 'close');
        else if (!res.socket || res.socket.destroyed) return; // the browser went away mid-upload
        throw e;
      }
      if (size === 0) throw new ReleaseError('the upload was empty');
      const info = await inspectApk(tmp);
      if (info.signature === 'none') throw new ReleaseError('the APK is not signed, so no phone could install it. Sign the build and upload it again.');

      const sha = hash.digest('hex');
      const expected=req.headers['x-apk-sha256'];
      if((Number.isFinite(declared) && declared!==size) || (expected!==undefined && expected!==sha))
        throw new ReleaseError('APK checksum mismatch');
      const disk=createHash('sha256');
      for await(const chunk of createReadStream(tmp))disk.update(chunk);
      if(disk.digest('hex')!==sha)throw new ReleaseError('APK disk verification failed');
      await verifyIdentity(tmp,{versionName,code});
      authorize();
      if (db.prepare('SELECT id FROM app_releases WHERE sha256 = ?').get(sha)) throw new ReleaseError('this exact file is already uploaded', 409);
      requireNewerCode(code); // re-check: another upload may have finished while this one was in flight

      const destination = fileOf(sha);
      await chmod(tmp, 0o644);
      await syncPath(tmp);
      // Only the request that created this directory entry may clean it up.
      try { await link(tmp,destination); }
      catch(e) {
        if(e.code==='EEXIST') throw new ReleaseError('APK already present',409);
        throw e;
      }
      finalPath = destination;
      // Remove the staging name before making the committed release visible or
      // returning success. The durable directory must contain only the APK.
      await rm(tmp, { force: true });
      await syncPath(cfg.apkDir);
      authorize();

      const now = nowIso();
      let id;
      db.exec('BEGIN IMMEDIATE');
      try {
        requireNewerCode(code);
        db.prepare("UPDATE app_releases SET status = 'archived' WHERE status = 'active'").run();
        id = Number(db.prepare(`INSERT INTO app_releases
          (version_name, version_code, notes, sha256, size, signature, status, uploaded_by, created_at, activated_at)
          VALUES (?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)`).run(versionName, code, notes, sha, size, info.signature, actor, now, now).lastInsertRowid);
        db.exec('COMMIT');
      } catch (e) {
        db.exec('ROLLBACK');
        throw e;
      }
      finalPath = null; // the release is saved: from here on the file must stay
      audit(null, actor, 'release.upload', `${versionName} (${code}) sha256 ${sha.slice(0, 16)} ${size} bytes`);
      send(res, 201, publicRow(db.prepare('SELECT * FROM app_releases WHERE id = ?').get(id)));
    } catch (e) {
      if (finalPath) await rm(finalPath, { force: true });
      throw e;
    } finally {
      await rm(tmp, { force: true });
    }
  }

  async function activate(res, id, actor, audit, authorize) {
    const rel = db.prepare('SELECT * FROM app_releases WHERE id = ?').get(id);
    if (!rel) throw new ReleaseError('release not found', 404);
    if (rel.status !== 'active') {
      const before=activeRow()?.id??null;
      const file=fileOf(rel.sha256);
      // Verify bytes before launching external Android tools; never follow a symlink.
      let handle;
      try{handle=await openVerifiedApk(cfg.apkDir,rel); await handle.close();}
      catch{throw new ReleaseError('Archived APK checksum mismatch or unavailable',409);}
      await verifyIdentity(file,{versionName:rel.version_name,code:rel.version_code});
      try{handle=await openVerifiedApk(cfg.apkDir,rel); await handle.close();}
      catch{throw new ReleaseError('Archived APK checksum mismatch or unavailable',409);}
      authorize();
      db.exec('BEGIN IMMEDIATE');
      try {
        if((activeRow()?.id??null)!==before)
          throw new ReleaseError('Live release changed; refresh and confirm again',409);
        if(!db.prepare('SELECT 1 FROM app_releases WHERE id=? AND sha256=?').get(id,rel.sha256))
          throw new ReleaseError('Archived release changed',409);
        db.prepare("UPDATE app_releases SET status = 'archived' WHERE status = 'active'").run();
        db.prepare("UPDATE app_releases SET status = 'active', activated_at = ? WHERE id = ?").run(nowIso(), id);
        db.exec('COMMIT');
      } catch (e) {
        db.exec('ROLLBACK');
        throw e;
      }
      audit(null, actor, 'release.activate', `${rel.version_name} (${rel.version_code})`);
    }
    send(res, 200, publicRow(db.prepare('SELECT * FROM app_releases WHERE id = ?').get(id)));
  }

  async function remove(res, id, actor, audit) {
    const rel = db.prepare('SELECT * FROM app_releases WHERE id = ?').get(id);
    if (!rel) throw new ReleaseError('release not found', 404);
    if (rel.status === 'active') throw new ReleaseError('this is the live release: publish or activate another one before deleting it', 409);
    db.prepare('DELETE FROM app_releases WHERE id = ?').run(id);
    verified.delete(rel.sha256);
    if(/^[a-f0-9]{64}$/.test(rel.sha256))await rm(fileOf(rel.sha256), { force: true });
    audit(null, actor, 'release.delete', `${rel.version_name} (${rel.version_code})`);
    send(res, 200, { message: 'release deleted' });
  }

  /** Owner API for parts like ['owner', 'api', 'releases', ...]. The caller has already checked the session. */
  async function handleOwnerApi(req, res, parts, method, actor, audit, authorize=()=>{}) {
    try {
      if (method === 'GET' && parts.length === 3) {
        const rows = db.prepare('SELECT * FROM app_releases ORDER BY version_code DESC').all();
        return send(res, 200, { max_bytes: cfg.apkMaxBytes, highest_version_code:currentCode(), releases: rows.map(publicRow) });
      }
      if (method === 'POST' && parts.length === 3) return await upload(req, res, actor, audit, authorize);

      const id = Number(parts[3]);
      if (!Number.isInteger(id) || id < 1) throw new ReleaseError('invalid release id');
      if (method === 'POST' && parts.length === 5 && parts[4] === 'activate') return await activate(res, id, actor, audit, authorize);
      if (method === 'DELETE' && parts.length === 4) return await remove(res, id, actor, audit);
      return send(res, 404, { error: 'not found' });
    } catch (e) {
      if (e instanceof ReleaseError) return send(res, e.status, { error: e.message });
      throw e;
    }
  }

  return { active, handleDownload, handleOwnerApi };
}
