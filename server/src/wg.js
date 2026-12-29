// Adds and removes WireGuard peers on the MikroTik that sits in front of the server.
import { request, Agent } from 'node:https';
import { connect as tlsConnect } from 'node:tls';
import { isIP } from 'node:net';
import { request as httpRequest } from 'node:http';

/** "none": only remembers the calls. For development and tests. */
export class NoneAdapter {
  constructor() { this.peers = new Map(); this.access = new Map(); }
  async addPeer({ publicKey, tunnelIp, comment }) { this.peers.set(publicKey, { tunnelIp, comment }); }
  async removePeer({ publicKey }) { this.peers.delete(publicKey); }
  /** `from` (a phone's tunnel address) may reach exactly the addresses in `to`. An empty list removes it. */
  async setAccess({ from, to }) { if (to.length) this.access.set(from, new Set(to)); else this.access.delete(from); }
}

// Rules the server writes in the hub's firewall carry this comment prefix, so it only ever touches its own.
export const ACCESS_CHAIN = 'aramtek-vpn';
export const ACCESS_TAG = 'aramtek-vpn:';

const HUB_TIMEOUT=8000;
const MAX_HUB_RESPONSE=16*1024*1024;
const fingerprint = s => String(s??'').replace(/:/g,'').toLowerCase();
function privateHost(host) {
  if(isIP(host)!==4)return false;
  const [a,b]=host.split('.').map(Number);
  return a===10 || a===127 || (a===172 && b>=16 && b<=31) || (a===192 && b===168);
}

/** Hand the HTTP client a socket only AFTER the certificate has been verified. Node's
 * checkServerIdentity callback is not called for a self-signed certificate that failed CA validation. */
class PinnedAgent extends Agent {
  constructor(pin) { super({keepAlive:false,maxCachedSessions:0}); this.pin=pin; }
  createConnection(options, callback) {
    const {path:_,...tlsOptions}=options;
    const socket=tlsConnect({...tlsOptions,rejectUnauthorized:false});
    let done=false;
    const fail=err=>{
      if(done)return;
      done=true; clearTimeout(timer); socket.destroy(); callback(err);
    };
    const timer=setTimeout(()=>fail(new Error('RouterOS TLS timeout')),HUB_TIMEOUT);
    socket.once('error',fail);
    socket.once('secureConnect',()=>{
      if(done)return;
      const cert=socket.getPeerCertificate();
      const now=Date.now();
      if(fingerprint(cert?.fingerprint256)!==this.pin) return fail(new Error('RouterOS certificate fingerprint mismatch'));
      if(!(Date.parse(cert.valid_from)<=now && now<=Date.parse(cert.valid_to))) return fail(new Error('RouterOS certificate expired or not yet valid'));
      done=true; clearTimeout(timer); socket.removeListener('error',fail); callback(null,socket);
    });
    // Do not return the socket synchronously: Agent waits for our callback before HTTP writes.
  }
}

/** RouterOS 7 REST: /interface/wireguard/peers. Uses a limited user, kept in the environment. */
export class RouterOsAdapter {
  constructor(cfg) {
    const endpoint=new URL(cfg.wgRouterosUrl);
    if(endpoint.username || endpoint.password || endpoint.search || endpoint.hash || !['https:','http:'].includes(endpoint.protocol))
      throw Error('Invalid RouterOS hub URL');
    if(endpoint.protocol==='http:' && !(cfg.wgRouterosAllowHttp===true && privateHost(endpoint.hostname)))
      throw Error('RouterOS HTTP requires explicit permission and a private IPv4 address');
    const pin=fingerprint(cfg.wgRouterosFingerprint);
    if(pin && !/^[0-9a-f]{64}$/.test(pin))throw Error('Invalid RouterOS SHA-256 certificate fingerprint');
    if(pin && endpoint.protocol!=='https:')throw Error('RouterOS certificate fingerprint requires HTTPS');
    this.cfg = cfg; this.pin=pin;
  }

  #call(method, path, body) {
    const u = new URL(this.cfg.wgRouterosUrl + '/rest' + path);
    const secure = u.protocol === 'https:';
    const payload = body ? JSON.stringify(body) : undefined;
    const opts = {
      method, hostname: u.hostname, port: u.port || (secure ? 443 : 80), path: u.pathname + u.search, timeout: 8000,
      headers: {
        Authorization: 'Basic ' + Buffer.from(`${this.cfg.wgRouterosUser}:${this.cfg.wgRouterosPassword}`).toString('base64'),
        ...(payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {}),
      },
    };
    const agent=secure && this.pin ? new PinnedAgent(this.pin) : undefined;
    // Without a configured pin, normal CA + hostname verification remains mandatory.
    if(agent)opts.agent=agent;
    else if(secure)opts.rejectUnauthorized=true;
    return new Promise((resolve, reject) => {
      let timer, settled=false;
      const finish=(err,value)=>{if(settled)return;settled=true;clearTimeout(timer);agent?.destroy();err?reject(err):resolve(value);};
      const req = (secure ? request : httpRequest)(opts, (res) => {
        const chunks=[]; let size=0;
        res.on('data', c=>{
          size+=c.length;
          if(size>MAX_HUB_RESPONSE) {req.destroy(new Error('RouterOS response too large'));return;}
          chunks.push(c);
        });
        res.on('error',e=>finish(e));
        res.on('end', () => {
          const data=Buffer.concat(chunks).toString('utf8');
          if(res.statusCode<200||res.statusCode>=300)return finish(new Error(`RouterOS ${res.statusCode}: ${data.slice(0,200)}`));
          try {finish(null,data?JSON.parse(data):null);}
          catch {finish(new Error('RouterOS returned invalid JSON'));}
        });
      });
      timer=setTimeout(()=>req.destroy(new Error('RouterOS deadline exceeded')),2*HUB_TIMEOUT);
      req.on('timeout', () => req.destroy(new Error('RouterOS timeout')));
      req.on('error', e=>finish(e));
      if (payload) req.write(payload);
      req.end();
    });
  }

  /** Adds the peer, or corrects it when it is already there, so calling it twice is safe. */
  async addPeer({ publicKey, tunnelIp, comment }) {
    const body = { 'allowed-address': `${tunnelIp}/32`, comment };
    const found = await this.#call('GET', `/interface/wireguard/peers?public-key=${encodeURIComponent(publicKey)}`);
    if (found?.length) {
      await this.#call('PATCH', `/interface/wireguard/peers/${encodeURIComponent(found[0]['.id'])}`, body);
      return;
    }
    await this.#call('PUT', '/interface/wireguard/peers', { interface: this.cfg.wgInterface, 'public-key': publicKey, ...body });
  }

  async removePeer({ publicKey }) {
    const found = await this.#call('GET', `/interface/wireguard/peers?public-key=${encodeURIComponent(publicKey)}`);
    for (const p of found ?? []) await this.#call('DELETE', `/interface/wireguard/peers/${encodeURIComponent(p['.id'])}`);
  }

  /**
   * Makes the hub's "aramtek-vpn" chain allow `from` to reach exactly the addresses in `to`: one accept rule per
   * pair, appended after anything the chain already holds. Rules of other phones, and rules this server did not
   * write, are left alone. The hub's own forward rules decide what happens to traffic no rule here accepts.
   */
  async setAccess({ from, to }) {
    const prefix = `${ACCESS_TAG}${from}>`;
    const rules = (await this.#call('GET', `/ip/firewall/filter?chain=${ACCESS_CHAIN}`)) ?? [];
    const mine = rules.filter((r) => typeof r.comment === 'string' && r.comment.startsWith(prefix));
    const want = new Set(to);
    const kept = new Set();
    for (const r of mine) {
      const dst = r.comment.slice(prefix.length);
      if (want.has(dst) && !kept.has(dst)) kept.add(dst); // keep one rule per pair
      else await this.#call('DELETE', `/ip/firewall/filter/${encodeURIComponent(r['.id'])}`);
    }
    for (const dst of want) {
      if (kept.has(dst)) continue;
      await this.#call('PUT', '/ip/firewall/filter', {
        chain: ACCESS_CHAIN, action: 'accept', 'src-address': from, 'dst-address': dst, comment: `${prefix}${dst}`,
      });
    }
  }
}

import { UbuntuAdapter } from './ubuntu.js';
export function createAdapter(cfg, db) {
  if (cfg.wgAdapter === 'ubuntu') return new UbuntuAdapter(cfg, db);
  if (cfg.wgAdapter && !['none','routeros'].includes(cfg.wgAdapter)) throw Error('Unknown WG_ADAPTER');
  return cfg.wgAdapter === 'routeros' ? new RouterOsAdapter(cfg) : new NoneAdapter();
}
