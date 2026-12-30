import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {loadConfig} from '../src/config.js';
import {openDb} from '../src/db.js';
import {createApp} from '../src/app.js';
import {NoneAdapter} from '../src/wg.js';
import {identityRevision} from '../src/router-lifecycle.js';
import {sha256} from '../src/util.js';

test('router ownership, restart, failed and concurrent replacement, release', async t=>{
  const dir=mkdtempSync(join(tmpdir(),'router-life-'));
  const cfg=loadConfig({}, {dbPath:join(dir,'server.db'),licenceKeyPath:join(dir,'key.pem'),
    routerBackupDir:join(dir,'backups'),masterKey:'a'.repeat(64),adminKey:'b'.repeat(32)});
  let db,server,url;
  const wg=new NoneAdapter();
  async function stop(){
    if(server?.listening) await new Promise(resolve=>server.close(resolve));
    db?.close();
    db=null;
  }
  async function start(){
    db=openDb(cfg.dbPath);
    server=createApp(db,cfg,wg);
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    url='http://127.0.0.1:'+server.address().port;
  }
  t.after(async()=>{await stop();rmSync(dir,{recursive:true,force:true});});
  const call=async(path,token,body,method='POST')=>{
    const res=await fetch(url+'/routers'+path,{method,headers:{Authorization:'Bearer '+token,
      'Content-Type':'application/json'},body:JSON.stringify(body)});
    return {status:res.status,body:await res.json()};
  };
  await start();
  for(const id of [1,2]){
    db.prepare(`INSERT INTO accounts(id,email,phone,password_hash,activated_at,created_at)
      VALUES(?,?,?,'fixture',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)`).run(id,id+'@example.invalid',String(id));
    db.prepare(`INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen)
      VALUES(?,'fixture','fixture',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)`).run(id,sha256('user'+id));
    db.prepare(`INSERT INTO licences(account_id,plan,starts_at,expires_at,created_at)
      VALUES(?,'paid','2020-01-01','2099-01-01',CURRENT_TIMESTAMP)`).run(id);
  }
  const add=await call('','user1',{serial:'TOWER00001'});
  assert.equal(add.status,201);
  const id=add.body.id, path='/'+id;
  const revision=()=>identityRevision(row());
  const replace=(serial,who='user1')=>call(path+'/replace',who,{serial,expected_revision:revision()});
  const remove=who=>call(path,who,{expected_revision:revision()},'DELETE');
  const row=()=>db.prepare('SELECT * FROM routers WHERE id=?').get(id);
  const seat=()=>db.prepare('SELECT * FROM licences WHERE account_id=1').get();
  const original=seat();
  assert.equal((await call(path,'user1',{},'DELETE')).status,409);
  assert.equal((await call(path+'/replace','user1',{serial:'TOWER00002'})).status,409);
  const listed=(await call(path,'user1',undefined,'GET')).body;
  assert.equal(listed.identity_revision,revision());
  assert.equal('router_token_hash' in listed,false);
  assert.equal('enroll_hash' in listed,false);
  assert.equal((await call('','user2',{serial:'TOWER00001'})).status,409);
  assert.equal((await replace('TOWER00002','user2')).status,404);
  assert.equal((await remove('user2')).status,404);
  const key=Buffer.alloc(32,7).toString('base64');
  db.prepare('UPDATE routers SET public_key=?,router_token_hash=? WHERE id=?').run(key,sha256('device'),id);
  await stop();
  await start();
  assert.equal((await call(path+'/heartbeat','device',{})).status,200);
  const oldRevision=revision();
  db.prepare("UPDATE routers SET api_user='old',api_password_enc='old',api_port=1234,api_scheme='http',latency_ms=12,backup_checked_at='now' WHERE id=?").run(id);
  db.prepare("INSERT INTO router_tls_binding VALUES(?, 'digest', 1)").run(id);
  db.prepare("INSERT INTO router_sync VALUES(?, 'binding','ciphertext','revision')").run(id);
  db.prepare("INSERT INTO script_binding VALUES(?,1,NULL,NULL)").run(id);
  db.prepare("INSERT INTO ppp_cursor VALUES(?,'{}')").run(id);
  db.prepare("INSERT INTO ppp_days VALUES(?,'2099-01-01','{}')").run(id);
  db.prepare("INSERT INTO push_watch VALUES(?,'{}',1)").run(id);
  const backupReply=await fetch(url+'/routers/'+id+'/backups?kind=rsc',{method:'PUT',headers:{Authorization:'Bearer device'},body:'/ip firewall filter\nadd chain=input action=drop\n'});
  assert.equal(backupReply.status,201);
  const backupId=(await backupReply.json()).id;
  assert.equal(db.prepare('SELECT serial FROM backup_origin WHERE copy=?').get(backupId).serial,'TOWER00001');
  const drop=wg.removePeer.bind(wg);
  wg.removePeer=async()=>{throw Error('offline');};
  assert.equal((await remove('user1')).status,502);
  assert.equal((await replace('TOWER00002')).status,502);
  assert.equal(row().serial,original.serial);
  assert.ok(db.prepare('SELECT 1 FROM router_backups WHERE id=?').get(backupId));
  wg.removePeer=drop;
  // A revoked session during a hub await must not commit a destructive operation.
  wg.removePeer=async peer=>{await drop(peer);db.prepare('DELETE FROM devices WHERE account_id=1').run();};
  assert.equal((await remove('user1')).status,401);
  assert.ok(row());
  assert.ok(wg.peers.has(key));
  assert.ok(db.prepare('SELECT 1 FROM router_backups WHERE id=?').get(backupId));
  db.prepare("INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen) VALUES(1,'fixture','fixture',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)").run(sha256('user1'));
  wg.removePeer=drop;
  db.exec("CREATE TRIGGER fail_delete BEFORE DELETE ON routers BEGIN SELECT RAISE(ABORT,'fixture'); END");
  assert.equal((await remove('user1')).status,500);
  assert.ok(db.prepare('SELECT 1 FROM router_backups WHERE id=?').get(backupId));
  assert.ok(wg.peers.has(key));
  db.exec('DROP TRIGGER fail_delete');
  db.exec("CREATE TRIGGER fail_swap BEFORE UPDATE OF serial ON routers BEGIN SELECT RAISE(ABORT,'fixture'); END");
  assert.equal((await replace('TOWER00002')).status,500);
  assert.deepEqual(seat(),original);
  assert.equal(row().serial,original.serial);
  assert.ok(wg.peers.has(key));
  db.exec('DROP TRIGGER fail_swap');
  let resume,entered;
  const gate=new Promise(resolve=>{resume=resolve});
  const started=new Promise(resolve=>{entered=resolve});
  wg.removePeer=async peer=>{entered();await gate;await drop(peer);};
  const pending=replace('TOWER00002');
  await Promise.race([started,pending.then(()=>{throw Error('replacement exited early')})]);
  try {
    assert.equal((await call(path+'/heartbeat','device',{})).status,409);
    assert.equal((await call(path+'/enroll','user1',{})).status,409);
    assert.equal((await call(path+'/script','user1',undefined,'GET')).status,409);
    assert.equal((await remove('user1')).status,409);
    assert.equal((await replace('TOWER00003')).status,409);
  } finally { resume(); }
  assert.equal((await pending).status,200);
  assert.equal(row().tunnel_ip,add.body.tunnel_ip);
  assert.equal(seat().serial,'TOWER00002');
  assert.equal(row().api_port,443);
  assert.equal(row().api_scheme,'https');
  for(const field of ['api_user','api_password_enc','latency_ms','backup_checked_at','last_seen','router_token_hash','public_key'])assert.equal(row()[field],null,field);
  for(const [table,column] of [['router_tls_binding','router'],['router_sync','router'],['script_binding','router'],['ppp_cursor','router'],['ppp_days','router'],['push_watch','router'],['metrics','router_id']])
    assert.equal(db.prepare('SELECT COUNT(*) n FROM '+table+' WHERE '+column+'=?').get(id).n,0,table);
  assert.ok(db.prepare('SELECT 1 FROM router_backups WHERE id=?').get(backupId),'historical backup survives replacement');
  assert.equal((await call(path,'user1',{expected_revision:oldRevision},'DELETE')).status,409);
  assert.equal((await call(path+'/replace','user1',{expected_revision:oldRevision,serial:'TOWER00003'})).status,409);
  assert.equal((await call(path+'/heartbeat','device',{})).status,401);
  assert.equal((await remove('user1')).status,200);
  assert.equal(seat().serial,null);
  assert.equal(seat().expires_at,original.expires_at);
  assert.equal((await call('','user1',{serial:'TOWER00003'})).status,201);
  assert.equal(seat().id,original.id);
  assert.equal(seat().expires_at,original.expires_at);
});
