// One complete frame per router. Never treat a missing batch as a mass disconnect.
const day = t => new Date(t + 10800000).toISOString().slice(0,10); // Damascus UTC+3
export function trafficStore(db) {
  db.exec(`CREATE TABLE IF NOT EXISTS ppp_days(
    router INTEGER REFERENCES routers(id) ON DELETE CASCADE, day TEXT, totals TEXT,
    PRIMARY KEY(router,day));
    CREATE TABLE IF NOT EXISTS ppp_cursor(router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE, data TEXT);`)
  const cache = new Map(), batches = new Map()
  const loadDay = db.prepare('SELECT totals FROM ppp_days WHERE router=? AND day=?')
  const saveDay = db.prepare('INSERT OR REPLACE INTO ppp_days VALUES(?,?,?)')
  const cursor = db.prepare('INSERT OR REPLACE INTO ppp_cursor VALUES(?,?)')
  const load = db.prepare('SELECT data FROM ppp_cursor WHERE router=?')
  function prune(now) {
    db.prepare('DELETE FROM ppp_days WHERE day<?').run(day(now-29*86400000))
    db.prepare("DELETE FROM ppp_cursor WHERE json_extract(data,'$.at') < ?").run(now-30*86400000)
    for(const [id,s] of cache) if(now-s.at>180000) { if(s.at>s.saved && s.date>=day(now-29*86400000)) persist(id,s); cache.delete(id) }
    for(const [id,b] of batches) if(now-b.at>30000) batches.delete(id)
  }
  prune(Date.now())
  const midnight = setInterval(()=>{try{prune(Date.now())}catch{}},3600000)
  midnight.unref()
  function frame(id, stamp, rows, now=Date.now()) {
    let s=cache.get(id)
    if(!s) {
      const last=JSON.parse(load.get(id)?.data || '{"at":0,"prev":[]}')
      s={...last,prev:new Map(last.prev),live:new Map(),saved:last.at}
    }
    if(stamp===s.stamp || now-s.at<4000) return
    const today=day(now), elapsed=now-s.at
    const changed=s.date!==today
    if(changed && s.totals) saveDay.run(id,s.date,JSON.stringify([...s.totals]))
    const totals=changed || !s.totals ? new Map(JSON.parse(loadDay.get(id,today)?.totals || '[]')) : s.totals
    const prev=new Map(), live=new Map()
    const gap=elapsed>20000 || changed
    for(const [user,c] of rows) {
      const p=s.prev.get(user)
      const t=totals.get(user) || {down:0,up:0,gaps:0,drops:0}
      let samples=gap ? [] : s.live.get(user)||[]
      if(!p || c[2]!==p[2] || c[0]<p[0] || c[1]<p[1]) {
        if(p) t.drops++
        t.gaps++
        samples=[]
      } else {
        if(gap) t.gaps++
        const d=c[0]-p[0], u=c[1]-p[1]
        if(!changed) { t.down+=d; t.up+=u }
        if(!gap) samples=[...samples.filter(x=>now-x[0]<120000),[now,d,u,elapsed]].slice(-12)
      }
      totals.set(user,t); prev.set(user,c); live.set(user,samples)
    }
    for(const user of s.prev.keys()) if(!prev.has(user) && totals.has(user)) totals.get(user).drops++
    const next={prev,live,totals,stamp,at:now,date:today,saved:s.saved}
    if(changed || now-s.saved>=60000) {
      db.exec('BEGIN IMMEDIATE')
      try {
        saveDay.run(id,today,JSON.stringify([...totals]))
        cursor.run(id,JSON.stringify({prev:[...prev],stamp,at:now,date:today}))
        db.exec('COMMIT')
        next.saved=now
      } catch(e){db.exec('ROLLBACK'); cache.delete(id); throw e}
    }
    cache.set(id,next)
  }
  function receive(id,text,now=Date.now()) {
    const [head,...lines]=text.replace(/\n$/, '').split('\n')
    const [stamp,part,final]=head.split('|')
    if(!/^[0-9wdhms:.]{1,48}$/.test(stamp)|| !/^\d{1,3}$/.test(part)|| !/^[01]$/.test(final)) return false
    if(part==='0') batches.set(id,{stamp,part:0,rows:new Map(),at:now})
    const b=batches.get(id)
    if(!b || b.stamp!==stamp || b.part!==Number(part) || now-b.at>20000) return false
    for(const line of lines) {
      const [tx,rx,key,...name]=line.split('|'), user=name.join('|')
      if(!user || user.length>256 || !key || key.length>80 || b.rows.size>=5000 ||
        ![tx,rx].every(v=>/^\d+$/.test(v)&&Number.isSafeInteger(+v))) {batches.delete(id);return false}
      b.rows.set(user,[+tx,+rx,key])
    }
    b.part++
    if(final==='1'){batches.delete(id);frame(id,stamp,b.rows,now)}
    return true
  }
  function report(id,user,now=Date.now()) {
    const s=cache.get(id), days=[]
    for(const row of db.prepare('SELECT * FROM ppp_days WHERE router=? AND day>=? ORDER BY day').all(id,day(now-29*86400000))){
      const t=(row.day===s?.date ? s.totals : new Map(JSON.parse(row.totals))).get(user)
      if(t) days.push({date:row.day,...t})
    }
    const samples=(s?.live.get(user)||[]).filter(x=>now-x[0]<120000)
    const sum=i=>samples.reduce((v,x)=>v+x[i],0)
    const ms=sum(3)
    const rate=i=>({avg:ms?Math.round(sum(i)*8000/ms):null,peak:ms?Math.round(Math.max(...samples.map(x=>x[i]*8000/x[3]))):null})
    return {today:day(now),days,at:s?.at??null,stale:!s||now-s.at>25000,count:samples.length,seconds:Math.round(ms/1000),down:rate(1),up:rate(2)}
  }
  function persist(id,s) {
      if(!db.prepare("SELECT id FROM routers WHERE id=?").get(id)) return
      db.exec("BEGIN IMMEDIATE")
      try {
        saveDay.run(id,s.date,JSON.stringify([...s.totals]))
        cursor.run(id,JSON.stringify({prev:[...s.prev],stamp:s.stamp,at:s.at,date:s.date}))
        db.exec("COMMIT")
      } catch(e){db.exec("ROLLBACK");throw e}
  }
  function close(){
    clearInterval(midnight)
    for(const [id,s] of cache){
      persist(id,s)
    }
    cache.clear()
    batches.clear()
  }
  return {receive,report,prune,close,forget(id){cache.delete(id);batches.delete(id)}}
}
