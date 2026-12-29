import {createVpnAccess} from '../src/vpn.js';
import {listRouters} from '../src/slots.js';
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {openDb} from '../src/db.js';
import {loadConfig} from '../src/config.js';
import {createApp} from '../src/app.js';
import {createOwner} from '../src/owner.js';
import {totpAt} from '../src/totp.js';
import {UbuntuAdapter, desired, validKey} from '../src/ubuntu.js';
import {sha256} from '../src/util.js';
const key=n=>Buffer.alloc(32,n).toString('base64');
function fixture(){
 const db=openDb(':memory:');
 const cfg=loadConfig({WG_ADAPTER:'ubuntu',WG_SERVER_PUBLIC_KEY:key(9)},{licenceKeyPath:':memory:',masterKey:'a'.repeat(64)});
 for(const id of [1,2]){
  db.exec(`
   INSERT INTO accounts(email,phone,password_hash,created_at,activated_at) VALUES ('x${id}','${id}','x','2020','2020');
   INSERT INTO licences(account_id,serial,plan,starts_at,expires_at,created_at) VALUES (${id},'s${id}','x','2020-01-01','2099-12-31','2020');
   INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,public_key,created_at)
   VALUES (${id},'x','s${id}',${id+1},'10.99.0.${id+1}','${key(id)}','2020');
   INSERT INTO devices(account_id,client_id,name,token_hash,created_at,last_seen) VALUES (${id},'phone','phone','token${id}','2020','2020');
   INSERT INTO vpn_peers(account_id,tunnel_ip,public_key,created_at,device_id,session_hash) VALUES (${id},'10.99.200.${id+1}','${key(id+2)}','2020',${id},'token${id}');
  `);
 }
 return {cfg,db};
}
test('eligibility, expiry, serial binding, suspension and deletion',()=>{
 const {db}=fixture();
 assert.equal(desired(db).length,4);
 db.exec("UPDATE accounts SET disabled=1 WHERE id=1");
 assert.deepEqual(desired(db).map(r=>r.owner),[2,2]);
 db.exec("UPDATE accounts SET disabled=0;UPDATE licences SET expires_at='2000-01-01' WHERE account_id=2");
 assert.deepEqual(desired(db).map(r=>r.owner),[1]);
 db.exec("UPDATE licences SET serial=NULL WHERE account_id=1");
 assert.deepEqual(desired(db).map(r=>r.role),[]);
 db.exec('DELETE FROM accounts WHERE id=1');
 assert.equal(desired(db).length,0);
 assert.ok(!validKey(key(0))&&!validKey('injection'));
 db.close();
});
test('helper failure retries, no manual cross-account grants',async()=>{
 const {cfg,db}=fixture();
 let count=0;
 const wg=new UbuntuAdapter(cfg,db,async rows=>{
   if(!count++) throw Error('down');
   assert.deepEqual(rows,desired(db));
 });
 await assert.rejects(wg.sync());
 await wg.setAccess({from:'10.99.200.2',to:['10.99.0.3']});
 await assert.rejects(wg.addPeer({publicKey:key(1),tunnelIp:'10.99.0.3'}));
 db.close();
});
test('authenticated owner manages both roles; authorization and isolation survive changes',async t=>{
 const {cfg,db}=fixture();
 let live=[];
 const wg=new UbuntuAdapter(cfg,db,async rows=>{live=rows;});
 const email='owner@example.org', password='Password-example-99';
 const {secret}=createOwner(db,cfg,email,password);
 const server=createApp(db,cfg,wg);
 await new Promise(r=>server.listen(0,'127.0.0.1',r));
 t.after(()=>{server.close();db.close();});
 const post=(path,obj,cookie='')=>fetch('http://127.0.0.1:'+server.address().port+path,{method:'POST',headers:{'Content-Type':'application/json',cookie},body:JSON.stringify(obj)});
 const path='/owner/api/accounts/1/wireguard';
 assert.equal((await post(path,{})).status,401);
 const login=await post('/owner/api/login',{email,password,code:totpAt(secret,Date.now()),totp:totpAt(secret,Date.now())});
 assert.equal(login.status,200);
 const cookie=login.headers.get('set-cookie').split(';')[0];
 for (const role of ['phone','router']){
   const act=async(action,id=1)=>(await post(path,{action,role,id},cookie)).status;
   assert.equal(await act('disable',2),404);
   assert.equal(await act('disable'),200);
   assert.ok(!live.some(p=>p.owner===1&&p.role===role));
   assert.equal(live.filter(p=>p.owner===2).length,2);
   assert.equal(await act('enable'),200);
   assert.ok(live.some(p=>p.owner===1&&p.role===role));
   assert.equal(await act('remove'),200);
   assert.ok(!live.some(p=>p.owner===1&&p.role===role));
 }
 db.prepare("UPDATE routers SET enroll_hash=?,enroll_expires='2099-01-01' WHERE id=1").run(sha256('otp'));
 const enroll=pub=>fetch('http://127.0.0.1:'+server.address().port+'/routers/1/ping',{method:'POST',headers:{authorization:'Bearer otp','content-type':'application/json'},body:JSON.stringify({public_key:pub})});
 assert.equal((await enroll(key(4))).status,409);
 assert.equal((await enroll(key(7))).status,200);
 assert.ok(live.some(r=>r.pub===key(7)));
 assert.equal((await enroll(key(6))).status,401);
 assert.equal((await server.vpnAccess.register({id:1},key(2),db.prepare("SELECT * FROM devices WHERE id=1").get())).status,403);
 assert.equal((await server.vpnAccess.register({id:1},key(6),db.prepare("SELECT * FROM devices WHERE id=1").get())).status,200);
 assert.ok(live.some(r=>r.pub===key(6)));
});

test('future licences, activation and hub recovery use the same eligibility snapshot',async t=>{
 const {cfg,db}=fixture();
 t.after(()=>db.close());
 let live=[];
 const adapter=new UbuntuAdapter(cfg,db,async rows=>{live=rows;});
 const access=createVpnAccess(db,cfg,adapter);
 db.exec("UPDATE licences SET starts_at='2098-01-01' WHERE account_id=1");
 assert.equal(access.entitled(1),false);
 assert.equal(access.entitled(2),true);
 await adapter.sync();
 assert.deepEqual(live.map(p=>p.owner),[2,2]);
 db.exec("UPDATE licences SET starts_at='2020-01-01' WHERE account_id=1");
 assert.equal(access.entitled(1),true);
 await adapter.sync();
 assert.equal(live.length,4);
 const expected=live;
 live=[];
 const restarted=new UbuntuAdapter(cfg,db,async rows=>{live=rows;});
 await restarted.sync();
 assert.deepEqual(live,expected);
});

test('slow Ubuntu refresh does not accumulate periodic calls or lose explicit changes',async t=>{
 const {cfg,db}=fixture();
 const calls=[];
 let release;
 const blocked=new Promise(resolve=>{release=resolve;});
 const adapter=new UbuntuAdapter(cfg,db,async rows=>{
   calls.push(rows.length);
   if(calls.length===1) await blocked;
 });
 let tick;
 let scheduled=0;
 t.mock.method(globalThis,'setInterval',fn=>{
   scheduled++;
   tick=fn;
   return {unref(){}};
 });
 t.after(()=>{adapter.stop();db.close();});
 adapter.start();
 adapter.start();
 await Promise.resolve();
 assert.equal(scheduled,1);
 for(let i=0;i<20;i++) void tick();
 const removal=adapter.removePeer({publicKey:key(1)});
 release();
 await removal;
 assert.deepEqual(calls,[4,3]);
 await tick();
 assert.deepEqual(calls,[4,3,4]);
});

test('router list uses one statement, returns newest sample and keeps unassigned rows', t=>{
 const {db}=fixture();
 t.after(()=>db.close());
 db.exec(`
   INSERT INTO metrics(router_id,at,online,cpu,mem_free_kb,mem_total_kb)
     VALUES(1,'2026',1,1,23,45),(1,'2026',1,7,89,123);
   INSERT INTO routers(account_id,name,serial,tunnel_index,tunnel_ip,created_at)
     VALUES(1,'spare','unused',50,'10.99.0.50','2026');
 `);
 let statements=0;
 const count={prepare(sql){ statements++; return db.prepare(sql); }};
 const [live,spare,...others]=listRouters(count,1);
 assert.equal(statements,1);
 assert.equal(others.length,0);
 assert.deepEqual([live.cpu,live.mem_free_kb,live.mem_total_kb],[7,89,123]);
 assert.equal(live.licence_state,'active');
 assert.equal(spare.cpu,null);
 assert.equal(spare.licence_state,'expired');
 assert.equal('licence_id' in spare,false);
 db.exec("UPDATE licences SET status='pending',pending_days=2,expires_at='' WHERE account_id=1");
 assert.equal(listRouters(db,1)[0].licence_state,'pending');
 assert.equal(listRouters(db,1)[0].licence_expires_at,null);
});


test('Ubuntu excludes revoked and legacy phone sessions but keeps addresses until confirmed removal',async t=>{
 const {cfg,db}=fixture(); t.after(()=>db.close());
 let fail=false,live=[];
 const hub=new UbuntuAdapter(cfg,db,async rows=>{if(fail)throw Error('down');live=rows});
 await hub.sync();assert.equal(live.length,4);
 db.exec("DELETE FROM devices WHERE id=1;UPDATE vpn_peers SET session_hash=NULL WHERE account_id=2");
 assert.deepEqual(desired(db).map(r=>r.role),['router','router']);
 fail=true;await assert.rejects(hub.sync());
 assert.equal(db.prepare('SELECT count(*) n FROM vpn_peers').get().n,2);
 fail=false;await hub.sync();assert.equal(live.length,2);
 assert.equal(db.prepare('SELECT count(*) n FROM vpn_peers').get().n,0);
});
