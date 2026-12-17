import {editorStore,compile,render,specimen} from './script-editor.js';

export function createVersions(db){
  db.exec(`
    CREATE TABLE IF NOT EXISTS script_versions(
      id INTEGER PRIMARY KEY, poll TEXT NOT NULL, binary TEXT NOT NULL, stamp INTEGER NOT NULL);
    INSERT OR IGNORE INTO script_versions VALUES(1,'30m','1d',0);
    CREATE TABLE IF NOT EXISTS script_network(
      version INTEGER PRIMARY KEY REFERENCES script_versions(id) ON DELETE CASCADE,
      beat TEXT NOT NULL, keepalive TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS script_channel(
      id INTEGER PRIMARY KEY CHECK(id=1), generation INTEGER, live INTEGER, pilot INTEGER,
      target INTEGER REFERENCES routers(id) ON DELETE SET NULL);
    INSERT OR IGNORE INTO script_channel VALUES(1,1,1,NULL,NULL);
    CREATE TABLE IF NOT EXISTS script_binding(
      router INTEGER PRIMARY KEY REFERENCES routers(id) ON DELETE CASCADE,
      active INTEGER, pending INTEGER, digest TEXT);
  `);
  const channel=()=>db.prepare('SELECT * FROM script_channel').get();
  const query=`SELECT v.*,coalesce(n.beat,'1m') beat,coalesce(n.keepalive,'25s') keepalive
    FROM script_versions v LEFT JOIN script_network n ON n.version=v.id`;
  const get=id=>db.prepare(query+' WHERE v.id=?').get(id);
  const editor=editorStore(db);
  const preview=v=>render(specimen(v),v.id?editor.plan(v.id):null);
  return {
    report(){return {work:editor.list(),channel:channel(),versions:db.prepare(query+' ORDER BY v.id DESC').all(),
      pilots:db.prepare('SELECT id,name,account_id FROM routers WHERE enrolled_at IS NULL AND public_key IS NULL ORDER BY id DESC').all()};},
    change(b){
      const c=channel();
      if(!b||c.generation!==b.generation)return null;
      let plan=null;
      if(['saveText','readText','validate','commitText','source'].includes(b.action)){
        if(!Number.isSafeInteger(b.id))return null;
        if(b.action==='readText')return editor.read(b.id);
        const v=get(b.id);
        if(!v)return null;
        if(b.action==='source')return {script:preview(v),live:preview(get(c.live))};
        if(b.action==='saveText')return editor.save(b.id,b.text);
        if(typeof b.text!=='string')return null;
        const parsed=compile(b.text,v);
        if(parsed.error)return parsed;
        plan=parsed.plan;
        const script=render(specimen(parsed.schedule),plan);
        if(b.action==='validate')return {script};
        b={...parsed.schedule,action:'draft'};
      }
      if(b.action==='draft'){
        if(!plan&&Number.isSafeInteger(b.id))plan=editor.plan(b.id);
        if(!['15m','30m','1h','2h'].includes(b.poll)||!['12h','1d','2d'].includes(b.binary))return null;
        const beat=b.beat??'1m',keepalive=b.keepalive??'25s';
        if(!['30s','1m'].includes(beat)||!['15s','20s','25s','30s'].includes(keepalive))return null;
        render(specimen({...b,beat,keepalive}),plan);
        db.exec('SAVEPOINT draft');
        try{
        const id=Number(db.prepare('INSERT INTO script_versions(poll,binary,stamp) VALUES(?,?,?)').run(b.poll,b.binary,Date.now()).lastInsertRowid);
        db.prepare('INSERT INTO script_network VALUES(?,?,?)').run(id,beat,keepalive);
        if(plan)editor.write(id,plan);
        db.exec('RELEASE draft');
        return {id};
        }catch(e){db.exec('ROLLBACK TO draft; RELEASE draft');throw e;}
      }
      if(!Number.isSafeInteger(b.id)||!get(b.id))return null;
      if(b.action==='preview')return {script:preview(get(b.id))};
      if(['pilot','publish'].includes(b.action))preview(get(b.id));
      if(b.action==='pilot'){
        if(!Number.isSafeInteger(b.target)||!db.prepare('SELECT 1 FROM routers WHERE id=? AND public_key IS NULL AND enrolled_at IS NULL').get(b.target))return null;
        db.prepare('UPDATE script_channel SET generation=generation+1,pilot=?,target=?').run(b.id,b.target);
      }else if(b.action==='publish'){
        db.prepare('UPDATE script_channel SET generation=generation+1,live=?,pilot=NULL,target=NULL').run(b.id);
      }else if(b.action==='cancel'){
        db.prepare('UPDATE script_channel SET generation=generation+1,pilot=NULL,target=NULL').run();
      }else return null;
      return {id:b.id};
    },
    active(id){return get(db.prepare('SELECT active FROM script_binding WHERE router=?').get(id)?.active??1);},
    issue(router,digest){
      const c=channel();
      const v=router.enrolled_at||router.public_key?this.active(router.id):get(c.target===router.id?c.pilot:c.live);
      db.prepare(`INSERT INTO script_binding(router,pending,digest) VALUES(?,?,?)
        ON CONFLICT(router) DO UPDATE SET pending=excluded.pending,digest=excluded.digest`).run(router.id,v.id,digest);
      return {...v,editorPlan:editor.plan(v.id)};
    },
    confirm(id,digest){
      db.prepare('UPDATE script_binding SET active=pending,pending=NULL,digest=NULL WHERE router=? AND digest=?').run(id,digest);
    }
  };
}
