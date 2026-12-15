// Adds and removes WireGuard peers on the MikroTik that sits in front of the server.
import { request } from 'node:https';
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

/** RouterOS 7 REST: /interface/wireguard/peers. Uses a limited user, kept in the environment. */
export class RouterOsAdapter {
  constructor(cfg) { this.cfg = cfg; }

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
    if (secure) {
      // The MikroTik has a self-signed certificate. When its fingerprint is given, only that certificate is accepted.
      opts.rejectUnauthorized = false;
      const want = this.cfg.wgRouterosFingerprint.replace(/:/g, '').toLowerCase();
      if (want) opts.checkServerIdentity = (_h, cert) => (cert.fingerprint256.replace(/:/g, '').toLowerCase() === want ? undefined : new Error('certificate fingerprint mismatch'));
    }
    return new Promise((resolve, reject) => {
      const req = (secure ? request : httpRequest)(opts, (res) => {
        let data = '';
        res.on('data', (c) => (data += c));
        res.on('end', () => {
          if (res.statusCode >= 200 && res.statusCode < 300) resolve(data ? JSON.parse(data) : null);
          else reject(new Error(`RouterOS ${res.statusCode}: ${data.slice(0, 200)}`));
        });
      });
      req.on('timeout', () => req.destroy(new Error('RouterOS timeout')));
      req.on('error', reject);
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
