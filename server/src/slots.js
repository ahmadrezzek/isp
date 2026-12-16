// Zero-day legacy trial = expired. Blank timestamps are only for unstarted grants.
export function issue(db,owner,days,plan='trial') {
  const now=new Date().toISOString();
  const id=Number(db.prepare('INSERT INTO licences(account_id,plan,status,starts_at,expires_at,created_at,pending_days) VALUES(?,?,?,?,?,?,?)')
    .run(owner,plan,days?'pending':'active',days?'':now,days?'':now,now,days).lastInsertRowid);
  return {id,pending_days:days,expires_at:days?null:now};
}
export function extend(db,id,days) {
  const l=db.prepare('SELECT * FROM licences WHERE id=?').get(id);
  if(l.status==='pending') {
    db.prepare('UPDATE licences SET pending_days=pending_days+? WHERE id=?').run(days,id);
    return {id,serial:l.serial,pending_days:l.pending_days+days,expires_at:null};
  }
  const end=new Date(Math.max(Date.now(),Date.parse(l.expires_at))+days*86400000).toISOString();
  db.prepare("UPDATE licences SET status='active',expires_at=? WHERE id=?").run(end,id);
  return {id,serial:l.serial,expires_at:end};
}
export function available(db,owner) {
  return db.prepare(`SELECT * FROM licences WHERE account_id=? AND serial IS NULL AND
    ((status='active' AND starts_at<=? AND expires_at>?) OR (status='pending' AND pending_days>0))
    ORDER BY CASE status WHEN 'active' THEN 0 ELSE 1 END,expires_at,id LIMIT 1`)
    .get(owner,new Date().toISOString(),new Date().toISOString());
}
export function eligible(db,r) {
  return db.prepare(`SELECT l.* FROM licences l JOIN accounts a ON a.id=l.account_id
    WHERE l.account_id=? AND l.serial=? AND a.disabled=0 AND a.activated_at IS NOT NULL AND
    ((l.status='pending' AND l.pending_days>0) OR
    (l.status='active' AND julianday(l.starts_at)<=julianday('now') AND julianday(l.expires_at)>julianday('now')))`).get(r.account_id,r.serial);
}
export function activate(db,r,now) {
  const l=eligible(db,r);
  if(!l) throw Error('licence no longer available');
  if(l.status==='pending') db.prepare("UPDATE licences SET status='active',starts_at=?,expires_at=?,pending_days=0 WHERE id=? AND status='pending'")
    .run(now,new Date(Date.parse(now)+l.pending_days*86400000).toISOString(),l.id);
}
