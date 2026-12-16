// Client dashboard: read-only view of the client's own network. Plain JavaScript, no inline handlers.
(() => {
  const $ = (id) => document.getElementById(id);
  const el = (tag, attrs = {}, ...kids) => {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (k === 'class') n.className = v;
      else if (k === 'text') n.textContent = v;
      else n.setAttribute(k, v);
    }
    for (const kid of kids) n.append(kid);
    return n;
  };
  const LANG = document.documentElement.lang === 'en' ? 'en' : 'ar';
  const TEXT = {
    ar: {
      brandTitle: (n) => `شبكة ${n}`, online: 'الراوتر متصل', offline: 'الراوتر غير متصل بالخادم حالياً',
      liveOk: 'البيانات الحية متاحة الآن.', liveOff: 'تظهر البيانات الحية عند اتصال الراوتر. ما يُعرض أدناه آخر ما وصل إلى الخادم.',
      noRouterYet: 'بانتظار إضافة الراوتر من التطبيق', active: 'نشط', expired: 'منتهٍ', expires: 'ينتهي',
      noLicences: 'لا توجد تراخيص.', up: 'متصل', down: 'غير متصل', memory: 'ذاكرة',
      download: 'تحميل تطبيق ARAM-TEK', soon: 'رابط التحميل قريباً.', loadFailed: 'تعذّر تحميل البيانات.', noServer: 'تعذّر الاتصال بالخادم.',
    },
    en: {
      brandTitle: (n) => `${n} network`, online: 'Router online', offline: 'The router is not connected to the server right now',
      liveOk: 'Live data is available now.', liveOff: 'Live data appears when the router connects. What is shown below is the latest that reached the server.',
      noRouterYet: 'Waiting for the router to be added from the app', active: 'Active', expired: 'Expired', expires: 'Expires',
      noLicences: 'No licences.', up: 'Online', down: 'Offline', memory: 'Memory',
      download: 'Download the ARAM-TEK app', soon: 'Download link coming soon.', loadFailed: 'Could not load the data.', noServer: 'Could not reach the server.',
    },
  }[LANG];
  const when = (iso) => (iso ? new Date(iso).toLocaleString(LANG === 'en' ? 'en-GB' : 'ar') : '—');
  const td = (text, cls) => el('td', cls ? { class: cls, text: String(text ?? '—') } : { text: String(text ?? '—') });

  function health(r) {
    const parts = [];
    if (r.cpu != null) parts.push(`${r.cpu}%`);
    if (r.mem_free_kb != null && r.mem_total_kb > 0) {
      const usedPct = 100 - Math.round((r.mem_free_kb * 100) / r.mem_total_kb);
      parts.push(`${TEXT.memory} ${usedPct}%`);
    }
    return parts.length ? parts.join(' · ') : '—';
  }

  async function load() {
    const res = await fetch('/web/api/dashboard', { credentials: 'same-origin', cache: 'no-store' });
    if (res.status === 401) { location.assign('/login'); return; }
    if (!res.ok) { $('err').textContent = TEXT.loadFailed; return; }
    render(await res.json());
  }

  function render(d) {
    $('brand').textContent = d.account.network_name || 'ARAM-TEK';
    $('title').textContent = TEXT.brandTitle(d.account.network_name);

    const live = $('live');
    live.classList.remove('hidden');
    live.replaceChildren(
      el('h2', { text: d.live ? TEXT.online : TEXT.offline }),
      el('p', { class: d.live ? 'ok' : 'muted', text: d.live ? TEXT.liveOk : TEXT.liveOff }),
    );

    $('account').replaceChildren(
      el('p', { text: d.account.full_name }),
      el('p', { class: 'muted', text: d.account.email }),
      el('p', { class: 'muted', text: d.account.phone }),
    );

    $('licences').replaceChildren(...(d.licences.length
      ? d.licences.map((l) => el('p', {},
          l.serial ? el('code', { text: l.serial }) : el('span', { class: 'muted', text: TEXT.noRouterYet }), ' ',
          el('span', { class: l.status==='pending'?'muted':l.active ? 'ok' : 'bad', text: l.status==='pending'?(LANG==='ar'?'بانتظار الربط':'Pending link'):l.active ? TEXT.active : TEXT.expired }),
          el('div', { class: 'muted', text: l.status==='pending'? l.pending_days+(LANG==='ar'?' يوماً من أول ربط':' days from first link') : `${TEXT.expires}: ${when(l.expires_at)}` }),
        ))
      : [el('p', { class: 'muted', text: TEXT.noLicences })]));

    $('routers').replaceChildren(...d.routers.map((r) => el('tr', {},
      el('td', {}, el('span', { class: r.online ? 'ok' : 'bad', text: r.online ? TEXT.up : TEXT.down })),
      td(r.name),
      el('td', {}, el('code', { text: r.serial ?? '—' })),
      td(when(r.last_seen)),
      td(r.latency_ms != null ? `${r.latency_ms} ms` : '—'),
      td(health(r)),
    )));

    $('activity').replaceChildren(...d.activity.map((a) => el('tr', {},
      td(when(a.at)), td(a.action), td(a.detail),
    )));

    $('appLink').replaceChildren(d.app_url
      ? el('a', { class: 'btn', href: d.app_url, rel: 'noopener', text: TEXT.download })
      : el('p', { class: 'muted', text: TEXT.soon }));
  }

  $('logout').addEventListener('click', async () => {
    try { await fetch('/web/api/logout', { method: 'POST', credentials: 'same-origin' }); } catch { /* ignore */ }
    location.assign('/login');
  });

  load().catch(() => { $('err').textContent = TEXT.noServer; });
})();
