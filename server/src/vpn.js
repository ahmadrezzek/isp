/**
 * Who may use the phone VPN, and keeping the hub in step with that.
 *
 * A phone may be on the hub only while its current device session is valid and its account is entitled: not disabled, and holding an active licence that has
 * not expired. When the account stops being entitled the phone's WireGuard peer is removed from the hub; when it is
 * entitled again the peer is put back with the same address, so the app does not have to do anything.
 *
 * With WG_FIREWALL=1 the server also writes, in the hub's "aramtek-vpn" chain, one accept rule for each phone and
 * each router of the SAME account, and no others. Together with the hub's own rule that drops traffic going from the
 * VPN interface back out of it (deploy/hub-firewall.rsc), a phone can reach its owner's routers and nothing else.
 *
 * The database is the truth. `sync(accountId)` makes the hub match it and is safe to repeat; `sweep()` finds
 * accounts whose state has changed (an expired licence, a changed router list) and syncs only those, so a quiet
 * system makes no calls to the hub. `reconcile()` runs once at start-up and rewrites everything.
 */
import { validKey } from './ubuntu.js';
import { nowIso, tunnelIpFor } from './util.js';

const FIRST_INDEX = 2; // index 1 would be the hub's own address
const LAST_INDEX = 251;

export function createVpnAccess(db, cfg, wg, log = console) {
  const queues = new Map(); // accountId -> promise: one change at a time per account
  const pending = new Set();
  let timer = null;
  let sweeping = false;

  const audit = (accountId, action, detail) =>
    db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), accountId, 'system', action, detail ?? null);

  /** Not disabled, activated, and holding an active licence that has not run out. */
  function entitled(accountId) {
    const a = db.prepare('SELECT disabled, activated_at FROM accounts WHERE id = ?').get(accountId);
    if (!a || a.disabled || !a.activated_at) return false;
    return !!db.prepare("SELECT 1 FROM licences WHERE account_id = ? AND status = 'active' AND julianday(starts_at)<=julianday('now') AND julianday(expires_at)>julianday(starts_at) AND julianday(expires_at)+(CASE WHEN plan='demo3' THEN 0 ELSE 3 END)>julianday('now') LIMIT 1").get(accountId);
  }

  const routerAddresses = (accountId) =>
    db.prepare("SELECT r.tunnel_ip FROM routers r JOIN licences l ON r.account_id=l.account_id AND r.serial=l.serial WHERE r.account_id=? AND l.status='active' AND julianday(l.starts_at)<=julianday('now') AND julianday(l.expires_at)>julianday(l.starts_at) AND julianday(l.expires_at)+(CASE WHEN l.plan='demo3' THEN 0 ELSE 3 END)>julianday('now') ORDER BY r.id").all(accountId).map((r) => r.tunnel_ip);

  /** The lowest free phone address, or null when the range is full. Never reuses an address that is in use. */
  function allocate() {
    const used = new Set(db.prepare('SELECT tunnel_ip FROM vpn_peers').all().map((r) => r.tunnel_ip));
    for (let i = FIRST_INDEX; i <= LAST_INDEX; i++) {
      const ip = tunnelIpFor(cfg.vpnBase, i);
      if (!used.has(ip)) return ip;
    }
    return null;
  }

  const comment = (accountId, email) => `phone ${email ?? accountId}`;

  /** Runs `fn` after any earlier change for the same account has finished. */
  function queued(accountId, fn) {
    const run = (queues.get(accountId) ?? Promise.resolve()).catch(() => {}).then(fn);
    queues.set(accountId, run);
    run.finally(() => { if (queues.get(accountId) === run) queues.delete(accountId); }).catch(() => {});
    return run;
  }

  async function syncNow(accountId, { force = false } = {}) {
    const ok = entitled(accountId);
    const email = db.prepare('SELECT email FROM accounts WHERE id = ?').get(accountId)?.email;
    const routers = ok ? routerAddresses(accountId) : [];
    const sig = routers.join(',');
    const peers = db.prepare('SELECT p.*, EXISTS(SELECT 1 FROM vpn_bound_peers b WHERE b.id=p.id) AS bound FROM vpn_peers p WHERE account_id = ? ORDER BY id').all(accountId);
    if (cfg.wgAdapter==='ubuntu') {
      try { await wg.sync(); return {entitled:ok,phones:peers.length,failures:0}; }
      catch { return {entitled:ok,phones:peers.length,failures:1}; }
    }
    let failures = 0;
    for (const p of peers) {
      const allowed = ok && !!p.bound;
      try {
        if (allowed) {
          if (force || !p.on_hub) {
            await wg.addPeer({ publicKey: p.public_key, tunnelIp: p.tunnel_ip, comment: comment(accountId, email) });
            db.prepare('UPDATE vpn_peers SET on_hub = 1 WHERE id = ?').run(p.id);
            if (!p.on_hub) audit(accountId, 'vpn.grant', p.tunnel_ip);
          }
          if (cfg.wgFirewall && (force || p.access_sig !== sig)) {
            await wg.setAccess({ from: p.tunnel_ip, to: routers });
            db.prepare('UPDATE vpn_peers SET access_sig = ? WHERE id = ?').run(sig, p.id);
          }
        } else {
          // Take the firewall rules away first, so that if removing the peer fails the phone still reaches nothing.
          if (cfg.wgFirewall && (force || !p.bound || p.access_sig !== '')) {
            await wg.setAccess({ from: p.tunnel_ip, to: [] });
            db.prepare("UPDATE vpn_peers SET access_sig = '' WHERE id = ?").run(p.id);
          }
          if (force || !p.bound || p.on_hub) {
            await wg.removePeer({ publicKey: p.public_key });
            db.prepare('UPDATE vpn_peers SET on_hub = 0 WHERE id = ?').run(p.id);
            if (p.on_hub) audit(accountId, 'vpn.revoke', p.tunnel_ip);
          }
          if (!p.bound) db.prepare('DELETE FROM vpn_peers WHERE id=? AND id NOT IN (SELECT id FROM vpn_bound_peers)').run(p.id);
        }
      } catch (e) {
        failures++;
        // Leave the state as it was, so the next sweep tries again. A failed removal is retried every sweep.
        if (allowed && force) db.prepare('UPDATE vpn_peers SET on_hub = 0, access_sig = NULL WHERE id = ?').run(p.id);
        if (!allowed && force) db.prepare('UPDATE vpn_peers SET on_hub = 1, access_sig = NULL WHERE id = ?').run(p.id);
        log.error?.(`vpn: could not update the hub for phone ${p.tunnel_ip} (account ${accountId}): ${e.message}`);
      }
    }
    return { entitled: ok, phones: peers.length, failures };
  }

  const sync = (accountId, opts) => queued(accountId, () => syncNow(accountId, opts));

  /** Start a sync in the background (for request handlers). Use idle() to wait for them in tests. */
  function syncSoon(accountId) {
    const p = sync(accountId).catch((e) => log.error?.(`vpn: sync failed for account ${accountId}: ${e.message}`));
    pending.add(p);
    p.finally(() => pending.delete(p));
    return p;
  }
  const idle = async () => { while (pending.size) await Promise.all([...pending]); };

  /**
   * Takes every phone of an account off the hub for good, because the account is being deleted: the firewall rules
   * first, then the peer, then the row. A phone that could not be removed stays in the table (and the account stays
   * disabled), so the next sweep keeps trying.
   */
  async function purgeNow(accountId) {
    const peers = db.prepare('SELECT * FROM vpn_peers WHERE account_id = ?').all(accountId);
    let failures = 0;
    for (const p of peers) {
      try {
        if (cfg.wgFirewall) await wg.setAccess({ from: p.tunnel_ip, to: [] });
        await wg.removePeer({ publicKey: p.public_key });
        db.prepare('DELETE FROM vpn_peers WHERE id = ?').run(p.id);
      } catch (e) {
        failures++;
        log.error?.(`vpn: could not remove phone ${p.tunnel_ip} of account ${accountId} from the hub: ${e.message}`);
      }
    }
    return { phones: peers.length, failures };
  }
  const purge = (accountId) => queued(accountId, () => purgeNow(accountId));

  /** Register exactly one peer per authenticated device session. */
  function register(account, publicKey, device) {
    return queued(account.id, () => registerNow(account, publicKey, device));
  }

  function currentDevice(account, device) {
    return !!device && !!db.prepare('SELECT 1 FROM devices WHERE id=? AND account_id=? AND token_hash=?')
      .get(device.id, account.id, device.token_hash);
  }

  // Do not enqueue sync again inside the account queue. Recheck a device after asynchronous hub
  // operations so a concurrent logout or token rotation cannot complete a stale registration.
  async function registerNow(account, publicKey, device) {
    if (!currentDevice(account, device)) return {status:401,error:'device session revoked'};
    if (!validKey(publicKey) || publicKey===cfg.wgServerPublicKey) return {status:400,error:'invalid key'};
    if (db.prepare('SELECT 1 FROM routers WHERE public_key=? UNION SELECT 1 FROM wg_blocked WHERE pub=?').get(publicKey,publicKey))
      return {status:403,error:'key unavailable'};
    if (!entitled(account.id)) return { status: 403, error: 'no active licence for this account' };

    const existing = db.prepare('SELECT p.*, EXISTS(SELECT 1 FROM vpn_bound_peers b WHERE b.id=p.id) AS bound FROM vpn_peers p WHERE public_key=?').get(publicKey);
    if (existing && (existing.account_id!==account.id || (existing.bound && existing.device_id!==device.id)))
      return {status:409,error:'key already registered'};

    // A lost/replaced key must be removed from the hub before its address can be reassigned.
    const old=db.prepare('SELECT * FROM vpn_peers WHERE device_id=? AND public_key<>?').get(device.id, publicKey);
    if(old) {
      db.prepare('UPDATE vpn_peers SET session_hash=NULL WHERE id=?').run(old.id);
      await syncNow(account.id);
      if(db.prepare('SELECT 1 FROM vpn_peers WHERE id=?').get(old.id))
        return {status:502,error:'could not remove the previous phone key, try again'};
    }
    if (!currentDevice(account,device)) return {status:401,error:'device session revoked'};
    if (!entitled(account.id)) return {status:403,error:'no active licence for this account'};

    if(db.prepare('SELECT 1 FROM routers WHERE public_key=? UNION SELECT 1 FROM wg_blocked WHERE pub=?').get(publicKey,publicKey))return {status:403,error:'key unavailable'};
    // Re-read after an awaited sync: it may have removed an unbound legacy row.
    const prior=db.prepare('SELECT p.*, EXISTS(SELECT 1 FROM vpn_bound_peers b WHERE b.id=p.id) AS bound FROM vpn_peers p WHERE public_key=?').get(publicKey);
    if(prior && (prior.account_id!==account.id || (prior.bound && prior.device_id!==device.id)))
      return {status:409,error:'key already registered'};
    let tunnelIp=prior?.tunnel_ip;
    if(prior) {
      db.prepare('UPDATE vpn_peers SET device_id=?,session_hash=? WHERE id=?').run(device.id,device.token_hash,prior.id);
    } else {
      tunnelIp=allocate();
      if(!tunnelIp) return {status:503,error:'no VPN addresses left'};
      db.prepare('INSERT INTO vpn_peers (account_id,public_key,tunnel_ip,created_at,on_hub,access_sig,device_id,session_hash) VALUES (?,?,?,?,0,NULL,?,?)')
        .run(account.id,publicKey,tunnelIp,nowIso(),device.id,device.token_hash);
    }
    const result=await syncNow(account.id);
    if (!currentDevice(account,device)) {
      await syncNow(account.id);
      return {status:401,error:'device session revoked'};
    }
    if (!entitled(account.id)) {
      await syncNow(account.id);
      return {status:403,error:'no active licence for this account'};
    }
    const peer=db.prepare('SELECT * FROM vpn_bound_peers WHERE public_key=? AND device_id=?').get(publicKey,device.id);
    if(!peer?.on_hub || result.failures) {
      // An add could have reached the hub before a failed response. Keep its reservation until
      // removal is confirmed; a failed hub response can never free an address still in use.
      if(!prior && !peer?.on_hub) {
        db.prepare('UPDATE vpn_peers SET session_hash=NULL,on_hub=1,access_sig=NULL WHERE public_key=?').run(publicKey);
        await syncNow(account.id);
      }
      return {status:502,error:'could not register the phone with the hub, try again'};
    }
    if(!prior) audit(account.id,'vpn.register',tunnelIp);
    return {status:200,tunnelIp};
  }

  /** Looks for accounts whose phones are not in the state they should be, and syncs only those. */
  async function sweep() {
    if (sweeping) return { synced: 0 };
    sweeping = true;
    try {
      const accounts = db.prepare('SELECT DISTINCT account_id FROM vpn_peers').all().map((r) => r.account_id);
      let synced = 0;
      for (const accountId of accounts) {
        const ok = entitled(accountId);
        const sig = ok ? routerAddresses(accountId).join(',') : '';
        const peers = db.prepare('SELECT p.on_hub,p.access_sig,EXISTS(SELECT 1 FROM vpn_bound_peers b WHERE b.id=p.id) AS bound FROM vpn_peers p WHERE account_id=?').all(accountId);
        const stale = peers.some((p) => !p.bound || (ok !== !!p.on_hub) || (cfg.wgFirewall && p.access_sig !== sig));
        if (!stale) continue;
        synced++;
        await sync(accountId).catch((e) => log.error?.(`vpn: sync failed for account ${accountId}: ${e.message}`));
      }
      return { synced };
    } finally { sweeping = false; }
  }

  /** Rewrites the hub from the database, for every account with a phone. Run once when the server starts. */
  async function reconcile() {
    const accounts = db.prepare('SELECT DISTINCT account_id FROM vpn_peers').all().map((r) => r.account_id);
    let failures = 0;
    for (const accountId of accounts) failures += (await sync(accountId, { force: true })).failures;
    return { accounts: accounts.length, failures };
  }

  function start() {
    if (cfg.wgAdapter==='ubuntu') return; // UbuntuAdapter owns the global timer.
    if (timer) return;
    reconcile().catch((e) => log.error?.(`vpn: start-up reconcile failed: ${e.message}`));
    timer = setInterval(() => { sweep().catch((e) => log.error?.(`vpn: sweep failed: ${e.message}`)); }, cfg.vpnSweepSeconds * 1000);
    timer.unref();
  }
  function stop() { if (timer) clearInterval(timer); timer = null; }

  return { entitled, allocate, register, purge, sync, syncSoon, sweep, reconcile, start, stop, idle };
}
