import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {billingArchive} from '../src/billing-archive.js';

const now=new Date('2027-01-01T12:00:00Z');
const valid={serial:'BOARD1', subject:'0123456789abcdef'.repeat(2), history:'2025-12=P;2026-01=U;2026-02=10/4'};
function setup(t) {
  const db=new DatabaseSync(':memory:');
  t.after(()=>db.close());
  db.exec(`CREATE TABLE accounts(id INTEGER PRIMARY KEY);
    INSERT INTO accounts VALUES(1),(2);
    CREATE TABLE routers(id INTEGER PRIMARY KEY,account_id INTEGER,serial TEXT);
    INSERT INTO routers VALUES(1,1,'BOARD1'),(2,1,'BOARD2'),(3,2,'BOARD3');`);
  const access=billingArchive(db);
  return {db,call:(body,account=1,router=1)=>access(account,router,body,now)};
}

test('archive snapshots are immutable, independently readable and idempotent',t=>{
  const {db,call}=setup(t);
  const {ref}=call(valid);
  assert.equal(ref,'1ac7814a0e00a4176f82ecc48bd8e2a1');
  assert.match(ref,/^[a-f0-9]{32}$/);
  assert.equal(call(valid).ref,ref);
  const next=call({...valid,history:'2026-01=P'});
  assert.notEqual(next.ref,ref);
  assert.equal(db.prepare('SELECT count(*) n FROM billing_archives').get().n,2);
  const rows=call({serial:valid.serial,refs:[ref,ref,next.ref]}).records;
  assert.equal(rows.length,2);
  assert.equal(rows[0].history,valid.history);
  assert.equal(rows[0].subject,valid.subject);
  assert.equal(rows[1].history,'2026-01=P');
});

test('account, router and serial isolation survives changes to the linked router',t=>{
  const {db,call}=setup(t);
  const {ref}=call(valid);
  assert.equal(call(valid,2),null);
  assert.equal(call({serial:'BOARD1',refs:[ref]},2),null);
  assert.equal(call({serial:'BOARD2',refs:[ref]},1,2).records.length,0);
  assert.equal(call({serial:'BOARD3',refs:[ref]},2,3).records.length,0);
  db.exec("UPDATE routers SET serial='REPLACED' WHERE id=1");
  assert.equal(call(valid),null);
  assert.equal(call({serial:'REPLACED',refs:[ref]}).records.length,0);
});

test('invalid archives, current-year months and arbitrary subscriber data are rejected', t=>{
  const {call}=setup(t);
  for(const history of ['', '2026-00=P','2026-13=U','2027-01=P','2028-01=U','2026-01=P;2026-01=U',
    '2026-01=10/10','2026-02=40/0','2026-02=1/0.1234567','2026-02=1/2','John | phone | 2026: paid2',
    '2026-02=U;2026-01=P',null]) assert.equal(call({...valid,history}),null);
  assert.equal(call({...valid,comment:'private'}),null);
  assert.equal(call({...valid,subject:'username'}),null);
  assert.equal(call({serial:'BOARD1',refs:new Array(101).fill('a'.repeat(32))}),null);
});

test('HTTP import is authenticated and independently readable without the subscriber comment', async t=>{
  const {createApp}=await import('../src/app.js');
  const {openDb}=await import('../src/db.js');
  const {loadConfig}=await import('../src/config.js');
  const {NoneAdapter}=await import('../src/wg.js');
  const adminKey='test-only-archive-key-not-used-outside-test';
  const cfg=loadConfig({}, {masterKey:'a'.repeat(64),adminKey,dbPath:':memory:',licenceKeyPath:':memory:',minPassword:8});
  const db=openDb(':memory:');
  const server=createApp(db,cfg,new NoneAdapter());
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(async()=>{ await new Promise(resolve=>server.close(resolve)); db.close(); });
  const post=async(path,body,auth={})=>{
    const res=await fetch('http://127.0.0.1:'+server.address().port+path,{
      method:'POST', headers:{'content-type':'application/json',...auth},body:JSON.stringify(body)
    });
    return {code:res.status,data:await res.json()};
  };
  const admin={'x-admin-key':adminKey};
  const login={email:'archive@example.com',password:'test-password-1234'};
  const user=await post('/admin/accounts',{...login,phone:'963933300011',full_name:'Test Client',network_name:'Test Net'},admin);
  const session=await post('/auth/login',{...login,client_id:'archive-test',device_name:'Android'});
  const headers={Authorization:'Bearer '+session.data.token};
  await post('/admin/accounts/'+user.data.id+'/licences',{days:30},admin);
  const router=await post('/routers',{serial:'RTR000010A',name:'Test'},headers);
  assert.equal(router.code,201);
  const path='/routers/'+router.data.id+'/billing-archive';
  const payload={...valid,serial:router.data.serial,history:'2022-01=P;2022-12=10/4'};
  assert.equal((await post(path,payload)).code,401);
  const saved=await post(path,payload,headers);
  assert.equal(saved.code,200);
  const read=await post(path,{serial:payload.serial,refs:[saved.data.ref]},headers);
  assert.equal(read.data.records[0].history,payload.history);
  assert.equal(read.data.records[0].ref,saved.data.ref);
  const endpoint='/routers/'+router.data.id+'/payments';
  const query={serial:router.data.serial,subjects:[valid.subject]};
  assert.equal((await post(endpoint,query)).code,401);
  const record={serial:router.data.serial,subject:valid.subject,operation:'c'.repeat(32),revision:0,
    book:{removed:[],from:'',legacy:'a'.repeat(32),months:{'2027-01':'P'},receipts:{'2027-01':{a:10,currency:'$',d:'2027-01-01',parts:[]}}}};
  const first=await post(endpoint,record,headers);
  assert.equal(first.code,200);
  assert.equal((await post(endpoint,{...record,operation:'b'.repeat(32)},headers)).code,409);
  assert.deepEqual((await post(endpoint,query,headers)).data.records[0].book,record.book);
});
