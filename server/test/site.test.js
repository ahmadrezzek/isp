/**
 * Public website in Arabic and English: pages, language choice, pricing and refund text from configuration,
 * and the rules every page must keep (no inline script or style, nothing left unfilled).
 * Run: node --test test/site.test.js
 */
import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { loadConfig, parsePlans } from '../src/config.js';
import { openDb } from '../src/db.js';
import { NoneAdapter } from '../src/wg.js';
import { createApp } from '../src/app.js';
import { STRINGS } from '../src/site-strings.js';
import { render, durationLabel, plansBlock, refundText, trialText, langFor, esc } from '../src/site.js';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'web-ui');
const PUBLIC = ['/', '/pricing', '/about', '/contact', '/privacy', '/terms', '/refund'];
const AUTH = ['/login', '/signup', '/dashboard'];
const ARABIC = /[؀-ۿ]/;

const servers = [];
async function start(overrides = {}) {
  const cfg = loadConfig({}, {
    masterKey: 'f'.repeat(64), dbPath: ':memory:', licenceKeyPath: ':memory:',
    ownerWhatsapp: '963933111222', contactEmail: 'help@example.com', trialDays: 14, refundDays: 7,
    plans: [{ months: 1, usd: 10 }, { months: 12, usd: 100 }],
    ...overrides,
  });
  const server = createApp(openDb(':memory:'), cfg, new NoneAdapter());
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  servers.push(server);
  return `http://127.0.0.1:${server.address().port}`;
}
const get = async (base, path, headers = {}) => {
  const res = await fetch(base + path, { headers, redirect: 'manual' });
  return { status: res.status, text: await res.text(), headers: res.headers };
};
/** The page text without the language-switch link, which is deliberately written in the other language. */
const withoutSwitch = (html) => html.replace(/<a class="lang"[^>]*>[^<]*<\/a>/, '');

let base;
before(async () => { base = await start(); });
after(() => Promise.all(servers.map((s) => new Promise((resolve) => s.close(resolve)))));

describe('every page, in both languages', () => {
  for (const path of [...PUBLIC, ...AUTH]) {
    for (const lang of ['ar', 'en']) {
      test(`${path} in ${lang}`, async () => {
        const r = await get(base, `${path}?lang=${lang}`);
        assert.equal(r.status, 200);
        assert.match(r.text, new RegExp(`<html lang="${lang}" dir="${lang === 'ar' ? 'rtl' : 'ltr'}">`));
        assert.equal(r.headers.get('content-language'), lang);
        assert.doesNotMatch(r.text, /\{\{|\}\}/, 'nothing left unfilled');
        assert.doesNotMatch(r.text, /\sstyle=/i, 'the CSP forbids inline style attributes');
        assert.doesNotMatch(r.text, /<style|\son[a-z]+=|javascript:/i, 'no inline style, handler or javascript: link');
        for (const m of r.text.matchAll(/<script\b[^>]*>/g)) assert.match(m[0], /src="\/web\/[a-z]+\.js"/, 'scripts are external files');
        assert.match(r.text, /<title>[^<]+<\/title>/);
        if (lang === 'en') assert.doesNotMatch(withoutSwitch(r.text), ARABIC, 'no Arabic left on an English page');
        else assert.match(r.text, ARABIC);
      });
    }
  }

  test('public pages have navigation, the legal footer and a language link to the same page', async () => {
    for (const path of PUBLIC) {
      const ar = (await get(base, `${path}?lang=ar`)).text;
      assert.match(ar, /href="\/pricing"/);
      assert.match(ar, /href="\/privacy"/);
      assert.match(ar, /href="\/terms"/);
      assert.match(ar, /href="\/refund"/);
      assert.match(ar, new RegExp(`href="${path}\\?lang=en" hreflang="en" lang="en"`), `${path} links to its English version`);
      const en = (await get(base, `${path}?lang=en`)).text;
      assert.match(en, new RegExp(`href="${path}\\?lang=ar" hreflang="ar" lang="ar"`), `${path} links to its Arabic version`);
    }
  });

  test('sign-in, sign-up and dashboard are not indexed and have the language link', async () => {
    for (const path of AUTH) {
      const r = await get(base, path);
      assert.match(r.text, /<meta name="robots" content="noindex, nofollow">/);
      assert.match(r.text, new RegExp(`href="${path}\\?lang=en"`));
    }
  });

  test('the dashboard still has what its script needs', async () => {
    const html = (await get(base, '/dashboard?lang=en')).text;
    for (const id of ['brand', 'logout', 'title', 'err', 'live', 'account', 'licences', 'routers', 'activity', 'appLink']) {
      assert.match(html, new RegExp(`id="${id}"`), `#${id}`);
    }
    assert.match(html, /<script src="\/web\/dashboard\.js"><\/script>/);
  });

  test('the sign-up page keeps the WhatsApp number for its script and links the legal pages', async () => {
    const html = (await get(base, '/signup?lang=en')).text;
    assert.match(html, /data-wa="963933111222"/);
    assert.match(html, /href="\/terms"/);
    assert.match(html, /href="\/privacy"/);
    assert.match(html, /<a href="\/login">here<\/a>/);
  });
});

describe('choosing the language', () => {
  test('Arabic is the default, whatever the browser asks for', async () => {
    const r = await get(base, '/pricing', { 'Accept-Language': 'en-US,en;q=0.9' });
    assert.match(r.text, /<html lang="ar" dir="rtl">/);
    assert.equal(r.headers.get('set-cookie'), null, 'nothing is remembered until the person chooses');
  });

  test('?lang= is used and remembered in a cookie', async () => {
    const r = await get(base, '/pricing?lang=en');
    assert.match(r.text, /<html lang="en" dir="ltr">/);
    assert.match(r.headers.get('set-cookie'), /^lang=en; Path=\/; Max-Age=31536000; SameSite=Lax/);
  });

  test('the cookie keeps the language on later visits, and ?lang= overrides it', async () => {
    const kept = await get(base, '/about', { Cookie: 'lang=en' });
    assert.match(kept.text, /<html lang="en"/);
    assert.equal(kept.headers.get('set-cookie'), null);
    const changed = await get(base, '/about?lang=ar', { Cookie: 'lang=en' });
    assert.match(changed.text, /<html lang="ar"/);
    assert.match(changed.headers.get('set-cookie'), /^lang=ar;/);
  });

  test('an unknown language is ignored and never reaches a header or the page', async () => {
    const r = await get(base, '/pricing?lang=%0d%0aSet-Cookie:x=1', { Cookie: 'lang=<script>' });
    assert.equal(r.status, 200);
    assert.match(r.text, /<html lang="ar"/);
    assert.equal(r.headers.get('set-cookie'), null);
    assert.doesNotMatch(r.text, /<script>/);
  });

  test('the answer depends on the cookie, so caches are told', async () => {
    assert.match((await get(base, '/')).headers.get('vary'), /Cookie/);
  });

  test('langFor tolerates a broken request', () => {
    assert.deepEqual(langFor({ url: 'http://[bad', headers: {} }), { lang: 'ar', remember: false });
    assert.deepEqual(langFor({ url: '/x?lang=en', headers: {} }), { lang: 'en', remember: true });
  });
});

describe('texts', () => {
  test('both languages have exactly the same keys', () => {
    assert.deepEqual(Object.keys(STRINGS.ar).sort(), Object.keys(STRINGS.en).sort());
    for (const lang of ['ar', 'en']) {
      for (const [k, v] of Object.entries(STRINGS[lang])) assert.ok(v.trim(), `${lang} ${k} is empty`);
    }
  });

  test('every page exists in both languages, and the fragments are balanced', () => {
    const files = readdirSync(join(root, 'pages'));
    for (const name of ['landing', 'pricing', 'about', 'contact', 'privacy', 'terms', 'refund']) {
      for (const lang of ['ar', 'en']) assert.ok(files.includes(`${name}.${lang}.html`), `${name}.${lang}.html`);
      const [a, e] = ['ar', 'en'].map((lang) => readFileSync(join(root, 'pages', `${name}.${lang}.html`), 'utf8'));
      const tags = (s) => ({ section: (s.match(/<section\b/g) ?? []).length, h2: (s.match(/<h2>/g) ?? []).length, li: (s.match(/<li>/g) ?? []).length });
      assert.deepEqual(tags(a), tags(e), `${name}: the two languages have the same structure`);
      for (const [lang, s] of [['ar', a], ['en', e]]) {
        assert.equal((s.match(/<section\b/g) ?? []).length, (s.match(/<\/section>/g) ?? []).length, `${name}.${lang} sections close`);
        assert.equal((s.match(/<article\b/g) ?? []).length, (s.match(/<\/article>/g) ?? []).length, `${name}.${lang} articles close`);
        assert.equal((s.match(/<ul\b/g) ?? []).length, (s.match(/<\/ul>/g) ?? []).length, `${name}.${lang} lists close`);
      }
    }
  });

  test('the client scripts have the same messages in both languages', () => {
    for (const file of ['login.js', 'signup.js', 'dashboard.js']) {
      const src = readFileSync(join(root, file), 'utf8');
      const ar = src.match(/\bar: \{([\s\S]*?)\n?\s*\},?\s*\n\s*en: \{/)?.[1] ?? src.match(/\bar: \{([\s\S]*?)\},\s*\n\s*en: \{/)?.[1];
      const en = src.match(/\ben: \{([\s\S]*?)\},?\s*\n\s*\}\[/)?.[1];
      assert.ok(ar && en, `${file} has an ar and an en table`);
      const keys = (s) => [...s.matchAll(/(?:^|[\s,{])([A-Za-z]\w*):/g)].map((m) => m[1]).sort();
      assert.deepEqual(keys(ar), keys(en), `${file}: same message keys`);
      assert.doesNotMatch(en, ARABIC, `${file}: the English table has no Arabic`);
    }
  });

  test('render escapes dictionary text, fills named values, and refuses an unknown placeholder', () => {
    assert.equal(render('{{t:nav.pricing}}', 'en'), 'Pricing');
    assert.equal(render('<{{X}}>', 'en', { X: 'ok' }), '<ok>');
    assert.throws(() => render('{{nope}}', 'en'), /unfilled placeholder/);
    assert.throws(() => render('{{t:no.such.key}}', 'en'), /missing text/);
    assert.equal(render('{{X}}', 'en', { X: '{{t:nav.pricing}}' }), '{{t:nav.pricing}}', 'a filled value is not read again as a placeholder');
    assert.equal(esc('<a href="x">&\'</a>'), '&lt;a href=&quot;x&quot;&gt;&amp;&#39;&lt;/a&gt;');
  });
});

describe('pricing from configuration', () => {
  test('shows the configured plans, per-month price and saving, and the trial', async () => {
    const en = (await get(base, '/pricing?lang=en')).text;
    assert.match(en, /<h3>1 month<\/h3>/);
    assert.match(en, /<h3>1 year<\/h3>/);
    assert.match(en, /10 USD/);
    assert.match(en, /100 USD/);
    assert.match(en, /8\.33 USD<\/span> per month/);
    assert.match(en, /Save 17%/);
    assert.match(en, /free 14-day trial/);
    const ar = (await get(base, '/pricing?lang=ar')).text;
    assert.match(ar, /<h3>شهر واحد<\/h3>/);
    assert.match(ar, /<h3>سنة<\/h3>/);
    assert.match(ar, /توفير 17%/);
    assert.match(ar, /14 يوماً/);
    assert.match(ar, /<span class="num">100 USD<\/span>/, 'the price is isolated from the right-to-left text');
  });

  test('with no plans configured no price is invented', async () => {
    const other = await start({ plans: [] });
    for (const lang of ['ar', 'en']) {
      const r = await get(other, `/pricing?lang=${lang}`);
      assert.doesNotMatch(r.text, /\d\s*USD\b/, 'no amount (the text still names USDT as a payment method)');
      assert.doesNotMatch(r.text, /class="plan"/);
      assert.match(r.text, lang === 'en' ? /Contact us to get the current subscription prices/ : /تواصل معنا لمعرفة أسعار الاشتراك الحالية/);
      assert.match(r.text, /wa\.me\/963933111222/, 'with a way to ask');
    }
  });

  test('plans are validated: anything malformed is ignored as a whole', () => {
    assert.deepEqual(parsePlans('[{"months":12,"usd":100},{"months":1,"usd":10}]'), [{ months: 1, usd: 10 }, { months: 12, usd: 100 }]);
    for (const bad of [undefined, '', 'nope', '{}', '[]', '[{"months":0,"usd":5}]', '[{"months":1.5,"usd":5}]', '[{"months":61,"usd":5}]',
      '[{"months":1,"usd":-1}]', '[{"months":1,"usd":0}]', '[{"months":1,"usd":"5"}]', '[{"months":1,"usd":1e9}]',
      '[{"months":1,"usd":1},{"months":1,"usd":2}]', JSON.stringify(Array.from({ length: 7 }, (_, i) => ({ months: i + 1, usd: 1 })))]) {
      assert.deepEqual(parsePlans(bad), [], String(bad));
    }
  });

  test('a plan that is not cheaper per month shows no saving', () => {
    const html = plansBlock([{ months: 1, usd: 10 }, { months: 3, usd: 30 }], 'en');
    assert.doesNotMatch(html, /Save/);
    assert.match(plansBlock([{ months: 3, usd: 24 }], 'en'), /8 USD<\/span> per month/);
  });

  test('duration and trial wording, including Arabic number forms', () => {
    assert.deepEqual([1, 2, 3, 11, 12, 24, 36].map((m) => durationLabel(m, 'ar')), ['شهر واحد', 'شهران', '3 أشهر', '11 شهراً', 'سنة', 'سنتان', '3 سنوات']);
    assert.deepEqual([1, 6, 12, 24].map((m) => durationLabel(m, 'en')), ['1 month', '6 months', '1 year', '2 years']);
    assert.match(trialText(7, 'ar'), /7 أيام/);
    assert.match(trialText(2, 'ar'), /يومين/);
    assert.match(trialText(14, 'en'), /14-day/);
  });
});

describe('refund and contact from configuration', () => {
  test('the refund page states the configured window', async () => {
    const r = await get(base, '/refund?lang=en');
    assert.match(r.text, /within 7 days of paying/);
    assert.match((await get(base, '/refund?lang=ar')).text, /خلال 7 أيام من تاريخ الدفع/);
  });

  test('a window of 0 days says payments are not refundable after activation', async () => {
    const other = await start({ refundDays: 0 });
    assert.match((await get(other, '/refund?lang=en')).text, /not refundable once the licence is activated/);
    assert.match((await get(other, '/refund?lang=ar')).text, /لا تُسترد الدفعات بعد تفعيل الترخيص/);
    assert.match(refundText(1, 'en'), /within 1 day of paying/);
  });

  test('the refund window defaults to 7 days and a typo does not turn refunds off', () => {
    assert.equal(loadConfig({}).refundDays, 7);
    assert.equal(loadConfig({ REFUND_DAYS: 'abc' }).refundDays, 7);
    assert.equal(loadConfig({ REFUND_DAYS: '0' }).refundDays, 0);
    assert.equal(loadConfig({ REFUND_DAYS: '999' }).refundDays, 60);
  });

  test('contact page lists WhatsApp and e-mail, and says so when there are none', async () => {
    const en = (await get(base, '/contact?lang=en')).text;
    assert.match(en, /href="https:\/\/wa\.me\/963933111222"/);
    assert.match(en, /href="mailto:help@example\.com"/);
    const none = await start({ ownerWhatsapp: '', contactEmail: '' });
    const r = await get(none, '/contact?lang=en');
    assert.doesNotMatch(r.text, /wa\.me|mailto:/);
    assert.match(r.text, /Contact details will be added soon/);
  });

  test('a contact e-mail that could break out of the page is dropped', () => {
    for (const bad of ['"><script>@x.io', 'a@b.c', 'a b@x.io', "x'@y.io", 'a<b>@x.io', 'plain']) {
      assert.equal(loadConfig({ CONTACT_EMAIL: bad }).contactEmail, '', bad);
    }
    assert.equal(loadConfig({ CONTACT_EMAIL: 'support@aramtek.tech' }).contactEmail, 'support@aramtek.tech');
  });

  test('the privacy page shows how many backups are kept', async () => {
    const other = await start({ routerBackupKeep: 55, routerBackupKeepBinary: 7 });
    assert.match((await get(other, '/privacy?lang=en')).text, /up to 55 configuration exports and 7 binary backups/);
    assert.match((await get(other, '/privacy?lang=ar')).text, /حتى 55 ملف تصدير إعدادات و7 نسخة ثنائية/);
  });
});

describe('what the pages promise matches what the system does', () => {
  test('the privacy page names the router backups and that downloads are logged', async () => {
    const en = (await get(base, '/privacy?lang=en')).text;
    assert.match(en, /Router backups/);
    assert.match(en, /AES-256-GCM/);
    assert.match(en, /recorded in your account's activity log/);
    assert.match(en, /deleted from the server/);
    const ar = (await get(base, '/privacy?lang=ar')).text;
    assert.match(ar, /AES-256-GCM/);
    assert.match(ar, /يُسجَّل في سجل نشاط حسابك/);
  });

  test('the landing page no longer says subscriber data stays only on the router', async () => {
    const ar = (await get(base, '/?lang=ar')).text;
    assert.doesNotMatch(ar, /على راوترك فقط/);
    assert.match(ar, /ميزات التطبيق/);
    assert.match(ar, /مشفّرة على الخادم/);
  });

  test('unfinished features are still labelled as under development', async () => {
    assert.match((await get(base, '/?lang=ar')).text, /قيد التطوير/);
    assert.match((await get(base, '/?lang=en')).text, /under development/);
  });

  test('other methods and unknown pages are not served as pages', async () => {
    assert.equal((await fetch(`${base}/pricing`, { method: 'POST' })).status, 404);
    assert.equal((await get(base, '/nothing-here')).status, 404);
    assert.equal((await get(base, '/pricing/extra')).status, 404);
  });
});
