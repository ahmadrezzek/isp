import { DatabaseSync } from 'node:sqlite';
import { readFileSync } from 'node:fs';
import { desired, validKey } from '../server/src/ubuntu.js';
const db=new DatabaseSync('/opt/isp/data/server.db',{readOnly:true});
if (!db.prepare("SELECT 1 FROM sqlite_master WHERE name='wg_blocked'").get()) db.exec('CREATE TEMP TABLE wg_blocked(pub TEXT PRIMARY KEY)');
const rows=desired(db);
const expected=new Map(rows.map(r=>[r.pub,r.ip+'/32']));
if (expected.size!==rows.length || rows.some(r=>!validKey(r.pub))) throw Error('Invalid or duplicate peer keys');
const live=readFileSync(0,'utf8').trim();
const entries=live?live.split('\n'):[];
for(const line of entries){
 const [pub,ip]=line.split('\t');
 if(!expected.has(pub)||expected.get(pub)!==ip) throw Error('Unmatched active peer: '+ip+' — check DB, licence, activation and phone key');
}
if(process.argv.includes('--exact')&&entries.length!==rows.length) throw Error('Missing live peer');
console.table(rows.map(({role,owner,ip})=>({role,owner,ip})));
db.close();
