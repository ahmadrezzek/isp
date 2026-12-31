import { DatabaseSync } from 'node:sqlite';
import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';

const SCHEMA = `
CREATE TABLE IF NOT EXISTS wg_blocked(pub TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS accounts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  email TEXT NOT NULL UNIQUE,
  phone TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  full_name TEXT,
  network_name TEXT,
  created_at TEXT NOT NULL,
  disabled INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS devices (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
  client_id TEXT NOT NULL,
  name TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL,
  last_seen TEXT NOT NULL,
  UNIQUE (account_id, client_id)
);
-- A licence authorises one router on the account; it carries no serial up front. Its "serial" column
-- mirrors whichever router currently uses it (set when the client adds or replaces their router),
-- purely so the owner panel and the client can see which physical router a licence covers.
CREATE TABLE IF NOT EXISTS licences (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
  serial TEXT UNIQUE,
  plan TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'active',
  starts_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS licences_account ON licences(account_id);
CREATE TABLE IF NOT EXISTS vpn_peers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
  public_key TEXT NOT NULL UNIQUE,
  tunnel_ip TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS routers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
  name TEXT NOT NULL,
  tunnel_index INTEGER NOT NULL UNIQUE,
  tunnel_ip TEXT NOT NULL UNIQUE,
  public_key TEXT,
  enroll_hash TEXT,
  enroll_expires TEXT,
  enrolled_at TEXT,
  api_user TEXT,
  api_password_enc TEXT,
  api_port INTEGER NOT NULL DEFAULT 443,
  api_scheme TEXT NOT NULL DEFAULT 'https',
  last_seen TEXT,
  latency_ms INTEGER,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS owners (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  email TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  totp_secret_enc TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS owner_sessions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  owner_id INTEGER NOT NULL REFERENCES owners(id) ON DELETE CASCADE,
  token_hash TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS backup_origin(copy INTEGER PRIMARY KEY REFERENCES router_backups(id) ON DELETE CASCADE, serial TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS bulletin(id INTEGER PRIMARY KEY, body TEXT NOT NULL, stamp INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS support_chat(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE, staff INTEGER NOT NULL, body TEXT NOT NULL, stamp INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS chat_thread ON support_chat(account_id,id);
CREATE TABLE IF NOT EXISTS demo_used(account_id INTEGER PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS tutorial_videos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL,
  file_key TEXT NOT NULL UNIQUE,
  size INTEGER NOT NULL CHECK(size > 0),
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS storefront(id INTEGER PRIMARY KEY CHECK(id=1), plans TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS metrics (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  router_id INTEGER NOT NULL REFERENCES routers(id) ON DELETE CASCADE,
  at TEXT NOT NULL,
  online INTEGER NOT NULL,
  latency_ms INTEGER,
  clients INTEGER,
  error TEXT
);
CREATE INDEX IF NOT EXISTS metrics_router_at ON metrics(router_id, at);
CREATE TABLE IF NOT EXISTS audit (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  at TEXT NOT NULL,
  account_id INTEGER,
  actor TEXT NOT NULL,
  action TEXT NOT NULL,
  detail TEXT
);
-- Router backups uploaded by the routers. The content lives in <ROUTER_BACKUP_DIR>/<router_id>/<id>.enc
-- (gzip, then AES-256-GCM). kind: 'rsc' (text export) or 'backup' (binary). reason: why it was stored:
-- first | config_change | scheduled | manual. summary: JSON counts of what changed against the previous export.
CREATE TABLE IF NOT EXISTS router_backups (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  router_id INTEGER NOT NULL REFERENCES routers(id) ON DELETE CASCADE,
  kind TEXT NOT NULL,
  reason TEXT NOT NULL,
  note TEXT NOT NULL DEFAULT '',
  summary TEXT,
  full_hash TEXT NOT NULL,
  config_hash TEXT,
  size INTEGER NOT NULL,
  stored_size INTEGER NOT NULL,
  content_hash TEXT,
  ros_version TEXT,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS router_backups_router ON router_backups(router_id, kind, id);
-- What the client did in the app (sent by the app, handed back to it after a reinstall, shown to the owner).
-- event_id is made by the app, so a batch sent twice is stored once. router_change = the action changed the
-- router's configuration; such actions become the note beside the backup that follows them.
CREATE TABLE IF NOT EXISTS client_actions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
  event_id TEXT NOT NULL,
  device_name TEXT NOT NULL DEFAULT '',
  at TEXT NOT NULL,
  received_at TEXT NOT NULL,
  action TEXT NOT NULL,
  label TEXT NOT NULL DEFAULT '',
  router_change INTEGER NOT NULL DEFAULT 0,
  router_id INTEGER,
  router_serial TEXT,
  event_hash TEXT,
  UNIQUE (account_id, event_id)
);
CREATE INDEX IF NOT EXISTS client_actions_account ON client_actions(account_id, id);
-- Android app builds uploaded by the owner. The file is stored as <sha256>.apk in the APK directory.
-- At most one row is 'active' (the one /download/app.apk serves); older ones stay 'archived' for rollback.
CREATE TABLE IF NOT EXISTS app_releases (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  version_name TEXT NOT NULL,
  version_code INTEGER NOT NULL UNIQUE,
  notes TEXT NOT NULL DEFAULT '',
  sha256 TEXT NOT NULL UNIQUE,
  size INTEGER NOT NULL,
  signature TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'archived',
  downloads INTEGER NOT NULL DEFAULT 0,
  uploaded_by TEXT NOT NULL,
  created_at TEXT NOT NULL,
  activated_at TEXT
);
`;

export function openDb(path) {
  if (path !== ':memory:') mkdirSync(dirname(path), { recursive: true });
  const db = new DatabaseSync(path);
  try {
    db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; BEGIN IMMEDIATE;');
    migrate(db);
    db.exec('COMMIT');
    return db;
  } catch (error) {
    try { db.exec('ROLLBACK'); } catch { /* transaction did not start */ }
    db.close();
    throw error;
  }
}

function migrate(db) {
  db.exec(SCHEMA);
  // Publishing reserves a version code permanently, even if an archived row
  // is later deleted. Recover historical codes from our own structured audit
  // records when migrating a pre-watermark database.
  db.exec(`
    CREATE UNIQUE INDEX IF NOT EXISTS one_active_app_release ON app_releases(status) WHERE status='active';
    CREATE TABLE IF NOT EXISTS release_sequence(
      id INTEGER PRIMARY KEY CHECK(id=1), max_code INTEGER NOT NULL CHECK(max_code BETWEEN 0 AND 2100000000));
    INSERT OR IGNORE INTO release_sequence VALUES(1,0);
    CREATE TRIGGER IF NOT EXISTS release_sequence_insert AFTER INSERT ON app_releases
      BEGIN UPDATE release_sequence SET max_code=max(max_code,NEW.version_code) WHERE id=1; END;
    CREATE TRIGGER IF NOT EXISTS release_sequence_update AFTER UPDATE OF version_code ON app_releases
      BEGIN UPDATE release_sequence SET max_code=max(max_code,NEW.version_code) WHERE id=1; END;
  `);
  let high=db.prepare('SELECT MAX(version_code) n FROM app_releases').get().n??0;
  for(const {detail} of db.prepare("SELECT detail FROM audit WHERE action IN ('release.upload','release.delete','release.activate') AND account_id IS NULL").iterate()){
    const match=/^[0-9A-Za-z][0-9A-Za-z._+-]{0,39} \(([0-9]{1,10})\)(?: sha256 [a-f0-9]{16} [0-9]+ bytes)?$/.exec(detail??'');
    if(match&&Number(match[1])<=2100000000)high=Math.max(high,Number(match[1]));
  }
  db.prepare('UPDATE release_sequence SET max_code=max(max_code,?) WHERE id=1').run(high);
  const backupCols=db.prepare('PRAGMA table_info(router_backups)').all().map(c=>c.name);
  if(!backupCols.includes('content_hash'))db.exec('ALTER TABLE router_backups ADD COLUMN content_hash TEXT');
  if(!backupCols.includes('ros_version'))db.exec('ALTER TABLE router_backups ADD COLUMN ros_version TEXT');
  const actionCols=db.prepare('PRAGMA table_info(client_actions)').all().map(c=>c.name);
  for(const [name,type] of [['router_id','INTEGER'],['router_serial','TEXT'],['event_hash','TEXT']])
    if(!actionCols.includes(name))db.exec('ALTER TABLE client_actions ADD COLUMN '+name+' '+type);
  db.exec('CREATE INDEX IF NOT EXISTS client_actions_router ON client_actions(account_id,router_id,router_serial,received_at)');
  // Databases created before these columns existed get them added in place.
  const cols = db.prepare('PRAGMA table_info(accounts)').all().map((c) => c.name);
  if (!cols.includes('device_limit')) db.exec('ALTER TABLE accounts ADD COLUMN device_limit INTEGER');
  if (!cols.includes('full_name')) db.exec('ALTER TABLE accounts ADD COLUMN full_name TEXT');
  if (!cols.includes('network_name')) db.exec('ALTER TABLE accounts ADD COLUMN network_name TEXT');
  // Accounts created by the owner are active at once. Self sign-ups stay pending until the owner activates them.
  const acc2 = db.prepare('PRAGMA table_info(accounts)').all().map((c) => c.name);
  if (!acc2.includes('activated_at')) {
    db.exec('ALTER TABLE accounts ADD COLUMN activated_at TEXT');
    db.exec('UPDATE accounts SET activated_at = created_at');
  }
  // Preserve the legacy licenses table for explicit reconciliation. Its grants
  // cannot safely be assigned to individual routers automatically.
  // Licences created before this stopped requiring a serial up front: rebuild the table so `serial`
  // is nullable (SQLite cannot drop a NOT NULL constraint in place).
  const licCol = db.prepare('PRAGMA table_info(licences)').all().find((c) => c.name === 'serial');
  if (licCol && licCol.notnull) {
    const columns = db.prepare('PRAGMA table_xinfo(licences)').all().map(c => c.name);
    const known = ['id','account_id','serial','plan','status','starts_at','expires_at','created_at','pending_days'];
    if (columns.some(name => !known.includes(name))) throw Error('Unrecognized licence columns');
    // Dropping a referenced table can cascade to related records.
    if (db.prepare(`SELECT 1 FROM sqlite_master m, pragma_foreign_key_list(m.name) f
        WHERE m.type='table' AND lower(f."table")='licences'`).get()) {
      throw Error('Review foreign keys referencing licences before rebuilding');
    }
    const objects = db.prepare(`SELECT sql FROM sqlite_master WHERE tbl_name='licences'
      AND type IN ('index','trigger') AND sql IS NOT NULL`).all();
    const sequence = db.prepare("SELECT seq FROM sqlite_sequence WHERE name='licences'").get();
    const days = columns.includes('pending_days') ? 'pending_days' : '0';
    db.exec('DROP TRIGGER IF EXISTS release_router_seat');
    db.exec(`
      CREATE TABLE licences_new (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
        serial TEXT UNIQUE,
        plan TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'active',
        starts_at TEXT NOT NULL,
        expires_at TEXT NOT NULL,
        created_at TEXT NOT NULL,
        pending_days INTEGER NOT NULL DEFAULT 0
      );
      INSERT INTO licences_new (id, account_id, serial, plan, status, starts_at, expires_at, created_at, pending_days)
        SELECT id, account_id, serial, plan, status, starts_at, expires_at, created_at, ${days} FROM licences;
      DROP TABLE licences;
      ALTER TABLE licences_new RENAME TO licences;
    `);
    for (const object of objects) db.exec(object.sql);
    if (sequence) db.prepare("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='licences'").run(sequence.seq);
    if (db.prepare('PRAGMA foreign_key_check(licences)').get()) throw Error('Invalid licence references');
  }
  const rcols = db.prepare('PRAGMA table_info(routers)').all().map((c) => c.name);
  if (!rcols.includes('serial')) db.exec('ALTER TABLE routers ADD COLUMN serial TEXT');
  db.exec('CREATE UNIQUE INDEX IF NOT EXISTS routers_serial ON routers(serial)');
  // Long-term router token (hashed), issued at enrollment; the router uses it for heartbeats after the enroll token expires.
  if (!rcols.includes('router_token_hash') && !db.prepare('PRAGMA table_info(routers)').all().some((c) => c.name === 'router_token_hash')) {
    db.exec('ALTER TABLE routers ADD COLUMN router_token_hash TEXT');
  }
  // Phone VPN peers: on_hub = the phone's peer is on the hub now; access_sig = the router addresses its
  // firewall rules were last written for. Rows from before these columns existed are on the hub.
  const vcols = db.prepare('PRAGMA table_info(vpn_peers)').all().map((c) => c.name);
  if (!vcols.includes('on_hub')) db.exec('ALTER TABLE vpn_peers ADD COLUMN on_hub INTEGER NOT NULL DEFAULT 1');
  if (!vcols.includes('access_sig')) db.exec('ALTER TABLE vpn_peers ADD COLUMN access_sig TEXT');
  // Keep revoked rows until the hub confirms removal. No cascading FK to devices: deletion must
  // invalidate entitlement immediately, without losing the key/address needed to retry removal.
  if (!vcols.includes('device_id')) db.exec('ALTER TABLE vpn_peers ADD COLUMN device_id INTEGER');
  if (!vcols.includes('session_hash')) db.exec('ALTER TABLE vpn_peers ADD COLUMN session_hash TEXT');
  db.exec(`CREATE UNIQUE INDEX IF NOT EXISTS vpn_one_peer_per_device ON vpn_peers(device_id) WHERE device_id IS NOT NULL;
    CREATE VIEW IF NOT EXISTS vpn_bound_peers AS SELECT p.* FROM vpn_peers p JOIN devices d
      ON d.id=p.device_id AND d.account_id=p.account_id AND d.token_hash=p.session_hash;`);

  // The last time the router offered a backup that the server could read (stored or not).
  if (!db.prepare('PRAGMA table_info(routers)').all().some((c) => c.name === 'backup_checked_at')) {
    db.exec('ALTER TABLE routers ADD COLUMN backup_checked_at TEXT');
  }
  const mcols = db.prepare('PRAGMA table_info(metrics)').all().map((c) => c.name);
  if (!mcols.includes('cpu')) db.exec('ALTER TABLE metrics ADD COLUMN cpu INTEGER');
  if (!mcols.includes('mem_free_kb')) db.exec('ALTER TABLE metrics ADD COLUMN mem_free_kb INTEGER');
  if (!mcols.includes('mem_total_kb')) db.exec('ALTER TABLE metrics ADD COLUMN mem_total_kb INTEGER');
  // openDb wraps this upgrade in BEGIN IMMEDIATE. Keep existing unexpired requests.
  const oldWait = db.prepare('PRAGMA table_info(activation_wait)').all();
  const upgradeWait = oldWait.length && !oldWait.some(c=>c.name==='issued_hash');
  if (upgradeWait) db.exec(`
    DROP TRIGGER IF EXISTS revoke_activation_wait;
    ALTER TABLE activation_wait RENAME TO activation_wait_old;
  `);
  db.exec(`
    CREATE TABLE IF NOT EXISTS activation_wait (
      account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
      digest TEXT NOT NULL UNIQUE, client_id TEXT NOT NULL, expires INTEGER NOT NULL,
      issued_hash TEXT UNIQUE, PRIMARY KEY(account_id,client_id)
    );
    CREATE TRIGGER IF NOT EXISTS revoke_activation_wait AFTER UPDATE OF password_hash, disabled, email ON accounts
    BEGIN DELETE FROM activation_wait WHERE account_id=OLD.id; END;
    CREATE TRIGGER IF NOT EXISTS activation_device_deleted AFTER DELETE ON devices
    BEGIN DELETE FROM activation_wait WHERE issued_hash=OLD.token_hash; END;
    CREATE TRIGGER IF NOT EXISTS activation_device_changed AFTER UPDATE OF token_hash ON devices
    BEGIN DELETE FROM activation_wait WHERE issued_hash=OLD.token_hash; END;
  `);
  if (upgradeWait) db.exec(`
    INSERT INTO activation_wait(account_id,digest,client_id,expires)
      SELECT account_id,digest,client_id,expires FROM activation_wait_old;
    DROP TABLE activation_wait_old;
  `);
  // A credential change or explicit block revokes existing device sessions even if the
  // account is later re-enabled. Device/activation/VPN triggers keep dependent state coherent.
  db.exec(`CREATE TRIGGER IF NOT EXISTS revoke_account_sessions AFTER UPDATE OF password_hash, disabled, email ON accounts
    WHEN NEW.password_hash IS NOT OLD.password_hash OR NEW.email IS NOT OLD.email OR (NEW.disabled=1 AND OLD.disabled<>1)
    BEGIN DELETE FROM devices WHERE account_id=OLD.id; END;
    DELETE FROM devices WHERE account_id IN (SELECT id FROM accounts WHERE disabled=1);
    CREATE TABLE IF NOT EXISTS owner_totp_last(owner_id INTEGER PRIMARY KEY REFERENCES owners(id) ON DELETE CASCADE, step INTEGER NOT NULL);`);
  db.exec('CREATE INDEX IF NOT EXISTS metrics_router_latest ON metrics(router_id, id)');
  if(!db.prepare('PRAGMA table_info(licences)').all().some(c=>c.name==='pending_days'))
    db.exec('ALTER TABLE licences ADD COLUMN pending_days INTEGER NOT NULL DEFAULT 0');
  db.exec(`CREATE TRIGGER IF NOT EXISTS release_router_seat AFTER DELETE ON routers BEGIN
      UPDATE licences SET serial=NULL WHERE account_id=OLD.account_id AND serial=OLD.serial;
    END;
    `);
  if(db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='web_sessions'").get()) db.exec("DELETE FROM web_sessions");
}
