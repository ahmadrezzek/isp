import {test} from 'node:test'
import assert from 'node:assert/strict'
import {DatabaseSync} from 'node:sqlite'
import {trafficStore} from '../src/traffic.js'
const start=Date.parse('2026-12-01T08:00Z')
function setup(){
 const db=new DatabaseSync(':memory:')
 db.exec('CREATE TABLE routers(id INTEGER PRIMARY KEY); INSERT INTO routers VALUES(1),(2)')
 return trafficStore(db)
}
for(const n of [100,500,1000]) test('PPP batches '+n,()=>{
 const store=setup()
 for(let tick=0;tick<=15;tick++){
  for(let offset=0;offset<n;offset+=50){
   const rows=Array.from({length:50},(_,j)=>[5000000*tick,100000*tick,'*'+j,'subscriber-'+(offset+j)].join('|'))
   assert.ok(store.receive(1,[tick,offset/50,+(offset+50===n)].join('|')+'\n'+rows.join('\n'),start+10000*tick))
  }
 }
 const s=store.report(1,'subscriber-'+(n-1),start+150000)
 assert.equal(s.count,12);assert.equal(s.down.avg,4000000);assert.equal(s.up.avg,80000)
 assert.equal(s.days[0].down,75000000)
 assert.equal(store.report(2,'subscriber-1',start).days.length,0)
})
test('session change, incomplete frame, gaps, expiry',()=>{
 const s=setup()
 const push=(t,data)=>s.receive(1,t+'|0|1\n'+data,start+t*1000)
 push(0,'20|10|a|ab')
 push(10,'40|10|a|ab')
 s.receive(1,'20|0|0\n1|1|a|xx',start+20000)
 push(30,'5|5|b|ab')
 push(60,'25|15|b|ab')
 const r=s.report(1,'ab',start+60000)
 assert.equal(r.days[0].drops,1);assert.equal(r.days[0].down,40);assert.equal(r.count,0)
 s.prune(start+31*86400000)
 assert.equal(s.report(1,'ab',start+31*86400000).days.length,0)
})

test('duplicate frame does not count twice, no stale rates after 120s',()=>{
 const s=setup()
 s.receive(1,'1|0|1\n20|30|a|ab',start)
 s.receive(1,'2|0|1\n30|40|a|ab',start+10000)
 s.receive(1,'2|0|1\n30|40|a|ab',start+16000)
 const r=s.report(1,'ab',start+16000)
 assert.equal(r.count,1)
 assert.equal(r.days[0].down,10)
 assert.equal(s.report(1,'ab',start+131000).down.avg,null)
})
test('counter cursor survives server restart, two routers with identical usernames',()=>{
 const db=new DatabaseSync(':memory:')
 db.exec('CREATE TABLE routers(id INTEGER PRIMARY KEY); INSERT INTO routers VALUES(1),(2)')
 const t=Math.ceil(Date.now()/86400000)*86400000
 const s=trafficStore(db)
 for(let i=0;i<=6;i++){
   s.receive(1,i+'|0|1\n'+(i*5)+'|0|a|x',t+i*10000)
   s.receive(2,i+'|0|1\n'+(i*10)+'|0|b|x',t+i*10000)
 }
 const again=trafficStore(db)
 again.receive(1,'7|0|1\n35|0|a|x',t+70000)
 assert.equal(again.report(1,'x',t+70000).days[0].down,35)
 assert.equal(again.report(2,'x',t+70000).days[0].down,60)
})
