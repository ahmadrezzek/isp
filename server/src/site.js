/**
 * Arabic / English rendering for the public website. No libraries.
 *
 *   - langFor(req)         which language to answer in: ?lang=, then the "lang" cookie, then Arabic
 *   - render(src, lang, v) fills {{t:key}}, {{h:key}} and {{name}} placeholders; an unknown one is a bug and throws
 *   - buildPage(...)       the shared shell: header, language switch, footer; <html lang dir> follows the language
 *
 * Every value that reaches a page is escaped here, except the blocks this module builds itself from escaped parts.
 * Pages carry no inline script or style (the CSP forbids both).
 */
import { STRINGS } from './site-strings.js';

export const LANGS = ['ar', 'en'];
export const DEFAULT_LANG = 'ar';
export const DIR = { ar: 'rtl', en: 'ltr' };

export const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

export function t(lang, key) {
  const v = STRINGS[lang]?.[key];
  if (v === undefined) throw new Error(`missing text "${key}" for ${lang}`);
  return v;
}

/** Language for this request, and whether the person just chose it (so the server remembers it). */
export function langFor(req) {
  let asked = null;
  try { asked = new URL(req.url, 'http://x').searchParams.get('lang'); } catch { /* bad url: ignore */ }
  if (LANGS.includes(asked)) return { lang: asked, remember: true };
  for (const part of (req.headers.cookie ?? '').split(';')) {
    const [k, ...v] = part.trim().split('=');
    if (k === 'lang' && LANGS.includes(v.join('='))) return { lang: v.join('='), remember: false };
  }
  return { lang: DEFAULT_LANG, remember: false };
}

export function render(src, lang, vars = {}) {
  return src.replace(/\{\{\s*([A-Za-z_][\w.:-]*)\s*\}\}/g, (_m, key) => {
    if (key.startsWith('t:')) return esc(t(lang, key.slice(2)));
    if (key.startsWith('h:')) return t(lang, key); // written in site-strings.js, trusted
    if (Object.hasOwn(vars, key)) return String(vars[key]);
    throw new Error(`unfilled placeholder {{${key}}}`);
  });
}

/** One link to the other language for the same page. `path` is always one of our own fixed paths. */
export function langSwitch(lang, path) {
  const other = t(lang, 'lang.code');
  return `<a class="lang" href="${esc(path)}?lang=${esc(other)}" hreflang="${esc(other)}" lang="${esc(other)}" title="${esc(t(lang, 'lang.title'))}">${esc(t(lang, 'lang.name'))}</a>`;
}

function nav(lang) {
  const link = (href, key) => `<a href="${href}">${esc(t(lang, key))}</a>`;
  return `<nav class="nav" aria-label="${esc(t(lang, 'nav.label'))}">${link('/features','nav.features')}${link('/guide','nav.guide')}${link('/videos','nav.videos')}${link('/pricing', 'nav.pricing')}${link('/about', 'nav.about')}${link('/contact', 'nav.contact')}</nav>`;
}

function footer(lang) {
  const link = (href, key) => `<a href="${href}">${esc(t(lang, key))}</a>`;
  return `<footer class="site muted"><nav aria-label="${esc(t(lang, 'foot.label'))}">${link('/privacy', 'foot.privacy')}${link('/terms', 'foot.terms')}${link('/refund', 'foot.refund')}</nav><span>© ARAM-TEK · Powered by ARAM tek team · <bdi dir="ltr">+963937017967</bdi></span></footer>`;
}

export function buildPage({lang,path,title,description,body}) {
  return `<!doctype html>
<html lang="${lang}" dir="${DIR[lang]}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta property="og:title" content="${esc(title)}">
<meta property="og:description" content="${esc(description)}">
<meta property="og:type" content="website">
<link rel="alternate" hreflang="ar" href="${esc(path)}?lang=ar">
<link rel="alternate" hreflang="en" href="${esc(path)}?lang=en">
<title>${esc(title)}</title>
${description ? `<meta name="description" content="${esc(description)}">\n` : ''}<link rel="stylesheet" href="/web/site.css">
</head>
<body>
<main>
  <header class="top">
    <a class="brand" id="brand" href="/"><svg width="38" height="38" viewBox="0 0 100 100" aria-hidden="true"><circle cx="50" cy="50" r="47" fill="#122e54" stroke="#15c5d5" stroke-width="3"/><path d="M23 44 Q50 17 77 44 M32 54 Q50 36 68 54 M42 64 Q50 56 58 64" stroke="#15c5d5" stroke-width="5" stroke-linecap="round" fill="none"/><circle cx="50" cy="73" r="4" fill="white"/><circle cx="86" cy="19" r="5" fill="#fa6257"/></svg> aram-tek</a>
    ${nav(lang)}
    <div class="tools">${langSwitch(lang, path)}</div>
  </header>
${body}
${footer(lang)}
</main>
</body>
</html>
`;
}

// ---- blocks built from configuration --------------------------------------------------------------

const money = (usd) => `${Number(usd).toFixed(2).replace(/\.00$/, '')} USD`;
const num = (text) => `<span class="num">${esc(text)}</span>`;

/** "1 month", "12 months", "1 year"... in the page's language. */
export function durationLabel(months, lang) {
  if (lang === 'en') {
    if (months % 12 === 0) { const y = months / 12; return `${y} ${y === 1 ? 'year' : 'years'}`; }
    return `${months} ${months === 1 ? 'month' : 'months'}`;
  }
  if (months === 1) return 'شهر واحد';
  if (months === 2) return 'شهران';
  if (months === 12) return 'سنة';
  if (months === 24) return 'سنتان';
  if (months % 12 === 0 && months <= 60) return `${months / 12} سنوات`;
  if (months >= 3 && months <= 10) return `${months} أشهر`;
  return `${months} شهراً`;
}

const PLAN_TEXT = {
  ar: { perMonth: 'شهرياً', save: (n) => `توفير ${n}% مقارنة بالاشتراك الشهري`, licence: 'ترخيص لراوتر واحد', features: 'كل ميزات التطبيق المتاحة', none: 'الأسعار الحالية', noneText: 'تواصل معنا لمعرفة أسعار الاشتراك الحالية.' },
  en: { perMonth: 'per month', save: (n) => `Save ${n}% compared with paying monthly`, licence: 'Licence for one router', features: 'All available app features', none: 'Current prices', noneText: 'Contact us to get the current subscription prices.' },
};

/** The plan cards. With no plans configured it says to ask, and never shows a made-up price. */
export function plansBlock(plans, lang, waLink = '') {
  const x = PLAN_TEXT[lang];
  if (!plans?.length) {
    return `<section class="card"><h2>${esc(x.none)}</h2><p>${esc(x.noneText)}</p>${waLink}</section>`;
  }

  const cards = plans.map((p) => {
    const monthly=plans.find(m=>m.months===1&&(m.routers??1)===(p.routers??1)); const per = p.usd / p.months;
    const save = monthly && p.months > 1 ? Math.round((1 - per / monthly.usd) * 100) : 0;
    return `<article class="plan">
  <h3>${esc(durationLabel(p.months, lang))}</h3>
  <p class="price">${num(money(p.usd))}</p>
  ${p.months > 1 ? `<p class="muted">${num(money(per))} ${esc(x.perMonth)}</p>` : ''}
  ${save >= 1 ? `<p class="ok">${esc(x.save(save))}</p>` : ''}
  <ul class="feat"><li>${p.routers>1 ? (lang==='ar'?'عدد الراوترات المشمولة • ':'Routers included • ')+p.routers : esc(x.licence)}</li><li>${esc(x.features)}</li></ul>
</article>`;
  }).join('\n');
  return `<section class="plans">${cards}</section>`;
}

/** "7 أيام", "يومين", "14 يوماً" — Arabic counts need the right noun form. */
export function daysLabelAr(d) {
  if (d === 1) return 'يوم واحد';
  if (d === 2) return 'يومين';
  if (d >= 3 && d <= 10) return `${d} أيام`;
  return `${d} يوماً`;
}

const TRIAL_TEXT = {
  ar: (d) => `تجربة مجانية لمدة ${daysLabelAr(d)} لراوتر واحد، دون أي دفع مسبق، لتتأكد أن الخدمة تناسب شبكتك قبل الاشتراك.`,
  en: (d) => `A free ${d}-day trial for one router, with no payment up front, so you can check the service suits your network before you subscribe.`,
};
export const trialText = (days, lang) => TRIAL_TEXT[lang](Number(days) || 0);

const REFUND_TEXT = {
  ar: {
    window: (d) => `يمكنك طلب استرداد كامل لدفعتك خلال ${daysLabelAr(d)} من تاريخ الدفع، دون الحاجة إلى ذكر سبب. بعد انقضاء هذه المدة لا تُسترد الدفعات، إلا في حالة الدفع المكرر أو إذا لم نقدّم الخدمة.`,
    none: 'لا تُسترد الدفعات بعد تفعيل الترخيص، إلا في حالة الدفع المكرر أو إذا لم نقدّم الخدمة. لذلك نوفّر تجربة مجانية قبل الدفع.',
  },
  en: {
    window: (d) => `You can ask for a full refund of a payment within ${d} ${d === 1 ? 'day' : 'days'} of paying, without giving a reason. After that, payments are not refundable, except for a duplicate payment or if we did not provide the service.`,
    none: 'Payments are not refundable once the licence is activated, except for a duplicate payment or if we did not provide the service. That is why there is a free trial before you pay.',
  },
};
export const refundText = (days, lang) => (days > 0 ? REFUND_TEXT[lang].window(days) : REFUND_TEXT[lang].none);

/** Contact methods from configuration, as list items. */
export function contactItems(cfg, lang) {
  const items = [];
  if (cfg.ownerWhatsapp) {
    const label = lang === 'en' ? 'WhatsApp' : 'واتساب';
    items.push(`<li><strong>${esc(label)}:</strong> <a href="https://wa.me/${esc(cfg.ownerWhatsapp)}" rel="noopener">${num('+' + cfg.ownerWhatsapp)}</a></li>`);
  }
  if (cfg.contactEmail) {
    const label = lang === 'en' ? 'Email' : 'البريد الإلكتروني';
    items.push(`<li><strong>${esc(label)}:</strong> <a href="mailto:${esc(cfg.contactEmail)}">${num(cfg.contactEmail)}</a></li>`);
  }
  return items;
}

const CONTACT_NONE = { ar: 'ستُضاف بيانات التواصل قريباً.', en: 'Contact details will be added soon.' };

/** The "how to reach us" list, or a short note while nothing is configured. */
export function contactBlock(cfg, lang) {
  const items = contactItems(cfg, lang);
  return items.length ? `<ul class="feat">${items.join('')}</ul>` : `<p class="muted">${esc(CONTACT_NONE[lang])}</p>`;
}
