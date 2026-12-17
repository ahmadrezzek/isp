import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {createVersions} from '../src/script-versions.js';
import {specimen,compile,render} from '../src/script-editor.js';
import {buildEnrollScript} from '../src/routeros-script.js';
const v={id:1,beat:'1m',binary:'1d',poll:'30m',keepalive:'25s'};
const src=specimen(v);
test('editor exact roundtrip and scoped scheduler edits use real per-router fields',()=>{
  assert.equal(render(src,compile(src,v).plan),src);
  const text=':put "Start enrollment"\n# test\n:delay 1s\n'+src.replace('interval=30m','interval=1h').replace('$tries < 8)', '$tries < 11)');
  const {plan,schedule}=compile(text,v);
  assert.equal(schedule.poll,'1h');
  const real=buildEnrollScript({routerId:15,enrollToken:'one_time_example',serverPublicKey:'B'.repeat(43)+'=',endpoint:'192.0.2.4',endpointPort:51820,serverTunnelIp:'10.99.0.1',tunnelIp:'10.99.0.16',baseUrl:'https://site.invalid',schedule});
  const out=render(real,plan);
  assert.match(out,/Start enrollment/);
  assert.match(out,/\$tries < 11\)/);
  assert.match(out,/one_time_example/);
  assert.match(out,/10\.99\.0\.16\/32/);
  assert.doesNotMatch(out,/DEMO_ONLY/);
  assert.match(out,/interval=1h/);
});
test('protected commands, unsafe strings, stale templates and invalid waits fail closed',()=>{
  for(const text of [src.replace('DEMO_ONLY','other'),src.replace('check-certificate=yes','check-certificate=no'),
    src.replace('interval=30m','interval=9s'),src.replace('$tries < 8)', '$tries < 16)'),src.replace('/ip address\n',''),
    ':put "$rtoken"\n'+src,':delay 5s\n'.repeat(3)+src,'# test\\\n'+src,':put "ok"; :delay 50s\n'+src])assert.ok(compile(text,v).error);
  assert.throws(()=>render(src,{hash:'old',additions:[]}));
});
test('working copies are separate from releases and preserve edits after re-opening database',()=>{
  const db=new DatabaseSync(':memory:');
  db.exec('CREATE TABLE routers(id INTEGER PRIMARY KEY,name TEXT,account_id INTEGER,public_key TEXT,enrolled_at TEXT)');
  const ver=createVersions(db);
  const doIt=(action,text,id=1)=>ver.change({action,text,id,generation:1});
  const text='# owner annotation\n'+src;
  const draft=doIt('saveText','incomplete');
  assert.equal(doIt('readText','',draft.saved).body,'incomplete');
  assert.equal(doIt('saveText',src.replace('DEMO_ONLY','other')),null);
  assert.ok(doIt('commitText','incomplete').error);
  const {id}=doIt('commitText',text);
  assert.equal(ver.report().channel.live,1);
  assert.equal(doIt('source','',id).script,text);
  assert.equal(doIt('publish','',id).id,id);
  assert.equal(createVersions(db).report().channel.live,id);
  assert.equal(ver.change({action:'publish',id:1,generation:2}).id,1);
  db.close();
});
