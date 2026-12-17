import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {createAnalytics} from '../src/analytics.js';

function fixture(){
  const db=new DatabaseSync(':memory:');
  db.exec('CREATE TABLE app_releases(downloads INTEGER); INSERT INTO app_releases VALUES(13)');
  let now=Date.parse('2026-12-17T13:00:00Z');
  const req={headers:{'user-agent':'Mozilla','x-forwarded-for':'192.0.2.20'},socket:{remoteAddress:'127.0.0.1'},url:'/?ref=whatsapp1'};
  return {db,req,stats:createAnalytics(db,()=>now),advance:m=>{now+=m*60000;}};
}
test('sessions, daily visitors, attribution and inactivity',()=>{
  const {req,stats,advance,db}=fixture();
  stats.page(req,'');req.url='/guide';stats.page(req,'guide');
  assert.equal(stats.report().active,1);
  advance(6); assert.equal(stats.report().active,0);
  advance(24);stats.page(req,'pricing');
  assert.deepEqual(stats.report().days[0],{date:'2026-12-17',visit:2,unique:1,view:3,start:0,full:0});
  assert.equal(stats.report().sources.whatsapp1.visit,1);
  assert.equal(stats.report().legacy,13);
  advance(450);stats.page(req,'');
  assert.equal(stats.report().days[0].unique,1);
  assert.equal(stats.report().days[1].visit,2);
  assert.doesNotMatch(JSON.stringify(db.prepare('SELECT * FROM site_metrics').all()),/Mozilla|192\.0\.2/);
});
test('ignore previews and count starts independently of success',()=>{
  const {stats,req}=fixture(), rel={version_code:108,version_name:'1.0.1'};
  stats.page({...req,headers:{'user-agent':'WhatsApp/2'}},'');
  stats.page({...req,headers:{'sec-purpose':'prefetch'}},'');
  assert.equal(stats.report().days[0].view,0);
  stats.download(req,rel,true);
  stats.download(req,rel,false);
  stats.download(req,rel,true)();
  assert.deepEqual(stats.report().versions['1.0.1 (#108)'],{start:3,full:1});
});
test('proxy, source allowlist, new client and totals after restart',()=>{
  const {req,stats,db}=fixture();req.url='/?ref=private-id';
  stats.page(req,'');
  req.headers['x-forwarded-for']='192.0.2.21';stats.page(req,'');
  assert.equal(stats.report().days[0].unique,2);
  assert.equal(stats.report().sources.direct.visit,2);
  assert.equal(createAnalytics(db).report().totals.view,2);
});
