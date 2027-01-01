import {createHash} from 'node:crypto';

// Immutable imports. Only year/month, status, and the USD amounts already present
// on partial payments are accepted. Never store a router comment or a PPP password.
function validHistory(value, year) {
  if (typeof value !== 'string' || !value.length || value.length > 4096) return false;
  let last = 0;
  for (const field of value.split(';')) {
    const m = /^([0-9]{4})-(0[1-9]|1[0-2])=(P|U|([0-9]{1,15}(?:\.[0-9]{1,6})?)\/([0-9]{1,15}(?:\.[0-9]{1,6})?))$/.exec(field);
    if (!m || Number(m[1]) < 1 || Number(m[1]) >= year) return false;
    const period = Number(m[1]+m[2]);
    if (period <= last) return false;
    last = period;
    if (m[4] && !(Number(m[4]) > Number(m[5]) && Number(m[5]) > 0)) return false;
  }
  return true;
}

export function billingArchive(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS billing_archives (
    account INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    router INTEGER NOT NULL, serial TEXT NOT NULL, ref TEXT NOT NULL,
    subject TEXT NOT NULL, history TEXT NOT NULL, created TEXT NOT NULL,
    PRIMARY KEY (account, router, serial, ref))`);
  const owner = db.prepare('SELECT serial FROM routers WHERE id=? AND account_id=?');
  const get = db.prepare('SELECT ref,subject,history FROM billing_archives WHERE account=? AND router=? AND serial=? AND ref=?');
  const insert = db.prepare(`INSERT INTO billing_archives(account,router,serial,ref,subject,history,created)
    VALUES(?,?,?,?,?,?,?) ON CONFLICT(account,router,serial,ref) DO NOTHING`);
  const count = db.prepare('SELECT COUNT(*) AS n FROM billing_archives WHERE account=? AND router=?');
  return (account, router, body, now = new Date()) => {
    const serial = owner.get(router,account)?.serial;
    if (!serial || typeof body?.serial!=='string' || body.serial!==serial) return null;
    const scope = [account,router,serial];
    const keys = Object.keys(body).sort().join(',');
    if (keys==='refs,serial' && Array.isArray(body.refs) && body.refs.length>0 && body.refs.length<=100 &&
        body.refs.every(ref=>typeof ref==='string' && /^[0-9a-f]{32}$/.test(ref))) {
      return {records:[...new Set(body.refs)].map(ref=>get.get(...scope,ref)).filter(Boolean)};
    }
    // Permit the new year when the first local timezone has reached January.
    const year = new Date(now.getTime()+14*3600000).getUTCFullYear();
    if (keys!=='history,serial,subject' || typeof body.subject!=='string' ||
        !/^[0-9a-f]{32}$/.test(body.subject) || !validHistory(body.history,year)) return null;
    const ref = createHash('sha256').update(body.subject+'\n'+body.history).digest('hex').slice(0,32);
    if (!get.get(...scope,ref)) {
      if (count.get(account,router).n>=100000) return null;
      insert.run(...scope,ref,body.subject,body.history,now.toISOString());
    }
    const saved = get.get(...scope,ref);
    return saved?.subject===body.subject && saved.history===body.history ? {ref} : null;
  };
}
