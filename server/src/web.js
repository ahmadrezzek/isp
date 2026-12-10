/**
 * Public website: landing page, one login page for both roles, and the client dashboard.
 *   - The owner signs in with password + authenticator code and is sent to /owner.
 *   - A client signs in with email + password and is sent to /dashboard, which shows its own network.
 * Client pages are read-only. Subscriber passwords are never on the server, so they never appear here.
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { randomBytes } from 'node:crypto';
import { hashPassword, verifyPassword, sha256, nowIso, normalizeEmail, Limiter } from './util.js';

const here = dirname(fileURLToPath(import.meta.url));
const UI = join(here, 'web-ui');
const SESSION_HOURS = 12;
const COOKIE = 'web_sid';
const DUMMY = hashPassword('dummy-client-password');

const htmlHeaders = () => ({
  'Content-Type': 'text/html; charset=utf-8',
  'Content-Security-Policy': "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'strict-origin-when-cross-origin',
  'Cache-Control': 'no-cache',
});

const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

function send(res, status, body, headers = {}) {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload), 'Cache-Control': 'no-store', ...headers });
  res.end(payload);
}
const fail = (res, status, msg) => send(res, status, { error: msg });

function readJson(req, maxBytes = 65536) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (c) => { total += c.length; if (total > maxBytes) reject(new Error('body too large')); else chunks.push(c); });
    req.on('end', () => { try { resolve(JSON.parse(Buffer.concat(chunks).toString() || '{}')); } catch { resolve({}); } });
    req.on('error', reject);
  });
}

function cookieValue(req, name) {
  for (const part of (req.headers.cookie ?? '').split(';')) {
    const [k, ...v] = part.trim().split('=');
    if (k === name) return v.join('=');
  }
  return null;
}

/** Public links from config. Only https links are shown. */
function siteLinks(cfg, releases) {
  // A release uploaded from the owner panel wins over the APK_URL setting.
  const live = releases?.active() ?? null;
  const apk = live ? '/download/app.apk' : (/^https:\/\//.test(cfg.apkUrl ?? '') ? cfg.apkUrl : '');
  const wa = /^\d{8,15}$/.test(cfg.ownerWhatsapp ?? '') ? cfg.ownerWhatsapp : '';
  const apkBlock = apk
    ? `<a class="btn" href="${esc(apk)}" rel="noopener">تحميل تطبيق ARAM-TEK</a>`
    : '<span class="btn disabled" aria-disabled="true">تحميل التطبيق قريباً</span>';
  const waBlock = wa
    ? `<a class="btn ghost" href="https://wa.me/${esc(wa)}" rel="noopener">تواصل معنا عبر واتساب</a>`
    : '';
  // Version and SHA-256 next to the link, so a downloaded file can be checked against it.
  const apkInfo = live
    ? `<p class="muted">الإصدار ${esc(live.version_name)} · ${(live.size / 1048576).toFixed(1)} MB<br>SHA-256: <code>${esc(live.sha256)}</code></p>`
    : '';
  return { apkBlock, apkInfo, waBlock, apk, waNumber: wa };
}

export function createWebRoutes(db, cfg, ownerRoutes, releases) {
  const limiter = new Limiter(cfg.loginPerMinute, 60_000);
  const secure = process.env.NODE_ENV === 'production' ? '; Secure' : '';

  function clientSession(req) {
    const raw = cookieValue(req, COOKIE);
    if (!raw) return null;
    const row = db.prepare(`
      SELECT s.id AS session_id, s.expires_at, a.* FROM web_sessions s JOIN accounts a ON a.id = s.account_id
      WHERE s.token_hash = ?
    `).get(sha256(raw));
    if (!row || Date.parse(row.expires_at) < Date.now() || row.disabled || !row.activated_at) return null;
    return row;
  }

  function audit(accountId, actor, action, detail) {
    db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), accountId, actor, action, detail ?? null);
  }

  async function login(req, res, body) {
    const email = normalizeEmail(body.email);
    if (email && db.prepare('SELECT id FROM owners WHERE email = ?').get(email)) {
      // Owners use the same page, with the authenticator code, and the owner's own session.
      return ownerRoutes.loginWithBody(req, res, body);
    }
    const ip = req.socket.remoteAddress ?? 'unknown';
    if (limiter.blocked(ip)) return fail(res, 429, 'too many attempts');
    const acc = email ? db.prepare('SELECT * FROM accounts WHERE email = ?').get(email) : null;
    const pass = String(body.password ?? '');
    const passOk = verifyPassword(pass, acc?.password_hash ?? DUMMY);
    if (acc && passOk && !acc.disabled && !acc.activated_at) {
      return fail(res, 403, 'account pending activation');
    }
    if (!acc || !passOk || acc.disabled) {
      limiter.hit(ip);
      return fail(res, 401, 'invalid credentials');
    }
    limiter.clear(ip);
    const raw = randomBytes(32).toString('base64url');
    const expires = new Date(Date.now() + SESSION_HOURS * 3600_000).toISOString();
    db.prepare('INSERT INTO web_sessions (account_id, token_hash, created_at, expires_at) VALUES (?, ?, ?, ?)').run(acc.id, sha256(raw), nowIso(), expires);
    audit(acc.id, acc.email, 'web.login', 'website');
    return send(res, 200, { role: 'client', email: acc.email }, {
      'Set-Cookie': `${COOKIE}=${raw}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${SESSION_HOURS * 3600}${secure}`,
    });
  }

  function dashboard(res, acc) {
    const now = Date.now();
    const licences = db.prepare('SELECT id, serial, plan, status, expires_at FROM licences WHERE account_id = ? ORDER BY id').all(acc.id)
      .map((l) => ({ ...l, active: l.status === 'active' && Date.parse(l.expires_at) > now }));
    const limit = cfg.onlineSeconds * 1000;
    const routers = db.prepare(`
      SELECT id, name, serial, tunnel_ip, enrolled_at, last_seen, latency_ms,
             (SELECT cpu FROM metrics m WHERE m.router_id = routers.id ORDER BY m.id DESC LIMIT 1) AS cpu,
             (SELECT mem_free_kb FROM metrics m WHERE m.router_id = routers.id ORDER BY m.id DESC LIMIT 1) AS mem_free_kb,
             (SELECT mem_total_kb FROM metrics m WHERE m.router_id = routers.id ORDER BY m.id DESC LIMIT 1) AS mem_total_kb
      FROM routers WHERE account_id = ? ORDER BY id
    `).all(acc.id)
      .map((r) => ({ ...r, online: !!r.last_seen && now - Date.parse(r.last_seen) < limit }));
    const activity = db.prepare('SELECT at, actor, action, detail FROM audit WHERE account_id = ? ORDER BY id DESC LIMIT 30').all(acc.id);
    send(res, 200, {
      account: { full_name: acc.full_name, network_name: acc.network_name, email: acc.email, phone: acc.phone },
      licences,
      routers,
      live: routers.some((r) => r.online),
      activity,
      app_url: siteLinks(cfg, releases).apk || null,
    });
  }

  function page(res, file, extraHeaders = {}) {
    res.writeHead(200, { ...htmlHeaders(), ...extraHeaders });
    res.end(readFileSync(join(UI, file)));
  }

  return async function handleWeb(req, res, parts, method) {
    // Landing page
    if (method === 'GET' && parts.length === 0) {
      const { apkBlock, apkInfo, waBlock } = siteLinks(cfg, releases);
      const html = readFileSync(join(UI, 'landing.html'), 'utf8')
        .replace('{{APK_BLOCK}}', apkBlock)
        .replace('{{APK_INFO}}', apkInfo)
        .replace('{{WA_BLOCK}}', waBlock);
      res.writeHead(200, htmlHeaders());
      res.end(html);
      return true;
    }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'login') { page(res, 'login.html'); return true; }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'dashboard') { page(res, 'dashboard.html'); return true; }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'signup') {
      const wa = siteLinks(cfg).waNumber;
      const html = readFileSync(join(UI, 'signup.html'), 'utf8').replace('{{WA_NUMBER}}', wa);
      res.writeHead(200, htmlHeaders());
      res.end(html);
      return true;
    }
    if (method === 'GET' && parts[0] === 'web' && parts[1] === 'signup.js') {
      res.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-cache', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI, 'signup.js')));
      return true;
    }
    if (method === 'GET' && parts[0] === 'web' && parts[1] === 'site.css') {
      res.writeHead(200, { 'Content-Type': 'text/css; charset=utf-8', 'Cache-Control': 'no-cache', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI, 'site.css')));
      return true;
    }
    if (method === 'GET' && parts[0] === 'web' && parts[1] === 'login.js') {
      res.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-cache', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI, 'login.js')));
      return true;
    }
    if (method === 'GET' && parts[0] === 'web' && parts[1] === 'dashboard.js') {
      res.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-cache', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI, 'dashboard.js')));
      return true;
    }

    if (parts[0] !== 'web' || parts[1] !== 'api') return false;

    if (method === 'POST' && parts[2] === 'login') {
      await login(req, res, await readJson(req));
      return true;
    }
    if (method === 'POST' && parts[2] === 'logout') {
      const raw = cookieValue(req, COOKIE);
      if (raw) db.prepare('DELETE FROM web_sessions WHERE token_hash = ?').run(sha256(raw));
      send(res, 200, { message: 'signed out' }, { 'Set-Cookie': `${COOKIE}=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0${secure}` });
      return true;
    }
    if (method === 'GET' && parts[2] === 'dashboard') {
      const acc = clientSession(req);
      if (!acc) { fail(res, 401, 'sign in required'); return true; }
      dashboard(res, acc);
      return true;
    }
    fail(res, 404, 'not found');
    return true;
  };
}
