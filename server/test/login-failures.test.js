import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {loginFailures} from '../src/login-failures.js';
test('rejection history is bounded, time-filtered and removes unsafe display values',()=>{
 const db=new DatabaseSync(':memory:');db.exec('CREATE TABLE accounts(id INTEGER PRIMARY KEY)');
 let now=1;
 const h=loginFailures(db,()=>now);
 h.record(null,'hidden\u202e@x.net','unknown');
 assert.equal(h.report().rows[0].email,null);
 now+=8*86400000;
 assert.equal(h.report().rows.length,0);
 for(let i=0;i<10005;i++)h.record(null,null,'limited');
 assert.equal(h.report().today,10000);
 assert.equal(h.report().rows.length,200);
 db.close();
});
