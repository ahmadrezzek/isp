import {readFileSync} from 'node:fs';
import {sign,randomUUID} from 'node:crypto';
import {encrypt,decrypt,sha256,Limiter} from './util.js';
import {expiredAccount,eligible} from './slots.js';

// HTTP v1. Use fixed Google endpoints, never a URL supplied by an API request.
export function googleSender(file,request=fetch) {
  const key=JSON.parse(readFileSync(file,'utf8'));
  if(key.type!=='service_account'||!key.private_key||!key.client_email||!/^[-a-z0-9]+$/.test(key.project_id))throw Error('invalid FCM credentials');
  const encode=x=>Buffer.from(JSON.stringify(x)).toString('base64url');
  const aud='https://oauth2.googleapis.com/token';
  const post=(url,headers,body)=>request(url,{method:'POST',headers,body,redirect:'error',signal:AbortSignal.timeout(10000)});
  let bearer,until=0,pending;
  async function refresh(){
    const iat=Math.floor(Date.now()/1000);
    const claims={iss:key.client_email,scope:'https://www.googleapis.com/auth/firebase.messaging',aud,iat,exp:iat+3600};
    const input=encode({alg:'RS256',typ:'JWT'})+'.'+encode(claims);
    const assertion=input+'.'+sign('RSA-SHA256',Buffer.from(input),key.private_key).toString('base64url');
    const r=await post(aud,{'Content-Type':'application/x-www-form-urlencoded'},new URLSearchParams({grant_type:'urn:ietf:params:oauth:grant-type:jwt-bearer',assertion}));
    if(!r.ok)throw Error('oauth');
    const data=await r.json();
    if(!data.access_token)throw Error('oauth');
    bearer=data.access_token;until=Date.now()+1000*(data.expires_in-120);
  }
  return async(token,data,ttl)=>{
    if(!bearer||Date.now()>=until)await (pending??=refresh().finally(()=>{pending=null}));
    const message={token,data,android:{priority:'HIGH',ttl:ttl+'s'}};
    const r=await post('https://fcm.googleapis.com/v1/projects/'+key.project_id+'/messages:send',
      {Authorization:'Bearer '+bearer,'Content-Type':'application/json'},JSON.stringify({message}));
    if(r.ok){await r.text();return 'sent'}
    if(r.status===401)until=0;
    const error=(await r.json()).error;
    if(error?.details?.some(x=>x.errorCode==='UNREGISTERED'))return 'gone';
    return 'http_'+r.status;
  };
}

export function pushService(db,cfg,live,send=cfg.pushSender){
  db.exec(`
  CREATE TABLE IF NOT EXISTS push_devices(device INTEGER PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE, hash TEXT UNIQUE, token TEXT, binding TEXT, build INTEGER);
  CREATE TABLE IF NOT EXISTS push_registration_state(device INTEGER PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE, revision INTEGER NOT NULL, binding TEXT NOT NULL, hash TEXT, build INTEGER NOT NULL);
  CREATE TABLE IF NOT EXISTS push_token_generation(hash TEXT PRIMARY KEY,revision INTEGER NOT NULL,device INTEGER NOT NULL,binding TEXT NOT NULL,stamp INTEGER NOT NULL);
  CREATE TABLE IF NOT EXISTS push_queue(id INTEGER PRIMARY KEY AUTOINCREMENT,device INTEGER REFERENCES push_devices(device) ON DELETE CASCADE,event TEXT,body TEXT,expires INTEGER,due INTEGER,attempts INTEGER DEFAULT 0, UNIQUE(device,event));
  CREATE INDEX IF NOT EXISTS push_due ON push_queue(due);
  CREATE TABLE IF NOT EXISTS push_watch(router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE, snapshot TEXT, stamp INTEGER NOT NULL DEFAULT 0);
  CREATE TRIGGER IF NOT EXISTS push_relogin AFTER UPDATE OF token_hash ON devices BEGIN DELETE FROM push_devices WHERE device=OLD.id; END;
  CREATE TRIGGER IF NOT EXISTS push_replaced AFTER UPDATE OF serial ON routers BEGIN DELETE FROM push_watch WHERE router=OLD.id; END;
  CREATE TRIGGER IF NOT EXISTS push_registration_relogin AFTER UPDATE OF token_hash ON devices BEGIN DELETE FROM push_registration_state WHERE device=OLD.id; END;
  CREATE TRIGGER IF NOT EXISTS push_watch_identity AFTER UPDATE OF router_token_hash,public_key,account_id ON routers
    WHEN OLD.router_token_hash IS NOT NEW.router_token_hash OR OLD.public_key IS NOT NEW.public_key OR OLD.account_id IS NOT NEW.account_id
    BEGIN DELETE FROM push_watch WHERE router=OLD.id; END;`);
  if(!db.prepare('PRAGMA table_info(push_watch)').all().some(c=>c.name==='stamp'))
    db.exec('ALTER TABLE push_watch ADD COLUMN stamp INTEGER NOT NULL DEFAULT 0');
  // A server outage also ages last_seen. Allow one 60s heartbeat plus a
  // 30s scan interval before evaluating missed heartbeats after restart.
  const routerReadyAt=Date.now()+90000;
  let busy=false,last='idle';
  const registrationLimit=new Limiter(40,60000);
  if(!send&&process.env.CREDENTIALS_DIRECTORY&&process.env.ARAM_FCM==='1'){
    try{send=googleSender(process.env.CREDENTIALS_DIRECTORY+'/firebase.json')}
    catch{last='credential_error';console.error('FCM credentials unavailable')}
  }
  const validBinding=x=>typeof x==='string'&&/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(x);
  const validToken=x=>typeof x==='string'&&/^[\w:.-]{24,4096}$/.test(x);
  function updateRegistration(id,b) {
    const {token,binding,build,revision}=b??{};
    const limitKey=String(id);
    if(registrationLimit.blocked(limitKey))return 429;
    registrationLimit.hit(limitKey);
    const sequenced=revision!==undefined;
    if(!(sequenced?validBinding(binding):typeof binding==='string'&&/^[-a-f0-9]{36}$/.test(binding))||!Number.isSafeInteger(build)||build<1||
      !(validToken(token)||(sequenced&&token===null))||
      (sequenced&&(!Number.isSafeInteger(revision)||revision<1)))return 400;
    const current=db.prepare('SELECT * FROM push_registration_state WHERE device=?').get(id);
    const hash=token===null?null:sha256(token);
    if(current&&(!sequenced||revision<current.revision))return 409;
    const previousHash=hash??current?.hash;
    const generation=previousHash&&db.prepare('SELECT * FROM push_token_generation WHERE hash=?').get(previousHash);
    if(generation&&(!sequenced||revision<generation.revision||
      (revision===generation.revision&&(generation.device!==id||generation.binding!==binding))))return 409;
    if(current&&revision===current.revision)
      return current.binding===binding&&current.hash===hash&&current.build===build?200:409;
    // One SQL transaction: a failed token transfer never removes someone else's registration.
    db.exec('BEGIN IMMEDIATE');
    try{
      if(token===null)db.prepare('DELETE FROM push_devices WHERE device=?').run(id);
      else{
        db.prepare('DELETE FROM push_devices WHERE hash=? AND device<>?').run(hash,id);
        db.prepare('DELETE FROM push_devices WHERE device=? AND binding<>?').run(id,binding);
        db.prepare('INSERT INTO push_devices VALUES(?,?,?,?,?) ON CONFLICT(device) DO UPDATE SET token=excluded.token,hash=excluded.hash,build=excluded.build')
          .run(id,hash,encrypt(cfg.masterKey,token),binding,build);
      }
      if(sequenced){
        db.prepare(`INSERT INTO push_registration_state VALUES(?,?,?,?,?)
          ON CONFLICT(device) DO UPDATE SET revision=excluded.revision,binding=excluded.binding,hash=excluded.hash,build=excluded.build`)
          .run(id,revision,binding,hash,build);
        if(previousHash)db.prepare(`INSERT INTO push_token_generation VALUES(?,?,?,?,?)
          ON CONFLICT(hash) DO UPDATE SET revision=excluded.revision,device=excluded.device,binding=excluded.binding,stamp=excluded.stamp`)
          .run(previousHash,revision,id,binding,Date.now());
      }
      db.exec('COMMIT');
      return 200;
    }catch(e){db.exec('ROLLBACK');throw e;}
  }
  function register(id,b){return updateRegistration(id,b)===200;}
  function unregister(id){
    if(db.prepare('SELECT 1 FROM push_registration_state WHERE device=?').get(id))return false;
    db.prepare('DELETE FROM push_devices WHERE device=?').run(id);
    return true;
  }
  function queue(account,kind,text,event=randomUUID(),maxBuild=null,ttl=86400000,meta=null){
    if(!send)return 0;
    const now=Date.now();
    const n=db.prepare(`INSERT OR IGNORE INTO push_queue(device,event,body,expires,due)
      SELECT p.device,?,?,?,? FROM push_devices p JOIN devices d ON d.id=p.device JOIN accounts a ON a.id=d.account_id
      WHERE a.disabled=0 AND a.activated_at IS NOT NULL AND (? IS NULL OR d.account_id=?) AND (? IS NULL OR p.build<?)`)
      .run(event,encrypt(cfg.masterKey,JSON.stringify({kind,text:Array.from(text).slice(0,600).join(''),...(meta?{meta}:{})})),now+ttl,now,account,account,maxBuild,maxBuild).changes;
    return n;
  }
  function watch(router,snapshot){
    if(typeof snapshot!=='string'||snapshot.length>30000||!/^([SD][0-9A-Fa-f*]+,)*$/.test(snapshot))return;
    const prev=new Set((db.prepare('SELECT snapshot FROM push_watch WHERE router=?').get(router.id)?.snapshot||'').split(','));
    const present=new Set(snapshot.split(',').filter(Boolean));
    // Retire recovered transitions immediately. A later down transition must not revive an older job.
    for(const row of db.prepare("SELECT id,body FROM push_queue WHERE event LIKE ? AND due IS NOT NULL").all('watch:'+router.id+':%')){
      try{
        const data=JSON.parse(decrypt(cfg.masterKey,row.body));
        const devices=data.meta.devices.filter(x=>present.has(x));
        if(devices.length===data.meta.devices.length)continue;
        if(!devices.length)db.prepare('DELETE FROM push_queue WHERE id=?').run(row.id);
        else db.prepare('UPDATE push_queue SET body=? WHERE id=?').run(encrypt(cfg.masterKey,JSON.stringify({...data,meta:{...data.meta,devices}})),row.id);
      }catch{db.prepare('DELETE FROM push_queue WHERE id=?').run(row.id);}
    }
    const down=[...present].filter(x=>!prev.has(x));
    for(const [prefix,label] of [['S','السكترات'],['D','صحون المشتركين']]){
      const devices=down.filter(x=>x[0]===prefix);
      if(devices.length)queue(router.account_id,'watch',router.name+' • فقد الاتصال بعدد '+devices.length+' من '+label+'. افتح المراقبة للتحقق.',
        'watch:'+router.id+':'+randomUUID(),null,600000,{router:router.id,serial:router.serial,key:router.public_key,token:router.router_token_hash,devices,prefix});
    }
    db.prepare('INSERT OR REPLACE INTO push_watch(router,snapshot,stamp) VALUES(?,?,?)').run(router.id,snapshot,Date.now());
  }
  function scan(now=Date.now()){
    if(!send)return;
    db.prepare("DELETE FROM push_queue WHERE expires<=? AND event NOT LIKE 'apk:%' AND event NOT LIKE 'router:%'").run(now);
    db.prepare('DELETE FROM push_token_generation WHERE stamp<? AND hash NOT IN (SELECT hash FROM push_devices)').run(now-30*86400000);
    const apk=live();
    db.prepare("DELETE FROM push_queue WHERE event LIKE 'apk:%' AND event<>?").run('apk:'+(apk?.version_code??'none'));
    db.prepare("DELETE FROM push_queue WHERE event LIKE 'router:%' AND event NOT IN (SELECT 'router:'||id||':'||last_seen FROM routers WHERE last_seen IS NOT NULL AND public_key IS NOT NULL)").run();
    if(apk)queue(null,'update','إصدار جديد متاح للتنزيل '+apk.version_name,'apk:'+apk.version_code,apk.version_code,30*86400000);
    for(const l of db.prepare("SELECT * FROM licences WHERE status='active' AND serial IS NOT NULL AND julianday(expires_at) BETWEEN julianday('now') AND julianday('now')+3").all()){
      const days=Math.ceil((Date.parse(l.expires_at)-now)/86400000);
      if(days!==1&&(days!==3||l.plan==='demo3'))continue;
      queue(l.account_id,'licence','ينتهي ترخيص الراوتر '+l.serial+(days===1?' خلال 24 ساعة':' خلال 3 أيام'),'lic:'+l.id+':'+l.expires_at+':'+days,null,4*86400000);
    }
    if(now<routerReadyAt)return;
    for(const r of db.prepare("SELECT * FROM routers WHERE public_key IS NOT NULL AND last_seen IS NOT NULL AND julianday(last_seen)<=julianday('now')-3.0/1440").all()){
      if(eligible(db,r)?.status==='active')queue(r.account_id,'router','انقطع اتصال الخادم بالراوتر '+r.name+' منذ 3 دقائق أو أكثر','router:'+r.id+':'+r.last_seen,null,30*86400000);
    }
  }
  async function deliver(row){
    const current=db.prepare('SELECT p.*,d.account_id,a.disabled,a.activated_at FROM push_devices p JOIN devices d ON d.id=p.device JOIN accounts a ON a.id=d.account_id WHERE p.device=?').get(row.device);
    let status='skipped';
    // Recheck against current records after retries and between delivery batches.
    row=db.prepare("SELECT * FROM push_queue WHERE id=? AND device=? AND due<=? AND expires>?").get(row.id,row.device,Date.now(),Date.now());
    if(!row)return;
    const discard=()=>{db.prepare('DELETE FROM push_queue WHERE id=?').run(row.id)};
    if(!current)return discard();
    if(row.event.startsWith('apk:')){
      const code=Number(row.event.slice(4));
      if(code!==live()?.version_code || current.build>=code)return discard();
    }
    if(row.event.startsWith('router:')){
      const [,id,...seen]=row.event.split(':');
      const router=db.prepare("SELECT id,account_id,serial FROM routers WHERE id=? AND account_id=? AND last_seen=? AND public_key IS NOT NULL")
        .get(Number(id),current.account_id,seen.join(':'));
      if(!router || eligible(db,router)?.status!=='active')return discard();
    }
    if(row.event.startsWith('lic:')&&!db.prepare("SELECT 1 FROM licences WHERE id=? AND account_id=? AND expires_at=? AND status='active' AND julianday(expires_at)>julianday('now')").get(Number(row.event.split(':')[1]),current.account_id,row.event.split(':').slice(2,-1).join(':'))) {
      return discard();
    }
    if(current&&!current.disabled&&current.activated_at&&!expiredAccount(db,current.account_id)){
      try{
        const {kind,text,meta}=JSON.parse(decrypt(cfg.masterKey,row.body));
        let message=text;
        if(kind==='watch'){
          // Old watch jobs have no identity or snapshot; never send an unverified outage.
          if(!meta||!Array.isArray(meta.devices))return discard();
          const r=db.prepare('SELECT * FROM routers WHERE id=? AND account_id=? AND serial IS ? AND public_key IS ? AND router_token_hash IS ?')
            .get(meta.router,current.account_id,meta.serial,meta.key,meta.token);
          const snap=r&&db.prepare('SELECT snapshot,stamp FROM push_watch WHERE router=?').get(r.id);
          if(!r||eligible(db,r)?.status!=='active'||!snap||Date.now()-snap.stamp>120000)return discard();
          const present=new Set(snap.snapshot.split(','));
          const n=meta.devices.filter(x=>present.has(x)).length;
          if(!n)return discard();
          const label=meta.prefix==='S'?'السكترات':'صحون المشتركين';
          message=r.name+' • فقد الاتصال بعدد '+n+' من '+label+'. افتح المراقبة للتحقق.';
        }
        status=await send(decrypt(cfg.masterKey,current.token),{kind,text:message,binding:current.binding,event:sha256(row.event),expires:String(row.expires)},Math.max(1,Math.min(3600,Math.floor((row.expires-Date.now())/1000))));
      }catch{status='retry'}
      last=status;
      // Do not apply a response from an old async FCM send to a newly rotated token/binding.
      const latest=db.prepare('SELECT hash,binding FROM push_devices WHERE device=?').get(row.device);
      if(!latest||latest.hash!==current.hash||latest.binding!==current.binding)return;
      if(status==='gone')db.prepare('DELETE FROM push_devices WHERE device=? AND hash=? AND binding=?').run(row.device,current.hash,current.binding);
    }
    if(['sent','skipped','gone'].includes(status)||row.attempts>=6){
      db.prepare('UPDATE push_queue SET due=NULL,body=NULL WHERE id=?').run(row.id);
    }else db.prepare('UPDATE push_queue SET attempts=attempts+1,due=? WHERE id=?').run(Date.now()+15000*2**row.attempts,row.id);
  }
  async function flush(){
    if(!send||busy)return;
    busy=true;
    try{
      const now=Date.now();
      // Filter before LIMIT so old outage alerts cannot block other jobs.
      const rows=db.prepare(`SELECT * FROM push_queue WHERE due<=? AND expires>?
        AND (? OR event NOT LIKE 'router:%') ORDER BY due,id LIMIT 100`)
        .all(now,now,Number(now>=routerReadyAt));
      for(let i=0;i<rows.length;i+=8)await Promise.all(rows.slice(i,i+8).map(deliver));
    }finally{busy=false}
  }
  return {register,updateRegistration,unregister,queue,watch,scan,flush,status:()=>({configured:!!send,last,devices:db.prepare('SELECT count(*) n FROM push_devices').get().n})};
}
