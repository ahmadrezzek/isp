import { VIDEO_LIMIT, listVideos, uploadVideo, renameVideo, deleteVideo } from './videos.js';
import {currentRouter,identityRevision} from './router-lifecycle.js';
import {RequestError,readJsonObject,ownerOriginAllowed} from './request-auth.js';
import {clientAddress} from './account-controls.js';
import {parsePlans} from './config.js';
import {publicPlans} from './web.js';
import * as slots from './slots.js';
/**
 * Owner panel: a separate login for the app owner (not clients), protected by password + TOTP,
 * with a server-side session cookie. Every change is written to the audit log under the owner's email.
 *
 * Create the owner (prints the two-factor secret once, to add to an authenticator app):
 *   OWNER_PASSWORD='...' MASTER_KEY=... node src/owner.js create owner@example.com
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { randomBytes } from 'node:crypto';
import { hashPassword, verifyPassword, DUMMY_HASH, sha256, nowIso, normalizeEmail, normalizePhone, cleanName, Limiter, encrypt, decrypt } from './util.js';
import { newSecret, matchedTotpStep, otpauthUri } from './totp.js';

const here = dirname(fileURLToPath(import.meta.url));
const UI_DIR = join(here, 'owner-ui');
const SESSION_HOURS = 12;
const COOKIE = 'owner_sid';

const HEADERS_HTML = {
  'Content-Type': 'text/html; charset=utf-8',
  'Content-Security-Policy': "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'X-Robots-Tag': 'noindex, nofollow',
  'Referrer-Policy': 'no-referrer',
  'Cache-Control': 'no-store',
};

function send(res, status, body, headers = {}) {
  const payload = typeof body === 'string' ? body : JSON.stringify(body);
  const type = typeof body === 'string' ? 'text/plain; charset=utf-8' : 'application/json';
  res.writeHead(status, { 'Content-Type': type, 'Content-Length': Buffer.byteLength(payload), 'Cache-Control': 'no-store', ...headers });
  res.end(payload);
}
const fail = (res, status, msg) => send(res, status, { error: msg });

function cookieValue(req, name) {
  const raw = req.headers.cookie ?? '';
  for (const part of raw.split(';')) {
    const [k, ...v] = part.trim().split('=');
    if (k === name) return v.join('=');
  }
  return null;
}

/** Create an owner with a password and a fresh TOTP secret. Returns the secret (show once). */
export function createOwner(db, cfg, email, password) {
  const e = normalizeEmail(email);
  if (!e) throw new Error('invalid email');
  if (password.length < Math.max(12, cfg.minPassword)) throw new Error('owner password must be at least 12 characters');
  if (db.prepare('SELECT id FROM owners WHERE email = ?').get(e)) throw new Error('owner already exists');
  const secret = newSecret();
  db.prepare('INSERT INTO owners (email, password_hash, totp_secret_enc, created_at) VALUES (?, ?, ?, ?)')
    .run(e, hashPassword(password), encrypt(cfg.masterKey, secret), nowIso());
  return { secret, uri: otpauthUri(secret, e) };
}

import {observeLogin,serverStatus} from './account-cloud.js';
export function createOwnerRoutes(db, cfg, wgAdapter, { releases, routerBackups, vpnAccess, clientActions, removal, push, analytics, setupCenter, versions, failedLogins, controls, changingRouters=new Set(), forgetTraffic=()=>{} } = {}) {
  function reportedVersions(id=null) {
    const groups=new Map();
    const rows=db.prepare(`SELECT d.id,d.account_id,d.name,d.created_at,d.last_seen,p.build,r.version_name,
      (SELECT version_code FROM app_releases WHERE status='active' LIMIT 1) AS live_code
      FROM devices d LEFT JOIN push_devices p ON p.device=d.id
      LEFT JOIN app_releases r ON r.version_code=p.build
      WHERE ${id===null?'1=1':'d.account_id=?'}
      ORDER BY d.last_seen DESC`).all(...(id===null?[]:[id]));
    for(const {account_id,...device} of rows){
      if(!groups.has(account_id))groups.set(account_id,[]);
      groups.get(account_id).push(device);
    }
    return groups;
  }
  const purgingAccounts=new Set();
  const limiter = new Limiter(cfg.loginPerMinute, 60_000);
  const ownerLimiter=new Limiter(5,5*60_000);
  const secure = process.env.NODE_ENV === 'production' ? '; Secure' : '';

  function session(req) {
    const raw = cookieValue(req, COOKIE);
    if (!raw) return null;
    const row = db.prepare('SELECT s.id, s.expires_at, o.email, o.id AS owner_id FROM owner_sessions s JOIN owners o ON o.id = s.owner_id WHERE s.token_hash = ?').get(sha256(raw));
    if (!row || !(Date.parse(row.expires_at)>Date.now())) return null;
    return row;
  }

  // accountId ties the entry to a client, so the client can see what the owner did on its account.
  function audit(accountId, actor, action, detail) {
    db.prepare('INSERT INTO audit (at, account_id, actor, action, detail) VALUES (?, ?, ?, ?, ?)').run(nowIso(), accountId ?? null, actor, action, detail ?? null);
  }

  function accountIdOf(parts, i) { return Number(parts[i]); }

  // Password, then TOTP. Sets the owner session cookie and sends the response.
  async function loginWithBody(req, res, body) {
      const ip = clientAddress(req);
      const event=observeLogin(db,res,'owner',ip);
      if (limiter.blocked(ip)) return fail(res, 429, 'too many attempts'), true;
      const owner = db.prepare('SELECT * FROM owners WHERE email = ?').get(normalizeEmail(body.email) ?? '');
      event.email=owner?.email??'';
      const pass = typeof body.password==='string'?body.password:'';
      if(owner && ownerLimiter.blocked(owner.id))return fail(res,429,'too many attempts'),true;
      // Always run the password check to avoid a timing oracle on the email.
      const passOk = verifyPassword(pass, owner?.password_hash ?? DUMMY_HASH);
      if (!owner || !passOk) { limiter.hit(ip); if(owner)ownerLimiter.hit(owner.id);return fail(res, 401, 'invalid credentials'), true; }
      const secret = decrypt(cfg.masterKey, owner.totp_secret_enc);
      const step=matchedTotpStep(secret,body.code);
      if(step===null){limiter.hit(ip);ownerLimiter.hit(owner.id);return fail(res,401,'invalid credentials'),true;}
      const raw = randomBytes(32).toString('base64url');
      const expires = new Date(Date.now() + SESSION_HOURS * 3600_000).toISOString();
      db.exec('BEGIN IMMEDIATE');
      try{
        const consumed=db.prepare(`INSERT INTO owner_totp_last(owner_id,step) VALUES(?,?)
          ON CONFLICT(owner_id) DO UPDATE SET step=excluded.step WHERE excluded.step>owner_totp_last.step`).run(owner.id,step);
        if(!consumed.changes){db.exec('ROLLBACK');limiter.hit(ip);ownerLimiter.hit(owner.id);return fail(res,401,'invalid credentials'),true;}
        db.prepare('DELETE FROM owner_sessions WHERE expires_at<=?').run(nowIso());
        db.prepare('INSERT INTO owner_sessions (owner_id, token_hash, created_at, expires_at) VALUES (?, ?, ?, ?)').run(owner.id, sha256(raw), nowIso(), expires);
        audit(null, `owner:${owner.email}`, 'owner.login', ip);
        db.exec('COMMIT');
      }catch(e){db.exec('ROLLBACK');throw e;}
      limiter.clear(ip);ownerLimiter.clear(owner.id);
      send(res, 200, { role: 'owner', email: owner.email, expires_at: expires }, {
        'Set-Cookie': `${COOKIE}=${raw}; Path=/owner; HttpOnly; SameSite=Strict; Max-Age=${SESSION_HOURS * 3600}${secure}`,
      });
      return true;
  }

  /** Returns true when the request was handled. */
  async function purgeAccount(accountId,actor,check=()=>{}) {
      if(purgingAccounts.has(accountId))return null;
      purgingAccounts.add(accountId);
      const locked=[];
      try{
        check();
        db.prepare('UPDATE accounts SET disabled = 1 WHERE id = ?').run(accountId);
        db.prepare('DELETE FROM devices WHERE account_id = ?').run(accountId);
        const routers=db.prepare('SELECT * FROM routers WHERE account_id=?').all(accountId);
        if(routers.some(r=>changingRouters.has(r.id))) {
          vpnAccess?.syncSoon(accountId);
          audit(accountId,actor,'account.delete_blocked','router change in progress; account disabled');
          return null;
        }
        for(const r of routers){changingRouters.add(r.id);locked.push(r.id);}
        let failures=0;
        if(vpnAccess)failures+=(await vpnAccess.purge(accountId)).failures;
        for(const r of routers){
          if(!r.public_key)continue;
          try{await wgAdapter.removePeer({publicKey:r.public_key});}catch{failures++;}
        }
        if(failures){
          audit(accountId,actor,'account.delete_blocked','WireGuard cleanup failed; account disabled and sessions revoked');
          return null;
        }
        if(routerBackups)for(const r of routers)await routerBackups.quiesce(r.id);
        check();
        if(routers.some(r=>!currentRouter(db,r))||db.prepare('SELECT count(*) n FROM routers WHERE account_id=?').get(accountId).n!==routers.length) return null;
        db.exec('BEGIN');
        try{
          db.prepare('DELETE FROM audit WHERE account_id=?').run(accountId);
          db.prepare('DELETE FROM accounts WHERE id=?').run(accountId);
          audit(null,actor,'account.delete',`account #${accountId} deleted with ${routers.length} router(s)`);
          db.exec('COMMIT');
        }catch(e){db.exec('ROLLBACK');throw e;}
        for(const r of routers)forgetTraffic(r.id);
        if(routerBackups)for(const r of routers)await routerBackups.cleanupDirectory(r.id);
        return routers;
      }finally{
        for(const id of locked)changingRouters.delete(id);
        purgingAccounts.delete(accountId);
      }
  }

  async function handleOwner(req, res, parts, method) {
    if (parts[0] !== 'owner') return false;

    // ---- static UI ----------------------------------------------------------------
    if (method === 'GET' && parts.length === 1) {
      res.writeHead(200, HEADERS_HTML);
      res.end(readFileSync(join(UI_DIR, 'index.html')));
      return true;
    }
    if (method === 'GET' && parts.length === 2 && parts[1] === 'app.js') {
      res.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI_DIR, 'app.js')));
      return true;
    }
    if (parts[1] !== 'api') return false;
    if(!['GET','HEAD','OPTIONS'].includes(method)&&!ownerOriginAllowed(req,cfg.publicUrl))return fail(res,403,'origin not allowed'),true;

    // ---- login: password, then TOTP. Two-factor is mandatory. ---------------------
    if (method === 'POST' && parts[2] === 'login' && parts.length===3) {
      return loginWithBody(req, res, await readJsonObject(req)), true;
    }

    // Everything below needs a valid session.
    const s = session(req);
    if (!s) return fail(res, 401, 'sign in required'), true;
    const actor = `owner:${s.email}`;
    const authorize=()=>{
      if(session(req)?.id!==s.id)throw new RequestError(401,'owner session revoked');
      if(parts[2]==='accounts'&&parts.length>=4&&method!=='GET'&&purgingAccounts.has(Number(parts[3])))throw new RequestError(409,'account change in progress');
      if(parts[2]==='accounts' && parts.length>=4 && method!=='GET' && controls.trashed(Number(parts[3])))
        throw new RequestError(409,'استعد الحساب أولاً');
    };
    const readJson=async(req,limit=65536)=>{
      const body=await readJsonObject(req,limit);authorize();return body;
    };

    if(method==='POST' && parts.length===3 && ['trash','restore'].includes(parts[2])){
      const {ids,confirm_email}=await readJson(req)??{};
      if(!Array.isArray(ids)||!ids.length||ids.length>300||!ids.every(id=>Number.isSafeInteger(id)&&id>0)||new Set(ids).size!==ids.length)
        return fail(res,400,'تحقق من التحديد (حتى 300 حساب)'),true;
      if(ids.some(id=>purgingAccounts.has(id)))return fail(res,409,'account change in progress'),true;
      const individual=ids.length===1 && !!confirm_email && db.prepare('SELECT email FROM accounts WHERE id=?').get(ids[0])?.email===confirm_email;
      if(confirm_email&&!individual)return fail(res,400,'البريد غير مطابق'),true;
      if(!controls.move(ids,parts[2]==='restore',(id,action)=>audit(id,actor,action,null),individual))
        return fail(res,409,'تغيرت البيانات أو يوجد حساب محمي. حدّث القائمة.'),true;
      for(const id of ids)vpnAccess?.syncSoon(id);
      return send(res,200,{count:ids.length}),true;
    }
    if(parts[2]==='accounts' && parts.length>=4 && method!=='GET'){
      const id=Number(parts[3]);
      if(purgingAccounts.has(id))return fail(res,409,'account change in progress'),true;
      if(Number.isSafeInteger(id)&&controls.trashed(id))return fail(res,409,'استعد الحساب أولاً'),true;
      if(method==='POST'&&parts.length===5&&parts[4]==='unlock'&&Number.isSafeInteger(id)){
        if(!db.prepare('SELECT id FROM accounts WHERE id=?').get(id))return fail(res,404,'unknown account'),true;
        controls.reset(id);
        audit(id,actor,'account.unlock',null);
        return send(res,200,{id}),true;
      }
    }
    if(method==='GET'&&parts.length===3&&parts[2]==='server-status'){
      res.setHeader('Cache-Control','private, no-store');
      return send(res,200,await serverStatus(db,cfg.dbPath)),true;
    }
    if(method==='GET'&&parts.length===3&&parts[2]==='login-failures'){
      res.setHeader('Cache-Control','private, no-store');
      return send(res,200,failedLogins.report()),true;
    }
    if(parts.length===3 && parts[2]==='script-versions'){
      res.setHeader('Cache-Control','private, no-store');
      if(method==='GET')return send(res,200,versions.report()),true;
      if(method!=='POST'||!/^application\/json/i.test(req.headers['content-type']||''))return fail(res,415,'JSON required'),true;
      const b=await readJson(req,150000);
      const result=versions.change(b);
      if(!result)return fail(res,409,'تغيّرت الحالة أو القيم غير صالحة. حدّث الصفحة.'),true;
      if(!result.error&&['pilot','publish','draft','cancel','commitText','saveText'].includes(b.action))audit(null,actor,'script.'+b.action,'v'+(result.saved??result.id)+(b.action==='pilot'?' router '+b.target:''));
      return send(res,200,result),true;
    }
    if(parts.length===3 && parts[2]==='setup-center'){
      res.setHeader('Cache-Control','private, no-store');
      if(method==='GET')return send(res,200,setupCenter.report()),true;
      if(method!=='POST'||!/^application\/json/i.test(req.headers['content-type']||''))return fail(res,415,'JSON required'),true;
      const policy=setupCenter.publish(await readJson(req,1024));
      if(!policy)return fail(res,409,'تحقق من القيم وحدّث الصفحة'),true;
      audit(null,actor,'setup.publish',String(policy.revision));
      return send(res,200,policy),true;
    }
    if (method==='GET' && parts.length===3 && parts[2]==='analytics') {
      res.setHeader('Cache-Control','private, no-store');
      send(res,200,analytics.report());
      return true;
    }
    if(parts[2]==='push'){
      if(method==='GET')return send(res,200,push.status()),true;
      if(method!=='POST'||!/^application\/json/i.test(req.headers['content-type']||''))return fail(res,415,'JSON required'),true;
      const id=Number(parts[3]),text=String((await readJson(req)).body??'').trim();
      if(!text||text.length>600||!db.prepare('SELECT 1 FROM accounts WHERE id=? AND disabled=0').get(id))return fail(res,400,'تحقق من الحساب ونص الإشعار'),true;
      const count=push.queue(id,'direct',text);
      if(!count)return fail(res,409,'تحقق من إعداد Firebase وتسجيل هاتف العميل'),true;
      audit(id,actor,'push.direct',String(count));
      return send(res,200,{count}),true;
    }
    if(parts[2]==='support'){
      const id=Number(parts[3]);
      if(parts[3]!==undefined&&!db.prepare('SELECT id FROM accounts WHERE id=?').get(id))return fail(res,404,'unknown account'),true;
      if(method==='POST'){
        if(!/^application\/json/i.test(req.headers['content-type']||''))return fail(res,415,'JSON required'),true;
        const body=String((await readJson(req)).body??'').trim();
        if(body.length>1500||(!body&&id))return fail(res,400,'invalid message'),true;
        if(id)db.prepare('INSERT INTO support_chat(account_id,staff,body,stamp) VALUES(?,1,?,?)').run(id,body,Date.now());
        else db.prepare('INSERT OR REPLACE INTO bulletin VALUES(1,?,?)').run(body,Date.now());
        if(id)push.queue(id,'support','رد فريق الدعم على محادثتك. افتح قسم الدعم لقراءة الرد.');
        else if(body)push.queue(null,'announcement',body);
        audit(id||null,actor,id?'support.reply':'bulletin.update',null);
      }else if(method!=='GET')return fail(res,405,'method'),true;
      return send(res,200,id?{messages:db.prepare('SELECT staff,body,stamp FROM support_chat WHERE account_id=? ORDER BY id DESC LIMIT 60').all(id).reverse()}:{
        notice:db.prepare('SELECT body FROM bulletin WHERE id=1').get()?.body??'',
        threads:db.prepare('SELECT a.id,a.email,a.network_name,c.staff FROM support_chat c JOIN accounts a ON a.id=c.account_id WHERE c.id=(SELECT max(id) FROM support_chat WHERE account_id=a.id) ORDER BY c.staff,c.id DESC').all()
      }),true;
    }
    if(parts[2]==='prices' && parts.length===3) {
      if(method==='GET') return send(res,200,{plans:publicPlans(db,cfg)}),true;
      if(method==='POST') {
        if(!/^application\/json(?:;|$)/i.test(req.headers['content-type']||'')) return fail(res,415,'JSON required'),true;
        const {plans}=await readJson(req);
        const clean=parsePlans(JSON.stringify(plans));
        if(!Array.isArray(plans)||plans.length!==clean.length||clean.some(p=>Math.abs(p.usd*100-Math.round(p.usd*100))>1e-7 || p.usd<0.01))
          return fail(res,400,'تحقق من السعر والمدة وعدم تكرار المدة'),true;
        db.prepare('INSERT OR REPLACE INTO storefront(id,plans) VALUES(1,?)').run(JSON.stringify(clean));
        audit(null,actor,'prices.update',JSON.stringify(clean));
        return send(res,200,{plans:clean}),true;
      }
    }
    if (removal && method==='POST' && parts[2]==='routers' && parts.length===5 && parts[4]==='removal') {
      const id=Number(parts[3]);
      const b=await readJson(req);
      if(changingRouters.has(id)||purgingAccounts.has(b.owner)||!removal.queue(id,actor,b)) return fail(res,409,'تحقق من التفويض والرقم التسلسلي وحالة الطلب'),true;
      audit(b.owner,actor,b.cancel?'removal.cancel':'removal.queue',id+' '+b.scope);
      send(res,200,removal.status(id));
      return true;
    }
    if (method === 'POST' && parts[2] === 'logout') {
      db.prepare('DELETE FROM owner_sessions WHERE token_hash = ?').run(sha256(cookieValue(req, COOKIE)));
      audit(null, actor, 'owner.logout', null);
      send(res, 200, { message: 'signed out' }, { 'Set-Cookie': `${COOKIE}=; Path=/owner; HttpOnly; SameSite=Strict; Max-Age=0${secure}` });
      return true;
    }
    if (method === 'GET' && parts[2] === 'me') {
      send(res, 200, { email: s.email, expires_at: s.expires_at });
      return true;
    }

    if (method === 'GET' && parts[2] === 'accounts' && parts.length === 3) {
      const rows = db.prepare(`
        SELECT a.id, a.email, a.phone, a.full_name, a.network_name, a.created_at, a.disabled, a.activated_at,a.device_limit,
          (SELECT COUNT(*) FROM routers WHERE account_id=a.id) router_count,
          t.expires trash_until, l.until_ms locked_until
        FROM accounts a LEFT JOIN account_trash t ON t.account=a.id
        LEFT JOIN account_locks l ON l.account=a.id ORDER BY a.id DESC
      `).all();
      const lic = db.prepare('SELECT id, account_id, serial, plan, status, pending_days, starts_at, expires_at FROM licences ORDER BY id').all();
      const byAcc = new Map();
      for (const l of lic) {
        if (!byAcc.has(l.account_id)) byAcc.set(l.account_id, []);
        byAcc.get(l.account_id).push(l);
      }
      const now = Date.now();
      const versions=reportedVersions();
      send(res, 200, rows.map((a) => ({
        ...a, protected:controls.protectedId(a.id), effective_limit:a.device_limit??cfg.maxDevices, app_versions:versions.get(a.id)??[],
        licences: (byAcc.get(a.id) ?? []).map((l) => ({ ...l, grace:slots.deadline(l)>now && Date.parse(l.expires_at)<=now, active: l.status === 'active' && Date.parse(l.expires_at) > now })),
      })));
      return true;
    }

    if (cfg.wgAdapter==='ubuntu' && method==='POST' && parts.length===5 &&
        parts[2]==='accounts' && parts[4]==='wireguard') {
      if (!req.headers['content-type']?.startsWith('application/json')) return fail(res,415,'JSON required'), true;
      const accountId=accountIdOf(parts,3);
      const {role,id,action}=await readJson(req);
      if (!['phone','router'].includes(role) || !Number.isSafeInteger(id) ||
          !['disable','enable','remove'].includes(action)) return fail(res,400,'invalid peer action'),true;
      if(role==='router'&&changingRouters.has(id))return fail(res,409,'router change in progress'),true;
      const table=role==='router'?'routers':'vpn_peers';
      const row=db.prepare(`SELECT public_key,tunnel_ip FROM ${table} WHERE id=? AND account_id=?`).get(id,accountId);
      if (!row?.public_key) return fail(res,404,'peer not found'),true;
      if (action==='disable') db.prepare('INSERT OR IGNORE INTO wg_blocked(pub) VALUES(?)').run(row.public_key);
      if (action==='enable') db.prepare('DELETE FROM wg_blocked WHERE pub=?').run(row.public_key);
      if (action==='remove') {
        if (role==='phone') db.prepare('UPDATE vpn_peers SET session_hash=NULL WHERE id=?').run(id);
        else db.prepare('UPDATE routers SET public_key=NULL, enrolled_at=NULL, enroll_hash=NULL, enroll_expires=NULL, router_token_hash=NULL WHERE id=?').run(id);
      }
      audit(accountId,actor,'wg.'+action,role+' '+row.tunnel_ip);
      try { await wgAdapter.sync(); }
      catch { return fail(res,503,'حُفظ التغيير وستُعاد محاولة المزامنة تلقائياً'),true; }
      send(res,200,{ok:true});
      return true;
    }

    if(method==='POST' && parts.length===5 && parts[2]==='accounts' && ['device-limit','end-session'].includes(parts[4])){
      const id=accountIdOf(parts,3);
      const body=await readJson(req);
      if(!db.prepare('SELECT id FROM accounts WHERE id=?').get(id))return fail(res,404,'account not found'),true;
      if(parts[4]==='end-session'){
        if(!Number.isSafeInteger(body?.device) || !db.prepare('DELETE FROM devices WHERE account_id=? AND id=?').run(id,body.device).changes)
          return fail(res,404,'الجلسة غير موجودة'),true;
        audit(id,actor,'device.logout',String(body.device));
        const syncResult=await vpnAccess?.syncSoon(id);
        return send(res,200,{ok:true,vpn_pending:!!vpnAccess&&syncResult?.failures!==0}),true;
      }else{
        const value=body?.limit;
        if(value!==null&&(!Number.isSafeInteger(value)||value<1))return fail(res,400,'أدخل عددًا صحيحًا موجبًا'),true;
        const used=db.prepare('SELECT COUNT(*) n FROM devices WHERE account_id=?').get(id).n;
        if(used>(value??cfg.maxDevices))return fail(res,409,'أنه جلسات الأجهزة الزائدة أولًا'),true;
        db.prepare('UPDATE accounts SET device_limit=? WHERE id=?').run(value,id);
        audit(id,actor,'device.limit',String(value??'default'));
      }
      return send(res,200,{ok:true}),true;
    }

    // One client's file: everything the owner needs to see about them on one page (no keys, no tokens, no hashes).
    if (method === 'GET' && parts[2] === 'accounts' && parts.length === 4) {
      const accountId = accountIdOf(parts, 3);
      const account = db.prepare('SELECT id, email, phone, full_name, network_name, created_at, activated_at, disabled, device_limit FROM accounts WHERE id = ?').get(accountId);
      if (!account) return fail(res, 404, 'account not found'), true;
      const now = Date.now();
      const licences = db.prepare('SELECT id, serial, plan, status, pending_days, starts_at, expires_at FROM licences WHERE account_id = ? ORDER BY id').all(accountId)
        .map((l) => ({ ...l, grace:slots.deadline(l)>now && Date.parse(l.expires_at)<=now, active: l.status === 'active' && Date.parse(l.expires_at) > now }));
      const routers = db.prepare(`
        SELECT r.id, r.name, r.serial, r.tunnel_ip, r.enrolled_at, r.last_seen, r.latency_ms, r.backup_checked_at,
               m.cpu, m.mem_free_kb, m.mem_total_kb,
               (SELECT COUNT(*) FROM router_backups b WHERE b.router_id = r.id AND b.kind = 'rsc') AS rsc_copies,
               (SELECT COUNT(*) FROM router_backups b WHERE b.router_id = r.id AND b.kind = 'backup') AS binary_copies,
               (SELECT MAX(created_at) FROM router_backups b WHERE b.router_id = r.id) AS last_copy_at
        FROM routers r LEFT JOIN metrics m ON m.id=(SELECT id FROM metrics WHERE router_id=r.id ORDER BY id DESC LIMIT 1)
        WHERE r.account_id = ? ORDER BY r.id`).all(accountId)
        .map((r) => ({ ...r, online: !!r.last_seen && now - Date.parse(r.last_seen) < cfg.onlineSeconds * 1000 }));
      const phones = db.prepare('SELECT tunnel_ip, on_hub, created_at FROM vpn_peers WHERE account_id = ? ORDER BY id').all(accountId)
        .map((p) => ({ tunnel_ip: p.tunnel_ip, on_hub: !!p.on_hub, created_at: p.created_at }));
      const devices = reportedVersions(accountId).get(accountId)??[];
      send(res, 200, {
        account, licences, routers, phones, devices, default_limit:cfg.maxDevices,
        ...(cfg.wgAdapter === 'ubuntu' ? {wgPeers: db.prepare(`
          SELECT role,id,ip, pub IN (SELECT pub FROM wg_blocked) AS blocked FROM (
            SELECT 'router' role,id,tunnel_ip ip, public_key pub FROM routers WHERE account_id=? AND public_key IS NOT NULL
            UNION ALL SELECT 'phone',id,tunnel_ip,public_key FROM vpn_peers WHERE account_id=?
          )`).all(accountId, accountId)} : {}),
        vpn_allowed: vpnAccess ? vpnAccess.entitled(accountId) : null,
        actions_total: clientActions ? clientActions.count(accountId) : 0,
      });
      return true;
    }

    // What the client did in the app (see client-actions.js), newest first.
    if (method === 'GET' && parts[2] === 'accounts' && parts[4] === 'actions' && parts.length === 5) {
      const accountId = accountIdOf(parts, 3);
      if (!db.prepare('SELECT id FROM accounts WHERE id = ?').get(accountId)) return fail(res, 404, 'account not found'), true;
      const q = new URL(req.url, 'http://x').searchParams;
      send(res, 200, clientActions ? clientActions.list(accountId, { limit: q.get('limit'), before: q.get('before') }) : { actions: [], next_before: null });
      return true;
    }

    // The server's own trail for this account: logins, licence changes, router changes, what the owner did.
    if (method === 'GET' && parts[2] === 'accounts' && parts[4] === 'audit' && parts.length === 5) {
      const accountId = accountIdOf(parts, 3);
      if (!db.prepare('SELECT id FROM accounts WHERE id = ?').get(accountId)) return fail(res, 404, 'account not found'), true;
      send(res, 200, db.prepare('SELECT at, actor, action, detail FROM audit WHERE account_id = ? ORDER BY id DESC LIMIT 100').all(accountId));
      return true;
    }

    // Delete an account for good, with everything that belongs to it. The owner must type the account's email.
    //   1. the account is locked first (disabled, signed out everywhere), so nothing new can happen to it;
    //   2. phones and routers are taken off the hub. If the hub cannot be reached nothing is deleted and the owner
    //      can try again: a peer left behind on the hub would be a way in that nobody is watching;
    //   3. the backup files, then the rows (the rest follows by ON DELETE CASCADE) and the account's audit entries;
    //   4. one line stays in the audit trail: who deleted account number N, and when. No name, no email.
    // This exists only here, behind the password + TOTP session: the legacy /admin API has no way to destroy an account.
    if (parts[2]==='accounts' && ((method==='DELETE' && parts.length===4) ||
        (method==='POST' && parts.length===5 && parts[4]==='delete'))) {
      if(method==='POST'&&!/^application\/json(?:;|$)/i.test(req.headers['content-type']||''))return fail(res,415,'JSON required'),true;
      const accountId = accountIdOf(parts, 3);
      const account = db.prepare('SELECT id, email FROM accounts WHERE id = ?').get(accountId);
      if (!account) return fail(res, 404, 'account not found'), true;
      const body = await readJson(req);
      if (!normalizeEmail(body?.confirm_email)||normalizeEmail(body.confirm_email)!==normalizeEmail(account.email))
        return fail(res,400,'البريد غير مطابق لبريد الحساب'),true;

      let routers;
      try { routers=await purgeAccount(accountId,actor,()=>{
        if(session(req)?.id!==s.id)throw new RequestError(401,'owner session revoked');
        if(db.prepare('SELECT email FROM accounts WHERE id=?').get(accountId)?.email!==account.email)throw new RequestError(409,'account changed');
      }); }
      catch(e){
        if(e instanceof RequestError)throw e;
        console.error('owner account deletion',accountId,e.code||'unknown');
        return fail(res,500,['EACCES','EPERM','EROFS'].includes(e.code)?
          'تعذّر حذف النسخ. تحقّق من أذونات مجلد النسخ الاحتياطية على الخادم.':
          'لم يكتمل الحذف. راجع سجل isp-server ورقم الحساب قبل إعادة المحاولة.'),true;
      }
      if(!routers) return fail(res,502,'تعذّرت إزالة اتصال WireGuard. عُطّل الحساب ولم يكتمل الحذف. تحقق من aram-wg ثم أعد المحاولة.'), true;
      send(res, 200, {
        deleted: accountId,
        routers: routers.length,
        // The customer's router keeps its own setup and keeps trying to reach the server. Run this on it to clean it.
        router_cleanup: [
          '/system scheduler remove [find where name~"^aramtek"]',
          '/ip address remove [find where interface="wg-isp"]',
          '/interface wireguard peers remove [find where interface="wg-isp"]',
          '/interface wireguard remove [find where name="wg-isp"]',
        ].join('\n'),
      });
      return true;
    }

    if (method === 'POST' && parts[2] === 'accounts' && parts.length === 3) {
      const body = await readJson(req);
      const email = normalizeEmail(body.email);
      const phone = normalizePhone(body.phone);
      const fullName = cleanName(body.full_name ?? '', 80);
      const networkName = cleanName(body.network_name ?? '', 80);
      const pass = String(body.password ?? '');
      if (!email) return fail(res, 400, 'invalid email'), true;
      if (!phone) return fail(res, 400, 'invalid phone (include country code, no leading zero)'), true;
      if (!fullName || !networkName) return fail(res, 400, 'name and network name are required'), true;
      if (pass.length < cfg.minPassword) return fail(res, 400, `password must be at least ${cfg.minPassword} characters`), true;
      if (db.prepare('SELECT id FROM accounts WHERE email = ? OR phone = ?').get(email, phone)) return fail(res, 409, 'email or phone already registered'), true;
      const id = Number(db.prepare('INSERT INTO accounts (email, phone, password_hash, full_name, network_name, created_at, activated_at) VALUES (?, ?, ?, ?, ?, ?, ?)')
        .run(email, phone, hashPassword(pass), fullName, networkName, nowIso(), nowIso()).lastInsertRowid);
      audit(id, actor, 'account.create', networkName);
      send(res, 200, { id });
      return true;
    }

    // A licence authorises one router; it carries no serial up front. The client attaches it to
    // whichever real router they add from the app, which is when `serial` gets filled in (see /routers
    // in app.js). This also means one account can only ever have one router at a time, regardless of
    // how many licences it holds.
    if (method === 'POST' && parts[2] === 'accounts' && parts[4] === 'licences') {
      const accountId = accountIdOf(parts, 3);
      if (!db.prepare('SELECT id FROM accounts WHERE id = ?').get(accountId)) return fail(res, 404, 'account not found'), true;
      const body = await readJson(req);
      const days = Number(body.days ?? 30);
      if (!Number.isInteger(days) || days < 0 || days > 3650) return fail(res, 400, 'days must be 0 to 3650'), true;
      const demo=body.demo===true,n=demo?1:body.routers??1;
      if(!Number.isInteger(n)||n<1||n>100)return fail(res,400,'invalid router count'),true;
      if(demo&&db.prepare('SELECT 1 FROM demo_used WHERE account_id=?').get(accountId))return fail(res,409,'تم منح التجربة لهذا الحساب'),true;
      let issued;
      db.exec('BEGIN IMMEDIATE');
      try{
        if(demo)db.prepare('INSERT INTO demo_used VALUES(?)').run(accountId);
        for(let i=0;i<n;i++)issued=slots.issue(db,accountId,demo?cfg.trialDays:days,demo?'demo3':'paid');
        db.exec('COMMIT');
      }catch(e){db.exec('ROLLBACK');throw e}
        audit(accountId, actor, 'licence.create', `${n} × +${demo?cfg.trialDays:days}d`);
      vpnAccess?.syncSoon(accountId);
      send(res, 200, issued);
      return true;
    }

    if (method === 'POST' && parts[2] === 'licences' && parts[4] === 'extend') {
      const lic = db.prepare('SELECT * FROM licences WHERE id = ?').get(Number(parts[3]));
      if (!lic) return fail(res, 404, 'licence not found'), true;
      const body = await readJson(req);
      const days = Number(body.days);
      if (!Number.isInteger(days) || days <= 0 || days > 3650) return fail(res, 400, 'days must be 1 to 3650'), true;
      const extended=slots.extend(db,lic.id,days);
        audit(lic.account_id, actor, 'licence.extend', `${lic.serial ?? 'no router yet'} +${days}`);
      vpnAccess?.syncSoon(lic.account_id);
      send(res, 200, extended);
      return true;
    }

    if (method === 'POST' && parts[2] === 'accounts' && parts[4] === 'password') {
      const accountId = accountIdOf(parts, 3);
      const body = await readJson(req);
      const pass = String(body.password ?? '');
      if (pass.length < cfg.minPassword) return fail(res, 400, `password must be at least ${cfg.minPassword} characters`), true;
      const r = db.prepare('UPDATE accounts SET password_hash = ? WHERE id = ?').run(hashPassword(pass), accountId);
      if (!r.changes) return fail(res, 404, 'account not found'), true;
      // Sign the client out everywhere after a password reset.
      db.prepare('DELETE FROM devices WHERE account_id = ?').run(accountId);
      controls.reset(accountId);
      audit(accountId, actor, 'account.password_reset', 'password reset by owner');
      const syncResult=await vpnAccess?.syncSoon(accountId);
      send(res, 200, { message: 'password changed; the client is signed out on all devices',vpn_pending:!!vpnAccess&&syncResult?.failures!==0 });
      return true;
    }

    if (method === 'POST' && parts[2] === 'accounts' && parts[4] === 'activate') {
      const accountId = accountIdOf(parts, 3);
      const acc = db.prepare('SELECT id, activated_at FROM accounts WHERE id = ?').get(accountId);
      if (!acc) return fail(res, 404, 'account not found'), true;
      if (!acc.activated_at) {
        db.prepare('UPDATE accounts SET activated_at = ? WHERE id = ?').run(nowIso(), accountId);
        audit(accountId, actor, 'account.activate', null);
      }
      send(res, 200, { id: accountId, activated: true });
      return true;
    }

    if (method === 'POST' && parts[2] === 'accounts' && parts[4] === 'disabled') {
      const accountId = accountIdOf(parts, 3);
      const body = await readJson(req);
      if(typeof body.disabled!=='boolean')return fail(res,400,'disabled must be boolean'),true;
      const disabled = body.disabled ? 1 : 0;
      const r = db.prepare('UPDATE accounts SET disabled = ? WHERE id = ?').run(disabled, accountId);
      if (!r.changes) return fail(res, 404, 'account not found'), true;
      audit(accountId, actor, disabled ? 'account.disable' : 'account.enable', null);
      const synced=await vpnAccess?.syncSoon(accountId);
      send(res, 200, { id: accountId, disabled: !!disabled, vpn_pending:!!vpnAccess&&synced?.failures!==0 });
      return true;
    }

    if (method === 'GET' && parts[2] === 'routers' && parts.length === 3) {
      const rows = db.prepare(`
        SELECT r.id, r.name, r.serial, r.tunnel_ip, r.enrolled_at, r.last_seen, r.latency_ms, r.public_key,r.router_token_hash,r.enroll_hash,
               a.id AS account_id, a.email, a.network_name,
               EXISTS(SELECT 1 FROM router_sync WHERE router=r.id) synced,
               EXISTS(SELECT 1 FROM router_backups b JOIN backup_origin o ON o.copy=b.id WHERE b.router_id=r.id AND o.serial=r.serial) backed_up,
               m.cpu, m.mem_free_kb, m.mem_total_kb
        FROM routers r JOIN accounts a ON a.id = r.account_id
        LEFT JOIN metrics m ON m.id=(SELECT id FROM metrics WHERE router_id=r.id ORDER BY id DESC LIMIT 1)
        ORDER BY r.id DESC
      `).all();
      const limit = cfg.onlineSeconds * 1000;
      const now = Date.now();
      send(res, 200, rows.map((r) => {
        const identity_revision=identityRevision(r);
        const {public_key,router_token_hash,enroll_hash,...visible}=r;
        return {...visible,identity_revision,removal:removal?.status(r.id),online:!!r.last_seen&&now-Date.parse(r.last_seen)<limit};
      }));
      return true;
    }

    if (method === 'DELETE' && parts[2] === 'routers' && parts.length === 4) {
      const routerId = Number(parts[3]);
      const router = db.prepare('SELECT * FROM routers WHERE id = ?').get(routerId);
      if (!router) return fail(res, 404, 'router not found'), true;
      const body=await readJson(req,1024);
      if(changingRouters.has(routerId)||purgingAccounts.has(router.account_id)||!currentRouter(db,router)||body.expected_revision!==identityRevision(router))return fail(res,409,'router changed; refresh and confirm again'),true;
      changingRouters.add(routerId);
      try{
        if(router.public_key){
          try{await wgAdapter.removePeer({publicKey:router.public_key});}
          catch{return fail(res,502,'could not remove the peer from the hub; try again'),true;}
        }
        try{
          if(routerBackups)await routerBackups.quiesce(routerId);
          authorize();
          if(!currentRouter(db,router)||!db.prepare('DELETE FROM routers WHERE id=? AND account_id=?').run(routerId,router.account_id).changes)throw new RequestError(409,'router changed');
        }catch(e){
          if(router.public_key&&currentRouter(db,router)&&slots.eligible(db,router)?.status==='active'){
            try{await wgAdapter.addPeer({publicKey:router.public_key,tunnelIp:router.tunnel_ip});}
            catch{return fail(res,502,'router unchanged; peer recovery required'),true;}
          }
          throw e;
        }
        forgetTraffic(routerId);
        if(routerBackups)await routerBackups.cleanupDirectory(routerId);
        audit(router.account_id,actor,'router.remove',router.serial??router.name);
        vpnAccess?.syncSoon(router.account_id);
        send(res,200,{message:'router removed'});return true;
      }finally{changingRouters.delete(routerId);}
    }

    // Router backups: list, compare and download a client's exports (see router-backups.js).
    if (parts[2] === 'routers' && parts[4] === 'backups' && routerBackups) {
      await routerBackups.handleOwnerPath(req, res, parts, method, { actor, audit, authorize });
      return true;
    }

    if (parts[2] === 'videos') {
      const log = (action, detail) => audit(null, actor, action, detail);
      if (parts.length === 3 && method === 'GET') {
        send(res, 200, { videos: listVideos(db), max_bytes: cfg.videoMaxBytes ?? VIDEO_LIMIT });
      } else if (parts.length === 3 && method === 'POST') {
        send(res, 201, await uploadVideo(req, db, cfg, authorize, log));
      } else if (parts.length === 4 && /^[1-9]\d{0,14}$/.test(parts[3]) && method === 'PATCH') {
        if (!/^application\/json(?:;|$)/i.test(req.headers['content-type'] || ''))
          throw new RequestError(415, 'JSON required');
        renameVideo(db, Number(parts[3]), (await readJson(req, 2048)).title, log);
        send(res, 200, { ok: true });
      } else if (parts.length === 4 && /^[1-9]\d{0,14}$/.test(parts[3]) && method === 'DELETE') {
        deleteVideo(db, cfg, Number(parts[3]), log);
        send(res, 200, { ok: true });
      } else fail(res, 404, 'not found');
      return true;
    }

    // App releases: upload an APK, roll back to an older one, delete an archived one (see releases.js).
    if (parts[2] === 'releases' && releases) {
      await releases.handleOwnerApi(req, res, parts, method, actor, audit, authorize);
      return true;
    }

    if (method === 'GET' && parts[2] === 'audit') {
      const rows = db.prepare('SELECT at, actor, action, detail, account_id FROM audit ORDER BY id DESC LIMIT 200').all();
      send(res, 200, rows);
      return true;
    }

    return fail(res, 404, 'not found'), true;
  }

  handleOwner.finishRemoval=async id=>{
    try {
      const g=removal.claim(id);
      if(!g) return;
      if(g.scope==='account') {
        if(!await purgeAccount(g.owner,g.actor,()=>{if(!removal.stillFinalizing(g,true))throw Error('removal changed');})) removal.review(id);
        return;
      }
      if(changingRouters.has(id)){removal.review(id);return;}
      changingRouters.add(id);
      try{
      await wgAdapter.removePeer({publicKey:g.pub});
      if(!db.prepare('SELECT id FROM routers WHERE id=? AND account_id=? AND serial=? AND public_key=? AND router_token_hash=?').get(id,g.owner,g.serial,g.pub,g.token_hash)) {
        removal.review(id); return;
      }
      if(routerBackups) await routerBackups.quiesce(id);
      if(!removal.stillFinalizing(g)){removal.review(id);return;}
      const del=db.prepare('DELETE FROM routers WHERE id=? AND account_id=? AND serial=? AND public_key=? AND router_token_hash=?').run(id,g.owner,g.serial,g.pub,g.token_hash);
      if(!del.changes) { removal.review(id); return; }
      forgetTraffic(id);
      if(routerBackups)await routerBackups.cleanupDirectory(id);
      audit(g.owner,g.actor,'removal.complete',String(id));
      vpnAccess?.syncSoon(g.owner);
      }finally{changingRouters.delete(id);}
    } catch { removal.review(id); }
  };
  handleOwner.sweepTrash=()=>controls.sweep(purgeAccount);
  return handleOwner;
}

// ---- CLI -----------------------------------------------------------------------------

if (process.argv[1] && process.argv[1].endsWith('owner.js')) {
  const [cmd, email] = process.argv.slice(2);
  const { loadConfig } = await import('./config.js');
  const { openDb } = await import('./db.js');
  const cfg = loadConfig();
  if (cmd !== 'create' || !email) {
    console.error('usage: OWNER_PASSWORD=... owner.js create <email>');
    process.exit(2);
  }
  const pass = process.env.OWNER_PASSWORD ?? '';
  const db = openDb(cfg.dbPath);
  const { secret, uri } = createOwner(db, cfg, email, pass);
  console.log('owner created:', normalizeEmail(email));
  console.log('two-factor secret (add it to an authenticator app now; it is not shown again):', secret);
  console.log('or scan this URI:', uri);
}
