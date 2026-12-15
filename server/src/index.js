/**
 * Entry point: load config, open database, wire up WireGuard adapter, start the HTTP server.
 * Run with: node src/index.js
 */
import { loadConfig } from './config.js';
import { openDb } from './db.js';
import { createAdapter } from './wg.js';
import { createApp } from './app.js';

const cfg = loadConfig();
const db = openDb(cfg.dbPath);
const wg = createAdapter(cfg, db);
wg.start?.();
const server = createApp(db, cfg, wg);

server.listen(cfg.port, cfg.host, () => {
  console.log(`ISP manager server listening on http://${cfg.host}:${cfg.port}`);
  server.vpnAccess.start(); // put the hub's phone peers and rules in step with the database, then check every minute
  if (process.env.NODE_ENV !== 'production') {
    console.log('⚠  Running in development mode. Set NODE_ENV=production for a real deployment.');
  }
});

process.on('SIGTERM', () => { server.vpnAccess.stop(); server.close(() => process.exit(0)); });
process.on('SIGINT',  () => { server.vpnAccess.stop(); server.close(() => process.exit(0)); });
