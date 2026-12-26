import { isIP } from 'node:net';

export function clientAddress(req) {
  const peer=req.socket.remoteAddress??'unknown';
  // Only the local reverse proxy may supply the last hop.
  if (!['127.0.0.1','::1','::ffff:127.0.0.1'].includes(peer)) return peer;
  const forwarded=String(req.headers['x-forwarded-for']??'').split(',').at(-1).trim();
  return isIP(forwarded) ? forwarded : peer;
}

const retention=30*86400000;
export function accountControls(db,clock=Date.now) {
  db.exec(`CREATE TABLE IF NOT EXISTS account_trash(
    account INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    previous INTEGER NOT NULL, expires INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS account_locks(
    account INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    attempts TEXT NOT NULL, until_ms INTEGER NOT NULL);`);
  const trash=db.prepare('SELECT * FROM account_trash WHERE account=?');
  const lock=db.prepare('SELECT * FROM account_locks WHERE account=?');
  const unlock=db.prepare('DELETE FROM account_locks WHERE account=?');
  const protectedAccount=db.prepare(`SELECT EXISTS(SELECT 1 FROM routers WHERE account_id=:id)
    OR EXISTS(SELECT 1 FROM licences WHERE account_id=:id AND (status='active' OR pending_days>0))
    OR EXISTS(SELECT 1 FROM client_actions WHERE account_id=:id)
    OR EXISTS(SELECT 1 FROM account_cloud WHERE account=:id AND k!='settings') AS keep`);
  const protectedId=id=>!!protectedAccount.get({id}).keep;
  const purging=new Set();
  return {
    protectedId,
    until(id){return lock.get(id)?.until_ms||0},
    reset(id){unlock.run(id)},
    wrong(id){
      const now=clock(), state=lock.get(id);
      if(state?.until_ms>now)return state.until_ms;
      const hits=JSON.parse(state?.attempts??'[]').filter(t=>t>now-600000);
      hits.push(now);
      const until=hits.length>=5?now+1800000:0;
      db.prepare('INSERT OR REPLACE INTO account_locks VALUES(?,?,?)').run(id,JSON.stringify(until?[]:hits),until);
      return until;
    },
    trashed(id){return !!trash.get(id)},
    move(ids,restore,audit,individual=false){
      const expires=clock()+retention;
      db.exec('BEGIN IMMEDIATE');
      try{
        for(const id of ids){
          const row=db.prepare('SELECT disabled FROM accounts WHERE id=?').get(id);
          const old=trash.get(id);
          if(!row||purging.has(id)||(restore?!old:old||(!individual&&protectedId(id)))){
            db.exec('ROLLBACK');
            return false;
          }
          if(restore) db.prepare('DELETE FROM account_trash WHERE account=?').run(id);
          else {
            db.prepare('INSERT INTO account_trash VALUES(?,?,?)').run(id,row.disabled,expires);
            db.prepare('DELETE FROM devices WHERE account_id=?').run(id);
          }
          db.prepare('UPDATE accounts SET disabled=? WHERE id=?').run(restore?old.previous:1,id);
          audit(id,restore?'account.restore':'account.trash');
        }
        db.exec('COMMIT');
        return true;
      }catch(e){db.exec('ROLLBACK');throw e}
    },
    async sweep(purge){
      for(const {account:id} of db.prepare('SELECT account FROM account_trash WHERE expires<=?').all(clock())){
        if(purging.has(id)||!trash.get(id)||trash.get(id).expires>clock())continue;
        purging.add(id);
        try{await purge(id,'system:trash')}finally{purging.delete(id)}
      }
    }
  };
}
