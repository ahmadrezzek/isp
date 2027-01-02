import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {paymentLedger} from '../src/payment-ledger.js';

const serial='BOARD',subject='1'.repeat(32),legacy='0'.repeat(32);
const part={date:'2027-01-02',received:576,credit:4,unit:'SYP',quote:'SYP|144'};
const receipt={d:part.date,a:4,currency:'$',parts:[part]};
const book={removed:[],from:'2026-12',legacy,months:{'2026-12':'P','2027-01':'10/4'},receipts:{'2027-01':receipt}};
const request={serial,subject,book,revision:0,operation:'a'.repeat(32)};
const query={serial,subjects:[subject]};
function setup(t){
  const db=new DatabaseSync(':memory:');
  t.after(()=>db.close());
  db.exec(`CREATE TABLE accounts(id INTEGER PRIMARY KEY);INSERT INTO accounts VALUES(1),(2);
    CREATE TABLE routers(id INTEGER PRIMARY KEY,account_id INTEGER,serial TEXT);
    INSERT INTO routers VALUES(1,1,'BOARD'),(2,1,'OTHER'),(3,2,'SECOND');`);
  const service=paymentLedger(db);
  return {db,call:(body,a=1,r=1)=>service(a,r,body)};
}
test('server commits actual tender, current months and rates once, and a second phone can finish a payment',t=>{
  const {db,call}=setup(t);
  assert.deepEqual(call(query).records,[{subject,revision:0}]);
  const saved=call(request);
  assert.deepEqual(saved,{subject,revision:1,book});
  assert.deepEqual(call(request),saved);
  assert.deepEqual(call(query).records,[saved]);
  const later={...book,months:{...book.months,'2027-01':'P'},receipts:{'2027-01':{...receipt,a:10,parts:[part,{...part,unit:'$',credit:6,received:6,quote:''}]}}};
  assert.deepEqual(call({...request,operation:'b'.repeat(32),book:later}),{conflict:true});
  const end=call({...request,operation:'c'.repeat(32),book:later,revision:1});
  assert.deepEqual(end,{subject,revision:2,book:later});
  assert.deepEqual(call(request),{conflict:true});
  const status={...book,months:{'2026-12':'P','2027-01':'U'},receipts:{}};
  assert.equal(call({...request,operation:'d'.repeat(32),revision:2,book:status}).revision,3);
  assert.deepEqual(call(query).records[0].book,status);
  assert.equal(db.prepare('SELECT count(*) n FROM payment_changes').get().n,3);
  assert.deepEqual(JSON.parse(db.prepare('SELECT book FROM payment_changes WHERE revision=2').get().book),later);
});
test('router binding, payload and receipt validation reject ambiguous input',t=>{
  const {call}=setup(t);
  assert.equal(call(request,2),null);
  assert.equal(call(request,1,2),null);
  for(const b of [{...book,comment:'private'},{...book,months:{'2027-13':'P'}},
    {...book,months:{'2027-01':'U'}},{...book,months:{'2027-01':'10/10'}},
    ...[{...receipt,a:5},{...receipt,d:'2027-02-30'},{...receipt,parts:[{...part,received:90}]}].map(s=>({...book,receipts:{'2027-01':s}}))]){
    assert.equal(call({...request,book:b}),null);
  }
  assert.equal(call({...query,subjects:Array(51).fill(subject)}),null);
  assert.equal(call(query).records[0].revision,0);
  call(request);
  assert.equal(call({...query,serial:'OTHER'},1,2).records[0].revision,0);
  assert.equal(call({...query,serial:'SECOND'},2,3).records[0].revision,0);
});
test('if persistence fails the transaction is rolled back including the operation id',t=>{
  const {db,call}=setup(t);
  db.exec("CREATE TRIGGER disk_error BEFORE INSERT ON subscriber_payments BEGIN SELECT RAISE(ABORT,'failure'); END;");
  assert.throws(()=>call(request));
  assert.equal(db.prepare('SELECT count(*) n FROM payment_changes').get().n,0);
  db.exec('DROP TRIGGER disk_error');
  assert.equal(call(request).revision,1);
});
