// Run from the server directory. No connection to the live database.
import {linkSync,lstatSync,readdirSync, mkdtempSync,rmSync} from 'node:fs';
import {join,resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {DatabaseSync} from 'node:sqlite';
import {strict as assert} from 'node:assert';
const {restoreBackup}=await import(pathToFileURL(resolve('src/backup.js')));
const dir=process.argv[2] || '/opt/isp/backups';
const files=readdirSync(dir,{withFileTypes:true}).filter(e=>e.isFile()&&/^server-.*\.db\.enc$/.test(e.name)).map(e=>e.name);
for (const name of files) assert(/^server-\d{8}-\d{6}\.db\.enc$/.test(name), `Noncanonical backup filename: ${name}`);
const publish=process.argv[3]==='--restore-new';
const verifyRouterFiles=process.argv[3]==='--verify-router-files';
assert(process.argv.length<=3 || (publish && process.argv.length===5) || (verifyRouterFiles && process.argv.length===4),
 'Expected DIRECTORY [--restore-new FILENAME | --verify-router-files]');
const file=publish ? process.argv[4] : files.sort().at(-1);
if (publish) {
 assert(files.includes(file),'Select an existing canonical backup');
 assert.equal(process.env.DB_PATH,'/opt/isp/data/server.db');
}
assert(file,'No encrypted database found');
const tmp=mkdtempSync(join(publish ? '/opt/isp/data' : process.env.RUNTIME_DIRECTORY || '/dev/shm','aram-check-'));
try {
 const out=join(tmp,'check.db');
 restoreBackup(process.env.MASTER_KEY,join(dir,file),out);
 const db=new DatabaseSync(out,{readOnly:true});
 try {
  assert.equal(db.prepare('PRAGMA integrity_check').get().integrity_check,'ok');
  assert.equal(db.prepare('PRAGMA foreign_key_check').all().length,0);
  const expected=['accounts', 'app_login_failures', 'app_releases', 'audit', 'backup_origin', 'bulletin', 'client_actions', 'demo_used', 'devices', 'licences', 'metrics', 'owner_sessions', 'owners', 'ppp_cursor', 'ppp_days', 'push_devices', 'push_queue', 'push_watch', 'removal_grant', 'router_backups', 'router_sync', 'router_tls_binding', 'routers', 'script_binding', 'script_channel', 'script_edits', 'script_network', 'script_versions', 'script_work', 'setup_event', 'setup_policy', 'site_metrics', 'storefront', 'support_chat', 'vpn_peers', 'wg_blocked'];
  const tables=new Set(db.prepare("SELECT name FROM sqlite_master WHERE type='table'").all().map(x=>x.name));
  const missing=expected.filter(x=>!tables.has(x));
  console.log(file,'Integrity OK, foreign keys OK, expected tables',expected.length-missing.length,'/',expected.length);
  assert.deepEqual(missing,[]);
  assert(db.prepare("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='sync_reset'").get());
  assert(db.prepare("PRAGMA table_info(accounts)").all().some(c=>c.name==='device_limit'));
  console.log('Sync trigger and device_limit OK');
  if(verifyRouterFiles){
   const {loadConfig}=await import(pathToFileURL(resolve('src/config.js')));
   const {readVerifiedRouterBackup}=await import(pathToFileURL(resolve('src/router-backups.js')));
   const cfg=loadConfig();
   let checked=0;
   for(const row of db.prepare('SELECT * FROM router_backups ORDER BY id').iterate()){
    try{await readVerifiedRouterBackup(cfg,row)}
    catch{throw Error('Unverified router backup #'+row.id+' (router #'+row.router_id+')')}
    checked++;
   }
   console.log('Referenced router backup contents verified:',checked);
  }
 } finally {db.close()}
 if (publish) {
  const dest=process.env.DB_PATH;
  for (const suffix of ['-wal','-shm','-journal']) {
   assert(!lstatSync(dest+suffix,{throwIfNoEntry:false}),'Existing SQLite sidecar');
  }
  linkSync(out,dest);
  console.log('Verified database published at',dest);
 }
} finally {rmSync(tmp,{recursive:true,force:true})}
