// A precondition for destructive operations, not a credential. Never expose the
// enrollment or heartbeat token hashes themselves in list or owner responses.
import {sha256} from './util.js';
export function identityRevision(r) {
  return sha256(JSON.stringify([r.id,r.account_id,r.serial??null,r.public_key??null,
    r.router_token_hash??null,r.enroll_hash??null]));
}
export function currentRouter(db,r) {
  const current=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=?').get(r.id,r.account_id);
  return !!current && identityRevision(current)===identityRevision(r);
}
export function routerRevision(db,id) {
  const row=db.prepare('SELECT * FROM routers WHERE id=?').get(id);
  return row ? identityRevision(row) : null;
}
