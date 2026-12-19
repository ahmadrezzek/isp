// Authentication data is deliberately excluded. Only email-shaped identifiers are retained.
export function loginFailures(db,clock=Date.now){
  db.exec(`CREATE TABLE IF NOT EXISTS app_login_failures(
    id INTEGER PRIMARY KEY AUTOINCREMENT, stamp INTEGER NOT NULL,
    account INTEGER REFERENCES accounts(id) ON DELETE CASCADE,
    email TEXT, reason TEXT NOT NULL);
    CREATE INDEX IF NOT EXISTS app_failures_time ON app_login_failures(stamp);
    CREATE INDEX IF NOT EXISTS app_failures_account ON app_login_failures(account);`);
  const clean=db.prepare('DELETE FROM app_login_failures WHERE stamp<?');
  const limit=db.prepare('DELETE FROM app_login_failures WHERE id<=?');
  const insert=db.prepare('INSERT INTO app_login_failures(stamp,account,email,reason) VALUES(?,?,?,?)');
  function prune(){clean.run(clock()-7*86400000);}
  prune();
  return {
    record(account,email,reason){
      const safe=typeof email==='string'&&email.length<=254&&!/[\s\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]/u.test(email)?email:null;
      const row=insert.run(clock(),account??null,safe,reason);
      limit.run(Number(row.lastInsertRowid)-10000);
      prune();
    },
    report(){
      prune();
      const rows=db.prepare('SELECT stamp,account,email,reason FROM app_login_failures ORDER BY id DESC LIMIT 200').all();
      const today=db.prepare('SELECT count(*) n FROM app_login_failures WHERE stamp>=?').get(clock()-86400000).n;
      return {rows,today};
    }
  };
}
