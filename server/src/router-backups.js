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
 * copy (client-actions.js). A configuration change with no note was not made in the app: the list says 'external'.
 *
 * Reading (client app with its device token, or the owner panel):
 *   GET .../backups                         list, newest first, with a summary of what changed
 *   GET .../backups/diff?from=&to=&category=a,b&format=json|csv   compare two exports (secrets masked)
 *   GET .../backups/:id                     download the original file (an audited action)
 *
 * Files are stored gzipped and encrypted with MASTER_KEY, mode 600, one directory per router.
 */
import * as slots from './slots.js';
import { mkdir, readFile, rm, writeFile } from 'node:fs/promises';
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

export function createRouterBackups(db, cfg, { clientActions } = {}) {
  /**
   * One file is judged and stored at a time per router. A second upload that finishes while the first is still being
   * stored waits its turn (and then finds the same file already there), instead of being refused.
   */
  const queues = new Map();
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
    const current=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=? AND serial IS ? AND router_token_hash=?')
      .get(router.id,router.account_id,router.serial,router.router_token_hash);
    if(!current)throw new BackupError('invalid router token',401);
    if(slots.eligible(db,current)?.status!=='active')throw new BackupError('router access unavailable',403);
  }
  function requireTicket(t){
    const device=db.prepare(`SELECT 1 FROM devices d JOIN accounts a ON a.id=d.account_id
      WHERE d.id=? AND d.account_id=? AND d.token_hash=? AND a.disabled=0 AND a.activated_at IS NOT NULL`)
      .get(t.device,t.owner,t.session);
    const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=? AND serial IS ? AND public_key=? AND router_token_hash IS ?')
      .get(t.router,t.owner,t.serial,t.pub,t.routerToken);
    if(!device||!r||slots.eligible(db,r)?.status!=='active')throw new BackupError('forbidden',403);
    return r;
  }

  // ---- storage ----------------------------------------------------------------------

  async function readPlain(row) {
    const packed = await readFile(fileOf(row), 'utf8');
    return gunzipSync(Buffer.from(decrypt(cfg.masterKey, packed), 'base64'));
  }

  const lastOf = (routerId, kind) => db.prepare('SELECT * FROM router_backups WHERE router_id = ? AND kind = ? ORDER BY id DESC LIMIT 1').get(routerId, kind);

  async function prune(routerId, kind) {
    const old = db.prepare('SELECT * FROM router_backups WHERE router_id = ? AND kind = ? ORDER BY id DESC LIMIT -1 OFFSET ?').all(routerId, kind, kind === 'backup' ? cfg.routerBackupKeepBinary : cfg.routerBackupKeep);
    for (const row of old) {
      db.prepare('DELETE FROM router_backups WHERE id = ?').run(row.id);
      await rm(fileOf(row), { force: true });
    }
  }

  async function store(router, { kind, reason, note, summary, fullHash, configHash, plain }) {
    requireUploader(router);
    const gz = gzipSync(plain);
    const packed = encrypt(cfg.masterKey, gz.toString('base64'));
    const id = Number(db.prepare(`INSERT INTO router_backups
      (router_id, kind, reason, note, summary, full_hash, config_hash, size, stored_size, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`)
      .run(router.id, kind, reason, note, summary ? JSON.stringify(summary) : null, fullHash, configHash ?? null, plain.length, packed.length, nowIso()).lastInsertRowid);
    try {
      if(kind==='backup'&&router.serial) db.prepare('INSERT INTO backup_origin VALUES(?,?)').run(id,router.serial);
      await mkdir(dirOf(router.id), { recursive: true });
      await writeFile(join(dirOf(router.id), `${id}.enc`), packed, { mode: 0o600 });
    } catch (e) {
      db.prepare('DELETE FROM router_backups WHERE id = ?').run(id);
      throw e;
    }
    await prune(router.id, kind);
    return db.prepare('SELECT * FROM router_backups WHERE id = ?').get(id);
  }

  /** Delete every backup of a router (rows and files). Call it when the router is removed. */
  async function removeAll(routerId) {
    await rm(dirOf(routerId), { recursive: true, force: true });
    db.prepare('DELETE FROM router_backups WHERE router_id = ?').run(routerId);
  }

  // ---- what the list and the API show -----------------------------------------------

  /**
   * Where the change came from, for people: 'app' (the client did it in the app, and the note says what),
   * 'external' (the configuration changed and the app reported nothing: Winbox, SSH or a script),
   * 'schedule', 'first' or 'manual'.
   */
  const sourceOf = (r) => {
    if (r.reason === 'first' || r.reason === 'scheduled' || r.reason === 'manual') return r.reason === 'scheduled' ? 'schedule' : r.reason;
    return r.note ? 'app' : 'external';
  };

  const publicRow = (r) => ({
    id: r.id,
    kind: r.kind,
    reason: r.reason,
    source: sourceOf(r),
    note: r.note,
    size: r.size,
    created_at: r.created_at,
    summary: r.summary ? JSON.parse(r.summary) : null,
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
  const noteFor = (router, last, given) => given || (last && clientActions ? clientActions.noteSince(router.account_id, last.created_at) : '');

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
    const body = await readRaw(req, max);
    return oneAtATime(router.id, () => acceptFile(router, body, kind, trigger, note, res));
  }

  /** What the server does with a complete file, however it arrived: keep it or not, and answer. */
  async function acceptFile(router, body, kind, trigger, note, res) {
    requireUploader(router);
    if (body.length === 0) throw new BackupError('the upload was empty');
    const last = lastOf(router.id, kind);

    if (kind === 'backup') {
      markChecked(router);
      const fullHash = createHash('sha256').update(body).digest('hex');
      if (last && last.full_hash === fullHash && db.prepare("SELECT 1 FROM backup_origin WHERE copy=? AND serial=?").get(last.id,router.serial)) return send(res, 200, { stored: false, id: last.id, why: 'unchanged' });
      if (trigger === 'auto' && last && subscribersOnlyWait(last)) return send(res, 200, { stored: false, id: last.id, why: 'waiting' });
      const row = await store(router, { kind, reason: last ? (trigger === 'manual' ? 'manual' : 'scheduled') : 'first', note: noteFor(router, last, note), summary: null, fullHash, plain: body });
      return send(res, 201, { stored: true, id: row.id, reason: row.reason });
    }

    const text = body.toString('utf8');
    if (!looksLikeRsc(text)) throw new BackupError('this does not look like a RouterOS export (.rsc)');
    const fp = fingerprints(parseRsc(text));
    markChecked(router);

    let reason;
    if (!last) reason = 'first';
    else if (last.full_hash === fp.full) return send(res, 200, { stored: false, id: last.id, why: 'unchanged' });
    else if (trigger === 'manual') reason = 'manual';
    else if (last.config_hash !== fp.config) reason = 'config_change';
    else if (!subscribersOnlyWait(last)) reason = 'scheduled';
    else return send(res, 200, { stored: false, id: last.id, why: 'subscribers_only' });

    let summary = null;
    if (last) summary = lightSummary(diffRsc((await readPlain(last)).toString('utf8'), text));
    const row = await store(router, { kind, reason, note: noteFor(router, last, note), summary, fullHash: fp.full, configHash: fp.config, plain: body });
    return send(res, 201, { stored: true, id: row.id, reason });
  }

  // ---- receiving a file in pieces ---------------------------------------------------

  /**
   * Unfinished uploads, keyed router:kind:up. Several can be open for one router at once: the scheduler and a run
   * started by hand (or a slow run overlapping the next one) must not throw each other away. A router keeps at most
   * MAX_OPEN_UPLOADS; starting one more drops the least recently used.
   * { up, parts, bytes, total, at, lastSeq, lastSig }
   */
  const uploads = new Map();
  const sweepUploads = () => {
    const now = Date.now();
    for (const [key, u] of uploads) if (now - u.at > UPLOAD_TTL_MS) uploads.delete(key);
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
    const seq = Number(query.get('seq'));
    const total = Number(query.get('total'));
    if (!Number.isInteger(seq) || seq < 0 || seq > 200_000) throw new BackupError('seq must be a whole number from 0');
    if (!Number.isInteger(total) || total < 1) throw new BackupError('total must be the file size in bytes');
    const enc = query.get('enc') || 'raw';
    if (enc !== 'raw' && enc !== 'base64') throw new BackupError('enc must be raw or base64');
    const max = kind === 'rsc' ? cfg.rscMaxBytes : cfg.binBackupMaxBytes;
    if (total > max) throw new BackupError(`the file is larger than the ${Math.round(max / 1048576)} MB limit`, 413);

    const body = await readRaw(req, PART_MAX_BYTES);
    requireUploader(router);
    sweepUploads();
    const key = `${router.id}:${kind}:${up}:${router.router_token_hash}`;
    const sig = createHash('sha256').update(body).digest('hex');
    let u = uploads.get(key);
    if (seq === 0) {
      if (!u) makeRoom(router.id);
      u = { up, parts: [], bytes: 0, total, at: Date.now(), lastSeq: -1, lastSig: '' };
      uploads.set(key, u);
    } else if (!u) {
      // 410, not 409: the router log shows only the status text, and this one means "the server has no such upload".
      throw new BackupError('this upload was not started, expired, or was dropped: send it again from the first piece', 410);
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

    if (query.get('last') !== '1') return send(res, 202, { received: u.bytes, of: total });

    uploads.delete(key);
    if (u.bytes !== total) throw new BackupError(`the file arrived incomplete: ${u.bytes} of ${total} bytes`, 422);
    return oneAtATime(router.id, () => acceptFile(router, Buffer.concat(u.parts), kind, trigger, cleanNote(query.get('note')), res));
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
    const rscs = db.prepare("SELECT * FROM router_backups WHERE router_id = ? AND kind = 'rsc' ORDER BY id DESC").all(router.id);
    let to; let from;
    if (query.get('to')) to = find(router.id, Number(query.get('to')));
    else to = rscs[0];
    if (query.get('from')) from = find(router.id, Number(query.get('from')));
    else if (to) from = rscs.find((r) => r.id < to.id);
    if (!from || !to) throw new BackupError('two exports are needed to compare', 404);
    if (from.kind !== 'rsc' || to.kind !== 'rsc') throw new BackupError('only exports (.rsc) can be compared');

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
    authorize();
    const stamp = row.created_at.replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
    const ext = row.kind === 'rsc' ? 'rsc' : 'backup';
    audit(router.account_id, actor, 'backup.download', `#${row.id} ${row.kind}`);
    res.writeHead(200, {
      'Content-Type': row.kind === 'rsc' ? 'text/plain; charset=utf-8' : 'application/octet-stream',
      'Content-Disposition': `attachment; filename="${safeName(router.serial ?? `router-${router.id}`)}-${stamp}.${ext}"`,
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
      if(parts.length===5&&parts[4]==='prepare'&&method==='POST'){
        if(!authenticate())throw new BackupError('unauthorised',401);
        const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=?').get(routerId,req.account.id);
        if(!r)throw new BackupError('not found',404);
        if(!r.public_key||slots.eligible(db,r)?.status!=='active')throw new BackupError('router access unavailable',403);
        const row=find(routerId,Number(parts[3]));
        if(row.kind!=='backup'||!r.serial)throw new BackupError('binary only',400);
        const origin=db.prepare('SELECT serial FROM backup_origin WHERE copy=?').get(row.id);
        if(!origin||origin.serial!==r.serial)throw new BackupError('original serial unverified',409);
        const key=randomBytes(32).toString('hex');
        for(const [k,v] of tickets)if(v.until<Date.now()||v.router===routerId)tickets.delete(k);
        tickets.set(key,{router:routerId,id:row.id,until:Date.now()+90000,serial:r.serial,owner:r.account_id,pub:r.public_key,routerToken:r.router_token_hash,device:req.device.id,session:req.device.token_hash});
        audit(r.account_id,req.account.email,'backup.prepare','#'+row.id);
        return send(res,200,{ticket:key,serial:r.serial});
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
        return download(res,r,t.id,'restore',audit,()=>requireTicket(t));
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
      return readRoutes(req, res, method, router, parts.slice(3), req.account.email, audit,()=>{if(!authenticate())throw new BackupError('unauthorised',401);});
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

  return { handleRouterPath, handleOwnerPath, removeAll };
}
