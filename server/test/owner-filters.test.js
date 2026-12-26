import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

const source=readFileSync(new URL('../src/owner-ui/app.js',import.meta.url),'utf8');
const html=readFileSync(new URL('../src/owner-ui/index.html',import.meta.url),'utf8');
function fixture(){
  const map=new Map();
  return selector=>{
    assert.ok(html.includes('id="'+selector.slice(1)+'"'));
    if(!map.has(selector))map.set(selector,{value:'',replaceChildren(...items){this.items=items}});
    return map.get(selector);
  };
}
test('owner search never selects hidden or protected accounts and resets on filter changes',()=>{
  const $=fixture();
  const rows=[{id:1},{id:2,router_count:1,protected:true},{id:3,protected:true},{id:4,trash_until:1}]
    .map(x=>({a:{email:'owner'+x.id,licences:[],router_count:0,...x},card:{},pick:{disabled:x.protected}}));
  const code=source.slice(source.indexOf('  let customers='),source.indexOf('  function customerRow'));
  runInNewContext(code+';customers=rows;filterCustomers()',{$,rows});
  const filter=$('#accountFilter');
  filter.value='empty';filter.onchange();
  assert.deepEqual(rows.map(x=>x.card.hidden),[false,true,false,true]);
  $('#selectMatches').onclick();
  assert.deepEqual(rows.map(x=>x.pick.checked),[true,false,false,false]);
  $('#findCustomer').value='OWNER3';$('#findCustomer').oninput();
  assert.ok(!rows.some(x=>x.pick.checked));
  assert.deepEqual(rows.map(x=>x.card.hidden),[true,true,false,true]);
  $('#findCustomer').value='';
  filter.value='trash';filter.onchange();
  assert.deepEqual(rows.map(x=>x.card.hidden),[true,true,true,false]);
});
test('router filters combine search with connectivity and synchronization',async()=>{
  const $=fixture();
  const rows=[{online:true,synced:1,name:'North'},{online:false,name:'South'}];
  const code=source.slice(source.indexOf('  async function loadRouters'),source.indexOf('  async function loadAnalytics'));
  const noop=()=>{};
  await runInNewContext(code+';loadRouters()',{$,api:async()=>rows,el:noop,backupsButton:noop,deleteRouterButton:noop,remoteRemoval:noop,healthCell:noop});
  $('#routerFilter').value='sync';$('#routerFilter').onchange();
  assert.equal($('#routerRows').items.length,1);
  $('#findRouter').value='north';$('#findRouter').oninput();
  assert.equal($('#routerRows').items.length,0);
  $('#routerFilter').value='online';$('#routerFilter').onchange();
  assert.equal($('#routerRows').items.length,1);
});
