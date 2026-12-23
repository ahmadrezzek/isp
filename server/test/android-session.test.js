import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {loadConfig} from '../src/config.js';
import {openDb} from '../src/db.js';
import {createApp} from '../src/app.js';
import {NoneAdapter} from '../src/wg.js';
import {hashPassword} from '../src/util.js';
import {verifyLicence,loadSigningKeys,signLicence} from '../src/licence.js';

test('Android session, signed offline windows and restart', async t=>{
  const dir=mkdtempSync(join(tmpdir(),'android-session-'));
  const cfg=loadConfig({}, {dbPath:join(dir,'server.db'),licenceKeyPath:join(dir,'key.pem'),
    masterKey:'a'.repeat(64),adminKey:'b'.repeat(32),graceDays:3});
  let db,server,url;
  async function stop(){
    if(server?.listening) await new Promise(resolve=>server.close(resolve));
    db?.close();
    db=null;
  }
  t.after(async()=>{await stop();rmSync(dir,{recursive:true,force:true});});
  async function start(){
    db=openDb(cfg.dbPath);
    server=createApp(db,cfg,new NoneAdapter());
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    url='http://127.0.0.1:'+server.address().port;
  }
  await start();
  const email='mobile@example.invalid',password='fixture-password';
  const legacy='12345678-1234-4234-8234-123456789abc',phone='at1_'+'a'.repeat(48);
  const now=Date.now(), day=86400000;
  const iso=d=>new Date(now+d*day).toISOString();
  db.prepare('INSERT INTO accounts(id,email,phone,password_hash,activated_at,created_at) VALUES(1,?,?,?,?,?)')
    .run(email,'963933000001',hashPassword(password),iso(-10),iso(-10));
  for(const [serial,plan,end] of [['long','paid',10],['trial','demo3',1],['late','paid',-1],['ended','demo3',-1]]){
    db.prepare('INSERT INTO licences(account_id,serial,plan,starts_at,expires_at,created_at) VALUES(1,?,?,?,?,?)')
      .run(serial,plan,iso(-10),iso(end),iso(-10));
  }
  async function login(client_id){
    const res=await fetch(url+'/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({email,password,client_id,legacy_id:legacy,device_name:'test'})});
    assert.equal(res.status,200);
    return (await res.json()).token;
  }
  const tokens=(token,extra={})=>fetch(url+'/licence/tokens',{headers:{Authorization:'Bearer '+token,...extra}});
  const key=async()=> (await (await fetch(url+'/licence/public-key')).json()).public_key;
  const pem=await key(),token=await login(legacy);
  assert.equal((await tokens(token)).status,200);
  await stop();
  await start();
  assert.equal(await key(),pem);
  const res=await tokens(token,{'X-Aram-Phone':phone});
  assert.equal(res.status,200);
  assert.equal(db.prepare('SELECT client_id FROM devices').get().client_id,phone);
  const {licences}=await res.json();
  assert.deepEqual(licences.map(x=>x.serial).sort(),['late','long','trial']);
  const keys=loadSigningKeys(cfg.licenceKeyPath);
  for(const item of licences){
    const body=verifyLicence(item.token,keys.publicKey);
    assert.equal(body.serial,item.serial);
    assert.equal(body.offline_until,item.offline_until);
    const end=Date.parse(body.licence_expires_at)+(body.plan==='demo3'?0:3*day);
    assert.equal(Date.parse(body.access_until),end);
    assert.equal(Date.parse(body.offline_until),Math.min(end,Date.parse(body.issued_at)+3*day));
  }
  const renewed=await login(phone);
  assert.equal((await tokens(renewed)).status,200);
  assert.equal(db.prepare('SELECT count(*) AS n FROM devices').get().n,1);
  db.exec("UPDATE licences SET expires_at=datetime('now','-5 days')");
  await stop();
  await start();
  assert.equal((await tokens(renewed)).status,401);
  if(process.env.ARAM_ANDROID_FIXTURE){
    const old=signLicence({serial:'legacy',licence_expires_at:iso(1),offline_until:iso(2)},keys.privateKey);
    writeFileSync(process.env.ARAM_ANDROID_FIXTURE,JSON.stringify({pem,licences,old,now}),{flag:'wx',mode:0o600});
  }
});
