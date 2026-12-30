import { createConnection } from 'node:net';

export function validKey(key) {
  return typeof key === 'string' && /^[A-Za-z0-9+/]{43}=$/.test(key)
    && Buffer.from(key,'base64').toString('base64') === key && Buffer.from(key,'base64').some(Boolean);
}

// One statement gives a consistent view, including licence expiry during quiet periods.
export function desired(db) {
  return db.prepare(`
    WITH eligible AS (
      SELECT a.id AS owner, l.serial FROM accounts a JOIN licences l ON a.id=l.account_id
      WHERE a.disabled=0 AND a.activated_at IS NOT NULL AND l.status='active'
        AND julianday(l.starts_at)<=julianday('now') AND julianday(l.expires_at)>julianday(l.starts_at) AND julianday(l.expires_at)+(CASE WHEN l.plan='demo3' THEN 0 ELSE 3 END)>julianday('now')
    ), peers AS (
      SELECT account_id owner, 'router' role, tunnel_ip ip, public_key pub FROM routers r
      WHERE EXISTS (SELECT 1 FROM eligible e WHERE e.owner=r.account_id AND e.serial=r.serial)
      UNION ALL
      SELECT account_id,'phone',tunnel_ip,public_key FROM vpn_bound_peers WHERE account_id IN (SELECT owner FROM eligible)
    )
    SELECT * FROM peers WHERE pub IS NOT NULL AND pub NOT IN (SELECT pub FROM wg_blocked) ORDER BY ip
  `).all();
}

function send(peers) {
  return new Promise((resolve,reject)=>{
    const s=createConnection('/run/aram-wg/control');
    let reply='';
    s.setTimeout(12000,()=>s.destroy(new Error('WireGuard helper timeout')));
    s.on('connect',()=>s.write(JSON.stringify(peers)+'\n'));
    s.on('data',b=>{reply+=b;});
    s.on('error',reject);
    s.on('end',()=>reply==='ok\n'?resolve():reject(new Error('WireGuard sync failed, see aram-wg journal')));
  });
}

export class UbuntuAdapter {
  constructor(cfg,db,apply=send) {
    if (!db || cfg.wgInterface!=='wg-isp'||cfg.tunnelBase!=='10.99.0.0'||cfg.vpnBase!=='10.99.200.0'
        ||cfg.wgServerAddress!=='10.99.0.1'||!validKey(cfg.wgServerPublicKey)) throw Error('Invalid Ubuntu hub settings');
    this.db=db;
    this.apply=apply;
    this.tail=Promise.resolve();
  }
  sync(edit=x=>x) {
    const task=this.tail.then(async()=>{
      // Snapshot invalid rows before applying. Only reclaim an address after confirmed removal;
      // recheck its binding because a fresh authenticated registration may have occurred meanwhile.
      const revoked=this.db.prepare('SELECT id FROM vpn_peers WHERE id NOT IN (SELECT id FROM vpn_bound_peers)').all();
      const rows=edit(desired(this.db));
      await this.apply(rows);
      const active=new Set(rows.filter(r=>r.role==='phone').map(r=>r.pub));
      const set=this.db.prepare('UPDATE vpn_peers SET on_hub=? WHERE public_key=?');
      for (const p of this.db.prepare('SELECT public_key,on_hub FROM vpn_peers').all()) {
        if (!!p.on_hub!==active.has(p.public_key)) set.run(Number(active.has(p.public_key)),p.public_key);
      }
      const reclaim=this.db.prepare('DELETE FROM vpn_peers WHERE id=? AND on_hub=0 AND id NOT IN (SELECT id FROM vpn_bound_peers)');
      for(const p of revoked) reclaim.run(p.id);
    });
    this.tail=task.catch(()=>{});
    return task;
  }
  addPeer({publicKey,tunnelIp,provision}) {
    return this.sync(rows=>{
      if(provision) {
        const r=this.db.prepare(`SELECT r.account_id owner FROM routers r JOIN licences l ON l.account_id=r.account_id AND l.serial=r.serial
          JOIN accounts a ON a.id=r.account_id WHERE r.id=? AND r.public_key=? AND r.tunnel_ip=? AND a.disabled=0
          AND a.activated_at IS NOT NULL AND l.status='pending' AND l.pending_days>0 AND r.enroll_hash IS NOT NULL
          AND r.public_key NOT IN (SELECT pub FROM wg_blocked)`).get(provision,publicKey,tunnelIp);
        if(r) rows.push({owner:r.owner,role:'router',ip:tunnelIp,pub:publicKey});
      }
      if (!rows.some(r=>r.pub===publicKey&&r.ip===tunnelIp)) throw Error('Peer inactive or blocked');
      return rows;
    });
  }
  removePeer({publicKey}) {return this.sync(rows=>rows.filter(r=>r.pub!==publicKey));}
  // The helper derives all permitted pairs from owner IDs. Callers cannot grant arbitrary targets.
  setAccess() {return this.sync();}
  start() {
    if (this.timer) return;
    // Never enqueue a second periodic sync while the previous one is waiting.
    // Explicit add/remove requests still use the ordered queue.
    const tick=async()=>{
      if (this.refreshing) return;
      this.refreshing=true;
      try { await this.sync(); }
      catch (e) { console.error('Ubuntu WireGuard:',e.message); }
      finally { this.refreshing=false; }
    };
    this.timer=setInterval(tick,5000);
    this.timer.unref();
    void tick();
  }
  stop() {
    clearInterval(this.timer);
    this.timer=null;
  }
}
