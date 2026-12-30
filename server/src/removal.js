// A local administrator installs the task. Only the secret hash, device binding and
// state are kept here. No shell, RouterOS commands or credentials are returned.
import { sha256 } from './util.js';
import {identityRevision} from './router-lifecycle.js';
const FRESH=3*60000, PENDING=5*60000;

export function removals(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS removal_grant(
    router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE,
    owner INTEGER NOT NULL, serial TEXT NOT NULL, pub TEXT NOT NULL, token_hash TEXT NOT NULL,
    secret_hash TEXT NOT NULL, scope TEXT NOT NULL, expires INTEGER NOT NULL,
    state TEXT NOT NULL, actor TEXT, email TEXT, touched INTEGER NOT NULL, seen INTEGER
  )`);
  const cols=db.prepare('PRAGMA table_info(removal_grant)').all().map(c=>c.name);
  if(!cols.includes('protocol')){
    db.exec("ALTER TABLE removal_grant ADD COLUMN protocol INTEGER NOT NULL DEFAULT 1; ALTER TABLE removal_grant ADD COLUMN account_revision TEXT; UPDATE removal_grant SET state=CASE WHEN state IN ('started','confirmed','finalizing') THEN 'review' ELSE 'changed' END WHERE state NOT IN ('review','expired','changed')");
  }
  const generation=g=>sha256(g.secret_hash);
  const accountRevision=id=>{
    const a=db.prepare('SELECT id,email,phone,password_hash FROM accounts WHERE id=?').get(id);
    const licences=db.prepare('SELECT * FROM licences WHERE account_id=? ORDER BY id').all(id);
    const routers=db.prepare('SELECT * FROM routers WHERE account_id=? ORDER BY id').all(id).map(identityRevision);
    return sha256(JSON.stringify([a,licences,routers]));
  };
  const get = id => db.prepare(`SELECT g.*,a.email AS current_email,a.disabled,a.activated_at FROM removal_grant g
    JOIN routers r ON r.id=g.router AND r.account_id=g.owner AND r.serial=g.serial
    AND r.public_key=g.pub AND r.router_token_hash=g.token_hash JOIN accounts a ON a.id=g.owner
    WHERE g.router=?`).get(id);
  function status(id) {
    const g=get(id);
    if (!g) return null;
    const now=Date.now();
    const expired=(g.expires<=now && ['armed','pending'].includes(g.state))||(g.state==='pending'&&now-g.touched>PENDING);
    return {state:expired?'expired':g.state,scope:g.scope,expires:g.expires,seen:g.seen&&now-g.seen<=FRESH?g.seen:null,touched:g.touched,generation:generation(g)};
  }
  function grant(id,owner,b) {
    const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=?').get(id,owner);
    if(!r || !r.serial || !r.public_key || r.serial!==b.serial || r.public_key!==b.key ||
       !r.router_token_hash || r.router_token_hash!==sha256(String(b.proof||''))) return false;
    if(['started','confirmed','review','finalizing'].includes(get(id)?.state)) return false;
    if(b.scope==='revoke') {
      if(b.only_if_secret_hash!==undefined && get(id)?.secret_hash!==b.only_if_secret_hash)return false;
      db.prepare('DELETE FROM removal_grant WHERE router=?').run(id);
      return true;
    }
    if(b.protocol!==2||!['account','router'].includes(b.scope) || !/^[0-9a-f]{64}$/.test(b.secret_hash||'')) return false;
    const now=Date.now();
    db.prepare(`INSERT OR REPLACE INTO removal_grant
      (router,owner,serial,pub,token_hash,secret_hash,scope,expires,state,touched,protocol)
      VALUES(?,?,?,?,?,?,?,?,'armed',?,2)`).run(id,owner,r.serial,r.public_key,r.router_token_hash,b.secret_hash,b.scope,now+7*86400000,now);
    return true;
  }
  function queue(id,actor,b) {
    const g=get(id);
    if(!g || g.protocol!==2 || b.generation!==generation(g) || b.serial!==g.serial || g.scope!==b.scope || b.owner!==g.owner) return false;
    if(b.cancel===true) {
      return db.prepare("UPDATE removal_grant SET state='armed',actor=NULL,email=NULL,touched=? WHERE router=? AND state='pending'").run(Date.now(),id).changes===1;
    }
    if(g.disabled||!g.activated_at||g.expires<=Date.now() || g.state!=='armed' || !g.seen||Date.now()-g.seen>FRESH) return false;
    if(g.scope==='account' && (b.email!==g.current_email || !single(g))) return false;
    db.prepare("UPDATE removal_grant SET state='pending',actor=?,email=?,touched=?,account_revision=? WHERE router=?")
      .run(actor,g.current_email,Date.now(),g.scope==='account'?accountRevision(g.owner):null,id);
    return true;
  }
  function single(g) {
    return db.prepare('SELECT COUNT(*) n FROM routers WHERE account_id=?').get(g.owner).n===1;
  }
  function accountStillMatches(g){return g.scope==='router'||(g.email===g.current_email&&single(g)&&g.account_revision===accountRevision(g.owner));}
  function valid(g) { return !g.disabled&&!!g.activated_at&&accountStillMatches(g); }
  function beat(id,secret,phase) {
    const g=get(id);
    if(!g || g.protocol!==2 || !secret || sha256(secret)!==g.secret_hash) return null;
    const now=Date.now();
    if(phase==='changed' && ['armed','pending'].includes(g.state)) {
      db.prepare("UPDATE removal_grant SET state='changed',touched=? WHERE router=?").run(now,id);
      return 'expired';
    }
    if(phase==='poll') {
      db.prepare('UPDATE removal_grant SET seen=? WHERE router=?').run(now,id);
      if(['expired','changed'].includes(g.state))return 'expired';
      if(['armed','pending'].includes(g.state)&&(now>=g.expires||g.disabled||!g.activated_at||(g.state==='pending'&&(now-g.touched>PENDING||!valid(g))))){
        db.prepare("UPDATE removal_grant SET state='expired',touched=? WHERE router=?").run(now,id);
        return 'expired';
      }
      if(g.state!=='pending') return 'idle';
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
    if(!g || g.protocol!==2 || g.state!=='confirmed') return null;
    if(!valid(g)){review(id);return null;}
    db.prepare("UPDATE removal_grant SET state='finalizing',touched=? WHERE router=?").run(Date.now(),id);
    return g;
  }
  function review(id) {
    db.prepare("UPDATE removal_grant SET state='review',touched=? WHERE router=?").run(Date.now(),id);
  }
  function stillFinalizing(g,allowDisabled=false){
    const now=get(g.router);
    return !!now&&now.state==='finalizing'&&now.protocol===2&&now.secret_hash===g.secret_hash&&(allowDisabled?accountStillMatches(now):valid(now));
  }
  function recoverInterrupted(){db.exec("UPDATE removal_grant SET state='review' WHERE state IN ('started','confirmed','finalizing')");}
  return {status,grant,queue,beat,claim,review,stillFinalizing,recoverInterrupted};
}
