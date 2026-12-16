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
import { langFor, render, buildPage, esc, t, DEFAULT_LANG, plansBlock, trialText, refundText, contactBlock } from './site.js';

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

/** Public links from config, worded in the page's language. Only https links are shown. */
function siteLinks(cfg, releases, lang = DEFAULT_LANG) {
  // A release uploaded from the owner panel wins over the APK_URL setting.
  const live = releases?.active() ?? null;
  const apk = live ? '/download/app.apk' : (/^https:\/\//.test(cfg.apkUrl ?? '') ? cfg.apkUrl : '');
  const wa = /^\d{8,15}$/.test(cfg.ownerWhatsapp ?? '') ? cfg.ownerWhatsapp : '';
  const apkBlock = apk
    ? `<a class="btn" href="${esc(apk)}" rel="noopener">${esc(t(lang, 'apk.download'))}</a>`
    : `<span class="btn disabled" aria-disabled="true">${esc(t(lang, 'apk.soon'))}</span>`;
  const waBlock = wa
    ? `<a class="btn ghost" href="https://wa.me/${esc(wa)}" rel="noopener">${esc(t(lang, 'wa.chat'))}</a>`
    : '';
  // Version and SHA-256 next to the link, so a downloaded file can be checked against it.
  const apkInfo = live
    ? `<p class="muted">${esc(t(lang, 'apk.version'))} ${esc(live.version_name)} · ${(live.size / 1048576).toFixed(1)} MB<br>SHA-256: <code>${esc(live.sha256)}</code></p>`
    : '';
  return { apkBlock, apkInfo, waBlock, apk, waNumber: wa };
}

// Public pages made of one fragment per language (web-ui/pages/<name>.<lang>.html).
const CONTENT_PAGES = { '': 'landing', pricing: 'pricing', about: 'about', contact: 'contact', privacy: 'privacy', terms: 'terms', refund: 'refund' };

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
    const licences = db.prepare('SELECT id, serial, plan, status, pending_days, starts_at, expires_at FROM licences WHERE account_id = ? ORDER BY id').all(acc.id)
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

  /** Headers for a page in `lang`. When the person just picked the language it is remembered for a year. */
  function pageHeaders(lang, remember) {
    const h = { ...htmlHeaders(), 'Content-Language': lang, Vary: 'Cookie' };
    if (remember) h['Set-Cookie'] = `lang=${lang}; Path=/; Max-Age=31536000; SameSite=Lax${secure}`;
    return h;
  }

  function sendPage(res, lang, remember, html) {
    res.writeHead(200, pageHeaders(lang, remember));
    res.end(html);
  }

  /** Values the fragments of each public page can use. Everything here is already escaped HTML. */
  function contentVars(name, lang) {
    const links = siteLinks(cfg, releases, lang);
    const waButton = links.waBlock;
    if (name === 'landing') return { APK_BLOCK: links.apkBlock, APK_INFO: links.apkInfo, WA_BLOCK: links.waBlock };
    if (name === 'pricing') return { TRIAL_TEXT: esc(trialText(cfg.trialDays, lang)), PLANS_BLOCK: plansBlock(cfg.plans, lang, waButton ? `<p>${waButton}</p>` : '') };
    if (name === 'contact') return { CONTACT_BLOCK: contactBlock(cfg, lang) };
    if (name === 'privacy') return { BACKUP_KEEP: esc(cfg.routerBackupKeep), BACKUP_KEEP_BIN: esc(cfg.routerBackupKeepBinary) };
    if (name === 'refund') return { REFUND_TEXT: esc(refundText(cfg.refundDays, lang)) };
    return {};
  }

  function contentPage(req, res, route) {
    const { lang, remember } = langFor(req);
    const name = CONTENT_PAGES[route];
    const body = render(readFileSync(join(UI, 'pages', `${name}.${lang}.html`), 'utf8'), lang, contentVars(name, lang));
    sendPage(res, lang, remember, buildPage({
      lang, path: route ? `/${route}` : '/', body,
      title: t(lang, `page.${name}.title`), description: t(lang, `page.${name}.desc`),
    }));
  }

  /** Sign-in, sign-up and the client dashboard: same language handling, a plain header. */
  function plainPage(req, res, { name, file, vars = {}, script, actions = '' }) {
    const { lang, remember } = langFor(req);
    const body = render(readFileSync(join(UI, file), 'utf8'), lang, vars);
    sendPage(res, lang, remember, buildPage({
      lang, path: `/${name}`, body, variant: 'plain', narrow: name === 'dashboard' ? '' : 'narrow', robots: true, script,
      title: t(lang, `page.${name}.title`), actions: actions ? render(actions, lang) : '',
    }));
  }

  return async function handleWeb(req, res, parts, method) {
    // Public pages and the sign-in / sign-up / dashboard pages, in Arabic or English.
    if (method === 'GET' && parts.length === 0) { contentPage(req, res, ''); return true; }
    if (method === 'GET' && parts.length === 1 && Object.hasOwn(CONTENT_PAGES, parts[0]) && parts[0] !== '') { contentPage(req, res, parts[0]); return true; }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'login') {
      plainPage(req, res, { name: 'login', file: 'login.html', script: '/web/login.js' });
      return true;
    }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'dashboard') {
      plainPage(req, res, { name: 'dashboard', file: 'dashboard.html', script: '/web/dashboard.js', actions: '<button class="btn ghost" id="logout" type="button">{{t:dash.logout}}</button>' });
      return true;
    }
    if (method === 'GET' && parts.length === 1 && parts[0] === 'signup') {
      plainPage(req, res, { name: 'signup', file: 'signup.html', script: '/web/signup.js', vars: { WA_NUMBER: esc(siteLinks(cfg).waNumber) } });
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
