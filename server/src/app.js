/**
 * HTTP application: routes, middleware, all endpoints.
 * Returns a node:http server instance (not yet listening).
 *
 * Endpoints
 * ---------
 * POST /auth/register          – create account + trial licence
 * POST /auth/login             – return a device token
 * DELETE /auth/device          – revoke the calling device token
 * GET  /account                – account + licence info
 * GET  /routers                – list routers owned by this account
 * POST /routers                – add a router (reserve a tunnel slot)
 * GET  /routers/:id            – get one router (no secret fields)
 * DELETE /routers/:id          – remove a router and its WireGuard peer
 * POST /routers/:id/enroll     – start enrollment (get token + WireGuard config)
 * POST /routers/:id/ping       – router sends a heartbeat (authenticated by enroll token)
 * GET  /admin/accounts         – list all accounts [adminKey]
 * GET  /health                 – liveness probe (no auth)
 */

import { createServer } from 'node:http';
import { loadSigningKeys, signLicence, verifyLicence } from './licence.js';
import { hashPassword, verifyPassword, sha256, token, nowIso, normalizeEmail, normalizePhone, cleanName, Limiter, encrypt, decrypt, tunnelIpFor } from './util.js';

// ---- tiny helpers -------------------------------------------------------------------

const json = (res, status, body) => {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) });
  res.end(payload);
};
const ok = (res, body) => json(res, 200, body);
const err = (res, status, msg) => json(res, status, { error: msg });

function readBody(req, maxBytes = 65536) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (c) => { total += c.length; if (total > maxBytes) reject(new Error('body too large')); else chunks.push(c); });
    req.on('end', () => { try { resolve(JSON.parse(Buffer.concat(chunks).toString())); } catch { resolve({}); } });
    req.on('error', reject);
  });
}

// Split "GET /routers/5/enroll" into { method, parts: ['routers','5','enroll'] }.
function parse(req) {
  const url = new URL(req.url, 'http://x');
  const parts = url.pathname.replace(/^\/|\/$/g, '').split('/').filter(Boolean);
  return { method: req.method, parts };
}

// ---- auth middleware ----------------------------------------------------------------

/**
 * Authenticate by Bearer token. Returns the device row or null.
 * Also populates req.account with the full accounts row.
 */
function authenticate(req, db) {
  const auth = req.headers['authorization'] ?? '';
  if (!auth.startsWith('Bearer ')) return null;
  const raw = auth.slice(7).trim();
  const h = sha256(raw);
  const device = db.prepare('SELECT * FROM devices WHERE token_hash = ?').get(h);
  if (!device) return null;
  const account = db.prepare('SELECT * FROM accounts WHERE id = ?').get(device.account_id);
  if (!account || account.disabled) return null;
  // Update last_seen asynchronously (best effort).
  db.prepare('UPDATE devices SET last_seen = ? WHERE id = ?').run(nowIso(), device.id);
  req.device = device;
  req.account = account;
  return device;
}

// ---- tunnel IP allocation ----------------------------------------------------------

function nextTunnelIndex(db) {
  // Index 1 (10.99.0.1) is the hub's own address on the CCR, so routers start at 2.
  const used = new Set(db.prepare('SELECT tunnel_index FROM routers').all().map((r) => r.tunnel_index));
  for (let i = 2; i < 65535; i++) if (!used.has(i)) return i;
  throw new Error('tunnel space exhausted');
}

// ---- public WireGuard config block -------------------------------------------------

function wgClientConfig(router, cfg) {
  return [
    '[Interface]',
    `PrivateKey = <ROUTER_PRIVATE_KEY>`,
    `Address = ${router.tunnel_ip}/32`,
    '',
    '[Peer]',
    `PublicKey = ${cfg.wgServerPublicKey}`,
    `Endpoint = ${cfg.wgEndpoint}:${cfg.wgPort}`,
    `AllowedIPs = ${cfg.wgServerAddress}/32`,
    'PersistentKeepalive = 25',
  ].join('\n');
}

// ---- application factory -----------------------------------------------------------

export function createApp(db, cfg, wgAdapter) {
  const keys = loadSigningKeys(cfg.licenceKeyPath);
  // Rate limiters are per app instance, so each server (and each test server) keeps its own counts.
  const loginLimiter = new Limiter(cfg.loginPerMinute, 60_000);

  async function handle(req, res) {
    const ip = req.socket.remoteAddress ?? 'unknown';

    try {
      const { method, parts } = parse(req);

      // ---- health -------------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'health') {
        return ok(res, { status: 'ok', ts: nowIso() });
      }

      // ---- admin: create a client account (the owner of the app creates accounts) -----
      if (method === 'POST' && parts[0] === 'admin' && parts[1] === 'accounts' && parts.length === 2) {
        const key = (req.headers['x-admin-key'] ?? '').trim();
        if (!cfg.adminKey || key !== cfg.adminKey) return err(res, 403, 'forbidden');
        const body = await readBody(req);
        const email = normalizeEmail(body.email);
        const phone = normalizePhone(body.phone);
        const fullName = cleanName(body.full_name ?? '', 80);
        const networkName = cleanName(body.network_name ?? '', 80);
        const pass = String(body.password ?? '');
        const trialDays = Number.isInteger(body.trial_days) && body.trial_days >= 0 ? body.trial_days : cfg.trialDays;
        if (!email) return err(res, 400, 'invalid email');
        if (!phone) return err(res, 400, 'invalid phone (include country code, no leading zero)');
        if (!fullName) return err(res, 400, 'full_name is required');
        if (!networkName) return err(res, 400, 'network_name is required');
        if (pass.length < cfg.minPassword) return err(res, 400, `password must be at least ${cfg.minPassword} characters`);
        const existing = db.prepare('SELECT id FROM accounts WHERE email = ? OR phone = ?').get(email, phone);
        if (existing) return err(res, 409, 'email or phone already registered');
        const now = nowIso();
        const expiresAt = new Date(Date.now() + trialDays * 86400_000).toISOString();
        const result = db.prepare(
          'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at) VALUES (?, ?, ?, ?, ?, ?)',
        ).run(email, phone, hashPassword(pass), fullName, networkName, now);
        const accountId = Number(result.lastInsertRowid);
        db.prepare(
          `INSERT INTO licenses (account_id, plan, status, max_routers, max_subscribers, starts_at, expires_at)
           VALUES (?, 'trial', 'active', ?, 50, ?, ?)`,
        ).run(accountId, cfg.trialMaxRouters, now, expiresAt);
        db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)')
          .run(now, accountId, 'owner', 'account.create', networkName);
        return ok(res, { id: accountId, message: 'account created', trial_expires_at: expiresAt });
      }

      // ---- login -------------------------------------------------------------------
      if (method === 'POST' && parts[0] === 'auth' && parts[1] === 'login') {
        if (loginLimiter.blocked(ip)) return err(res, 429, 'too many login attempts');
        const body = await readBody(req);
        const email = normalizeEmail(body.email);
        const clientId = cleanName(body.client_id ?? 'unknown', 60);
        const deviceName = cleanName(body.device_name ?? 'unknown', 60);
        const pass = String(body.password ?? '');
        if (!email) { loginLimiter.hit(ip); return err(res, 400, 'invalid email'); }
        const account = db.prepare('SELECT * FROM accounts WHERE email = ?').get(email);
        // Always verify to avoid timing oracle.
        const hash = account?.password_hash ?? hashPassword('dummy');
        const ok_ = verifyPassword(pass, hash);
        if (!account || !ok_) { loginLimiter.hit(ip); return err(res, 401, 'invalid credentials'); }
        if (account.disabled) return err(res, 403, 'account disabled');
        // Check device cap.
        const deviceCount = db.prepare('SELECT COUNT(*) AS n FROM devices WHERE account_id = ?').get(account.id).n;
        const existing = db.prepare('SELECT * FROM devices WHERE account_id = ? AND client_id = ?').get(account.id, clientId);
        if (!existing && deviceCount >= cfg.maxDevices) return err(res, 403, `device limit reached (${cfg.maxDevices})`);
        loginLimiter.clear(ip);
        const raw = token();
        const h = sha256(raw);
        const now = nowIso();
        if (existing) {
          db.prepare('UPDATE devices SET token_hash = ?, name = ?, last_seen = ? WHERE id = ?').run(h, deviceName, now, existing.id);
        } else {
          db.prepare('INSERT INTO devices (account_id, client_id, name, token_hash, created_at, last_seen) VALUES (?, ?, ?, ?, ?, ?)').run(account.id, clientId, deviceName, h, now, now);
        }
        db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(now, account.id, email, 'login', deviceName);
        return ok(res, { token: raw });
      }

      // ---- revoke device -----------------------------------------------------------
      if (method === 'DELETE' && parts[0] === 'auth' && parts[1] === 'device') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        db.prepare('DELETE FROM devices WHERE id = ?').run(req.device.id);
        return ok(res, { message: 'device revoked' });
      }

      // ---- account info ------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'account') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const lic = db.prepare('SELECT * FROM licenses WHERE account_id = ?').get(req.account.id);
        const devices = db.prepare('SELECT client_id, name, last_seen FROM devices WHERE account_id = ?').all(req.account.id);
        return ok(res, {
          email: req.account.email,
          phone: req.account.phone,
          created_at: req.account.created_at,
          licence: lic ? { plan: lic.plan, status: lic.status, expires_at: lic.expires_at, max_routers: lic.max_routers } : null,
          devices,
        });
      }

      // ---- list routers ------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'routers' && parts.length === 1) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const routers = db.prepare(`
          SELECT id, name, tunnel_ip, public_key, enrolled_at, last_seen, latency_ms, api_port, api_scheme
          FROM routers WHERE account_id = ?
        `).all(req.account.id);
        return ok(res, routers);
      }

      // ---- add router --------------------------------------------------------------
      if (method === 'POST' && parts[0] === 'routers' && parts.length === 1) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const lic = db.prepare('SELECT * FROM licenses WHERE account_id = ?').get(req.account.id);
        if (!lic || lic.status !== 'active') return err(res, 403, 'no active licence');
        if (new Date(lic.expires_at) < new Date()) return err(res, 403, 'licence expired');
        const routerCount = db.prepare('SELECT COUNT(*) AS n FROM routers WHERE account_id = ?').get(req.account.id).n;
        if (routerCount >= lic.max_routers) return err(res, 403, `router limit reached (${lic.max_routers})`);
        const body = await readBody(req);
        const name = cleanName(body.name ?? 'Router', 60);
        const index = nextTunnelIndex(db);
        const tunnelIp = tunnelIpFor(cfg.tunnelBase, index);
        const now = nowIso();
        const result = db.prepare(`
          INSERT INTO routers (account_id, name, tunnel_index, tunnel_ip, created_at)
          VALUES (?, ?, ?, ?, ?)
        `).run(req.account.id, name, index, tunnelIp, now);
        const id = result.lastInsertRowid;
        db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(now, req.account.id, req.account.email, 'router.add', name);
        return json(res, 201, { id, name, tunnel_ip: tunnelIp });
      }

      // ---- single-router endpoints: GET /routers/:id  DELETE /routers/:id  POST /routers/:id/enroll  POST /routers/:id/ping
      if (parts[0] === 'routers' && parts.length >= 2) {
        const routerId = Number(parts[1]);
        if (!Number.isInteger(routerId) || routerId < 1) return err(res, 400, 'invalid router id');

        // GET /routers/:id
        if (method === 'GET' && parts.length === 2) {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare(`
            SELECT id, name, tunnel_ip, public_key, enrolled_at, last_seen, latency_ms, api_port, api_scheme, created_at
            FROM routers WHERE id = ? AND account_id = ?
          `).get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          return ok(res, router);
        }

        // DELETE /routers/:id
        if (method === 'DELETE' && parts.length === 2) {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          if (router.public_key) {
            try { await wgAdapter.removePeer({ publicKey: router.public_key }); } catch (e) { /* log but don't block */ }
          }
          db.prepare('DELETE FROM routers WHERE id = ?').run(routerId);
          db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), req.account.id, req.account.email, 'router.remove', router.name);
          return ok(res, { message: 'router removed' });
        }

        // POST /routers/:id/enroll — returns a one-time enrollment token and WireGuard client config.
        if (method === 'POST' && parts[2] === 'enroll') {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          const raw = token(32);
          const h = sha256(raw);
          const expires = new Date(Date.now() + cfg.enrollTokenHours * 3600_000).toISOString();
          db.prepare('UPDATE routers SET enroll_hash = ?, enroll_expires = ? WHERE id = ?').run(h, expires, routerId);
          db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), req.account.id, req.account.email, 'router.enroll_start', router.name);
          const wgConfig = cfg.wgServerPublicKey ? wgClientConfig(router, cfg) : null;
          return ok(res, { enroll_token: raw, expires_at: expires, wg_config: wgConfig, tunnel_ip: router.tunnel_ip });
        }

        // POST /routers/:id/ping — the router's heartbeat. Authenticated by enroll token (Authorization: Bearer <enroll_token>).
        if (method === 'POST' && parts[2] === 'ping') {
          const auth = req.headers['authorization'] ?? '';
          if (!auth.startsWith('Bearer ')) return err(res, 401, 'unauthorised');
          const raw = auth.slice(7).trim();
          const h = sha256(raw);
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND enroll_hash = ?').get(routerId, h);
          if (!router) return err(res, 401, 'invalid enroll token');
          if (router.enroll_expires && new Date(router.enroll_expires) < new Date()) return err(res, 401, 'enroll token expired');
          const body = await readBody(req);
          const publicKey = cleanName(body.public_key ?? '', 100);
          const latency = typeof body.latency_ms === 'number' ? Math.round(body.latency_ms) : null;
          const now = nowIso();
          const firstPing = !router.enrolled_at;
          const updates = { last_seen: now, latency_ms: latency };
          if (publicKey && !router.public_key) {
            updates.public_key = publicKey;
            updates.enrolled_at = now;
            try {
              await wgAdapter.addPeer({ publicKey, tunnelIp: router.tunnel_ip, comment: `isp-router-${router.id}` });
            } catch (e) {
              return err(res, 502, `wg peer registration failed: ${e.message}`);
            }
          }
          db.prepare(`
            UPDATE routers SET last_seen = ?, latency_ms = ?,
              ${updates.public_key ? 'public_key = ?, enrolled_at = ?,' : ''}
              id = id
            WHERE id = ?
          `).run(
            updates.last_seen, updates.latency_ms,
            ...(updates.public_key ? [updates.public_key, updates.enrolled_at] : []),
            router.id
          );
          if (firstPing) {
            db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(now, router.account_id, `router:${router.id}`, 'router.enrolled', router.name);
          }
          db.prepare('INSERT INTO metrics (router_id, at, online, latency_ms) VALUES (?, ?, ?, ?)').run(router.id, now, 1, latency);
          return ok(res, { message: 'ok', tunnel_ip: router.tunnel_ip });
        }
      }

      // ---- licence: public key for the app -----------------------------------------
      if (method === 'GET' && parts[0] === 'licence' && parts[1] === 'public-key') {
        return ok(res, { public_key: keys.publicKey.export({ type: 'spki', format: 'pem' }) });
      }

      // ---- licence: signed token for the signed-in device --------------------------
      if (method === 'GET' && parts[0] === 'licence' && parts[1] === 'token') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const lic = db.prepare(
          "SELECT * FROM licenses WHERE account_id = ? AND status = 'active'",
        ).get(req.account.id);
        if (!lic) return err(res, 403, 'no active licence');
        const now = Date.now();
        const expires = Date.parse(lic.expires_at);
        if (now >= expires) return err(res, 403, 'licence expired');
        // The app must come back online before offline_until. The grace period is set by graceDays.
        const offlineUntil = Math.min(now + cfg.graceDays * 86_400_000, expires);
        const token = signLicence({
          v: 1,
          account_id: req.account.id,
          plan: lic.plan,
          max_routers: lic.max_routers,
          licence_expires_at: lic.expires_at,
          issued_at: new Date(now).toISOString(),
          offline_until: new Date(offlineUntil).toISOString(),
        }, keys.privateKey);
        return ok(res, { token, offline_until: new Date(offlineUntil).toISOString() });
      }

      // ---- admin: extend the latest licence of an account --------------------------
      if (method === 'POST' && parts[0] === 'admin' && parts[1] === 'accounts' && parts[3] === 'extend' && parts.length === 4) {
        const key = (req.headers['x-admin-key'] ?? '').trim();
        if (!cfg.adminKey || key !== cfg.adminKey) return err(res, 403, 'forbidden');
        const accountId = Number(parts[2]);
        const body = await readBody(req);
        const days = Number(body.days);
        if (!Number.isInteger(days) || days <= 0 || days > 3650) return err(res, 400, 'days must be an integer from 1 to 3650');
        const lic = db.prepare('SELECT * FROM licenses WHERE account_id = ?').get(accountId);
        if (!lic) return err(res, 404, 'no licence for this account');
        const base = Math.max(Date.now(), Date.parse(lic.expires_at));
        const newExpiry = new Date(base + days * 86_400_000).toISOString();
        db.prepare("UPDATE licenses SET expires_at = ?, status = 'active' WHERE account_id = ?").run(newExpiry, accountId);
        db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)')
          .run(nowIso(), accountId, 'owner', 'licence.extend', String(days));
        return ok(res, { account_id: accountId, expires_at: newExpiry });
      }

      // ---- admin: list accounts ----------------------------------------------------
      if (method === 'GET' && parts[0] === 'admin' && parts[1] === 'accounts') {
        const key = (req.headers['x-admin-key'] ?? '').trim();
        if (!cfg.adminKey || key !== cfg.adminKey) return err(res, 403, 'forbidden');
        const accounts = db.prepare(`
          SELECT a.id, a.email, a.phone, a.created_at, a.disabled,
                 l.plan, l.status, l.expires_at, l.max_routers
          FROM accounts a LEFT JOIN licenses l ON l.account_id = a.id
          ORDER BY a.id DESC LIMIT 200
        `).all();
        return ok(res, accounts);
      }

      return err(res, 404, 'not found');
    } catch (e) {
      if (e.message === 'body too large') return err(res, 413, 'body too large');
      if (process.env.DEBUG_ERRORS) console.error(e);
      return err(res, 500, 'internal error');
    }
  }

  return createServer(handle);
}
