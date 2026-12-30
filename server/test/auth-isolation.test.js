import test from 'node:test';
import assert from 'node:assert/strict';
import {request} from 'node:http';
import {openDb} from '../src/db.js';
import {createApp} from '../src/app.js';
import {loadConfig} from '../src/config.js';
import {NoneAdapter} from '../src/wg.js';
import {createOwner} from '../src/owner.js';
import {totpAt} from '../src/totp.js';
import {hashPassword,sha256,Limiter,token} from '../src/util.js';

const password='fixture-password-99';
const key=n=>Buffer.alloc(32,n).toString('base64');
async function fixture(t,overrides={},wg=new NoneAdapter()){
  const db=openDb(':memory:');
  const cfg=loadConfig({}, {dbPath:':memory:',licenceKeyPath:':memory:',masterKey:'a'.repeat(64),
    adminKey:'b'.repeat(32),publicUrl:'https://owner.example.test',loginPerMinute:1000,...overrides});
  let server,url;
  async function start(){
    server=createApp(db,cfg,wg);
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    url='http://127.0.0.1:'+server.address().port;
  }
  async function stop(){if(server?.listening)await new Promise(resolve=>server.close(resolve));}
  await start();t.after(async()=>{await stop();db.close();});
  const call=async(method,path,body,headers={})=>{
    const res=await fetch(url+path,{method,headers:{'Content-Type':'application/json',...headers},...(body!==undefined?{body:JSON.stringify(body)}:{})});
    return {status:res.status,body:await res.json(),headers:res.headers};
  };
  function account(n){
    const email='isolation'+n+'@example.test';
    const id=Number(db.prepare("INSERT INTO accounts(email,phone,password_hash,created_at,activated_at) VALUES(?,?,?,?,?)")
      .run(email,'96393300'+String(n).padStart(4,'0'),hashPassword(password),new Date().toISOString(),new Date().toISOString()).lastInsertRowid);
    const raw=token();
    const device=Number(db.prepare("INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen) VALUES(?,'phone','test',?,'old','old')").run(id,sha256(raw)).lastInsertRowid);
    return {id,device,raw,email,headers:{Authorization:'Bearer '+raw}};
  }
  function seat(a,serial){
    db.prepare("INSERT INTO licences(account_id,serial,plan,status,starts_at,expires_at,created_at) VALUES(?,?,'paid','active',?,?,?)")
      .run(a.id,serial,new Date(Date.now()-10000).toISOString(),new Date(Date.now()+86400000).toISOString(),new Date().toISOString());
  }
  async function owner(){
    const email='owner@example.test',secret=createOwner(db,cfg,email,password).secret;
    const body={email,password,code:totpAt(secret,Date.now())};
    const res=await call('POST','/owner/api/login',body,{Origin:cfg.publicUrl});
    assert.equal(res.status,200);
    return {cookie:res.headers.get('set-cookie').split(';')[0],body};
  }
  // Wait for request event; the app listener runs before the following microtask, so it is
  // suspended reading the unfinished body when the caller revokes the session.
  async function slow(method,path,body,headers){
    const str=JSON.stringify(body);let seen;
    const started=new Promise(r=>seen=r);
    const listener=req=>{if(req.url===path){server.removeListener('request',listener);seen();}};
    server.prependListener('request',listener);
    let req;
    const result=new Promise((resolve,reject)=>{
      req=request(url+path,{method,headers:{...headers,'Content-Type':'application/json','Content-Length':Buffer.byteLength(str)}},res=>{
        const chunks=[];res.on('data',c=>chunks.push(c));res.on('end',()=>resolve({status:res.statusCode,body:JSON.parse(Buffer.concat(chunks).toString())}));
      });
      req.on('error',reject);req.write(str.slice(0,1));
    });
    await started;
    return ()=>{req.end(str.slice(1));return result;};
  }
  return {db,cfg,call,account,seat,owner,slow,stop,start};
}

test('owner TOTP can be used only once, including after HTTP server restart; origin is checked',async t=>{
  const f=await fixture(t),o=await f.owner(),a=f.account(1);
  const h={Cookie:o.cookie};
  assert.equal((await f.call('POST','/owner/api/accounts/'+a.id+'/disabled',{disabled:true},{...h,Origin:'https://sibling.example.test'})).status,403);
  assert.equal(f.db.prepare('SELECT disabled FROM accounts WHERE id=?').get(a.id).disabled,0);
  assert.equal((await f.call('POST','/owner/api/login',o.body)).status,401);
  await f.stop();await f.start();
  assert.equal((await f.call('POST','/owner/api/login',o.body)).status,401);
  assert.equal((await f.call('GET','/owner/api/me',undefined,h)).status,200);
});

test('revoked device and owner cannot finish a body that was authorized earlier',async t=>{
  const f=await fixture(t),a=f.account(2),o=await f.owner();
  f.seat(a,null);
  const complete=await f.slow('POST','/routers',{serial:'ISOLATE1',name:'test'},a.headers);
  assert.equal((await f.call('DELETE','/auth/device',undefined,a.headers)).status,200);
  assert.equal((await complete()).status,401);
  assert.equal(f.db.prepare('SELECT count(*) n FROM routers WHERE account_id=?').get(a.id).n,0);
  const h={Cookie:o.cookie};
  const finish=await f.slow('POST','/owner/api/accounts/'+a.id+'/disabled',{disabled:true},h);
  assert.equal((await f.call('POST','/owner/api/logout',{},h)).status,200);
  assert.equal((await finish()).status,401);
  assert.equal(f.db.prepare('SELECT disabled FROM accounts WHERE id=?').get(a.id).disabled,0);
});

test('manual disable, re-enable and password changes never resurrect a device or activation ticket',async t=>{
  const f=await fixture(t),a=f.account(3),b=f.account(4),o=await f.owner();
  const h={Cookie:o.cookie},path='/owner/api/accounts/'+a.id;
  assert.equal((await f.call('GET','/account',undefined,a.headers)).status,200);
  f.db.prepare('INSERT INTO activation_wait(account_id,digest,client_id,expires) VALUES(?,?,?,?)').run(a.id,sha256(token()),'wait',Date.now()+60000);
  assert.equal((await f.call('POST',path+'/disabled',{disabled:true},h)).status,200);
  assert.equal((await f.call('POST',path+'/disabled',{disabled:false},h)).status,200);
  assert.equal((await f.call('GET','/account',undefined,a.headers)).status,401);
  assert.equal(f.db.prepare('SELECT count(*) n FROM activation_wait WHERE account_id=?').get(a.id).n,0);
  const login=await f.call('POST','/auth/login',{email:a.email,password,client_id:'phone'});
  assert.equal(login.status,200);
  assert.match(login.headers.get('cache-control'),/no-store/);
  const current={Authorization:'Bearer '+login.body.token};
  assert.equal((await f.call('POST',path+'/password',{password:'new-password-123'},h)).status,200);
  assert.equal((await f.call('GET','/account',undefined,current)).status,401);
  assert.equal((await f.call('GET','/account',undefined,b.headers)).status,200);
});

test('all hub adapters reserve router keys before async enrollment and reject foreign key claims',async t=>{
  let entered,release;
  const pending=new Promise(r=>entered=r),hold=new Promise(r=>release=r);
  const hub=new NoneAdapter(),original=hub.addPeer.bind(hub);
  hub.addPeer=async p=>{if(p.publicKey===key(11)){entered();await hold;}return original(p);};
  const f=await fixture(t,{wgAdapter:'routeros',wgServerPublicKey:key(99)},hub);
  const a=f.account(5),b=f.account(6);
  f.seat(a,null);f.seat(b,null);
  const ra=(await f.call('POST','/routers',{serial:'ACCOUNT5',name:'a'},a.headers)).body.id;
  const rb=(await f.call('POST','/routers',{serial:'ACCOUNT6',name:'b'},b.headers)).body.id;
  const ta=(await f.call('POST','/routers/'+ra+'/enroll',{},a.headers)).body.enroll_token;
  const tb=(await f.call('POST','/routers/'+rb+'/enroll',{},b.headers)).body.enroll_token;
  const enroll=(id,raw,pub)=>f.call('POST','/routers/'+id+'/ping',{public_key:pub},{Authorization:'Bearer '+raw});
  const first=enroll(ra,ta,key(11));await pending;
  try{assert.equal((await enroll(rb,tb,key(11))).status,409);}finally{release();}
  assert.equal((await first).status,200);
  assert.equal((await enroll(rb,tb,key(12))).status,200);
  const o=await f.owner(),oldToken=f.db.prepare('SELECT router_token_hash FROM routers WHERE id=?').get(ra).router_token_hash;
  let removalStarted,finishRemoval;
  const started=new Promise(r=>removalStarted=r),resume=new Promise(r=>finishRemoval=r);
  const remove=hub.removePeer.bind(hub);
  hub.removePeer=async p=>{if(p.publicKey===key(11)){removalStarted();await resume;}return remove(p);};
  const fresh=(await f.call('POST','/routers/'+ra+'/enroll',{},a.headers)).body.enroll_token;
  const retry=(await f.call('POST','/routers/'+rb+'/enroll',{},b.headers)).body.enroll_token;
  const rotating=enroll(ra,fresh,key(14));await started;
  try{
    assert.equal((await enroll(rb,retry,key(11))).status,409);
    assert.equal((await f.call('DELETE','/owner/api/routers/'+ra,undefined,{Cookie:o.cookie})).status,409);
    assert.ok(oldToken);
    assert.equal(f.db.prepare('SELECT router_token_hash FROM routers WHERE id=?').get(ra).router_token_hash,null);
  }finally{finishRemoval();}
  assert.equal((await rotating).status,200);
  assert.equal((await enroll(rb,retry,key(11))).status,409);
  hub.removePeer=async()=>{throw Error('hub unavailable');};
  const expected_revision=(await f.call('GET','/routers/'+ra,undefined,a.headers)).body.identity_revision;
  assert.equal((await f.call('DELETE','/owner/api/routers/'+ra,{expected_revision},{Cookie:o.cookie})).status,502);
  assert.equal((await f.call('GET','/routers/'+ra,undefined,a.headers)).status,200);
  assert.equal((await f.call('GET','/routers/'+rb,undefined,a.headers)).status,404);
  assert.equal((await f.call('DELETE','/routers/'+rb,undefined,a.headers)).status,404);
});

test('backup uploads are blocked after token change or account disable, including unfinished parts',async t=>{
  const f=await fixture(t),a=f.account(7);f.seat(a,'BACKUP07');
  const raw=token(),next=token();
  const id=Number(f.db.prepare("INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,router_token_hash,created_at) VALUES(?,'r','BACKUP07',2,'10.99.0.2',?,?,'now')").run(a.id,key(13),sha256(raw)).lastInsertRowid);
  const path='/routers/'+id+'/backups/part?kind=backup&up=test&total=4&seq=';
  assert.equal((await f.call('POST',path+'0&last=0',{}, {Authorization:'Bearer '+raw})).status,202); // nonempty first part
  f.db.prepare('UPDATE routers SET router_token_hash=? WHERE id=?').run(sha256(next),id);
  assert.equal((await f.call('POST',path+'1&last=1',undefined,{Authorization:'Bearer '+raw})).status,401);
  assert.equal((await f.call('POST',path+'1&last=1',undefined,{Authorization:'Bearer '+next})).status,410);
  f.db.prepare('UPDATE accounts SET disabled=1 WHERE id=?').run(a.id);
  assert.equal((await f.call('POST',path+'0&last=0',undefined,{Authorization:'Bearer '+next})).status,403);
});

test('limiter has bounded memory and rate-limits new keys without dropping existing blocks',()=>{
  const l=new Limiter(2,1000,2);
  assert.equal(l.blocked('A',0),false);l.hit('A',0);l.hit('A',1);
  l.hit('B',1);assert.equal(l.blocked('A',2),true);assert.equal(l.blocked('C',2),true);
  assert.equal(l.hits.size,2);assert.equal(l.blocked('C',1002),false);
});

test('malformed and non-object JSON rejected without mutation',async t=>{
  const f=await fixture(t),a=f.account(8),o=await f.owner();
  const h={Cookie:o.cookie};
  assert.equal((await f.call('POST','/owner/api/accounts/'+a.id+'/disabled',[],h)).status,400);
  assert.equal(f.db.prepare('SELECT disabled FROM accounts WHERE id=?').get(a.id).disabled,0);
});

test('revocation during a streamed registration, activity, support or setup request prevents mutation',async t=>{
  const f=await fixture(t);
  const cases=[
    ['/push-device',{token:'F'.repeat(70),binding:'12345678-1234-1234-1234-123456789abc',build:3,revision:1},'push_devices'],
    ['/account/actions',{protocol:2,events:[{id:'pending_event1',at:new Date().toISOString(),action:'app.change',label:'x'}]},'client_actions'],
    ['/support',{body:'old message'},'support_chat'],
    ['/setup/events',{run:'a'.repeat(32),seq:1,revision:1,mode:0,stage:'Check',state:'Done',reason:'none'},'setup_event']
  ];
  for(let i=0;i<cases.length;i++){
    const [path,body,table]=cases[i],a=f.account(80+i);
    const complete=await f.slow('POST',path,body,a.headers);
    await f.call('DELETE','/auth/device',undefined,a.headers);
    assert.equal((await complete()).status,401,path);
    assert.equal(f.db.prepare('SELECT count(*) n FROM '+table).get().n,0,table);
  }
});

test('cloud revision prevents lost concurrent settings and note deletion resurrection',async t=>{
  const f=await fixture(t),a=f.account(90),b=f.account(91);
  const settings='/account-cloud/settings',note='/account-cloud/note-'+'d'.repeat(64);
  const get=path=>f.call('GET',path,undefined,a.headers);
  const post=(path,value,base_revision)=>f.call('POST',path,{value,base_revision},a.headers);
  const s=(await get(settings)).body;
  assert.equal(s.revision,0);
  assert.equal((await post(settings,{theme:2},0)).status,200);
  assert.equal((await post(settings,{font:2},0)).status,409);
  assert.equal((await post(settings,{font:2},1)).status,200);
  assert.deepEqual((await get(settings)).body.value,{theme:2,font:2});
  assert.equal((await f.call('POST',settings,{value:{theme:1}},a.headers)).status,409);
  assert.equal((await post(note,'first',0)).body.revision,1);
  assert.equal((await post(note,'',1)).body.revision,2);
  assert.deepEqual((await get(note)).body,{value:null,revision:2});
  assert.equal((await post(note,'old offline',1)).status,409);
  assert.equal((await f.call('POST',note,{value:'legacy overwrite'},a.headers)).status,409);
  assert.deepEqual((await f.call('GET',note,undefined,b.headers)).body,{value:null,revision:0});
  await f.stop();await f.start();
  assert.deepEqual((await get(note)).body,{value:null,revision:2});
  assert.equal((await post(note,'explicitly restored',2)).status,200);
});
