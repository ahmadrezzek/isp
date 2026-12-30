// Run with node deploy/test-upgrade.mjs /path/to/clean/main/checkout.
// All databases, credentials and keys are disposable. No live services.
import assert from 'node:assert/strict';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {createPublicKey} from 'node:crypto';

assert(process.argv[2], 'Supply the base checkout');
const base=pathToFileURL(resolve(process.argv[2],'server/src')+'/');
const candidate=new URL('../server/src/',import.meta.url);
const dir=mkdtempSync(join(tmpdir(),'aram-upgrade-'));
const dbFile=join(dir,'active.db');
const master='a'.repeat(64);
let backup, session, pem, routers, signed;
async function run(root,file,phase){
  const mod=name=>import(new URL(name+'.js',root));
  const [{openDb},{createApp},{loadConfig},{NoneAdapter},{hashPassword,sha256},
    {verifyLicence},{backupDatabase}]=await Promise.all(
      ['db','app','config','wg','util','licence','backup'].map(mod));
  const cfg=loadConfig({}, {dbPath:file,masterKey:master,adminKey:'b'.repeat(32),
    licenceKeyPath:join(dir,'key.pem'),apkDir:join(dir,'apk'),routerBackupDir:join(dir,'routers')});
  const db=openDb(file);
  let server;
  try {
    server=createApp(db,cfg,new NoneAdapter());
    await new Promise((ok,fail)=>server.once('error',fail).listen(0,'127.0.0.1',ok));
    const api=async(path,body,token=session)=>{
      const res=await fetch('http://127.0.0.1:'+server.address().port+path,{
        method:body?'POST':'GET',body:JSON.stringify(body),
        headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})}});
      assert.equal(res.status,200,phase+' '+path);
      return res.json();
    };
    if(phase==='base'){
      const email='drill@example.invalid',password='test-login-123';
      db.prepare(`INSERT INTO accounts(id,email,phone,password_hash,created_at,activated_at)
        VALUES(1,?,'963933000001',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)`).run(email,hashPassword(password));
      db.exec(`INSERT INTO licences(account_id,serial,plan,starts_at,expires_at,created_at)
        VALUES(1,'TEST000001','paid','2020-01-01','2099-01-01',CURRENT_TIMESTAMP)`);
      db.prepare(`INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,router_token_hash,created_at)
        VALUES(1,'test','TEST000001',2,'10.99.0.2',?,CURRENT_TIMESTAMP)`).run(sha256('synthetic-router'));
      session=(await api('/auth/login',{email,password,client_id:'mobile',device_name:'test'})).token;
      assert(session);
      await api('/routers/1/heartbeat',{cpu:31},'synthetic-router');
      routers=await api('/routers');
      assert.equal(routers[0].cpu,31);
      pem=(await api('/licence/public-key')).public_key;
      signed=(await api('/licence/tokens')).licences[0].token;
      // A deleted higher release must still reserve its version code after upgrade.
      db.prepare("INSERT INTO audit(at,actor,action,detail) VALUES(CURRENT_TIMESTAMP,'owner:fixture','release.delete','1.0.0 (118)')").run();
      backup=backupDatabase(db,master,join(dir,'backups'));
    }
    assert.equal((await api('/health')).database,'ok');
    const listed=await api('/routers');
    if(phase==='upgrade'){
      // Identity revision is additive; preserve the exact pre-upgrade values
      // of every existing field, and verify the new field independently.
      const comparable=listed.map((r,i)=>{
        assert.match(r.identity_revision,/^[a-f0-9]{64}$/);
        if(routers[i] && !Object.hasOwn(routers[i],'identity_revision')){
          const {identity_revision,...previous}=r;
          return previous;
        }
        return r;
      });
      assert.deepEqual(comparable,routers);
      if(db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='release_sequence'").get())
        assert.equal(db.prepare('SELECT max_code FROM release_sequence WHERE id=1').get().max_code,118);
    }else assert.deepEqual(listed,routers);
    assert.equal((await api('/licence/public-key')).public_key,pem);
    const current=(await api('/licence/tokens')).licences[0].token;
    for (const token of [signed,current]) assert.equal(verifyLicence(token,createPublicKey(pem)).serial,'TEST000001');
    assert.equal(db.prepare('PRAGMA integrity_check').get().integrity_check,'ok');
    assert.equal(db.prepare('PRAGMA foreign_key_check').all().length,0);
    if(phase!=='base'){
      await api('/routers/1/heartbeat',{cpu:42},'synthetic-router');
      const updated=(await api('/routers'))[0];
      assert.equal(updated.cpu,42);
      if(phase==='upgrade')assert.equal(updated.identity_revision,listed[0].identity_revision);
    }
    console.log(phase,'OK: session, router response, heartbeat, licence signatures and integrity');
  } finally {
    if(server?.listening) await new Promise(ok=>server.close(ok));
    db.close();
  }
}
try {
  await run(base,dbFile,'base');
  await run(candidate,dbFile,'upgrade');
  // A rollback must restore pre-upgrade state separately, never downgrade in place.
  const restored=join(dir,'rollback.db');
  const {restoreBackup}=await import(new URL('backup.js',candidate));
  restoreBackup(master,backup,restored);
  await run(base,restored,'rollback');
} finally { rmSync(dir,{recursive:true,force:true}); }
