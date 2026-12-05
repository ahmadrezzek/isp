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
  const when = (iso) => (iso ? new Date(iso).toLocaleString('ar') : '—');
  const td = (text, cls) => el('td', cls ? { class: cls, text: String(text ?? '—') } : { text: String(text ?? '—') });

  function health(r) {
    const parts = [];
    if (r.cpu != null) parts.push(`${r.cpu}%`);
    if (r.mem_free_kb != null && r.mem_total_kb > 0) {
      const usedPct = 100 - Math.round((r.mem_free_kb * 100) / r.mem_total_kb);
      parts.push(`ذاكرة ${usedPct}%`);
    }
    return parts.length ? parts.join(' · ') : '—';
  }

  async function load() {
    const res = await fetch('/web/api/dashboard', { credentials: 'same-origin', cache: 'no-store' });
    if (res.status === 401) { location.assign('/login'); return; }
    if (!res.ok) { $('err').textContent = 'تعذّر تحميل البيانات.'; return; }
    render(await res.json());
  }

  function render(d) {
    $('brand').textContent = d.account.network_name || 'ARAM-TEK';
    $('title').textContent = `شبكة ${d.account.network_name}`;

    const live = $('live');
    live.classList.remove('hidden');
    live.replaceChildren(
      el('h2', { text: d.live ? 'الراوتر متصل' : 'الراوتر غير متصل بالخادم حالياً' }),
      el('p', { class: d.live ? 'ok' : 'muted', text: d.live
        ? 'البيانات الحية متاحة الآن.'
        : 'تظهر البيانات الحية عند اتصال الراوتر. ما يُعرض أدناه آخر ما وصل إلى الخادم.' }),
    );

    $('account').replaceChildren(
      el('p', { text: d.account.full_name }),
      el('p', { class: 'muted', text: d.account.email }),
      el('p', { class: 'muted', text: d.account.phone }),
    );

    $('licences').replaceChildren(...(d.licences.length
      ? d.licences.map((l) => el('p', {},
          l.serial ? el('code', { text: l.serial }) : el('span', { class: 'muted', text: 'بانتظار إضافة الراوتر من التطبيق' }), ' ',
          el('span', { class: l.active ? 'ok' : 'bad', text: l.active ? 'نشط' : 'منتهٍ' }),
          el('div', { class: 'muted', text: `ينتهي: ${when(l.expires_at)}` }),
        ))
      : [el('p', { class: 'muted', text: 'لا توجد تراخيص.' })]));

    $('routers').replaceChildren(...d.routers.map((r) => el('tr', {},
      el('td', {}, el('span', { class: r.online ? 'ok' : 'bad', text: r.online ? 'متصل' : 'غير متصل' })),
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
      ? el('a', { class: 'btn', href: d.app_url, rel: 'noopener', text: 'تحميل تطبيق ARAM-TEK' })
      : el('p', { class: 'muted', text: 'رابط التحميل قريباً.' }));
  }

  $('logout').addEventListener('click', async () => {
    try { await fetch('/web/api/logout', { method: 'POST', credentials: 'same-origin' }); } catch { /* ignore */ }
    location.assign('/login');
  });

  load().catch(() => { $('err').textContent = 'تعذّر الاتصال بالخادم.'; });
})();
