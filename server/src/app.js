import {identityRevision,currentRouter,routerRevision} from './router-lifecycle.js';
import {RequestError,readJsonObject} from './request-auth.js';
import {accountControls,clientAddress} from './account-controls.js';
import * as slots from './slots.js';
import { trafficStore } from './traffic.js';
/**
 * HTTP application: routes, middleware, all endpoints.
 * Returns a node:http server instance (not yet listening).
 *
 * Endpoints
 * ---------
 * POST /auth/login                      – return a device token
 * DELETE /auth/device                   – revoke the calling device token
 * GET  /account                         – account + its licences
 * POST /account/actions                 – the app reports what the client did (batch, idempotent) [device token]
 * GET  /account/actions                 – those actions back, newest first, paged with ?before= [device token]
 * GET  /licence/public-key              – Ed25519 public key that verifies licence tokens
 * GET  /licence/tokens                  – one signed token per active licence [device token]
 * GET  /routers                         – list routers owned by this account
 * POST /routers                         – add a router by its serial (must hold a licence for it)
 * POST /routers/:id/replace             – a failed router is replaced by a new serial; the licence moves
 * GET  /routers/:id                     – get one router (no secret fields)
 * DELETE /routers/:id                   – remove a router and its WireGuard peer
 * POST /routers/:id/enroll              – start enrollment (get token + WireGuard config)
 * POST /routers/:id/ping                – router heartbeat (authenticated by enroll token)
 * POST /admin/accounts                  – create a client account [admin key]
 * GET  /admin/accounts                  – list accounts with licence counts [admin key]
 * POST /admin/accounts/:id/licences     – add a licence for one router serial [admin key]
 * POST /admin/licences/:id/extend       – extend one licence after payment [admin key]
 * GET  /health                          – liveness probe (no auth)
 * PUT  /routers/:id/backups             – the router uploads an export (router token); see router-backups.js
 * POST /routers/:id/backups/part        – the same, in pieces (what the router's scheduler does: fetch cannot upload files)
 * GET  /routers/:id/backups[/diff|/:id] – list, compare and download exports (own router only)
 * GET  /download/app.apk                – the live app release (Range supported); see releases.js
 * GET  /download/latest.json            – version, size and SHA-256 of the live release
 */

import { validKey } from './ubuntu.js';
import { createServer } from 'node:http';
import { enrollmentGuards } from './enrollment-guards.js';
import { render as renderEnrollment } from './script-editor.js';
import { createVersions } from './script-versions.js';
import { createHmac, sign, timingSafeEqual } from 'node:crypto';
import { loadSigningKeys, signLicence } from './licence.js';
import { hashPassword, verifyPassword, DUMMY_HASH, sha256, token, nowIso, normalizeEmail, normalizePhone, cleanName, Limiter, tunnelIpFor } from './util.js';
import { createOwnerRoutes } from './owner.js';
import { createWebRoutes } from './web.js';
import { createVpnAccess } from './vpn.js';
import { loginFailures } from './login-failures.js';
import { createSetupCenter } from './setup-center.js';
import { createAnalytics } from './analytics.js';
import { createReleases } from './releases.js';
import {pushService} from './push.js';
import { createRouterBackups } from './router-backups.js';
import { createClientActions, ActionError } from './client-actions.js';
import { removals } from './removal.js';
import { buildEnrollScript, schedulerSpecs } from './routeros-script.js';

// ---- tiny helpers -------------------------------------------------------------------

const json = (res, status, body) => {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) });
  res.end(payload);
};
const ok = (res, body) => json(res, 200, body);
const err = (res, status, msg) => json(res, status, { error: msg });

// Split "GET /routers/5/enroll" into { method, parts: ['routers','5','enroll'] }.
function parse(req) {
  const url = new URL(req.url, 'http://x');
  const parts = url.pathname.replace(/^\/|\/$/g, '').split('/').filter(Boolean);
  return { method: req.method, parts };
}

// Router and licence serials: 6 to 32 letters or digits, stored upper-case.
function normaliseSerial(v) {
  const s = String(v ?? '').trim().toUpperCase();
  return /^[A-Z0-9]{6,32}$/.test(s) ? s : null;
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
  if(!raw||raw.length>256)return null;
  const h = sha256(raw);
  const device = db.prepare('SELECT * FROM devices WHERE token_hash = ?').get(h);
  if (!device) return null;
  const account = db.prepare('SELECT * FROM accounts WHERE id = ?').get(device.account_id);
  if (!account || account.disabled || !account.activated_at) return null;
  if(slots.expiredAccount(db,account.id)){
    db.prepare('DELETE FROM devices WHERE account_id=?').run(account.id);
    return null;
  }
  // The first authenticated call acknowledges receipt of the activation response.
  db.prepare('DELETE FROM activation_wait WHERE issued_hash=?').run(h);
  // Upgrade an authenticated installation in place, without touching other sessions.
  const key=req.headers['x-aram-phone'];
  if(/^at1_[a-f0-9]{48}$/.test(key) && !device.client_id.startsWith('at1_')) {
    db.prepare('UPDATE OR IGNORE devices SET client_id=? WHERE id=?').run(key,device.id);
  }
  // Update last_seen (best effort).
  db.prepare('UPDATE devices SET last_seen = ? WHERE id = ?').run(nowIso(), device.id);
  req.device = device;
  req.account = account;
  return device;
}

// ---- tunnel IP allocation ----------------------------------------------------------

function nextTunnelIndex(db) {
  // Index 1 (10.99.0.1) is the hub's own address on the CCR, so routers start at 2.
  const used = new Set(db.prepare('SELECT tunnel_index FROM routers').all().map((r) => r.tunnel_index));
  for (let i = 2; i < 65535; i++) if ((i < 51200 || i >= 51456) && !used.has(i)) return i;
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

import {paymentLedger} from './payment-ledger.js';
import {billingArchive} from "./billing-archive.js";
import {initCloud, cloud, observeLogin} from './account-cloud.js';
export function createApp(db, cfg, wgAdapter) {
  initCloud(db);
  const billing = billingArchive(db);
  const payments = paymentLedger(db);
  const controls=accountControls(db);
  const changingRouters = new Set();
  const traffic = trafficStore(db);
  const keys = loadSigningKeys(cfg.licenceKeyPath);
  // Rate limiters are per app instance, so each server (and each test server) keeps its own counts.
  const loginLimiter = new Limiter(cfg.loginPerMinute, 60_000);
  const signupLimiter=new Limiter(cfg.loginPerMinute,60000);
  const activationLimiter=new Limiter(Math.max(120,cfg.loginPerMinute),60_000);
  const versions=createVersions(db);
  const guards=enrollmentGuards(db);
  const setupCenter=createSetupCenter(db);
  const analytics = createAnalytics(db);
  const releases = createReleases(db, cfg, analytics);
  const clientActions = createClientActions(db, cfg);
  const routerBackups = createRouterBackups(db, cfg, { clientActions, changingRouters });
  const vpnAccess = createVpnAccess(db, cfg, wgAdapter);
  const removal = removals(db);
  removal.recoverInterrupted();
  const push=pushService(db,cfg,releases.active);
  const failedLogins=loginFailures(db);
  const ownerRoutes = createOwnerRoutes(db, cfg, wgAdapter, { releases, routerBackups, vpnAccess, clientActions, removal, push, analytics, setupCenter, versions, failedLogins, controls, changingRouters, forgetTraffic:traffic.forget });
  const webRoutes = createWebRoutes(db, cfg, releases, analytics);

  // Constant-time check of the owner's admin key.
  const adminAuthorised = (req) => {
    const got = Buffer.from(String(req.headers['x-admin-key'] ?? '').trim());
    const want = Buffer.from(String(cfg.adminKey ?? ''));
    return want.length > 0 && got.length === want.length && timingSafeEqual(got, want);
  };

  const audit = (accountId, actor, action, detail) =>
    db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)')
      .run(nowIso(), accountId, actor, action, detail);

  function issueWait(id, clientId) {
    const ticket = token();
    db.prepare('DELETE FROM activation_wait WHERE expires<=?').run(Date.now());
    db.prepare('INSERT OR REPLACE INTO activation_wait(account_id,digest,client_id,expires) VALUES(?,?,?,?)')
      .run(id, sha256(ticket), clientId, Date.now() + 72 * 3600000);
    return { pending: true, activation_ticket: ticket };
  }

  // No await between validating a ticket and issuing the device session.
  function finishLogin(res, account, clientId, deviceName, legacyId, denied, ip, passwordLogin, recoveryToken = null) {
    if(slots.expiredAccount(db,account.id)) return denied(403,'licence expired','expired');
    // Check device cap.
    const deviceCount = db.prepare('SELECT COUNT(*) AS n FROM devices WHERE account_id = ?').get(account.id).n;
    const limit=account.device_limit??cfg.maxDevices;
    const lookup=db.prepare('SELECT * FROM devices WHERE account_id=? AND client_id=?');
    let existing=lookup.get(account.id,clientId);
    if(!existing && /^at1_[a-f0-9]{48}$/.test(clientId) && /^[a-f0-9-]{36}$/.test(legacyId)){
      existing=lookup.get(account.id,legacyId);
    }
    if (!existing && deviceCount >= limit) return denied(403,`device limit reached (${limit})`,"devices");
    if (passwordLogin) loginLimiter.clear(ip);
    const raw = recoveryToken ?? token();
    const h = sha256(raw);
    const now = nowIso();
    if (existing) {
      db.prepare('UPDATE devices SET token_hash = ?, name = ?, last_seen = ?, client_id=? WHERE id = ?').run(h, deviceName, now, clientId, existing.id);
      if(existing.token_hash!==h) vpnAccess.syncSoon(account.id);
    } else {
      db.prepare('INSERT INTO devices (account_id, client_id, name, token_hash, created_at, last_seen) VALUES (?, ?, ?, ?, ?, ?)').run(account.id, clientId, deviceName, h, now, now);
    }
    if (recoveryToken) {
      db.prepare(`UPDATE activation_wait SET issued_hash=?, expires=min(expires,?)
        WHERE account_id=? AND client_id=?`).run(h,Date.now()+600000,account.id,clientId);
    } else {
      db.prepare('DELETE FROM activation_wait WHERE account_id=? AND client_id=?').run(account.id,clientId);
    }
    audit(account.id, account.email, 'login', deviceName);
    return ok(res, { token: raw });
  }

  function currentDevice(req) {
    const device=req.device;
    if(!device)return false;
    return !!db.prepare(`SELECT 1 FROM devices d JOIN accounts a ON a.id=d.account_id
      WHERE d.id=? AND d.account_id=? AND d.token_hash=? AND a.disabled=0 AND a.activated_at IS NOT NULL`)
      .get(device.id,req.account.id,device.token_hash) && !slots.expiredAccount(db,req.account.id);
  }
  async function readBody(req,maxBytes=65536) {
    const body=await readJsonObject(req,maxBytes);
    if(req.device && !currentDevice(req))throw new RequestError(401,'device session revoked');
    return body;
  }

  async function handle(req, res) {
    const ip = clientAddress(req);

    try {
      const { method, parts } = parse(req);
      if(req.headers.authorization || req.headers['x-admin-key'] || ['auth','owner','admin'].includes(parts[0]))res.setHeader('Cache-Control','private, no-store');

      // ---- health -------------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'health') {
        try {
          db.prepare('SELECT id FROM routers LIMIT 1').get();
          return ok(res, { status: 'ok', database:'ok', ts: nowIso() });
        } catch { return err(res,503,'database unavailable'); }
      }

      // ---- app download: /download/app.apk and /download/latest.json (see releases.js) ---
      if (await releases.handleDownload(req, res, parts, method)) return;

      // ---- public website: public information and guide (see web.js) ---
      if (await webRoutes(req, res, parts, method)) return;

      // ---- owner panel (own login with password + TOTP; see owner.js) --------------
      if (await ownerRoutes(req, res, parts, method)) return;

      // ---- admin: create a client account (no licence yet) --------------------------
      if (method === 'POST' && parts[0] === 'admin' && parts[1] === 'accounts' && parts.length === 2) {
        if (!adminAuthorised(req)) return err(res, 403, 'forbidden');
        const body = await readBody(req);
        const email = normalizeEmail(body.email);
        const phone = normalizePhone(body.phone);
        const fullName = cleanName(body.full_name ?? '', 80);
        const networkName = cleanName(body.network_name ?? '', 80);
        const pass = String(body.password ?? '');
        if (!email) return err(res, 400, 'invalid email');
        if (!phone) return err(res, 400, 'invalid phone (include country code, no leading zero)');
        if (!fullName) return err(res, 400, 'full_name is required');
        if (!networkName) return err(res, 400, 'network_name is required');
        if (pass.length < cfg.minPassword) return err(res, 400, `password must be at least ${cfg.minPassword} characters`);
        if (db.prepare('SELECT id FROM accounts WHERE email = ? OR phone = ?').get(email, phone)) {
          return err(res, 409, 'email or phone already registered');
        }
        const now = nowIso();
        const accountId = Number(db.prepare(
          'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
        ).run(email, phone, hashPassword(pass), fullName, networkName, now, now).lastInsertRowid);
        audit(accountId, 'owner', 'account.create', networkName);
        return ok(res, { id: accountId, message: 'account created' });
      }

      // ---- admin: list accounts with their licence counts ---------------------------
      if (method === 'GET' && parts[0] === 'admin' && parts[1] === 'accounts' && parts.length === 2) {
        if (!adminAuthorised(req)) return err(res, 403, 'forbidden');
        const accounts = db.prepare(`
          SELECT a.id, a.email, a.phone, a.full_name, a.network_name, a.created_at, a.disabled,
                 COUNT(l.id) AS licences,
                 SUM(CASE WHEN l.status = 'active' AND l.expires_at > ? THEN 1 ELSE 0 END) AS active_licences
          FROM accounts a LEFT JOIN licences l ON l.account_id = a.id
          GROUP BY a.id ORDER BY a.id DESC LIMIT 200
        `).all(nowIso());
        return ok(res, accounts);
      }

      // ---- admin: add a licence to an account (no serial: it authorises one router, whichever ----
      // ---- serial the client later adds from the app) -------------------------------------------
      if (method === 'POST' && parts[0] === 'admin' && parts[1] === 'accounts' && parts[3] === 'licences' && parts.length === 4) {
        if (!adminAuthorised(req)) return err(res, 403, 'forbidden');
        const accountId = Number(parts[2]);
        if (!db.prepare('SELECT id FROM accounts WHERE id = ?').get(accountId)) return err(res, 404, 'account not found');
        const body = await readBody(req);
        const plan = body.plan==='trial'?'demo3':cleanName(body.plan ?? 'paid', 20);
        const days=plan==='demo3'?cfg.trialDays:Number(body.days??30);
        if (!Number.isInteger(days) || days < 0 || days > 3650) return err(res, 400, 'days must be an integer from 0 to 3650');
        if(plan==='demo3'&&!db.prepare('INSERT OR IGNORE INTO demo_used VALUES(?)').run(accountId).changes)return err(res,409,'trial already used');
        const issued=slots.issue(db,accountId,days,plan);
        audit(accountId, 'owner', 'licence.create', `+${days}d`);
        vpnAccess.syncSoon(accountId);
        return ok(res, issued);
      }

      // ---- admin: extend one licence after payment ----------------------------------
      if (method === 'POST' && parts[0] === 'admin' && parts[1] === 'licences' && parts[3] === 'extend' && parts.length === 4) {
        if (!adminAuthorised(req)) return err(res, 403, 'forbidden');
        const lic = db.prepare('SELECT * FROM licences WHERE id = ?').get(Number(parts[2]));
        if (!lic) return err(res, 404, 'licence not found');
        const body = await readBody(req);
        const days = Number(body.days);
        if (!Number.isInteger(days) || days <= 0 || days > 3650) return err(res, 400, 'days must be an integer from 1 to 3650');
        const extended=slots.extend(db,lic.id,days);
        audit(lic.account_id, 'owner', 'licence.extend', `${lic.serial ?? 'no router yet'} +${days}`);
        vpnAccess.syncSoon(lic.account_id);
        return ok(res, extended);
      }

      // ---- self sign-up: the account stays pending until the owner activates it ------
      if (method === 'POST' && parts[0] === 'auth' && parts[1] === 'signup' && parts.length===2) {
        if (signupLimiter.blocked(ip)) return err(res, 429, 'too many attempts');
        signupLimiter.hit(ip);
        const body = await readBody(req);
        const email = normalizeEmail(body.email);
        const phone = normalizePhone(body.phone);
        const fullName = cleanName(body.full_name ?? '', 80);
        const networkName = cleanName(body.network_name ?? '', 80);
        const pass = String(body.password ?? '');
        if (!email) return err(res, 400, 'invalid email');
        if (!phone) return err(res, 400, 'invalid phone (include country code, no leading zero)');
        if (!fullName) return err(res, 400, 'full name is required');
        if (!networkName) return err(res, 400, 'network name is required');
        if (pass.length < Math.max(8, cfg.minPassword)) return err(res, 400, 'password must be at least 8 characters');
        if (db.prepare('SELECT id FROM accounts WHERE email = ? OR phone = ?').get(email, phone)) {
          return err(res, 409, 'email or phone already registered');
        }
        const id = Number(db.prepare(
          'INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at) VALUES (?, ?, ?, ?, ?, ?)',
        ).run(email, phone, hashPassword(pass), fullName, networkName, nowIso()).lastInsertRowid);
        audit(id, email, 'account.signup', networkName);
        const clientId = cleanName(body.client_id ?? '', 60);
        if (body.wait_for_activation === true && clientId) {
          res.setHeader('Cache-Control', 'no-store');
          return json(res, 201, { id, ...issueWait(id, clientId) });
        }
        return json(res, 201, { id, pending: true, message: 'account created; it becomes active after the owner confirms it' });
      }

      if (method === 'POST' && parts.length === 2 && parts[0] === 'auth' && parts[1] === 'activation') {
        res.setHeader('Cache-Control', 'no-store');
        if(activationLimiter.blocked(ip))return err(res,429,'too many activation requests');
        activationLimiter.hit(ip);
        const body = await readBody(req, 2048);
        const clientId = cleanName(body.client_id ?? '', 60);
        const ticket = body.activation_ticket;
        if (typeof ticket !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(ticket)) return err(res,401,'invalid activation');
        const account = db.prepare(`SELECT a.*,w.issued_hash FROM activation_wait w JOIN accounts a ON a.id=w.account_id
          WHERE w.digest=? AND w.client_id=? AND w.expires>?`).get(sha256(ticket),clientId,Date.now());
        if (!account || account.disabled) return err(res,401,'invalid activation');
        if (body.cancel === true) {
          if (account.issued_hash) {
            db.prepare('DELETE FROM devices WHERE token_hash=?').run(account.issued_hash);
            vpnAccess.syncSoon(account.id);
          }
          db.prepare('DELETE FROM activation_wait WHERE digest=?').run(sha256(ticket));
          return ok(res,{cancelled:true});
        }
        if (!account.activated_at) return ok(res,{pending:true});
        if (body.status_only === true) return ok(res,{pending:false});
        // Opt-in retry. Never store the session token or the phone's retry secret.
        const retry = body.retry_id;
        if (retry !== undefined && (typeof retry !== 'string' || !/^[a-f0-9]{32}$/.test(retry)))
          return err(res,400,'invalid retry id');
        const recoveryToken = retry ? createHmac('sha256',Buffer.from(cfg.masterKey,'hex'))
          .update(JSON.stringify(['activation-v1',account.id,clientId,ticket,retry])).digest('base64url') : null;
        if (account.issued_hash) {
          if (!recoveryToken || sha256(recoveryToken)!==account.issued_hash ||
              !db.prepare('SELECT 1 FROM devices WHERE account_id=? AND client_id=? AND token_hash=?')
                 .get(account.id,clientId,account.issued_hash)) return err(res,401,'invalid activation');
          if (slots.expiredAccount(db,account.id)) return err(res,403,'licence expired');
          return ok(res,{token:recoveryToken});
        }
        return finishLogin(res, account, clientId, cleanName(body.device_name ?? 'phone',60),
          null, (code,message)=>err(res,code,message), ip, false, recoveryToken);
      }

      // ---- login -------------------------------------------------------------------
      if (method === 'POST' && parts[0] === 'auth' && parts[1] === 'login' && parts.length===2) {
        const event=observeLogin(db,res,'app',ip);
        const rejectLogin=(status,message,reason,id=null,address=null)=>{
          try { failedLogins.record(id,address,reason); }
          catch { console.error('login failure history unavailable'); }
          return err(res,status,message);
        };
        if (loginLimiter.blocked(ip)) return rejectLogin(429,'too many login attempts','limited');
        const body = await readBody(req);
        if(loginLimiter.blocked(ip))return rejectLogin(429,'too many login attempts','limited');
        const email = normalizeEmail(body.email);
        const clientId = cleanName(body.client_id ?? 'unknown', 60);
        const deviceName = cleanName(body.device_name ?? 'unknown', 60);
        const pass = String(body.password ?? '');
        if (!email || typeof body.password!=='string') { loginLimiter.hit(ip); return rejectLogin(400,'invalid login fields','invalid'); }
        const account = db.prepare('SELECT * FROM accounts WHERE email = ?').get(email);
        const entered=typeof body.email==='string'&&body.email.trim()!==pass.trim()?body.email.trim():null;
        event.email=account?.email??'';
        const denied=(status,message,reason)=>rejectLogin(status,message,reason,account?.id,entered);
        const blocked=until=>{
          const seconds=Math.max(1,Math.ceil((until-Date.now())/1000));
          res.setHeader('Retry-After',String(seconds));
          res.setHeader('Cache-Control','no-store');
          return denied(429,'توقف تسجيل الدخول مؤقتاً بسبب خمس محاولات فاشلة.','locked');
        };
        const until=account && controls.until(account.id);
        if(until>Date.now())return blocked(until);
        // Always verify to avoid timing oracle.
        const hash = account?.password_hash ?? DUMMY_HASH;
        const passOk = verifyPassword(pass, hash);
        if (!account || !passOk) {
          loginLimiter.hit(ip);
          const expiry=account && controls.wrong(account.id);
          if(expiry)return blocked(expiry);
          return denied(401,'invalid credentials',account?'wrong':'unknown');
        }
        controls.reset(account.id);
        if (account.disabled) return denied(403,'account disabled','disabled');
        if (!account.activated_at && body.wait_for_activation === true && clientId && clientId !== 'unknown') {
          res.setHeader('Cache-Control','no-store');
          return json(res,202,issueWait(account.id,clientId));
        }
        if (!account.activated_at) return denied(403,'account pending activation','pending');
        return finishLogin(res, account, clientId, deviceName, body.legacy_id, denied, ip, true);
      }

      if(parts[0]==='setup' && parts.length===2){
        if(!authenticate(req,db))return err(res,401,'unauthorised');
        res.setHeader('Cache-Control','private, no-store');
        if(method==='GET'&&parts[1]==='policy')return ok(res,{...setupCenter.current(),signed_enrollment:1,tls_binding:1});
        if(method==='POST'&&parts[1]==='events'){
          const body=await readBody(req,1024);
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          const status=setupCenter.record(req.account.id,body);
          return status===200?ok(res,{ok:true}):err(res,status,'invalid or excessive setup events');
        }
        return err(res,404,'not found');
      }
      if(parts[0]==='push-device'&&parts.length===1){
        if(!authenticate(req,db))return err(res,401,'unauthorised');
        res.setHeader('Cache-Control','private, no-store');
        if(method==='DELETE'){
          if(!push.unregister(req.device.id))return err(res,409,'registration protocol changed');
        } else if(method==='POST'){
          const body=await readBody(req,16384);
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          const result=push.updateRegistration(req.device.id,body);
          if(result!==200)return err(res,result,'invalid or stale registration');
        }else return err(res,405,'method');
        return ok(res,{ok:true});
      }
      if(parts[0]==='support' && parts.length===1){
        if(!authenticate(req,db))return err(res,401,'unauthorised');
        const id=req.account.id;
        if(method==='POST'){
          const input=await readBody(req,8192);
          if(!authenticate(req,db)||req.account.id!==id)return err(res,401,'unauthorised');
          const body=typeof input.body==='string'?input.body.trim():'';
          if(!body||body.length>1500)return err(res,400,'invalid message');
          if(db.prepare('SELECT count(*) n FROM support_chat WHERE account_id=? AND staff=0 AND stamp>?').get(id,Date.now()-60000).n>=12)return err(res,429,'try later');
          db.prepare('INSERT INTO support_chat(account_id,staff,body,stamp) VALUES(?,0,?,?)').run(id,body,Date.now());
        }else if(method!=='GET')return err(res,405,'method');
        const waiting=db.prepare('SELECT min(stamp) t FROM support_chat WHERE account_id=? AND id>coalesce((SELECT max(id) FROM support_chat WHERE account_id=? AND staff=1),0)').get(id,id).t;
        return ok(res,{notice:db.prepare('SELECT body,stamp FROM bulletin WHERE id=1').get(),whatsapp:waiting!=null&&Date.now()-waiting>=1800000,
          messages:req.url.includes('chat=1')?db.prepare('SELECT staff,body,stamp FROM support_chat WHERE account_id=? ORDER BY id DESC LIMIT 60').all(id).reverse():[]});
      }
      // ---- revoke device -----------------------------------------------------------
      if (method === 'DELETE' && parts[0] === 'auth' && parts[1] === 'device') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        db.prepare('DELETE FROM devices WHERE id = ?').run(req.device.id);
        const syncResult=await vpnAccess.syncSoon(req.account.id);
        return ok(res, { message: 'device revoked', vpn_pending:syncResult?.failures!==0 });
      }

      // ---- account info ------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'account' && parts.length === 1) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const licences = db.prepare('SELECT id, serial, plan, status, pending_days, starts_at, expires_at FROM licences WHERE account_id = ?').all(req.account.id);
        const devices = db.prepare('SELECT id, name, last_seen FROM devices WHERE account_id = ?').all(req.account.id);
        return ok(res, {
          email: req.account.email,
          phone: req.account.phone,
          full_name: req.account.full_name,
          network_name: req.account.network_name,
          created_at: req.account.created_at,
          licences,
          devices,
        });
      }

      // ---- client activity: everything done on this account, including the owner's maintenance ----
      if (method === 'GET' && parts[0] === 'account' && parts[1] === 'activity') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const rows = db.prepare(
          'SELECT at, actor, action, detail FROM audit WHERE account_id = ? ORDER BY id DESC LIMIT 200',
        ).all(req.account.id);
        return ok(res, rows);
      }

      // ---- what the client did in the app: the app sends it, and gets it back after a reinstall ----
      // (/account/activity above is a different thing: the audit trail the server itself writes.)
      if (parts[0] === 'account' && parts[1] === 'actions' && parts.length === 2 && (method === 'POST' || method === 'GET')) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        try {
          if (method === 'GET') {
            const q = new URL(req.url, 'http://x').searchParams;
            return ok(res, clientActions.list(req.account.id, { limit: q.get('limit'), before: q.get('before') }));
          }
          const body = await readBody(req, 131072);
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          return ok(res, clientActions.record(req.account.id, req.device.name, body.events,body.protocol));
        } catch (e) {
          if (e instanceof ActionError) return err(res, e.status, e.message);
          throw e;
        }
      }

      // ---- licence: public key for the app -----------------------------------------
      if (method === 'GET' && parts[0] === 'licence' && parts[1] === 'public-key') {
        return ok(res, { public_key: keys.publicKey.export({ type: 'spki', format: 'pem' }) });
      }

      // ---- licence: one signed token per active licence of the account ------------
      if (method === 'GET' && parts[0] === 'licence' && parts[1] === 'tokens') {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const now = Date.now();
        const rows = db.prepare("SELECT * FROM licences WHERE account_id = ? AND status = 'active'").all(req.account.id);
        const licences = [];
        for (const lic of rows) {
          const expires = Date.parse(lic.expires_at);
          const accessUntil=slots.deadline(lic);
          if (!Number.isFinite(expires) || now>=accessUntil || Date.parse(lic.starts_at)>now) continue;
          // The app must come back online before offline_until (graceDays, capped at expiry).
          const offlineUntil = new Date(Math.min(now + cfg.graceDays * 86_400_000, accessUntil)).toISOString();
          const token = signLicence({
            v: 2,
            account_id: req.account.id,
            licence_id: lic.id,
            tunnel_ip:db.prepare("SELECT tunnel_ip FROM routers WHERE account_id=? AND serial=?").get(req.account.id,lic.serial)?.tunnel_ip ?? "",
            serial: lic.serial,
            plan: lic.plan,
            licence_expires_at: lic.expires_at,
            access_until:new Date(accessUntil).toISOString(),
            issued_at: new Date(now).toISOString(),
            offline_until: offlineUntil,
          }, keys.privateKey);
          licences.push({ licence_id: lic.id, serial: lic.serial, token, offline_until: offlineUntil });
        }
        return ok(res, { account_id:req.account.id, licences,
          awaiting_licence: !db.prepare('SELECT 1 FROM licences WHERE account_id=?').get(req.account.id),
          setup_allowed:!!db.prepare("SELECT 1 FROM licences WHERE account_id=? AND status='pending' AND pending_days>0").get(req.account.id) });
      }

      if(parts.length===2 && parts[0]==='account-cloud' && ['GET','POST'].includes(method)){
        res.setHeader('Cache-Control','private, no-store');
        const body=method==='POST'?await readBody(req,32768):null;
        if(!authenticate(req,db))return err(res,401,'unauthorised');
        if(method==='POST' && (!body || !Object.hasOwn(body,'value')))return err(res,400,'missing value');
        const result=cloud(db,req.account.id,parts[1],body?.value,body?.base_revision);
        if(result?.conflict)return err(res,409,'cloud revision changed; read again');
        return result?ok(res,result):err(res,400,'invalid settings or note');
      }

      if(parts.length===1 && parts[0]==='connection-sync' && ['GET','POST'].includes(method)){
        res.setHeader('Cache-Control','private, no-store');
        const b=method==='POST'?await readBody(req,6144):null;
        if(!authenticate(req,db))return err(res,401,'unauthorised');
        const routers=db.prepare(`SELECT r.id,r.account_id,r.serial,r.public_key,r.tunnel_ip,t.digest
          FROM routers r JOIN router_tls_binding t ON t.router=r.id
          WHERE r.account_id=? AND r.public_key IS NOT NULL AND r.tunnel_ip IS NOT NULL`).all(req.account.id)
          .filter(r=>!changingRouters.has(r.id)&&slots.eligible(db,r)?.status==='active').map(r=>{
            const binding=JSON.stringify([r.account_id,r.id,r.serial,r.public_key,r.tunnel_ip,r.digest]);
            const saved=db.prepare('SELECT payload,revision FROM router_sync WHERE router=? AND binding=?').get(r.id,binding);
            return {...r,binding,revision:saved?.revision??'',payload:saved?.payload??''};
          });
        if(method==='GET')return ok(res,{routers});
        if(b?.forget===true && Object.keys(b).sort().join(',')==='binding,forget,id,revision'){
          const row=routers.find(r=>r.id===b.id);
          if(!row || row.binding!==b.binding || row.revision!==b.revision)return err(res,409,'refresh required');
          db.prepare('DELETE FROM router_sync WHERE router=? AND binding=? AND revision=?').run(row.id,row.binding,row.revision);
          return ok(res,{saved:true});
        }
        if(!b||Object.keys(b).sort().join(',')!=='binding,id,payload,revision'||
           typeof b.payload!=='string'||!/^v1[.][A-Za-z0-9+/]{60,4096}={0,2}$/.test(b.payload))
          return err(res,400,'invalid envelope');
        const row=routers.find(r=>r.id===b.id);
        if(!row)return err(res,404,'unavailable');
        if(row.binding!==b.binding||row.revision!==b.revision)return err(res,409,'refresh required');
        db.prepare('INSERT OR REPLACE INTO router_sync VALUES(?,?,?,?)')
          .run(row.id,row.binding,b.payload,sha256(b.payload));
        return ok(res,{saved:true});
      }

      // ---- list routers ------------------------------------------------------------
      if (method === 'GET' && parts[0] === 'routers' && parts.length === 1) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        return ok(res, slots.listRouters(db, req.account.id));
      }

      // ---- add router by serial: reserve one available licence per serial ---------
      if (method === 'POST' && parts[0] === 'routers' && parts.length === 1) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const body = await readBody(req);
        const serial = normaliseSerial(body.serial);
        if (!serial) return err(res, 400, 'serial is required');
        if(db.prepare('SELECT id FROM routers WHERE serial=?').get(serial)) return err(res,409,'this router is already added');
        const lic=slots.eligible(db,{account_id:req.account.id,serial}) ?? slots.available(db,req.account.id);
        if(!lic) return err(res,403,'no available licence for another router');
        const name = cleanName(body.name ?? 'Router', 60);
        const index = nextTunnelIndex(db);
        const tunnelIp = tunnelIpFor(cfg.tunnelBase, index);
        const now = nowIso();
        let id;
        db.exec('BEGIN IMMEDIATE');
        try {
        id = Number(db.prepare(
          'INSERT INTO routers (account_id, name, serial, tunnel_index, tunnel_ip, created_at) VALUES (?, ?, ?, ?, ?, ?)',
        ).run(req.account.id, name, serial, index, tunnelIp, now).lastInsertRowid);
        if(!db.prepare('UPDATE licences SET serial=? WHERE id=? AND (serial IS NULL OR serial=?)').run(serial,lic.id,serial).changes) throw Error('seat unavailable');
        db.exec('COMMIT');
        } catch(e) { db.exec('ROLLBACK'); throw e; }
        audit(req.account.id, req.account.email, 'router.add', serial);
        vpnAccess.syncSoon(req.account.id); // the account's phones may now reach this router
        return json(res, 201, { id, name, serial, tunnel_ip: tunnelIp });
      }

      // ---- phone VPN: the app generates its own key pair; the server registers only the public key ----
      if (method === 'POST' && parts[0] === 'account' && parts[1] === 'vpn' && parts.length === 2) {
        if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
        const body = await readBody(req);
        const pub = String(body.public_key ?? '');
        if (!/^[A-Za-z0-9+/]{43}=$/.test(pub)) return err(res, 400, 'invalid public key');
        // Only an account with an active licence may use the VPN; vpn.js adds or restores the phone on the hub.
        const reg = await vpnAccess.register(req.account, pub, req.device);
        if (reg.error) return err(res, reg.status, reg.error);
        return ok(res, {
          tunnel_ip: reg.tunnelIp,
          server_public_key: cfg.wgServerPublicKey,
          endpoint: cfg.wgEndpoint,
          endpoint_port: cfg.wgPort,
          hub_address: cfg.wgServerAddress,
          allowed_ips: `${cfg.tunnelBase}/16`,
        });
      }

      // ---- single-router endpoints ---------------------------------------------------
      if (parts[0] === 'routers' && parts.length >= 2) {
        const routerId = Number(parts[1]);
        if (!Number.isInteger(routerId) || routerId < 1) return err(res, 400, 'invalid router id');

        if(method==='POST' && parts.length===3 && parts[2]==='payments'){
          res.setHeader('Cache-Control','private, no-store');
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          const body=await readBody(req,131072);
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          const result=payments(req.account.id,routerId,body);
          if(result?.conflict)return err(res,409,'payment record changed');
          return result ? ok(res,result) : err(res,400,'invalid payment record or router');
        }
        if(method==='POST' && parts.length===3 && parts[2]==='billing-archive'){
          res.setHeader('Cache-Control','private, no-store');
          const body=await readBody(req,8192);
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          const result=billing(req.account.id,routerId,body);
          return result ? ok(res,result) : err(res,400,'invalid billing archive or router');
        }
        if(method==='POST' && parts.length===3 && parts[2]==='tls-binding'){
          if(!authenticate(req,db))return err(res,401,'unauthorised');
          const body=await readBody(req,1024);
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          const status=guards.check(req.account.id,routerId,body);
          return status===200?ok(res,{verified:true}):err(res,status,'router identity or certificate conflict');
        }
        if(method==='POST' && parts.length===3 && parts[2]==='removal-grant') {
          if(!authenticate(req,db)) return err(res,401,'unauthorised');
          const body=await readBody(req);
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          if(!removal.grant(routerId,req.account.id,body)) return err(res,409,'Check serial, key, heartbeat and removal status');
          audit(req.account.id,req.account.email,'removal.'+body.scope,String(routerId));
          return ok(res,{ok:true});
        }
        if(method==='POST' && parts.length===4 && parts[2]==='heartbeat' && parts[3]==='removal') {
          const m=/^Bearer ([a-f0-9]{64})$/.exec(req.headers.authorization||'');
          const body=await readBody(req);
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          const reply=m && removal.beat(routerId,m[1],body.phase);
          if(!reply) return err(res,403,'inactive grant');
          res.writeHead(200,{'Content-Type':'text/plain','Cache-Control':'no-store'});
          res.end(reply);
          if(body.phase==='done') await ownerRoutes.finishRemoval(routerId);
          return;
        }

        if(parts.length===3 && parts[2]==='traffic'){
          if(method==='GET'){
            if(!authenticate(req,db)) return err(res,401,'unauthorised')
            if(!db.prepare('SELECT id FROM routers WHERE id=? AND account_id=?').get(routerId,req.account.id)) return err(res,404,'not found')
            const user=new URL(req.url,'http://local').searchParams.get('user')
            if(!user || user.length>256) return err(res,400,'invalid user')
            res.setHeader('Cache-Control','no-store')
            return ok(res,traffic.report(routerId,user))
          }
          if(method!=='POST') return err(res,405,'method')
          // Direct WireGuard socket only. Public reverse proxy and forwarded headers are never trusted.
          const remote=(req.socket.remoteAddress??'').replace(/^::ffff:/,'')
          const local=req.socket.localAddress?.replace(/^::ffff:/,'')
          const permitted=()=>local===cfg.wgServerAddress && !!db.prepare(`SELECT r.id FROM routers r JOIN accounts a ON a.id=r.account_id
            JOIN licences l ON l.account_id=a.id AND l.serial=r.serial
            WHERE r.id=? AND r.tunnel_ip=? AND r.public_key IS NOT NULL AND a.disabled=0 AND a.activated_at IS NOT NULL
            AND l.status='active' AND julianday(l.starts_at)<=julianday('now') AND julianday(l.expires_at)>julianday(l.starts_at) AND julianday(l.expires_at)+(CASE WHEN l.plan='demo3' THEN 0 ELSE 3 END)>julianday('now')`).get(routerId,remote)
          const bound=db.prepare('SELECT * FROM routers WHERE id=?').get(routerId);
          if(!bound||changingRouters.has(routerId)||!permitted()) return err(res,403,'tunnel required')
          let size=0
          const chunks=[]
          for await(const chunk of req){size+=chunk.length;if(size>4096)return err(res,413,'large batch');chunks.push(chunk)}
          if(changingRouters.has(routerId)||!currentRouter(db,bound)||!permitted())return err(res,403,'tunnel required');
          return traffic.receive(routerId,Buffer.concat(chunks).toString()) ? ok(res,{ok:true}):err(res,400,'invalid batch')
        }

        // /routers/:id/backups... — the router uploads its exports here, the client app lists, compares and
        // downloads them (see router-backups.js). Each side authenticates inside the handler.
        if (parts[2] === 'backups') {
          return await routerBackups.handleRouterPath(req, res, parts, method, { authenticate: () => authenticate(req, db), audit });
        }

        // GET /routers/:id
        if (method === 'GET' && parts.length === 2) {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare(`
            SELECT id, name, serial, tunnel_ip, public_key, enrolled_at, last_seen, latency_ms, api_port, api_scheme, created_at
            FROM routers WHERE id = ? AND account_id = ?
          `).get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          return ok(res, {...router,identity_revision:routerRevision(db,routerId)});
        }

        // DELETE /routers/:id — release the licence without restarting its duration.
        if (method === 'DELETE' && parts.length === 2) {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          const body=await readBody(req,1024);
          if(changingRouters.has(routerId)||!currentRouter(db,router)||body.expected_revision!==identityRevision(router))
            return err(res,409,'router changed; refresh and confirm again');
          changingRouters.add(routerId);
          try {
            if (router.public_key) {
              try { await wgAdapter.removePeer({ publicKey: router.public_key }); }
              catch { return err(res,502,'could not remove the peer from the hub; try again'); }
            }
            try {
              await routerBackups.quiesce(routerId);
              if(!currentDevice(req))throw new RequestError(401,'device session revoked');
              if(!currentRouter(db,router))throw new RequestError(409,'router changed');
              if(!db.prepare('DELETE FROM routers WHERE id=? AND account_id=?').run(routerId,router.account_id).changes)
                throw new RequestError(409,'router changed');
            } catch(e) {
              if(router.public_key&&currentRouter(db,router)&&slots.eligible(db,router)?.status==='active'){
                try{await wgAdapter.addPeer({publicKey:router.public_key,tunnelIp:router.tunnel_ip});}
                catch{return err(res,502,'router unchanged; peer recovery required');}
              }
              throw e;
            }
            traffic.forget(routerId);
            await routerBackups.cleanupDirectory(routerId);
          } finally { changingRouters.delete(routerId); }
          audit(req.account.id, req.account.email, 'router.remove', router.serial ?? router.name);
          vpnAccess.syncSoon(req.account.id); // and may no longer reach this one
          return ok(res, { message: 'router removed' });
        }

        // POST /routers/:id/replace — a failed router is replaced by a new serial. The licence moves to it.
        if (method === 'POST' && parts.length === 3 && parts[2] === 'replace') {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          const body = await readBody(req);
          if(!currentRouter(db,router)||body.expected_revision!==identityRevision(router))return err(res,409,'router changed; refresh and confirm again');
          const newSerial = normaliseSerial(body.serial);
          if (!newSerial) return err(res, 400, 'serial is required');
          if (newSerial === router.serial) return err(res, 400, 'the new serial is the same as the current one');
          const lic = db.prepare('SELECT * FROM licences WHERE serial = ? AND account_id = ?').get(router.serial, req.account.id);
          if (!lic || !slots.eligible(db,router)) return err(res, 403, 'no active licence for this router');
          if (lic.status==="active" && slots.deadline(lic)<=Date.now()) return err(res, 403, 'licence expired');
          if (db.prepare('SELECT id FROM licences WHERE serial = ?').get(newSerial) || db.prepare('SELECT id FROM routers WHERE serial = ?').get(newSerial)) {
            return err(res, 409, 'serial already in use');
          }
          if (changingRouters.has(routerId)) return err(res,409,'router change in progress');
          changingRouters.add(routerId);
          try {
            const current = () => currentRouter(db,router);
            if (!current()) return err(res,409,'router changed');
            if (router.public_key) {
              try { await wgAdapter.removePeer({ publicKey: router.public_key }); }
              catch { return err(res,502,'could not remove the old peer from the hub; try again'); }
            }
            try {
              await routerBackups.quiesce(routerId);
              if(!currentDevice(req))throw new RequestError(401,'device session revoked');
              db.exec('BEGIN IMMEDIATE');
              try {
                if (!current() || slots.eligible(db,router)?.id !== lic.id ||
                    db.prepare('SELECT 1 FROM routers WHERE serial=? UNION ALL SELECT 1 FROM licences WHERE serial=?').get(newSerial,newSerial)) {
                  throw Object.assign(Error('router or licence changed'), { conflict:true });
                }
                if (!db.prepare('UPDATE licences SET serial=? WHERE id=? AND account_id=? AND serial=?')
                    .run(newSerial,lic.id,req.account.id,router.serial).changes) throw Error('licence update failed');
                if (!db.prepare(`UPDATE routers SET serial=?, public_key=NULL, enroll_hash=NULL,
                    enroll_expires=NULL, enrolled_at=NULL, router_token_hash=NULL, last_seen=NULL,
                    api_user=NULL, api_password_enc=NULL, api_port=443, api_scheme='https', latency_ms=NULL, backup_checked_at=NULL
                    WHERE id=? AND account_id=? AND serial=?`)
                    .run(newSerial,routerId,req.account.id,router.serial).changes) throw Error('router update failed');
                for(const [table,column] of [['router_tls_binding','router'],['router_sync','router'],['script_binding','router'],['removal_grant','router'],['metrics','router_id'],['ppp_days','router'],['ppp_cursor','router'],['push_watch','router']])
                  db.prepare('DELETE FROM '+table+' WHERE '+column+'=?').run(routerId);
                db.prepare('UPDATE script_channel SET generation=generation+1,pilot=NULL,target=NULL WHERE target=?').run(routerId);
                audit(req.account.id, req.account.email, 'router.replace', `${router.serial} -> ${newSerial}`);
                db.exec('COMMIT');
              } catch (e) { db.exec('ROLLBACK'); throw e; }
            } catch (e) {
              // Compensate only while the original peer is still assigned and eligible.
              if (router.public_key && current() && slots.eligible(db,router)?.status==='active') {
                try { await wgAdapter.addPeer({publicKey:router.public_key,tunnelIp:router.tunnel_ip}); }
                catch { return err(res,502,'router unchanged; peer recovery required'); }
              }
              if (e.conflict) return err(res,409,e.message);
              throw e;
            }
            traffic.forget(routerId);
            vpnAccess.syncSoon(req.account.id);
          } finally { changingRouters.delete(routerId); }
          return ok(res, { id: router.id, serial: newSerial, tunnel_ip: router.tunnel_ip, message: 'router replaced; enroll it again' });
        }

        // POST /routers/:id/enroll — returns a one-time enrollment token and WireGuard client config.
        if (method === 'POST' && parts.length===3 && parts[2] === 'enroll') {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          if (changingRouters.has(routerId)) return err(res,409,'router change in progress');
          const raw = token(32);
          const h = sha256(raw);
          const expires = new Date(Date.now() + cfg.enrollTokenHours * 3600_000).toISOString();
          db.prepare('UPDATE routers SET enroll_hash = ?, enroll_expires = ? WHERE id = ?').run(h, expires, routerId);
          audit(req.account.id, req.account.email, 'router.enroll_start', router.serial ?? router.name);
          const wgConfig = cfg.wgServerPublicKey ? wgClientConfig(router, cfg) : null;
          return ok(res, { enroll_token: raw, expires_at: expires, wg_config: wgConfig, tunnel_ip: router.tunnel_ip });
        }

        // GET /routers/:id/script — a fresh one-time enroll token inside a RouterOS script the customer pastes.
        if (method === 'GET' && parts.length === 3 && parts[2] === 'script') {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          if (changingRouters.has(routerId)) return err(res,409,'router change in progress');
          if (!cfg.wgServerPublicKey || !cfg.publicUrl.startsWith('https://') || cfg.publicUrl.includes('example.com')) {
            return err(res, 503, 'server is not configured for enrollment (PUBLIC_URL and WG_SERVER_PUBLIC_KEY must be set)');
          }
          const raw = token(32);
          const expires = new Date(Date.now() + cfg.enrollTokenHours * 3600_000).toISOString();
          db.prepare('UPDATE routers SET enroll_hash = ?, enroll_expires = ? WHERE id = ?').run(sha256(raw), expires, routerId);
          const schedule=versions.issue(router,sha256(raw));
          audit(req.account.id,req.account.email,'router.script','router '+routerId+' v'+schedule.id);
          const script = renderEnrollment(buildEnrollScript({
            schedule,routerId, enrollToken: raw,
            serverPublicKey: cfg.wgServerPublicKey,
            endpoint: cfg.wgEndpoint, endpointPort: cfg.wgPort,
            serverTunnelIp: cfg.wgServerAddress,
            tunnelIp: router.tunnel_ip,
            trafficPort: cfg.port,
            baseUrl: cfg.publicUrl,
          }),schedule.editorPlan);
          const nonce=req.headers['x-aram-challenge'];
          if(typeof nonce==='string' && /^[0-9a-f]{32}$/.test(nonce)){
            const message=['ARAM-TEK/enroll/v1',routerId,nonce,sha256(script)].join('\n');
            res.setHeader('X-Aram-Signature',sign(null,Buffer.from(message),keys.privateKey).toString('base64url'));
          }
          res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store', 'Content-Length': Buffer.byteLength(script) });
          res.end(script);
          return;
        }

        // GET /routers/:id/schedulers — the text of the three ARAM-TEK schedulers (heartbeat and two backups), with
        // $RTOKEN where the router's long-term token goes. The app checks the router against it every time it
        // connects and repairs what is wrong. The token itself is not here: the app reads it from the router.
        if (method === 'GET' && parts.length === 3 && parts[2] === 'schedulers') {
          if (!authenticate(req, db)) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT id FROM routers WHERE id = ? AND account_id = ?').get(routerId, req.account.id);
          if (!router) return err(res, 404, 'not found');
          if (changingRouters.has(routerId)) return err(res,409,'router change in progress');
          if (!cfg.publicUrl.startsWith('https://') || cfg.publicUrl.includes('example.com')) {
            return err(res, 503, 'server is not configured for enrollment (PUBLIC_URL must be set)');
          }
          return ok(res, {
            token_placeholder: '$RTOKEN',
            schedulers: schedulerSpecs(cfg.publicUrl, routerId, cfg.wgServerAddress, cfg.port, versions.active(routerId)).map((x) => ({
              name: x.name, interval: x.interval, policy: x.policy, on_event: x.onEvent,
            })),
          });
        }

        // POST /routers/:id/ping — enrollment. The one-time enroll token authenticates the router.
        // The first call with its public key adds the WireGuard peer on the hub and returns the long-term router token.
        if (method === 'POST' && parts.length===3 && parts[2] === 'ping') {
          const auth = req.headers['authorization'] ?? '';
          if (!auth.startsWith('Bearer ')) return err(res, 401, 'unauthorised');
          const raw = auth.slice(7).trim();
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND enroll_hash = ?').get(routerId, sha256(raw));
          if (!router) return err(res, 401, 'invalid enroll token');
          if (router.enroll_expires && new Date(router.enroll_expires) < new Date()) return err(res, 401, 'enroll token expired');
          const body = await readBody(req);
          if (changingRouters.has(routerId)) return err(res,409,'router change in progress');
          if (!db.prepare(`SELECT 1 FROM routers WHERE id=? AND serial IS ? AND enroll_hash=? AND julianday(enroll_expires)>julianday('now')`)
              .get(routerId,router.serial,sha256(raw))) return err(res,409,'enrollment changed');
          changingRouters.add(routerId);
          try {
            const publicKey = cleanName(body.public_key ?? '', 100);
            let expectedHash=sha256(raw);
            const seat=slots.eligible(db,router);
            if(!seat) return err(res,403,'licence expired or missing');
            if (!publicKey) return err(res, 400, 'public_key is required');
            if(cfg.wgAdapter!=='none'&&(!validKey(publicKey)||publicKey===cfg.wgServerPublicKey))return err(res,400,'invalid key');
            if(db.prepare('SELECT 1 FROM vpn_peers WHERE public_key=? UNION SELECT 1 FROM routers WHERE public_key=? AND id<>? UNION SELECT 1 FROM wg_blocked WHERE pub=?')
                .get(publicKey,publicKey,router.id,publicKey))return err(res,409,'key unavailable');
            // Reserve the key for this router before asynchronous hub operations on ALL adapters.
            const claim=sha256(token(32));expectedHash=claim;
            let blockedOld=false;
            db.exec('BEGIN IMMEDIATE');
            try{
              if(!db.prepare('UPDATE routers SET public_key=?,enroll_hash=?,router_token_hash=NULL WHERE id=? AND enroll_hash=?')
                  .run(publicKey,claim,router.id,sha256(raw)).changes){
                db.exec('ROLLBACK');return err(res,409,'enrollment changed');
              }
              // Do not let another account claim the old key while it is being removed from the hub.
              // Successful rotations retire this key; only a confirmed rollback may restore it.
              if(router.public_key&&router.public_key!==publicKey)
                blockedOld=!!db.prepare('INSERT OR IGNORE INTO wg_blocked(pub) VALUES(?)').run(router.public_key).changes;
              db.exec('COMMIT');
            }catch(e){db.exec('ROLLBACK');throw e;}
            const current=()=>db.prepare('SELECT 1 FROM routers WHERE id=? AND account_id=? AND serial IS ? AND enroll_hash=? AND public_key=?')
              .get(router.id,router.account_id,router.serial,claim,publicKey);
            let removedOld=false;
            try{
              if(cfg.wgAdapter==='ubuntu'){
                await wgAdapter.addPeer({publicKey,tunnelIp:router.tunnel_ip,provision:seat.status==='pending'?router.id:null});
              }else if(router.public_key!==publicKey){
                if(router.public_key){await wgAdapter.removePeer({publicKey:router.public_key});removedOld=true;}
                await wgAdapter.addPeer({publicKey,tunnelIp:router.tunnel_ip,comment:'router '+router.id});
              }
            }catch{
              // Restore the previous database reservation only if this claim still owns it.
              if(current()){
                // A failed add may have succeeded remotely. Never free the reservation while
                // that key may still be active. Ubuntu reconciles against the database.
                if(cfg.wgAdapter!=='ubuntu'&&router.public_key!==publicKey){
                  try{await wgAdapter.removePeer({publicKey});}catch{return err(res,503,'hub cleanup required');}
                }
                if(current()){
                  db.exec('BEGIN IMMEDIATE');
                  try{
                    db.prepare('UPDATE routers SET public_key=?,enroll_hash=?,router_token_hash=? WHERE id=? AND enroll_hash=?')
                      .run(router.public_key,sha256(raw),router.router_token_hash,router.id,claim);
                    if(blockedOld)db.prepare('DELETE FROM wg_blocked WHERE pub=?').run(router.public_key);
                    db.exec('COMMIT');
                  }catch(e){db.exec('ROLLBACK');throw e;}
                  if(removedOld&&router.public_key&&slots.eligible(db,router)?.status==='active'){
                    try{await wgAdapter.addPeer({publicKey:router.public_key,tunnelIp:router.tunnel_ip});}catch{/* reconciliation needed */}
                  }
                }
              }
              return err(res, cfg.wgAdapter==='ubuntu'?503:502,'check licence and WireGuard service');
            }
            if(!current()||!slots.eligible(db,router)){
              // Do not deliver a new router credential after the grant was revoked in flight.
              if(current()){
                try{await wgAdapter.removePeer({publicKey});}catch{return err(res,503,'hub cleanup required');}
                if(current())db.prepare('UPDATE routers SET public_key=NULL,enroll_hash=NULL,enroll_expires=NULL,router_token_hash=NULL WHERE id=? AND enroll_hash=?').run(router.id,claim);
              }
              return err(res,409,'enrollment changed');
            }
            const longToken = token(32);
            const now = nowIso();
            db.exec('BEGIN IMMEDIATE');
            try {
            if(!db.prepare('SELECT 1 FROM routers WHERE id=? AND serial=? AND enroll_hash=?').get(router.id,router.serial,expectedHash)) {
              db.exec('ROLLBACK'); return err(res,409,'enrollment changed');
            }
            versions.confirm(router.id,sha256(raw));
            slots.activate(db,router,now);
            // The enroll token is single-use: clearing it here means a second run needs a new script.
            db.prepare(`
              UPDATE routers SET public_key = ?, enrolled_at = COALESCE(enrolled_at, ?), router_token_hash = ?,
                enroll_hash = NULL, enroll_expires = NULL, last_seen = ? WHERE id = ?
            `).run(publicKey, now, sha256(longToken), now, router.id);
            db.exec('COMMIT');
            } catch(e) { db.exec('ROLLBACK'); throw e; }
            vpnAccess.syncSoon(router.account_id);
            audit(router.account_id, `router:${router.id}`, 'router.enrolled', router.serial ?? router.name);
            return ok(res, { message: 'ok', tunnel_ip: router.tunnel_ip, router_token: longToken });
          } finally { changingRouters.delete(routerId); }
        }

        // POST /routers/:id/heartbeat — every minute from the router. Authenticated by the long-term router token.
        if (method === 'POST' && parts.length===3 && parts[2] === 'heartbeat') {
          const auth = req.headers['authorization'] ?? '';
          if (!auth.startsWith('Bearer ')) return err(res, 401, 'unauthorised');
          const router = db.prepare('SELECT * FROM routers WHERE id = ? AND router_token_hash = ?').get(routerId, sha256(auth.slice(7).trim()));
          if (!router) return err(res, 401, 'invalid router token');
          const body = await readBody(req);
          if(!currentRouter(db,router))return err(res,401,'invalid router token');
          if(changingRouters.has(routerId))return err(res,409,'router change in progress');
          if(slots.eligible(db,router)?.status!=='active') return err(res,403,'licence expired');
          const num = (v, max) => (Number.isFinite(Number(v)) && Number(v) >= 0 ? Math.min(Math.round(Number(v)), max) : null);
          push.watch(router,body.watch);
          const cpu = num(body.cpu, 100);
          // RouterOS reports memory in bytes; stored in kilobytes.
          const toKb = (bytes) => { const n = num(bytes, 2 ** 40); return n === null ? null : Math.round(n / 1024); };
          const memFree = toKb(body.mem_free);
          const memTotal = toKb(body.mem_total);
          const now = nowIso();
          db.prepare('UPDATE routers SET last_seen = ? WHERE id = ?').run(now, router.id);
          db.prepare('INSERT INTO metrics (router_id, at, online, cpu, mem_free_kb, mem_total_kb) VALUES (?, ?, 1, ?, ?, ?)')
            .run(router.id, now, cpu, memFree, memTotal);
          return ok(res, { message: 'ok' });
        }
      }

      return err(res, 404, 'not found');
    } catch (e) {
      if(e instanceof RequestError)return err(res,e.status,e.message);
      if (e.message === 'body too large') return err(res, 413, 'body too large');
      if (process.env.DEBUG_ERRORS) console.error(e);
      return err(res, 500, 'internal error');
    }
  }

  const server = createServer(handle);
  const trashTimer=setInterval(()=>ownerRoutes.sweepTrash().catch(e=>console.error('Trash cleanup failed',e.message)),3600000);
  trashTimer.unref();
  server.once('close',()=>clearInterval(trashTimer));
  const dispatch=setInterval(()=>push.flush().catch(()=>console.error('Push dispatch failed')),5000);
  dispatch.unref();
  server.once('close',()=>clearInterval(dispatch));
  slots.expireSessions(db);
  const sweep=setInterval(()=>{try{slots.expireSessions(db);push.scan()}catch(e){console.error(e.message)}},30000);
  sweep.unref();
  server.once('close',()=>clearInterval(sweep));
  server.once('close',()=>{try{traffic.close()}catch(e){console.error('Failed to flush PPP usage',e.message)}});
  server.vpnAccess = vpnAccess; // index.js starts its sweep; tests call it directly
  return server;
}
