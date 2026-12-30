/**
 * Router backups kept on the server.
 *
 * The ROUTER pushes its export, so the server never needs the router's REST password and never has to read
 * a big file through REST (RouterOS cuts file contents short there):
 *
 *   PUT|POST /routers/:id/backups?kind=rsc|backup&trigger=auto|manual&note=...
 *            Authorization: Bearer <router token>      body = the file, as it is
 *
 * RouterOS "/tool fetch" cannot upload a file over HTTP ("only [s]ftp modes support upload", seen on 7.24) and a fetch
 * can send at most about 4 KB in http-data. So the router's scheduler reads the file in small pieces
 * (/file read) and posts them one by one:
 *
 *   POST /routers/:id/backups/part?kind=rsc|backup&trigger=auto&up=<id>&seq=0,1,2...&last=0|1&total=<bytes>[&enc=base64]
 *            Authorization: Bearer <router token>      body = this piece (base64 text when enc=base64: the binary backup)
 *
 * Pieces are kept in memory (a few unfinished uploads per router, each dropped after 15 minutes) and put together on the last one.
 * The assembled file must be exactly total bytes, so a piece lost or changed on the way is refused (422), not stored.
 * From then on it is handled exactly like the single-request upload above.
 *
 * The server decides whether to keep it (trigger=auto):
 *   - first export of this router                               -> stored ("first")
 *   - the configuration changed (subscribers do not count)      -> stored ("config_change")
 *   - only subscribers changed, and the last copy is older than ROUTER_BACKUP_EVERY_HOURS
 *                                                               -> stored ("scheduled")
 *   - anything else                                             -> not stored, answered 200 { stored: false }
 * trigger=manual stores whenever the export differs from the last one.
 * The binary backup (kind=backup) is offered once a day and is kept once a day (a copy is stored when the last one
 * is at least ROUTER_BACKUP_EVERY_HOURS minus one hour old).
 *
 * Every copy gets a note: the note= the caller sent, or else what the client changed in the app since the previous
 * copy (client-actions.js). A configuration change with no scoped note has unknown attribution (legacy API label 'external').
 *
 * Reading (client app with its device token, or the owner panel):
 *   GET .../backups                         list, newest first, with a summary of what changed
 *   GET .../backups/diff?from=&to=&category=a,b&format=json|csv   compare two exports (secrets masked)
 *   GET .../backups/:id                     download the original file (an audited action)
 *
 * Files are stored gzipped and encrypted with MASTER_KEY, mode 600, one directory per router.
 */
import * as slots from './slots.js';
import { readFile, rm, lstat } from 'node:fs/promises';
import { mkdirSync, writeFileSync, readFileSync, linkSync, rmSync, lstatSync, openSync, fsyncSync, closeSync } from 'node:fs';
import { randomBytes, createHash } from 'node:crypto';
import { gunzipSync, gzipSync } from 'node:zlib';
import { join } from 'node:path';
import { decrypt, encrypt, nowIso, sha256 } from './util.js';
import { diffRsc, diffToCsv, filterDiff, fingerprints, limitDiff, looksLikeRsc, parseRsc, CATEGORIES } from './rsc.js';

const MAX_DIFF_ITEMS = 5000;
const KINDS = new Set(['rsc', 'backup']);
/** One piece of a chunked upload: the router sends about 4 KB (base64 of the binary backup is a little more). */
const PART_MAX_BYTES = 64 * 1024;
const UPLOAD_TTL_MS = 15 * 60_000;
/** Unfinished uploads one router may have open at the same time. */
const MAX_OPEN_UPLOADS = 3;
const MAX_GLOBAL_UPLOADS = 128;
const MAX_PARTS = 100_000;
const MAX_BUFFERED_PARTS = 65_536;
const validHash = s => typeof s==='string' && /^[a-f0-9]{64}$/.test(s);
const validVersion = s => typeof s==='string' && s.length<=80 && /^[0-9]+(?:\.[0-9]+){1,3}[a-zA-Z0-9.-]*(?: \([a-zA-Z0-9 -]+\))?$/.test(s);
function uploadVersion(req) {
  const v=req.headers['x-routeros-version'];
  if(v===undefined)return null; // Older schedulers may still upload downloadable copies.
  if(!validVersion(v))throw new BackupError('invalid RouterOS version');
  return v;
}
function occupied(path){
  try{lstatSync(path);return true}catch(e){if(e.code==='ENOENT')return false;throw e}
}
function syncDirectory(path){
  const fd=openSync(path,'r');
  try{fsyncSync(fd)}finally{closeSync(fd)}
}


class BackupError extends Error {
  constructor(message, status = 400, headers = {}) { super(message); this.status = status; this.headers = headers; }
}

function send(res, status, body, headers = {}) {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload), 'Cache-Control': 'no-store', ...headers });
  res.end(payload);
}

/** Read the whole body up to `max` bytes. An oversized body is drained, then refused with 413. */
function readRaw(req, max) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let tooBig = false;
    req.on('data', (c) => {
      total += c.length;
      if (total > max) { tooBig = true; return; }
      chunks.push(c);
    });
    req.on('end', () => (tooBig ? reject(new BackupError(`the file is larger than the ${Math.round(max / 1048576)} MB limit`, 413)) : resolve(Buffer.concat(chunks))));
    req.on('error', reject);
  });
}

const cleanNote = (v) => String(v ?? '').replace(/[\u0000-\u001f]/g, ' ').trim().slice(0, 200);

/** A name for a downloaded file that is safe on every system: letters, digits, dot, dash, underscore. */
const safeName = (s) => String(s).replace(/[^A-Za-z0-9._-]+/g, '_').replace(/^_+|_+$/g, '') || 'router';

function decodedBackup(cfg,row,packed) {
    const max=row.kind==='backup'?cfg.binBackupMaxBytes:cfg.rscMaxBytes;
    if(!KINDS.has(row.kind)||!Number.isSafeInteger(row.size)||row.size<=0||row.size>max||
        !Number.isSafeInteger(row.stored_size)||row.stored_size<=0||Buffer.byteLength(packed)!==row.stored_size)
      throw new Error('invalid backup size');
    const plain=gunzipSync(Buffer.from(decrypt(cfg.masterKey,packed),'base64'),{maxOutputLength:row.size});
    if(plain.length!==row.size)throw new Error('incomplete backup');
    const digest=sha256(plain);
    if(row.content_hash!=null && (!validHash(row.content_hash)||digest!==row.content_hash))throw new Error('backup digest mismatch');
    // The comparison/deduplication fingerprints must match as well as the raw digest.
    if(row.kind==='backup'){
      if(digest!==row.full_hash)throw new Error('binary digest mismatch');
    } else {
      const text=plain.toString('utf8');
      if(!Buffer.from(text,'utf8').equals(plain)||!looksLikeRsc(text))throw new Error('invalid export');
      const fp=fingerprints(parseRsc(text));
      if(fp.full!==row.full_hash||fp.config!==row.config_hash)throw new Error('export fingerprint mismatch');
    }
    return plain;
  }

export async function readVerifiedRouterBackup(cfg,row) {
    try {
      if(!Number.isSafeInteger(row.id)||row.id<=0||!Number.isSafeInteger(row.router_id)||row.router_id<=0)
        throw new Error('invalid backup identity');
      const path=join(cfg.routerBackupDir,String(row.router_id),`${row.id}.enc`);
      const meta=await lstat(path);
      const max=row.kind==='backup'?cfg.binBackupMaxBytes:cfg.rscMaxBytes;
      // Avoid reading a substituted huge file or expanding a gzip bomb.
      if(!meta.isFile()||meta.size!==row.stored_size||meta.size>max*2+65536)throw new Error('invalid stored file');
      return decodedBackup(cfg,row,await readFile(path,'utf8'));
    } catch {
      throw new BackupError('backup content could not be verified',409);
    }
  }


export function createRouterBackups(db, cfg, { clientActions, changingRouters = new Set() } = {}) {
  /**
   * One file is judged and stored at a time per router. A second upload that finishes while the first is still being
   * stored waits its turn (and then finds the same file already there), instead of being refused.
   */
  const queues = new Map();
  const memoryBudget=Math.max(64*1024*1024,Math.max(cfg.rscMaxBytes,cfg.binBackupMaxBytes)*2);
  let inFlight=0,partReaders=0;
  const reservedUploads=()=>[...uploads.values()].reduce((sum,v)=>sum+v.total,0);
  function reserve(bytes){
    if(inFlight+reservedUploads()+bytes>memoryBudget)throw new BackupError('backup service busy; retry later',429);
    inFlight+=bytes;
    return ()=>{inFlight-=bytes};
  }
  const oneAtATime = async (routerId, fn) => {
    const before = queues.get(routerId) ?? Promise.resolve();
    let done;
    const mine = new Promise((resolve) => { done = resolve; });
    const tail = before.then(() => mine);
    queues.set(routerId, tail);
    await before;
    try {
      return await fn();
    } finally {
      done();
      if (queues.get(routerId) === tail) queues.delete(routerId);
    }
  };
  const dirOf = (routerId) => join(cfg.routerBackupDir, String(routerId));
  const fileOf = (row) => join(dirOf(row.router_id), `${row.id}.enc`);

  function requireUploader(router){
    if(changingRouters.has(router.id))throw new BackupError('router change in progress',409);
    const current=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=? AND serial IS ? AND router_token_hash=?')
      .get(router.id,router.account_id,router.serial,router.router_token_hash);
    if(!current)throw new BackupError('invalid router token',401);
    if(slots.eligible(db,current)?.status!=='active')throw new BackupError('router access unavailable',403);
  }
  function requireTicket(t){
    if(changingRouters.has(t.router))throw new BackupError('router change in progress',409);
    const device=db.prepare(`SELECT 1 FROM devices d JOIN accounts a ON a.id=d.account_id
      WHERE d.id=? AND d.account_id=? AND d.token_hash=? AND a.disabled=0 AND a.activated_at IS NOT NULL`)
      .get(t.device,t.owner,t.session);
    const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=? AND serial IS ? AND public_key=? AND router_token_hash IS ?')
      .get(t.router,t.owner,t.serial,t.pub,t.routerToken);
    if(!device||!r||slots.eligible(db,r)?.status!=='active')throw new BackupError('forbidden',403);
    return r;
  }

  // ---- storage ----------------------------------------------------------------------

  const readPlain=row=>readVerifiedRouterBackup(cfg,row);

  const originOf=id=>db.prepare('SELECT serial FROM backup_origin WHERE copy=?').get(id)?.serial??null;
  const copiesOf=(router,kind)=>db.prepare('SELECT b.* FROM router_backups b JOIN backup_origin o ON o.copy=b.id WHERE b.router_id=? AND b.kind=? AND o.serial=? ORDER BY b.id DESC').all(router.id,kind,router.serial);
  const lastOf=(router,kind)=>copiesOf(router,kind)[0];

  async function prune(router, kind) {
    const keep=kind==='backup'?cfg.routerBackupKeepBinary:cfg.routerBackupKeep;
    if(!Number.isSafeInteger(keep)||keep<1)return;
    const rows=copiesOf(router,kind);
    if(rows.length<=keep)return;
    // Do not evict potentially good recovery points when the retained set is damaged.
    try {for(const row of rows.slice(0,keep))await readPlain(row);requireUploader(router)}
    catch{return}
    for(const row of rows.slice(keep)){
      requireUploader(router);
      if(db.prepare('DELETE FROM router_backups WHERE id=? AND router_id=?').run(row.id,router.id).changes){
        try{await rm(fileOf(row),{force:true})}catch{ /* encrypted orphan; do not fail a committed upload */ }
      }
    }
  }

  async function store(router, { kind, reason, note, summary, fullHash, configHash, plain, version }) {
    requireUploader(router);
    const packed=encrypt(cfg.masterKey,gzipSync(plain).toString('base64'));
    const digest=sha256(plain);
    const dir=dirOf(router.id);
    mkdirSync(dir,{recursive:true,mode:0o700});
    // Sync the parent's entry for the per-router directory before committing any index entry.
    syncDirectory(cfg.routerBackupDir);
    const pending=join(dir,'.pending-'+randomBytes(16).toString('hex'));
    let id,inTransaction=false;
    try {
      writeFileSync(pending,packed,{mode:0o600,flag:'wx',flush:true});
      // Exercise decryption and exact byte verification before publishing the DB row.
      decodedBackup(cfg,{kind,size:plain.length,stored_size:packed.length,content_hash:digest,full_hash:fullHash,config_hash:configHash??null},readFileSync(pending,'utf8'));
      requireUploader(router);
      // No awaits within the transaction: readers never observe an incomplete row. Link only
      // after the encrypted bytes are durable. If a prior crash left an orphan, skip its ID.
      db.exec('BEGIN IMMEDIATE');inTransaction=true;
      const insert=db.prepare(`INSERT INTO router_backups
        (router_id,kind,reason,note,summary,full_hash,config_hash,size,stored_size,content_hash,ros_version,created_at)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`);
      for(;;){
        id=Number(insert.run(router.id,kind,reason,note,summary?JSON.stringify(summary):null,fullHash,
          configHash??null,plain.length,packed.length,digest,version??null,nowIso()).lastInsertRowid);
        const path=join(dir,`${id}.enc`);
        if(occupied(path)){db.prepare('DELETE FROM router_backups WHERE id=?').run(id);continue}
        if(router.serial)db.prepare('INSERT INTO backup_origin VALUES(?,?)').run(id,router.serial);
        linkSync(pending,path);
        syncDirectory(dir);
        db.exec('COMMIT');inTransaction=false;
        break;
      }
    }catch(e){
      if(inTransaction)try{db.exec('ROLLBACK')}catch{}
      // A linked encrypted file may be an orphan, or the commit could have succeeded
      // before a storage error. Never remove that possible recovery point here.
      throw e;
    }finally{try{rmSync(pending,{force:true})}catch{}}
    // Retention is secondary to the newly committed copy. A cleanup problem is not an upload failure.
    try{await prune(router,kind)}catch{}
    requireUploader(router);
    const row=db.prepare('SELECT * FROM router_backups WHERE id=? AND router_id=?').get(id,router.id);
    if(!row)throw new BackupError('router backup no longer available',409);
    return row;
  }

  /** The caller holds the router lifecycle lock, blocking new uploads during deletion. */
  async function quiesce(routerId) {
    for(const key of uploads.keys())if(key.startsWith(`${routerId}:`))uploads.delete(key);
    for(const key of completed.keys())if(key.startsWith(`${routerId}:`))completed.delete(key);
    for(const [key,t] of tickets)if(t.router===routerId)tickets.delete(key);
    await oneAtATime(routerId,async()=>{});
  }

  // Called ONLY after the router row has been committed as deleted. A filesystem
  // failure leaves an encrypted orphan, never a database row pointing to a missing file.
  async function cleanupDirectory(routerId) {
    if(db.prepare('SELECT 1 FROM routers WHERE id=?').get(routerId))throw Error('router still exists');
    try{await rm(dirOf(routerId),{recursive:true,force:true});}
    catch(e){console.error('Router backup directory cleanup pending',routerId,e.code||'unknown');}
  }

  // ---- what the list and the API show -----------------------------------------------

  /**
   * Where the change came from, for people: 'app' (there is a reported change note; not proof of the source),
   * 'external' (no matching report, origin unknown; legacy API label),
   * 'schedule', 'first' or 'manual'.
   */
  const sourceOf = (r) => {
    if (r.reason === 'first' || r.reason === 'scheduled' || r.reason === 'manual') return r.reason === 'scheduled' ? 'schedule' : r.reason;
    return r.note ? 'app' : 'external';
  };

  const publicRow = (r) => ({
    id: r.id,
    kind: r.kind,
    origin_serial: originOf(r.id),
    reason: r.reason,
    source: sourceOf(r),
    note: r.note,
    size: r.size,
    created_at: r.created_at,
    summary: r.summary ? JSON.parse(r.summary) : null,
    ros_version: r.ros_version ?? null,
  });

  /** Counts only, small enough to keep in the list: no line-level items. */
  const lightSummary = (diff) => ({
    added: diff.summary.added,
    removed: diff.summary.removed,
    modified: diff.summary.modified,
    total: diff.summary.total,
    categories: diff.summary.categories,
    sections: diff.summary.sections.length,
  });

  // ---- receiving an export from a router --------------------------------------------

  // How long a stored copy blocks the next scheduled one. The binary backup is offered once a day, and the clock of
  // the router and the upload time drift by seconds, so a copy that is a few minutes short of a full day still counts.
  const subscribersOnlyWait = (last) => {
    const hours = last.kind === 'backup' ? Math.max(0, cfg.routerBackupEveryHours - 1) : cfg.routerBackupEveryHours;
    return (Date.now() - Date.parse(last.created_at)) / 3_600_000 < hours;
  };

  const markChecked = (router) => db.prepare('UPDATE routers SET backup_checked_at = ? WHERE id = ?').run(nowIso(), router.id);

  /** A note given by the caller wins; otherwise what the client changed in the app since the previous copy. */
  const noteFor = (router, last, given) => given || (last && clientActions ? clientActions.noteSince(router, last.created_at) : '');

  async function ingest(router, req, res, query) {
    const kind = query.get('kind') || 'rsc';
    const trigger = query.get('trigger') || 'auto';
    if (!KINDS.has(kind)) throw new BackupError('kind must be rsc or backup');
    if (trigger !== 'auto' && trigger !== 'manual') throw new BackupError('trigger must be auto or manual');
    const note = cleanNote(query.get('note'));
    const max = kind === 'rsc' ? cfg.rscMaxBytes : cfg.binBackupMaxBytes;

    const declared = Number(req.headers['content-length']);
    if (Number.isFinite(declared) && declared > max) {
      throw new BackupError(`the file is larger than the ${Math.round(max / 1048576)} MB limit`, 413, { Connection: 'close' });
    }
    const version=uploadVersion(req);
    sweepUploads();
    const release=reserve(max);
    try{
      const body=await readRaw(req,max);
      return await oneAtATime(router.id,()=>acceptFile(router,body,kind,trigger,note,res,version));
    }finally{release()}

  }

  /** What the server does with a complete file, however it arrived: keep it or not, and answer. */
  async function acceptFile(router, body, kind, trigger, note, res, version=null) {
    requireUploader(router);
    if(!body.length)throw new BackupError('the upload was empty');
    const latest=lastOf(router,kind);
    let last=latest, lastBytes=null;
    if(last)try{lastBytes=await readPlain(last)}catch(e){if(!(e instanceof BackupError))throw e;last=null}
    requireUploader(router);
    const checked=(status,answer)=>{requireUploader(router);markChecked(router);send(res,status,answer);return {status,answer}};
    if(kind==='backup'){
      const fullHash=sha256(body);
      const matchingOrigin=last&&db.prepare('SELECT 1 FROM backup_origin WHERE copy=? AND serial=?').get(last.id,router.serial);
      const matchingVersion=last&&(!version||last.ros_version===version);
      if(matchingOrigin&&matchingVersion&&last.full_hash===fullHash)return checked(200,{stored:false,id:last.id,why:'unchanged'});
      if(trigger==='auto'&&matchingOrigin&&matchingVersion&&subscribersOnlyWait(last))return checked(200,{stored:false,id:last.id,why:'waiting'});
      const row=await store(router,{kind,reason:last?(trigger==='manual'?'manual':'scheduled'):'first',
        note:noteFor(router,last,note),summary:null,fullHash,plain:body,version});
      return checked(201,{stored:true,id:row.id,reason:row.reason});
    }
    const text=body.toString('utf8');
    if(!Buffer.from(text,'utf8').equals(body)||!looksLikeRsc(text))throw new BackupError('this does not look like a RouterOS export (.rsc)');
    const fp=fingerprints(parseRsc(text));
    let reason;
    if(!last)reason='first';
    else if(last.full_hash===fp.full)return checked(200,{stored:false,id:last.id,why:'unchanged'});
    else if(trigger==='manual')reason='manual';
    else if(last.config_hash!==fp.config)reason='config_change';
    else if(!subscribersOnlyWait(last))reason='scheduled';
    else return checked(200,{stored:false,id:last.id,why:'subscribers_only'});
    const summary=last?lightSummary(diffRsc(lastBytes.toString('utf8'),text)):null;
    const row=await store(router,{kind,reason,note:noteFor(router,last,note),summary,fullHash:fp.full,configHash:fp.config,plain:body,version});
    return checked(201,{stored:true,id:row.id,reason:row.reason});
  }

  // ---- receiving a file in pieces ---------------------------------------------------

  /**
   * Unfinished uploads, keyed router:kind:up. Several can be open for one router at once: the scheduler and a run
   * started by hand (or a slow run overlapping the next one) must not throw each other away. A router keeps at most
   * MAX_OPEN_UPLOADS; starting one more drops the least recently used.
   * { up, parts, bytes, total, at, lastSeq, lastSig }
   */
  const uploads = new Map();
  const completed = new Map();
  const sweepUploads = () => {
    const now = Date.now();
    for (const [key, u] of uploads) if (now - u.at > UPLOAD_TTL_MS) uploads.delete(key);
    for (const [key,u] of completed) if(now-u.at>UPLOAD_TTL_MS)completed.delete(key);
  };
  const makeRoom = (routerId) => {
    const mine = [...uploads].filter(([key]) => key.startsWith(`${routerId}:`));
    mine.sort((a, b) => a[1].at - b[1].at);
    while (mine.length >= MAX_OPEN_UPLOADS) uploads.delete(mine.shift()[0]);
  };

  async function receivePart(router, req, res, query) {
    const kind = query.get('kind') || 'rsc';
    const trigger = query.get('trigger') || 'auto';
    if (!KINDS.has(kind)) throw new BackupError('kind must be rsc or backup');
    if (trigger !== 'auto' && trigger !== 'manual') throw new BackupError('trigger must be auto or manual');
    const up = String(query.get('up') ?? '');
    if (!/^[A-Za-z0-9]{1,40}$/.test(up)) throw new BackupError('up must be 1 to 40 letters or digits');
    const seqText=query.get('seq'),totalText=query.get('total'),last=query.get('last');
    if(!/^(0|[1-9][0-9]*)$/.test(seqText??'')||!/^[1-9][0-9]*$/.test(totalText??'')||!['0','1'].includes(last))
      throw new BackupError('invalid piece metadata');
    const seq = Number(seqText);
    const total = Number(totalText);
    if (!Number.isSafeInteger(seq) || seq < 0 || seq >= MAX_PARTS) throw new BackupError('seq must be a whole number from 0');
    if (!Number.isSafeInteger(total) || total < 1) throw new BackupError('total must be the file size in bytes');
    const enc = query.get('enc') || 'raw';
    if (enc !== 'raw' && enc !== 'base64') throw new BackupError('enc must be raw or base64');
    const max = kind === 'rsc' ? cfg.rscMaxBytes : cfg.binBackupMaxBytes;
    if (total > max) throw new BackupError(`the file is larger than the ${Math.round(max / 1048576)} MB limit`, 413);

    const version=uploadVersion(req);
    const note=cleanNote(query.get('note'));
    sweepUploads();
    if(partReaders>=128)throw new BackupError('backup service busy; retry later',429);
    partReaders++;
    let body;
    try{body=await readRaw(req,PART_MAX_BYTES)}finally{partReaders--}
    requireUploader(router);
    sweepUploads();
    const key = `${router.id}:${kind}:${up}:${router.router_token_hash}`;
    const sig = createHash('sha256').update(last).update(body).digest('hex');
    const receipt=completed.get(key);
    if(receipt&&last==='1'&&receipt.seq===seq&&receipt.sig===sig&&receipt.total===total&&
      receipt.trigger===trigger&&receipt.note===note&&receipt.version===version&&receipt.enc===enc){
      const row=find(router.id,receipt.id);
      await readPlain(row);requireUploader(router);
      return send(res,200,{stored:false,id:receipt.id,why:receipt.why||'already_received'});
    }
    let u = uploads.get(key);
    if (seq === 0) {
      if(u)uploads.delete(key);
      makeRoom(router.id);
      completed.delete(key);
      const reserved=reservedUploads();
      if(uploads.size>=MAX_GLOBAL_UPLOADS||inFlight+reserved+total>memoryBudget)
        throw new BackupError('too many unfinished uploads; retry later',429);
      u = { up, parts: [], bytes: 0, total, enc, trigger, note, version, at: Date.now(), lastSeq: -1, lastSig: '' };
      uploads.set(key, u);
    } else if (!u) {
      // 410, not 409: the router log shows only the status text, and this one means "the server has no such upload".
      throw new BackupError('this upload was not started, expired, or was dropped: send it again from the first piece', 410);
    }
    if(u.total!==total||u.enc!==enc||u.trigger!==trigger||u.note!==note||u.version!==version){
      uploads.delete(key);throw new BackupError('upload metadata changed',409);
    }
    // The same piece again (a retry whose answer was lost) is taken once.
    if (seq > 0 && seq === u.lastSeq && sig === u.lastSig && total === u.total) {
      u.at = Date.now();
      return send(res, 202, { received: u.bytes, of: total });
    }
    if (seq !== u.parts.length || total !== u.total) {
      uploads.delete(key);
      throw new BackupError('the pieces arrived out of order: send the file again from the first piece', 409);
    }

    let piece = body;
    if (enc === 'base64') {
      const text = body.toString('latin1').replace(/\s+/g, '');
      if (!/^[A-Za-z0-9+/]*={0,2}$/.test(text)) {
        uploads.delete(key);
        throw new BackupError('a piece is not valid base64');
      }
      piece = Buffer.from(text, 'base64');
      if(piece.toString('base64')!==text){uploads.delete(key);throw new BackupError('a piece is not canonical base64')}
    }
    if(!piece.length){uploads.delete(key);throw new BackupError('empty piece')}
    // Per-piece overhead matters even when all payloads are only one byte.
    if([...uploads.values()].reduce((sum,v)=>sum+v.parts.length,0)>=MAX_BUFFERED_PARTS){
      uploads.delete(key);throw new BackupError('too many buffered pieces; restart upload',429);
    }
    u.bytes += piece.length;
    if (u.bytes > total || u.bytes > max) {
      uploads.delete(key);
      throw new BackupError(`more data arrived than the ${total} bytes announced`, 422);
    }
    u.parts.push(piece);
    u.lastSeq = seq;
    u.lastSig = sig;
    u.at = Date.now();

    if(last!=='1'){
      if(u.bytes===total){uploads.delete(key);throw new BackupError('missing final piece marker',422)}
      return send(res,202,{received:u.bytes,of:total});
    }

    uploads.delete(key);
    if (u.bytes !== total) throw new BackupError(`the file arrived incomplete: ${u.bytes} of ${total} bytes`, 422);
    const release=reserve(total);
    try{
      const result=await oneAtATime(router.id,()=>acceptFile(router,Buffer.concat(u.parts),kind,trigger,note,res,version));
      if(result?.answer?.id){
        while(completed.size>=512)completed.delete(completed.keys().next().value);
        completed.set(key,{id:result.answer.id,why:result.answer.why,seq,sig,total,trigger,note,version,enc,at:Date.now()});
      }
      return result;
    }finally{release()}
  }

  // ---- reading ----------------------------------------------------------------------

  function find(routerId, id) {
    const row = db.prepare('SELECT * FROM router_backups WHERE id = ? AND router_id = ?').get(id, routerId);
    if (!row) throw new BackupError('backup not found', 404);
    return row;
  }

  function list(res, router) {
    const rows = db.prepare('SELECT * FROM router_backups WHERE router_id = ? ORDER BY id DESC LIMIT 500').all(router.id);
    const checked = db.prepare('SELECT backup_checked_at FROM routers WHERE id = ?').get(router.id)?.backup_checked_at ?? null;
    send(res, 200, { router_id: router.id, categories: CATEGORIES, keep: cfg.routerBackupKeep, keep_binary: cfg.routerBackupKeepBinary, checked_at: checked, backups: rows.map(publicRow) });
  }

  async function compare(res, router, query, authorize) {
    const rscs=copiesOf(router,'rsc');
    let to; let from;
    if (query.get('to')) to = find(router.id, Number(query.get('to')));
    else to = rscs[0];
    if (query.get('from')) from = find(router.id, Number(query.get('from')));
    else if(to) {
      const origin=originOf(to.id);
      if(origin)from=copiesOf({...router,serial:origin},'rsc').find(r=>r.id<to.id);
    }
    if (!from || !to) throw new BackupError('two exports are needed to compare', 404);
    if (from.kind !== 'rsc' || to.kind !== 'rsc') throw new BackupError('only exports (.rsc) can be compared');
    const origin=originOf(to.id);
    if(!origin||originOf(from.id)!==origin)throw new BackupError('exports do not have the same verified router origin',409);

    const [oldText, newText] = await Promise.all([readPlain(from), readPlain(to)]).then((b) => b.map((x) => x.toString('utf8')));
    authorize();
    const cats = String(query.get('category') ?? '').split(',').map((s) => s.trim()).filter(Boolean);
    const bad = cats.find((c) => !CATEGORIES.includes(c));
    if (bad) throw new BackupError(`unknown category: ${bad}`);
    const diff = filterDiff(diffRsc(oldText, newText), cats);

    if (query.get('format') === 'csv') {
      const csv = diffToCsv(diff);
      res.writeHead(200, {
        'Content-Type': 'text/csv; charset=utf-8',
        'Content-Disposition': `attachment; filename="router-${router.id}-compare-${from.id}-${to.id}.csv"`,
        'Content-Length': Buffer.byteLength(csv),
        'Cache-Control': 'no-store',
        'X-Content-Type-Options': 'nosniff',
      });
      return res.end(csv);
    }
    const limited = limitDiff(diff, MAX_DIFF_ITEMS);
    send(res, 200, {
      from: { id: from.id, created_at: from.created_at, reason: from.reason, note: from.note },
      to: { id: to.id, created_at: to.created_at, reason: to.reason, note: to.note },
      categories: cats,
      summary: diff.summary,
      sections: limited.sections,
      truncated: limited.truncated,
    });
  }

  async function download(res, router, id, actor, audit, authorize) {
    const row = find(router.id, id);
    const data = await readPlain(row);
    authorize(row,data);
    const stamp = row.created_at.replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
    const ext = row.kind === 'rsc' ? 'rsc' : 'backup';
    audit(router.account_id, actor, 'backup.download', `#${row.id} ${row.kind}`);
    res.writeHead(200, {
      'Content-Type': row.kind === 'rsc' ? 'text/plain; charset=utf-8' : 'application/octet-stream',
      'Content-Disposition': `attachment; filename="${safeName(originOf(row.id) ?? `router-${router.id}-unknown`)}-${stamp}.${ext}"`,
      'Content-Length': data.length,
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
    });
    res.end(data);
  }

  /** GET routes shared by the client app and the owner panel. `rest` = the path after ".../backups". */
  async function readRoutes(req, res, method, router, rest, actor, audit, authorize) {
    const query = new URL(req.url, 'http://x').searchParams;
    if (method !== 'GET') throw new BackupError('method not allowed', 405);
    if (rest.length === 0) return list(res, router);
    if (rest.length === 1 && rest[0] === 'diff') return compare(res, router, query, authorize);
    if (rest.length === 1) {
      const id = Number(rest[0]);
      if (!Number.isInteger(id) || id < 1) throw new BackupError('invalid backup id');
      return download(res, router, id, actor, audit, authorize);
    }
    throw new BackupError('not found', 404);
  }

  async function guard(res, fn) {
    try {
      return await fn();
    } catch (e) {
      if (e instanceof BackupError) return send(res, e.status, { error: e.message }, e.headers);
      throw e;
    }
  }

  // ---- entry points for app.js and owner.js -----------------------------------------

  /**
   * /routers/:id/backups...  parts = ['routers', id, 'backups', ...rest].
   * PUT/POST come from the router (router token). GET comes from the client app (device token, own router only).
   */
  const tickets=new Map();
  async function handleRouterPath(req, res, parts, method, { authenticate, audit }) {
    const routerId = Number(parts[1]);
    return guard(res, async () => {
      if(parts.length===5&&['prepare','validate'].includes(parts[4])&&method==='POST'){
        if(!authenticate())throw new BackupError('unauthorised',401);
        const owner=req.account.id,device=req.device.id,session=req.device.token_hash;
        const raw=await readRaw(req,2048);
        let body;
        try{body=JSON.parse(raw.toString('utf8'))}catch{throw new BackupError('live RouterOS version required',400)}
        if(!validVersion(body?.version))throw new BackupError('live RouterOS version required',400);
        if(!authenticate()||req.account.id!==owner||req.device.id!==device||req.device.token_hash!==session)throw new BackupError('unauthorised',401);
        const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=?').get(routerId,owner);
        if(!r)throw new BackupError('not found',404);
        if(changingRouters.has(routerId)||!r.public_key||slots.eligible(db,r)?.status!=='active')throw new BackupError('router access unavailable',403);
        const row=find(routerId,Number(parts[3]));
        if(row.kind!=='backup'||!r.serial)throw new BackupError('binary only',400);
        const origin=db.prepare('SELECT serial FROM backup_origin WHERE copy=?').get(row.id);
        if(!origin||origin.serial!==r.serial)throw new BackupError('original serial unverified',409);
        if(!validVersion(row.ros_version)||row.ros_version!==body.version)throw new BackupError('backup RouterOS version not confirmed or does not match',409);
        const plain=await readPlain(row);
        const t={router:routerId,id:row.id,until:Date.now()+90000,serial:r.serial,owner,pub:r.public_key,routerToken:r.router_token_hash,
          device,session,version:row.ros_version,size:plain.length,digest:sha256(plain)};
        requireTicket(t);
        const liveRow=find(routerId,row.id);
        if(liveRow.ros_version!==t.version||liveRow.content_hash!==t.digest||
          !db.prepare('SELECT 1 FROM backup_origin WHERE copy=? AND serial=?').get(row.id,r.serial))throw new BackupError('backup identity changed',409);
        if(parts[4]==='validate'){
          if(body.sha256!==t.digest||body.size!==t.size)throw new BackupError('backup manifest changed',409);
          audit(r.account_id,req.account.email,'backup.validate','#'+row.id);
          return send(res,200,{serial:t.serial,version:t.version,size:t.size,sha256:t.digest,router_id:routerId,copy_id:row.id});
        }
        const key=randomBytes(32).toString('hex');
        for(const [k,v] of tickets)if(v.until<=Date.now()||v.router===routerId)tickets.delete(k);
        tickets.set(key,t);
        audit(r.account_id,req.account.email,'backup.prepare','#'+row.id);
        return send(res,200,{ticket:key,serial:r.serial,router_id:routerId,copy_id:row.id,version:t.version,size:t.size,sha256:t.digest});
      }
      if(parts.length===5&&parts[4]==='restore'&&method==='GET'){
        const key=req.headers['x-restore'];
        const t=tickets.get(key);
        const remote=req.socket.remoteAddress?.replace(/^::ffff:/,'');
        const local=req.socket.localAddress?.replace(/^::ffff:/,'');
        if(!t||t.until<=Date.now()||t.router!==routerId||t.id!==Number(parts[3])||local!==cfg.wgServerAddress)throw new BackupError('forbidden',403);
        const r=db.prepare('SELECT r.* FROM routers r JOIN accounts a ON a.id=r.account_id WHERE a.disabled=0 AND r.id=? AND r.serial=? AND r.account_id=? AND r.tunnel_ip=? AND r.public_key IS NOT NULL').get(routerId,t.serial,t.owner,remote);
        if(!r)throw new BackupError('forbidden',403);
        requireTicket(t);tickets.delete(key);
        return download(res,r,t.id,'restore',audit,(row,data)=>{
          requireTicket(t);
          if(t.until<=Date.now()||row.ros_version!==t.version||data.length!==t.size||sha256(data)!==t.digest||
            !db.prepare('SELECT 1 FROM backup_origin WHERE copy=? AND serial=?').get(t.id,t.serial))
            throw new BackupError('backup identity changed',409);
        });
      }
      if (method === 'PUT' || method === 'POST') {
        const piecewise = parts.length === 4 && parts[3] === 'part';
        if (parts.length !== 3 && !piecewise) throw new BackupError('not found', 404);
        const auth = req.headers.authorization ?? '';
        const router = auth.startsWith('Bearer ')
          ? db.prepare('SELECT * FROM routers WHERE id = ? AND router_token_hash = ?').get(routerId, sha256(auth.slice(7).trim()))
          : null;
        // The WWW-Authenticate header lets RouterOS "/tool fetch" report a clean 401 instead of a parse error.
        if (!router) throw new BackupError('invalid router token', 401, { 'WWW-Authenticate': 'Bearer realm="aramtek"' });
        requireUploader(router);
        const query = new URL(req.url, 'http://x').searchParams;
        return piecewise ? receivePart(router, req, res, query) : ingest(router, req, res, query);
      }
      if (!authenticate()) throw new BackupError('unauthorised', 401);
      const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
      if (!router) throw new BackupError('not found', 404);
      return readRoutes(req, res, method, router, parts.slice(3), req.account.email, audit,()=>{if(!authenticate())throw new BackupError('unauthorised',401);
        if(!db.prepare('SELECT 1 FROM routers WHERE id=? AND account_id=?').get(routerId,req.account.id))throw new BackupError('not found',404);});
    });
  }

  /** /owner/api/routers/:id/backups...  parts = ['owner', 'api', 'routers', id, 'backups', ...rest]. The session is already checked. */
  async function handleOwnerPath(req, res, parts, method, { actor, audit,authorize=()=>{} }) {
    return guard(res, async () => {
      const router = db.prepare('SELECT * FROM routers WHERE id = ?').get(Number(parts[3]));
      if (!router) throw new BackupError('router not found', 404);
      return readRoutes(req, res, method, router, parts.slice(5), actor, audit,authorize);
    });
  }

  return { handleRouterPath, handleOwnerPath, quiesce, cleanupDirectory };
}
