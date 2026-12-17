// Compile edits against an inert specimen. Never evaluate owner text or interpolate
// a real token into it. Only validated changes are replayed on a fresh script.
import {buildEnrollScript} from './routeros-script.js';
import {createHash} from 'node:crypto';
export function specimen(schedule){
  return buildEnrollScript({routerId:1,enrollToken:'DEMO_ONLY',serverPublicKey:'A'.repeat(43)+'=',
    endpoint:'192.0.2.1',endpointPort:51820,serverTunnelIp:'10.99.0.1',tunnelIp:'10.99.0.2',
    baseUrl:'https://example.invalid',schedule});
}
export const formatHash=()=>createHash('sha256').update(specimen(null)).digest('hex');
const lines=s=>s.replace(/\r\n?/g,'\n').split('\n');
const comment=s=>s.startsWith('#')||s==='';
function permitted(s){
  return s===''||/^#[^\x00-\x1f\\]{0,250}$/u.test(s)||
    /^:(put|log info) "[a-zA-Z0-9 ._:,+()/-]{1,100}"$/.test(s)||/^:delay [1-5]s$/.test(s);
}
const fields=[
  ['beat',/^add name="aramtek-heartbeat" interval=(30s|1m) /],
  ['poll',/^add name="aramtek-backup" interval=(15m|30m|1h|2h) /],
  ['binary',/^add name="aramtek-backup-bin" interval=(12h|1d|2d) /],
  ['keepalive',/^add interface="wg-isp" .* persistent-keepalive=(15s|20s|25s|30s) /],
];
export function compile(text,base){
  const input=lines(text),schedule={};
  if(input.length>300||Buffer.byteLength(text)>64000||/[\u202a-\u202e\u2066-\u2069\x00]/u.test(text))return {error:'نص كبير أو يحتوي محارف تحكم غير مسموحة'};
  for(const [key,pattern] of fields) schedule[key]=input.map(s=>s.match(pattern)).find(Boolean)?.[1]??base[key];
  const original=lines(specimen(base)).filter(s=>!comment(s));
  const expected=lines(specimen(schedule)).filter(s=>!comment(s));
  const wait=input.find(s=>s.startsWith(':while ([:len $raw]'))?.match(/\$tries < ([1-9]|1[0-5])\)/)?.[1]??'8';
  const line=expected.findIndex(s=>s.startsWith(':while ([:len $raw]'));
  if(line>=0)expected[line]=expected[line].replace('$tries < 8)', '$tries < '+wait+')');
  let index=0,delay=0;
  const additions=[];
  for(const [i,s] of input.entries()){
    if(index<expected.length && (s===expected[index] || (s.startsWith(':put "ARAM-TEK: enrolled fresh.')&&s===original[index]))){
      index++;
      continue;
    }
    if(!permitted(s)||s.startsWith(':put "ARAM-TEK: enrolled fresh.'))
      return {error:'السطر '+(i+1)+' غير مدعوم أو تغيّر ترتيب أمر محمي. راجع المقارنة.',line:i+1};
    if(s.startsWith(':delay'))delay+=Number(s[7]);
    if(delay>10)return {error:'مجموع الانتظار الإضافي يتجاوز 10 ثوانٍ',line:i+1};
    additions.push([index,s]);
  }
  if(index!==expected.length)return {error:'أمر أساسي مفقود في نهاية السكربت',line:input.length};
  return {schedule,plan:{hash:formatHash(),additions,wait}};
}
export function render(script,plan){
  if(!plan)return script;
  if(plan.hash!==formatHash())throw Error('stale enrollment template');
  const src=lines(script).filter(s=>!comment(s)),out=[];
  if(!/^([1-9]|1[0-5])$/.test(plan.wait))throw Error('invalid wait');
  const line=src.findIndex(s=>s.startsWith(':while ([:len $raw]'));
  if(line>=0)src[line]=src[line].replace('$tries < 8)', '$tries < '+plan.wait+')');
  const groups=new Map();
  for(const [at,s] of plan.additions){
    if(!Number.isInteger(at)||at<0||at>src.length||typeof s!=='string'||!permitted(s))throw Error('invalid editor plan');
    if(!groups.has(at))groups.set(at,[]);
    groups.get(at).push(s);
  }
  for(let i=0;i<=src.length;i++){
    out.push(...(groups.get(i)||[]));
    if(i<src.length)out.push(src[i]);
  }
  return out.join('\n');
}
export function editorStore(db){
  db.exec(`CREATE TABLE IF NOT EXISTS script_edits(version INTEGER PRIMARY KEY REFERENCES script_versions(id) ON DELETE CASCADE, plan TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS script_work(id INTEGER PRIMARY KEY AUTOINCREMENT, base INTEGER NOT NULL REFERENCES script_versions(id), body TEXT NOT NULL, stamp INTEGER NOT NULL);`);
  return {
    save(base,text){
      if(typeof text!=='string'||Buffer.byteLength(text)>64000||text.includes('\x00')||
        /:local enrollToken "(?!DEMO_ONLY")|-----BEGIN .*PRIVATE KEY-----|Bearer [A-Za-z0-9_-]{16,}/i.test(text))return null;
      const saved=Number(db.prepare('INSERT INTO script_work(base,body,stamp) VALUES(?,?,?)').run(base,text,Date.now()).lastInsertRowid);
      return {saved};
    },
    read(id){return db.prepare('SELECT * FROM script_work WHERE id=?').get(id);},
    list(){return db.prepare('SELECT id,base,stamp FROM script_work ORDER BY id DESC LIMIT 100').all();},
    plan(id){return JSON.parse(db.prepare('SELECT plan FROM script_edits WHERE version=?').get(id)?.plan??'null');},
    write(id,plan){db.prepare('INSERT INTO script_edits VALUES(?,?)').run(id,JSON.stringify(plan));}
  };
}
