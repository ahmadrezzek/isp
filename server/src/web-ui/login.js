// Single login page. The server decides the role: owner goes to /owner, client to /dashboard.
(() => {
  // Messages follow the page language (<html lang>), which the server sets.
  const TEXT = {
    ar: { many: 'محاولات كثيرة، حاول لاحقاً.', bad: 'البيانات غير صحيحة.' },
    en: { many: 'Too many attempts, try again later.', bad: 'The details are not correct.' },
  }[document.documentElement.lang === 'en' ? 'en' : 'ar'];
  const form = document.getElementById('form');
  const msg = document.getElementById('msg');
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    msg.textContent = '';
    const f = new FormData(form);
    const btn = form.querySelector('button[type=submit]');
    btn.disabled = true;
    try {
      const res = await fetch('/web/api/login', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: f.get('email'), password: f.get('password'), code: f.get('code') || '' }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data.error === 'too many attempts' ? TEXT.many : TEXT.bad);
      location.assign(data.role === 'owner' ? '/owner' : '/dashboard');
    } catch (err) {
      msg.textContent = err.message;
      btn.disabled = false;
    }
  });
})();
