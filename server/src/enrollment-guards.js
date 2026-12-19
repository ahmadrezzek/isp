// Store only a digest of the public TLS fingerprint. Never accept router credentials here.
import {sha256} from './util.js';

export function enrollmentGuards(db){
  db.exec(`
    CREATE TABLE IF NOT EXISTS router_tls_binding(
      router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE,
      digest TEXT NOT NULL UNIQUE, stamp INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS router_sync(
      router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE,
      binding TEXT NOT NULL, payload TEXT NOT NULL, revision TEXT NOT NULL);
    CREATE TRIGGER IF NOT EXISTS sync_reset AFTER UPDATE OF password_hash,email ON accounts
      WHEN NEW.password_hash<>OLD.password_hash OR NEW.email<>OLD.email
      BEGIN DELETE FROM router_sync WHERE router IN (SELECT id FROM routers WHERE account_id=NEW.id); END;
  `);
  return {
    check(account,id,b){
      if(typeof b?.fingerprint!=='string'||!/^[0-9a-f]{64}$/.test(b.fingerprint)||
        typeof b.key!=='string'||(!b.key&&b.checkOnly!==true)||b.key.length>100)return 400;
      const router=db.prepare('SELECT public_key FROM routers WHERE id=? AND account_id=?').get(id,account);
      if(!router)return 404;
      if((router.public_key??'')!==b.key)return 409;
      const digest=sha256(b.fingerprint);
      const prior=db.prepare('SELECT router,digest FROM router_tls_binding WHERE router=? OR digest=?').all(id,digest);
      if(prior.some(r=>r.router!==id||r.digest!==digest))return 409;
      if(!prior.length&&b.checkOnly!==true)db.prepare('INSERT INTO router_tls_binding VALUES(?,?,?)').run(id,digest,Date.now());
      return 200;
    }
  };
}
