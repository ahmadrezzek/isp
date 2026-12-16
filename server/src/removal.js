// A local administrator installs the task. Only the secret hash, device binding and
// state are kept here. No shell, RouterOS commands or credentials are returned.
import { sha256 } from './util.js';

export function removals(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS removal_grant(
    router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE,
    owner INTEGER NOT NULL, serial TEXT NOT NULL, pub TEXT NOT NULL, token_hash TEXT NOT NULL,
    secret_hash TEXT NOT NULL, scope TEXT NOT NULL, expires INTEGER NOT NULL,
    state TEXT NOT NULL, actor TEXT, email TEXT, touched INTEGER NOT NULL, seen INTEGER
  )`);
  const get = id => db.prepare(`SELECT g.*,a.email AS current_email FROM removal_grant g
    JOIN routers r ON r.id=g.router AND r.account_id=g.owner AND r.serial=g.serial
    AND r.public_key=g.pub AND r.router_token_hash=g.token_hash JOIN accounts a ON a.id=g.owner
    WHERE g.router=?`).get(id);
  function status(id) {
    const g=get(id);
    if (!g) return null;
    const expired=g.expires<=Date.now() && ['armed','pending'].includes(g.state);
    return {state:expired?'expired':g.state,scope:g.scope,expires:g.expires,seen:g.seen,touched:g.touched};
  }
  function grant(id,owner,b) {
    const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=?').get(id,owner);
    if(!r || !r.serial || !r.public_key || r.serial!==b.serial || r.public_key!==b.key ||
       !r.router_token_hash || r.router_token_hash!==sha256(String(b.proof||''))) return false;
    if(['started','confirmed','review','finalizing'].includes(get(id)?.state)) return false;
    if(b.scope==='revoke') {
      db.prepare('DELETE FROM removal_grant WHERE router=?').run(id);
      return true;
    }
    if(!['account','router'].includes(b.scope) || !/^[0-9a-f]{64}$/.test(b.secret_hash||'')) return false;
    const now=Date.now();
    db.prepare(`INSERT OR REPLACE INTO removal_grant
      (router,owner,serial,pub,token_hash,secret_hash,scope,expires,state,touched)
      VALUES(?,?,?,?,?,?,?,?,'armed',?)`).run(id,owner,r.serial,r.public_key,r.router_token_hash,b.secret_hash,b.scope,now+7*86400000,now);
    return true;
  }
  function queue(id,actor,b) {
    const g=get(id);
    if(!g || b.serial!==g.serial || g.scope!==b.scope || b.owner!==g.owner) return false;
    if(b.cancel===true) {
      return db.prepare("UPDATE removal_grant SET state='armed',actor=NULL,email=NULL,touched=? WHERE router=? AND state='pending'").run(Date.now(),id).changes===1;
    }
    if(g.expires<=Date.now() || g.state!=='armed' || !g.seen) return false;
    if(g.scope==='account' && (b.email!==g.current_email || !single(g))) return false;
    db.prepare("UPDATE removal_grant SET state='pending',actor=?,email=?,touched=? WHERE router=?")
      .run(actor,g.current_email,Date.now(),id);
    return true;
  }
  function single(g) {
    return db.prepare('SELECT COUNT(*) n FROM routers WHERE account_id=?').get(g.owner).n===1;
  }
  function valid(g) { return g.scope==='router' || (g.email===g.current_email && single(g)); }
  function beat(id,secret,phase) {
    const g=get(id);
    if(!g || !secret || sha256(secret)!==g.secret_hash) return null;
    const now=Date.now();
    if(phase==='changed' && ['armed','pending'].includes(g.state)) {
      db.prepare("UPDATE removal_grant SET state='changed',touched=? WHERE router=?").run(now,id);
      return 'expired';
    }
    if(phase==='poll') {
      db.prepare('UPDATE removal_grant SET seen=? WHERE router=?').run(now,id);
      if(now>=g.expires && ['armed','pending'].includes(g.state)) return 'expired';
      if(g.state!=='pending' || !valid(g)) return 'idle';
      db.prepare("UPDATE removal_grant SET state='started',touched=? WHERE router=?").run(now,id);
      return 'remove-'+g.scope;
    }
    if(phase==='done' && ['confirmed','finalizing','review'].includes(g.state)) return 'accepted';
    if(g.state!=='started' || !['done','failed'].includes(phase)) return null;
    const next=phase==='done' && valid(g) && now-g.touched<=3600000?'confirmed':'review';
    db.prepare('UPDATE removal_grant SET state=?,touched=? WHERE router=?').run(next,now,id);
    return 'accepted';
  }
  function claim(id) {
    const g=get(id);
    if(!g || g.state!=='confirmed' || !valid(g)) return null;
    db.prepare("UPDATE removal_grant SET state='finalizing',touched=? WHERE router=?").run(Date.now(),id);
    return g;
  }
  function review(id) {
    db.prepare("UPDATE removal_grant SET state='review',touched=? WHERE router=?").run(Date.now(),id);
  }
  return {status,grant,queue,beat,claim,review};
}
