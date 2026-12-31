import {cpus,totalmem,freemem,uptime} from 'node:os';
import {statfsSync} from 'node:fs';
import {dirname} from 'node:path';

export function initCloud(db){
  db.exec(`CREATE TABLE IF NOT EXISTS account_cloud(
    account INTEGER REFERENCES accounts(id) ON DELETE CASCADE, k TEXT, value TEXT NOT NULL, revision INTEGER NOT NULL DEFAULT 0, protected INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account,k));
    CREATE TABLE IF NOT EXISTS access_events(id INTEGER PRIMARY KEY, stamp INTEGER, source TEXT, email TEXT, ip TEXT, status INTEGER);
    CREATE INDEX IF NOT EXISTS access_time ON access_events(stamp)`);
  const columns=db.prepare('PRAGMA table_info(account_cloud)').all().map(c=>c.name);
  if(!columns.includes('revision'))db.exec('ALTER TABLE account_cloud ADD COLUMN revision INTEGER NOT NULL DEFAULT 0');
  if(!columns.includes('protected'))db.exec('ALTER TABLE account_cloud ADD COLUMN protected INTEGER NOT NULL DEFAULT 0');
}

export function observeLogin(db,res,source,ip){
  const attempt={email:''};
  res.once('finish',()=>{
    try {
      const now=Date.now();
      db.prepare('INSERT INTO access_events(stamp,source,email,ip,status) VALUES(?,?,?,?,?)')
        .run(now,source,attempt.email,ip,res.statusCode);
      db.prepare('DELETE FROM access_events WHERE stamp<? OR id<=?').run(now-30*86400000,db.prepare('SELECT max(id) n FROM access_events').get().n-50000);
    } catch { console.error('Login statistics unavailable'); }
  });
  return attempt;
}

// One revisioned setting prevents pairing another phone's unit with a stale rate.
function validExchange(text) {
  if (text === '') return true;
  if (typeof text !== 'string' || text.length > 33) return false;
  const [unit,rate,...extra] = text.split('|');
  return !extra.length && unit === unit.trim() && /^[\p{L}\p{Sc}][\p{L}\p{Sc}. ]{0,15}$/u.test(unit)
    && !['$','USD','US$','¤','NAN','INFINITY'].includes(unit.toUpperCase())
    && typeof rate === 'string' && /^(?:0|[1-9][0-9]{0,8})(?:\.[0-9]{0,5}[1-9])?$/.test(rate)
    && Number(rate)>0;
}

export function cloud(db,id,key,value,baseRevision){
  const note=/^note-[a-f0-9]{64}$/.test(key);
  if(!note && key!=='settings')return null;
  const previous=db.prepare('SELECT value,revision,protected FROM account_cloud WHERE account=? AND k=?').get(id,key);
  const old=previous?JSON.parse(previous.value):null;
  const revision=previous?.revision??0;
  if(value===undefined)return {value:old,revision};
  if(baseRevision!==undefined && (!Number.isSafeInteger(baseRevision)||baseRevision<0))return null;
  if(baseRevision!==undefined ? baseRevision!==revision : previous?.protected===1)return {conflict:true};
  const protectedWrite=baseRevision!==undefined || previous?.protected===1;
  if(note){
    if(typeof value!=='string'||value.length>2000)return null;
  } else {
    const valid={exchange:validExchange,currency:x=>typeof x==='string'&&/^[\p{L}\p{Sc}][\p{L}\p{Sc}. ]{0,15}$/u.test(x),lang:x=>['ar','en',''].includes(x),theme:x=>[0,1,2].includes(x),font:x=>[0,1,2].includes(x),
      cutoff:x=>Number.isInteger(x)&&x>=0&&x<=365, sales_reports:x=>typeof x==='boolean',
      country:x=>typeof x==='string'&&/^[0-9]{0,4}$/.test(x)};
    for(const k of ['net_name','net_phone','reminder'])valid[k]=x=>typeof x==='string'&&x.length<=2000;
    if(!value||typeof value!=='object'||Array.isArray(value)||!Object.entries(value).every(([k,v])=>Object.hasOwn(valid,k)&&valid[k](v)))return null;
    value={...old,...value};
  }
  // Keep a deletion tombstone: an older offline phone must not recreate a deleted note.
  if(note&&value==='')value=null;
  if(note&&!previous&&db.prepare("SELECT count(*) n FROM account_cloud WHERE account=? AND k LIKE 'note-%'").get(id).n>=10000)return null;
  const next=revision+1;
  db.prepare(`INSERT INTO account_cloud(account,k,value,revision,protected) VALUES(?,?,?,?,?)
    ON CONFLICT(account,k) DO UPDATE SET value=excluded.value,revision=excluded.revision,protected=excluded.protected`)
    .run(id,key,JSON.stringify(value),next,Number(protectedWrite));
  return {value,revision:next};
}

function sample(){
  return cpus().reduce(([idle,total],c)=>[idle+c.times.idle,total+Object.values(c.times).reduce((a,b)=>a+b,0)],[0,0]);
}
export async function serverStatus(db,path){
  const [i,t]=sample();
  await new Promise(resolve=>setTimeout(resolve,250));
  const [idle,total]=sample();
  const disk=statfsSync(path===':memory:'?'.':dirname(path));
  const now=Date.now();
  const counts=db.prepare('SELECT source, count(*) attempts, sum(status=200) successes FROM access_events WHERE stamp>=? GROUP BY source').all(now-86400000);
  return {time:new Date().toString(),uptime:uptime(),cpu:total>t?Math.round(100*(1-(idle-i)/(total-t))):null,
    ram:[totalmem()-freemem(),totalmem()],disk:[(disk.blocks-disk.bfree)*disk.bsize,disk.blocks*disk.bsize],
    counts,events:db.prepare('SELECT stamp,source,email,ip,status FROM access_events ORDER BY id DESC LIMIT 200').all()};
}
