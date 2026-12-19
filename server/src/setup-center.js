export function createSetupCenter(db) {
  db.exec(`
    CREATE TABLE IF NOT EXISTS setup_policy(
      revision INTEGER PRIMARY KEY, timeout INTEGER, retries INTEGER, stamp INTEGER);
    INSERT OR IGNORE INTO setup_policy VALUES(1,4,8,0);
    CREATE TABLE IF NOT EXISTS setup_event(
      account INTEGER REFERENCES accounts(id) ON DELETE CASCADE,
      run TEXT, seq INTEGER, revision INTEGER, mode INTEGER, stage TEXT, state TEXT, reason TEXT, stamp INTEGER,
      PRIMARY KEY(account,run,seq));
    CREATE INDEX IF NOT EXISTS setup_time ON setup_event(stamp);
    CREATE INDEX IF NOT EXISTS setup_rate ON setup_event(account,stamp);
  `);
  const current=()=>db.prepare('SELECT * FROM setup_policy ORDER BY revision DESC LIMIT 1').get();
  const prune=()=>db.prepare('DELETE FROM setup_event WHERE stamp<?').run(Date.now()-30*86400000);
  prune();
  return {
    current,
    publish(b){
      if(![4,6,10,15].includes(b?.timeout)||![2,4,6,8].includes(b.retries)||b.revision!==current().revision)return false;
      db.prepare('INSERT INTO setup_policy(timeout,retries,stamp) VALUES(?,?,?)').run(b.timeout,b.retries,Date.now());
      return current();
    },
    record(id,b){
      if(typeof b?.run!=='string'||!/^[a-f0-9]{32}$/.test(b.run)||!Number.isInteger(b.seq)||b.seq<1||b.seq>48||
        !Number.isInteger(b.revision)||b.revision<1||b.revision>current().revision||![0,1].includes(b.mode)||
        !['Connect','User','Link','Access','Check'].includes(b.stage)||
        !['Running','Done','Warning','Failed'].includes(b.state)||
        !['network','wgkey','secure','wgport','tlsconflict','rest','signature','existing','licence','none','dns','certificate','reach','permission','version','other','input'].includes(b.reason))return 400;
      const now=Date.now();
      if(db.prepare('SELECT count(*) n FROM setup_event WHERE account=? AND stamp>?').get(id,now-60000).n>=120)return 429;
      prune();
      db.prepare('INSERT OR IGNORE INTO setup_event VALUES(?,?,?,?,?,?,?,?,?)')
        .run(id,b.run,b.seq,b.revision,b.mode,b.stage,b.state,b.reason,now);
      return 200;
    },
    report(){
      prune();
      const events=db.prepare(`WITH recent AS (
        SELECT account,run,max(stamp) last FROM setup_event GROUP BY account,run ORDER BY last DESC LIMIT 50)
        SELECT e.* FROM setup_event e JOIN recent USING(account,run)
        ORDER BY recent.last DESC,e.account,e.run,e.seq`).all();
      return {policy:current(),history:db.prepare('SELECT * FROM setup_policy ORDER BY revision DESC LIMIT 10').all(),events};
    }
  };
}
