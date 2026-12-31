// Run from the server directory. No connection to the live database.
import {linkSync,lstatSync,readdirSync, mkdtempSync,rmSync,openSync,closeSync,fsyncSync} from 'node:fs';
import {dirname,join,resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {DatabaseSync} from 'node:sqlite';
import {strict as assert} from 'node:assert';
const {restoreBackup}=await import(pathToFileURL(resolve('src/backup.js')));
const dir=process.argv[2] || '/opt/isp/backups';
const files=readdirSync(dir,{withFileTypes:true}).filter(e=>e.isFile()&&/^server-.*\.db\.enc$/.test(e.name)).map(e=>e.name);
for (const name of files) assert(/^server-\d{8}-\d{6}\.db\.enc$/.test(name), `Noncanonical backup filename: ${name}`);
const publish=process.argv[3]==='--restore-new';
const verifyFiles=['--verify-files','--verify-router-files'].includes(process.argv[3]);
assert(process.argv.length<=3 || (publish && process.argv.length===5) || (verifyFiles && process.argv.length===4),
 'Expected DIRECTORY [--restore-new FILENAME | --verify-files]');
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
  assert(db.prepare("SELECT COUNT(*) n FROM app_releases WHERE status='active'").get().n<=1,'Multiple active APK releases');
  if(tables.has('release_sequence')){
   const hi=db.prepare('SELECT max_code FROM release_sequence WHERE id=1').get()?.max_code;
   const live=db.prepare('SELECT MAX(version_code) n FROM app_releases').get().n??0;
   assert(Number.isSafeInteger(hi)&&hi>=live&&hi<=2100000000,'Invalid release version watermark');
  }else console.log('Legacy backup: release version watermark will be migrated on server startup');
  if(verifyFiles||publish){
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
   const {openVerifiedApk}=await import(pathToFileURL(resolve('src/apk-storage.js')));
   let apkCount=0;
   for(const row of db.prepare('SELECT * FROM app_releases ORDER BY id').iterate()){
    try{const file=await openVerifiedApk(cfg.apkDir,row);await file.close();}
    catch{throw Error('Unverified APK #'+row.id+' (version code '+row.version_code+')');}
    apkCount++;
   }
   console.log('Referenced APK contents verified:',apkCount);
   if(tables.has('tutorial_videos')){
    for(const row of db.prepare('SELECT id,file_key,size FROM tutorial_videos').iterate()){
     assert(/^[0-9a-f]{32}$/.test(row.file_key),'Invalid video key');
     const stat=lstatSync(join(dirname(cfg.dbPath),'videos',row.file_key+'.mp4'));
     assert(stat.isFile() && stat.size===row.size && stat.size>0,'Invalid tutorial video #'+row.id);
    }
   }
  }
 } finally {db.close()}
 if (publish) {
  const dest=process.env.DB_PATH;
  for (const suffix of ['-wal','-shm','-journal']) {
   assert(!lstatSync(dest+suffix,{throwIfNoEntry:false}),'Existing SQLite sidecar');
  }
  linkSync(out,dest);
  const fd=openSync('/opt/isp/data','r');
  try{fsyncSync(fd);}finally{closeSync(fd);}
  console.log('Verified database published at',dest);
 }
} finally {rmSync(tmp,{recursive:true,force:true})}
