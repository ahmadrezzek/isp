/**
 * What the client does in the app, kept on the server.
 *
 * The app sends each action it records (a batch, so it can queue them while offline). The server keeps them per
 * account for three reasons: the owner can read them in the client's file, the app can fetch them back after it was
 * uninstalled, and the ones that changed the router's configuration become the note beside the next backup.
 *
 *   POST /account/actions   { events: [{ id, at, action, label, router }] }   device token, at most 100 per call
 *   GET  /account/actions?limit=200&before=<id>                                device token, own account only
 *   GET  /owner/api/accounts/:id/actions?limit=&before=                       owner session
 *
 * An event never carries a secret: `action` is a short code ("speed.update"), `label` a line of text for people.
 * The app decides what goes into the label. The server only cleans it and cuts it to length.
 */
import { Limiter, nowIso, sha256 } from './util.js';

export const MAX_BATCH = 100;
const MAX_LABEL = 200;
const ID = /^[A-Za-z0-9_-]{8,64}$/;
const ACTION = /^[a-z0-9]+(?:[._-][a-z0-9]+)*$/;
const FIVE_MINUTES = 5 * 60_000;
const TOO_OLD_MS = 400 * 86_400_000;

export class ActionError extends Error {
  constructor(message, status = 400) { super(message); this.status = status; }
}

/** One line of plain text: no control characters, no runs of spaces. */
const cleanText = (v, max) => String(v ?? '').replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, max);

export function createClientActions(db, cfg) {
  // A busy app sends a few batches a minute at most. This only stops a loop from filling the disk.
  const limiter = new Limiter(120, 60_000);

  /**
   * Stores a batch. Events that are malformed are counted and skipped; the rest are stored. An event whose id was
   * stored before is a duplicate (the app may retry a batch whose answer it never saw).
   */
  function record(accountId, deviceName, events, protocol) {
    if (!Array.isArray(events)) throw new ActionError('events must be a list');
    if (events.length > MAX_BATCH) throw new ActionError(`at most ${MAX_BATCH} events per request`);
    const key = String(accountId);
    if (limiter.blocked(key)) throw new ActionError('too many requests, slow down', 429);
    limiter.hit(key);

    const now = Date.now();
    const received = nowIso();
    const insert = db.prepare(`INSERT OR IGNORE INTO client_actions
      (account_id, event_id, device_name, at, received_at, action, label, router_change,router_id,router_serial,event_hash)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`);
    let accepted = 0; let duplicates = 0; let rejected = 0;
    const receipts=[];
    const receipt=(id,status)=>{if(protocol===2)receipts.push({id,status});};
    db.exec('BEGIN');
    try {
      for (const e of events) {
        const id = String(e?.id ?? '');
        const action = String(e?.action ?? '');
        if (!ID.test(id) || action.length > 60 || !ACTION.test(action)) { rejected++; receipt(id,'rejected'); continue; }
        const label=cleanText(e?.label,MAX_LABEL);
        const serial=typeof e.router_serial==='string' && /^[A-Z0-9-]{4,48}$/.test(e.router_serial)?e.router_serial:null;
        const reported=e.router===true;
        const fingerprint=sha256(JSON.stringify([e.at??null,action,label,reported,serial]));
        const existing=db.prepare('SELECT * FROM client_actions WHERE account_id=? AND event_id=?').get(accountId,id);
        if(existing){
          // Legacy events did not have a fingerprint. They must never acknowledge a different action.
          const same=existing.event_hash?existing.event_hash===fingerprint:
            existing.action===action && existing.label===label && !!existing.router_change===reported && !serial;
          if(same){duplicates++;receipt(id,'duplicate');}else{rejected++;receipt(id,'conflict');}
          continue;
        }
        const matches=reported&&serial?db.prepare('SELECT id,serial FROM routers WHERE account_id=? AND serial=? LIMIT 2').all(accountId,serial):[];
        const router=matches.length===1?matches[0]:null;
        // The time is the app's, but it is kept inside a sane window so one wrong phone clock cannot hide or fake history.
        let when = Date.parse(e?.at);
        if (!Number.isFinite(when)) when = now;
        when = Math.min(Math.max(when, now - TOO_OLD_MS), now + FIVE_MINUTES);
        const r = insert.run(accountId, id, cleanText(deviceName, 80), new Date(when).toISOString(), received, action,
          label, reported?1:0,router?.id??null,router?.serial??null,fingerprint);
        if (r.changes) {accepted++;receipt(id,'accepted');} else {duplicates++;receipt(id,'duplicate');}
      }
      // Keep the newest `clientActionsKeep` of this account.
      db.prepare(`DELETE FROM client_actions WHERE account_id = ? AND id <= (
        SELECT id FROM client_actions WHERE account_id = ? ORDER BY id DESC LIMIT 1 OFFSET ?)`)
        .run(accountId, accountId, cfg.clientActionsKeep);
      db.exec('COMMIT');
    } catch (e) {
      db.exec('ROLLBACK');
      throw e;
    }
    return { accepted, duplicates, rejected, ...(protocol===2?{receipts}:{}) };
  }

  /** Newest first. `next_before` is the id to pass as `before` for the next page, or null at the end. */
  function list(accountId, { limit, before } = {}) {
    const n = Math.min(500, Math.max(1, Math.trunc(Number(limit)) || 200));
    const b = Number.isInteger(Number(before)) && Number(before) > 0 ? Number(before) : null;
    const rows = db.prepare(`SELECT id, event_id, device_name, at, action, label, router_change,router_serial FROM client_actions
      WHERE account_id = ? AND (? IS NULL OR id < ?) ORDER BY id DESC LIMIT ?`).all(accountId, b, b, n);
    return {
      actions: rows.map((r) => ({ id: r.id, event_id: r.event_id, at: r.at, action: r.action, label: r.label, router: !!r.router_change, router_serial:r.router_serial, device: r.device_name })),
      next_before: rows.length === n ? rows[rows.length - 1].id : null,
    };
  }

  const count = (accountId) => db.prepare('SELECT COUNT(*) AS n FROM client_actions WHERE account_id = ?').get(accountId).n;

  /**
   * The note for a backup: what the client changed on the router since `sinceIso` (the previous backup), as one
   * line. Empty when the app reported nothing, which is how a change made from Winbox shows up.
   */
  function noteSince(router, sinceIso) {
    const rows = db.prepare(`SELECT action, label FROM client_actions
      WHERE account_id = ? AND router_id=? AND router_serial=? AND router_change = 1
        AND received_at > ? AND at > ? ORDER BY id LIMIT 50`).all(router.account_id,router.id,router.serial,sinceIso??'',sinceIso??'');
    const lines = [];
    for (const r of rows) {
      const text = r.label || r.action;
      if (lines[lines.length - 1] !== text) lines.push(text);
    }
    if (!lines.length) return '';
    let out = '';
    let used = 0;
    for (const line of lines) {
      const next = out ? `${out} · ${line}` : line;
      if (next.length > MAX_LABEL - 12) break;
      out = next;
      used++;
    }
    if (!out) return lines[0].slice(0, MAX_LABEL);
    return used < lines.length ? `${out} (+${lines.length - used})` : out;
  }

  return { record, list, count, noteSince };
}
