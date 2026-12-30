import {identityRevision} from './router-lifecycle.js';
// Zero-day legacy trial = expired. Blank timestamps are only for unstarted grants.
export function issue(db,owner,days,plan='trial') {
  if(expiredAccount(db,owner)) db.prepare('DELETE FROM devices WHERE account_id=?').run(owner);
  const now=new Date().toISOString();
  const id=Number(db.prepare('INSERT INTO licences(account_id,plan,status,starts_at,expires_at,created_at,pending_days) VALUES(?,?,?,?,?,?,?)')
    .run(owner,plan,days?'pending':'active',days?'':now,days?'':now,now,days).lastInsertRowid);
  return {id,pending_days:days,expires_at:days?null:now};
}
export function extend(db,id,days) {
  const l=db.prepare('SELECT * FROM licences WHERE id=?').get(id);
  if(expiredAccount(db,l.account_id)) db.prepare('DELETE FROM devices WHERE account_id=?').run(l.account_id);
  if(l.status==='pending') {
    db.prepare("UPDATE licences SET plan=CASE WHEN plan='demo3' THEN 'paid' ELSE plan END,pending_days=pending_days+? WHERE id=?").run(days,id);
    return {id,serial:l.serial,pending_days:l.pending_days+days,expires_at:null};
  }
  const end=new Date(Math.max(Date.now(),Date.parse(l.expires_at))+days*86400000).toISOString();
  db.prepare("UPDATE licences SET plan=CASE WHEN plan='demo3' THEN 'paid' ELSE plan END,status='active',expires_at=? WHERE id=?").run(end,id);
  return {id,serial:l.serial,expires_at:end};
}
export function available(db,owner) {
  return db.prepare(`SELECT * FROM licences WHERE account_id=? AND serial IS NULL AND
    ((status='active' AND starts_at<=? AND starts_at<expires_at AND julianday(expires_at)+(CASE WHEN plan='demo3' THEN 0 ELSE 3 END)>julianday(?)) OR (status='pending' AND pending_days>0))
    ORDER BY CASE status WHEN 'active' THEN 0 ELSE 1 END,expires_at,id LIMIT 1`)
    .get(owner,new Date().toISOString(),new Date().toISOString());
}
// Both queries use the same account and licence aliases.
const eligibleSql = `a.disabled=0 AND a.activated_at IS NOT NULL AND
    ((l.status='pending' AND l.pending_days>0) OR
    (l.status='active' AND julianday(l.starts_at)<=julianday('now') AND julianday(l.expires_at)>julianday(l.starts_at) AND julianday(l.expires_at)+(CASE WHEN l.plan='demo3' THEN 0 ELSE 3 END)>julianday('now')))`;
export function eligible(db,r) {
  return db.prepare(`SELECT l.* FROM licences l JOIN accounts a ON a.id=l.account_id
    WHERE l.account_id=? AND l.serial=? AND ${eligibleSql}`).get(r.account_id,r.serial);
}

export function listRouters(db, accountId) {
  const rows = db.prepare(`
    SELECT r.id, r.account_id, r.router_token_hash, r.enroll_hash, r.name, r.serial, r.tunnel_ip, r.public_key, r.enrolled_at,
           r.last_seen, r.latency_ms, r.api_port, r.api_scheme,
           m.cpu, m.mem_free_kb, m.mem_total_kb, l.id AS licence_id,
           NULLIF(l.expires_at,'') AS licence_expires_at,
           CASE WHEN ${eligibleSql} THEN l.status ELSE 'expired' END AS licence_state
    FROM routers r JOIN accounts a ON a.id=r.account_id
    LEFT JOIN licences l ON l.account_id=r.account_id AND l.serial=r.serial
    LEFT JOIN metrics m ON m.id=(
      SELECT id FROM metrics WHERE router_id=r.id ORDER BY id DESC LIMIT 1
    )
    WHERE r.account_id=? ORDER BY r.id
  `).all(accountId);
  // Preserve the previous JSON shape for a router without a seat.
  for (const row of rows) {
    if (row.licence_id === null) delete row.licence_id;
    row.identity_revision=identityRevision(row);
    delete row.account_id; delete row.router_token_hash; delete row.enroll_hash;
  }
  return rows;
}
export function activate(db,r,now) {
  const l=eligible(db,r);
  if(!l) throw Error('licence no longer available');
  if(l.status==='pending') db.prepare("UPDATE licences SET status='active',starts_at=?,expires_at=?,pending_days=0 WHERE id=? AND status='pending'")
    .run(now,new Date(Date.parse(now)+l.pending_days*86400000).toISOString(),l.id);
}

export const GRACE_MS=72*3600000;
export function deadline(lic) {
  const end=Date.parse(lic.expires_at);
  return lic.status==='active' && Date.parse(lic.starts_at)<end ? end+(lic.plan==='demo3'?0:GRACE_MS) : 0;
}
// Derived suspension preserves manual owner blocks. A renewal automatically lifts only the expired state.
export function expiredAccount(db,id,now=Date.now()){
  const rows=db.prepare('SELECT plan,status,starts_at,expires_at,pending_days FROM licences WHERE account_id=?').all(id);
  return rows.some(l=>deadline(l)>0) && !rows.some(l=>deadline(l)>now || (l.status==='pending' && l.pending_days>0));
}
export function expireSessions(db) {
  db.prepare(`DELETE FROM devices WHERE account_id IN (
    SELECT account_id FROM licences GROUP BY account_id
    HAVING MAX(CASE WHEN status='active' AND julianday(expires_at)>julianday(starts_at) THEN julianday(expires_at)+(CASE WHEN plan='demo3' THEN 0 ELSE 3 END) END)<=julianday('now')
       AND MAX(CASE WHEN status='pending' AND pending_days>0 THEN 1 ELSE 0 END)=0)`).run();
}
