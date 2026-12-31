import { listVideos, streamVideo } from './videos.js';
import { RequestError } from './request-auth.js';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { langFor, render, buildPage, esc, t, DEFAULT_LANG, plansBlock, trialText, refundText, contactBlock } from './site.js';

const here = dirname(fileURLToPath(import.meta.url));
const UI = join(here, 'web-ui');
const htmlHeaders = () => ({
  'Content-Type': 'text/html; charset=utf-8',
  'Content-Security-Policy': "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'strict-origin-when-cross-origin',
  'Cache-Control': 'no-cache',
});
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
const CONTENT_PAGES = { '': 'landing', features:'features', guide:'guide', videos: 'videos', pricing: 'pricing', about: 'about', contact: 'contact', privacy: 'privacy', terms: 'terms', refund: 'refund' };

export function createWebRoutes(db, cfg, releases, analytics) {
  const secure = process.env.NODE_ENV === 'production' ? '; Secure' : '';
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
    if (name === 'features') return { WA_BLOCK: links.waBlock };
    if (name === 'landing') return { APK_BLOCK: links.apkBlock, APK_INFO: links.apkInfo, WA_BLOCK: links.waBlock };
    if (name === 'pricing') return { TRIAL_TEXT: esc(trialText(cfg.trialDays, lang)), PLANS_BLOCK: plansBlock(publicPlans(db,cfg), lang, waButton ? `<p>${waButton}</p>` : '') };
    if (name === 'contact') return { CONTACT_BLOCK: contactBlock(cfg, lang) };
    if (name === 'privacy') return { BACKUP_KEEP: esc(cfg.routerBackupKeep), BACKUP_KEEP_BIN: esc(cfg.routerBackupKeepBinary) };
    if (name === 'refund') return { REFUND_TEXT: esc(refundText(cfg.refundDays, lang)) };
    return {};
  }

  function contentPage(req, res, route, videoId) {
    const { lang, remember } = langFor(req);
    const name = CONTENT_PAGES[route];
    const vars = contentVars(name, lang);
    let title = t(lang, `page.${name}.title`);
    if (name === 'videos') {
      const videos = listVideos(db);
      const active = videoId ? videos.find(v => v.id === videoId) : videos[0];
      if (videoId && !active) throw new RequestError(404, 'Video not found');
      if (active) title = active.title + ' — ARAM-TEK';
      vars.PLAYER = videoLibrary(videos, active, lang);
    }
    const body = render(readFileSync(join(UI, 'pages', `${name}.${lang}.html`), 'utf8'), lang, vars);
    res.once("finish", () => { if (res.statusCode === 200) analytics?.page(req, route); });
    sendPage(res, lang, remember, buildPage({
      lang, path: videoId ? `/videos/${videoId}` : '/' + route, body,
      title, description: t(lang, `page.${name}.desc`),
    }));
  }

  return async function handleWeb(req, res, parts, method) {
    if (parts[0] === 'videos' && parts.length === 2) {
      const media = /^([1-9]\d{0,14})\.mp4$/.exec(parts[1]);
      if (media && (method === 'GET' || method === 'HEAD')) {
        await streamVideo(req, res, db, cfg, Number(media[1]));
        return true;
      }
      if (method === 'GET' && /^[1-9]\d{0,14}$/.test(parts[1])) {
        contentPage(req, res, 'videos', Number(parts[1]));
        return true;
      }
    }
    if (method === 'GET' && parts.length === 0) { contentPage(req, res, ''); return true; }
    if (method === 'GET' && parts.length === 1 && Object.hasOwn(CONTENT_PAGES, parts[0]) && parts[0] !== '') { contentPage(req, res, parts[0]); return true; }
    if (method === 'GET' && parts.length===2 && parts[0] === 'web' && parts[1] === 'site.css') {
      res.writeHead(200, { 'Content-Type': 'text/css; charset=utf-8', 'Cache-Control': 'no-cache', 'X-Content-Type-Options': 'nosniff' });
      res.end(readFileSync(join(UI, 'site.css')));
      return true;
    }
    return false;
  };
}
export function publicPlans(db,cfg) {
  const row=db.prepare('SELECT plans FROM storefront WHERE id=1').get();
  return row ? JSON.parse(row.plans) : cfg.plans ?? [];
}

// One player per page so the browser only requests the selected recording.
function videoLibrary(videos, active, lang) {
  const label = key => esc(t(lang, key));
  if (!active) return `<div class="card tutorial-empty">
    <p>${label('videos.empty')}</p><a class="btn" href="/guide">${label('nav.guide')}</a>
  </div>`;
  const links = videos.map(v => `<li><a href="/videos/${v.id}"${v.id === active.id ? ' aria-current="page"' : ''}>
    <span class="play-symbol" aria-hidden="true"></span>
    <span class="tutorial-info"><bdi>${esc(v.title)}</bdi><small dir="ltr">${(v.size / 1048576).toFixed(1)} MB</small></span>
  </a></li>`).join('');
  return `<div class="tutorial-layout">
    <article class="tutorial-player">
      <video src="/videos/${active.id}.mp4" preload="metadata" controls playsinline aria-labelledby="playing"></video>
      <div><h2 id="playing" dir="auto">${esc(active.title)}</h2>
      <a href="/videos/${active.id}.mp4" target="_blank" rel="noopener">${label('videos.open')}</a></div>
    </article>
    <nav class="card tutorial-list" aria-labelledby="playlist">
      <h2 id="playlist">${label('videos.list')} <span class="pill">${videos.length}</span></h2>
      <ul>${links}</ul>
    </nav>
  </div>`;
}
