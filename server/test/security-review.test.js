import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Readable } from 'node:stream';
import { Limiter,readJsonObject,JsonBodyError,DUMMY_HASH,verifyPassword } from '../src/util.js';
import { loadConfig } from '../src/config.js';
import { openDb } from '../src/db.js';
import { createApp } from '../src/app.js';
import { NoneAdapter } from '../src/wg.js';

test('JSON object reader rejects malformed, arrays, scalars, and oversized bodies',async()=>{
  const read=(value,limit)=>readJsonObject(Readable.from([Buffer.from(value)]),limit);
  assert.deepEqual(await read(''),{});
  assert.deepEqual(await read('{"x":1}'),{x:1});
  for(const text of ['null','[]','123','"s"','{'])await assert.rejects(read(text),e=>e instanceof JsonBodyError&&e.status===400);
  await assert.rejects(read('{"x":1}',4),e=>e.status===413);
});
test('limiter bounds storage and frees expired keys',()=>{
  const limiter=new Limiter(2,1000,2);
  assert.equal(limiter.blocked('unused',0),false);
  assert.equal(limiter.hits.size,0);
  limiter.hit('a',0);limiter.hit('a',1);limiter.hit('a',2);
  assert.equal(limiter.hits.get('a').length,2);
  assert.equal(limiter.blocked('a',2),true);
  limiter.hit('b',2);
  assert.equal(limiter.blocked('c',3),true);
  limiter.hit('c',3);
  assert.equal(limiter.hits.size,2);
  assert.equal(limiter.blocked('c',1003),false);
  assert.equal(limiter.hits.size,0);
  assert.equal(verifyPassword('not-a-real-password',DUMMY_HASH),true);
});
test('signup attempts are bounded separately from login and API responses are not cached',async()=>{
  const db=openDb(':memory:');
  const cfg=loadConfig({}, {masterKey:'a'.repeat(64),licenceKeyPath:':memory:',loginPerMinute:2});
  const server=createApp(db,cfg,new NoneAdapter());
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const base='http://127.0.0.1:'+server.address().port;
  const call=(path,body,headers={})=>fetch(base+path,{method:'POST',headers:{'Content-Type':'application/json',...headers},body:JSON.stringify(body)});
  const signup=n=>({full_name:'Client',network_name:'Network',email:'test'+n+'@example.com',phone:'96393300000'+n,password:'password123'});
  try{
    for(const n of [1,2]){
      const r=await call('/auth/signup',signup(n));
      assert.equal(r.status,201);assert.equal(r.headers.get('cache-control'),'no-store');await r.text();
    }
    const limited=await call('/auth/signup',signup(3));assert.equal(limited.status,429);await limited.text();
    const login=await call('/auth/login',{email:'test1@example.com',password:'password123',client_id:'phone'});
    assert.equal(login.status,403);assert.equal(login.headers.get('cache-control'),'no-store');await login.text();
    const invalid=await call('/auth/login',null);assert.equal(invalid.status,400);await invalid.text();
    const owner=await call('/owner/api/login',{}, {'Sec-Fetch-Site':'same-site'});assert.equal(owner.status,403);await owner.text();
    assert.equal(db.prepare('SELECT count(*) n FROM accounts').get().n,2);
  }finally{await new Promise(resolve=>server.close(resolve));db.close();}
});
