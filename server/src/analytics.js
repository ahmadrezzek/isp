import { createHmac, randomBytes } from 'node:crypto';

const minute = 60000;
const day = ms => new Date(ms + 180 * minute).toISOString().slice(0, 10);
function ignore(req) {
  const h = req.headers;
  return /bot|crawler|spider|whatsapp|facebookexternalhit|preview|curl\/|wget\/|headless|telegram|slurp|monitor/i.test(h['user-agent'] || '') ||
    /prefetch|prerender/i.test([h.purpose,h['sec-purpose']].join(' '));
}
function origin(req) {
  const ref=new URL(req.url,'https://aramtek.tech').searchParams.get('ref')?.toLowerCase();
  if (/^(whatsapp|facebook|telegram|instagram|google)[0-9]{0,3}$/.test(ref)) return ref;
  try {
    const host=new URL(req.headers.referer).hostname;
    if (host==='aramtek.tech') return 'direct';
    for (const key of ['facebook','instagram','google','whatsapp']) {
      if (host===key+'.com'||host.endsWith('.'+key+'.com')) return key;
    }
    return 'other';
  } catch { return 'direct'; }
}

export function createAnalytics(db, clock=Date.now) {
  db.exec(`CREATE TABLE IF NOT EXISTS site_metrics(
    day TEXT, kind TEXT, label TEXT, n INTEGER NOT NULL,
    PRIMARY KEY(day,kind,label)) WITHOUT ROWID;`);
  const increment=db.prepare(`INSERT INTO site_metrics VALUES(?,?,?,1)
    ON CONFLICT(day,kind,label) DO UPDATE SET n=n+1`);
  const clients=new Map();
  let salt=randomBytes(32), current=day(clock()), warning=false;
  // Analytics must never break a page or interrupt an APK response.
  function safe(fn) {
    try { return fn(); } catch {
      if (!warning) console.warn('Site analytics unavailable');
      warning=true;
    }
  }
  function rotate(today) {
    if (today!==current) { clients.clear(); salt=randomBytes(32); current=today; }
  }
  function identity(req) {
    let ip=req.socket.remoteAddress||'';
    if (['127.0.0.1','::1','::ffff:127.0.0.1'].includes(ip)) {
      ip=req.headers['x-forwarded-for']?.split(',').at(-1).trim() || ip;
    }
    return createHmac('sha256',salt).update(ip+'\n'+(req.headers['user-agent']||'')).digest('hex');
  }
  function page(req,path) {
    safe(()=>{
      if (ignore(req)) return;
      const now=clock(),today=day(now);
      rotate(today);
      const id=identity(req), old=clients.get(id);
      const fresh=!old || now-old.last>=30*minute;
      const source=fresh?origin(req):old.source;
      clients.delete(id);
      if (clients.size>=50000) clients.delete(clients.keys().next().value);
      clients.set(id,{last:now,source});
      db.exec('SAVEPOINT site_page');
      try {
        increment.run(today,'view',path||'/');
        if (!old) increment.run(today,'unique','');
        if (fresh) increment.run(today,'visit',source);
        db.exec('RELEASE site_page');
      } catch(e) { db.exec('ROLLBACK TO site_page; RELEASE site_page'); throw e; }
    });
  }
  function download(req,rel,whole) {
    return safe(()=>{
      if (ignore(req)) return;
      const now=clock(),today=day(now);
      rotate(today);
      const user=clients.get(identity(req));
      const source=user && now-user.last<30*minute?user.source:origin(req);
      const version=rel.version_name+' (#'+rel.version_code+')';
      increment.run(today,'start',version);
      if (whole) return ()=>safe(()=>{
        increment.run(today,'full',version);
        increment.run(today,'sourceFull',source);
      });
    });
  }
  function report() {
    const now=clock(),today=day(now);
    rotate(today);
    const dates=Array.from({length:30},(_,i)=>day(now-i*86400000));
    const byDay=Object.fromEntries(dates.map(date=>[date,{date,view:0,visit:0,unique:0,start:0,full:0}]));
    const versions={},sources={},pages={};
    for (const {day:d,kind,label,n} of db.prepare('SELECT * FROM site_metrics WHERE day BETWEEN ? AND ?').all(dates[29],today)) {
      if (kind!=='sourceFull') byDay[d][kind]+=n;
      if (kind==='view') pages[label]=(pages[label]||0)+n;
      if (kind==='visit'||kind==='sourceFull') (sources[label]??={visit:0,sourceFull:0})[kind]+=n;
      if (kind==='start'||kind==='full') (versions[label]??={start:0,full:0})[kind]+=n;
    }
    const totals=Object.fromEntries(db.prepare('SELECT kind,SUM(n) n FROM site_metrics GROUP BY kind').all().map(r=>[r.kind,r.n]));
    const active=[...clients.values()].filter(u=>now-u.last<5*minute).length;
    return {active,days:Object.values(byDay),versions,sources,pages,totals,
      legacy:db.prepare('SELECT COALESCE(SUM(downloads),0) n FROM app_releases').get().n};
  }
  return {page,download,report};
}
