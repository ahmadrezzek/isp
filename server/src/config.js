// All settings come from environment variables, so nothing secret is written in the code.
import { randomBytes } from 'node:crypto';

const num = (v, d) => (v === undefined || v === '' ? d : Number(v));

/**
 * Subscription plans shown on the pricing page, from PLANS='[{"months":1,"usd":10},{"months":12,"usd":100}]'.
 * Nothing is invented: with no (or invalid) PLANS the page says to ask for the current prices.
 * Returns plans sorted by length; anything malformed makes the whole value be ignored.
 */
export function parsePlans(raw) {
  if (!raw) return [];
  try {
    const list = JSON.parse(raw);
    if (!Array.isArray(list) || list.length === 0 || list.length > 6) return [];
    const plans = [];
    for (const p of list) {
      const months = p?.months;
      const usd = p?.usd;
      if (!Number.isInteger(months) || months < 1 || months > 60) return [];
      if (typeof usd !== 'number' || !Number.isFinite(usd) || usd <= 0 || usd > 100000) return [];
      const routers=p.routers??1;
      if(!Number.isInteger(routers)||routers<1||routers>100)return [];
      plans.push(routers===1?{months,usd}:{months,usd,routers});
    }
    if (new Set(plans.map((p) => p.months*101+(p.routers??1))).size !== plans.length) return [];
    return plans.sort((a, b) => a.months - b.months);
  } catch {
    return [];
  }
}

const EMAIL = /^[^\s@<>"'&]{1,64}@[^\s@<>"'&]{1,200}\.[^\s@<>"'&]{2,}$/;

export function loadConfig(env = process.env, overrides = {}) {
  const devKey = () => randomBytes(32).toString('hex');
  const cfg = {
    port: num(env.PORT, 8080),
    host: env.HOST || '127.0.0.1',
    dbPath: env.DB_PATH || './data/server.db',
    // 32 bytes as 64 hex characters. Router passwords are encrypted with it. Losing it loses them.
    masterKey: env.MASTER_KEY || '',
    adminKey: env.ADMIN_KEY || '',
    minPassword: num(env.MIN_PASSWORD, 8),
    maxDevices: num(env.MAX_DEVICES, 3),
    trialDays: 30,
    trialMaxRouters: 1,
    graceDays: num(env.GRACE_DAYS, 3),
    enrollTokenHours: num(env.ENROLL_TOKEN_HOURS, 24),
    publicUrl: env.PUBLIC_URL || 'https://api.example.com',
    // WireGuard
    tunnelBase: env.TUNNEL_BASE || '10.99.0.0',
    // Phones get addresses in their own range inside the hub network (never the routers' range).
    vpnBase: env.VPN_BASE || '10.99.200.0',
    wgEndpoint: env.WG_ENDPOINT || 'api.example.com',
    wgPort: num(env.WG_PORT, 51820),
    wgServerPublicKey: env.WG_SERVER_PUBLIC_KEY || '',
    wgServerAddress: env.WG_SERVER_ADDRESS || '10.99.0.1',
    // How peers are added on the MikroTik in front of the server: "none" (development) or "routeros".
    wgAdapter: env.WG_ADAPTER || 'none',
    wgRouterosUrl: env.WG_ROUTEROS_URL || 'https://192.168.10.1:8443',
    wgRouterosUser: env.WG_ROUTEROS_USER || '',
    wgRouterosPassword: env.WG_ROUTEROS_PASSWORD || '',
    wgRouterosFingerprint: env.WG_ROUTEROS_FINGERPRINT || '',
    wgRouterosAllowHttp: env.WG_ROUTEROS_ALLOW_HTTP === '1',
    wgInterface: env.WG_INTERFACE || 'wg-isp',
    // Phone access control. Entitlement (active licence, account not disabled) is always enforced by adding and
    // removing the phone's WireGuard peer. With WG_FIREWALL=1 the server also keeps one accept rule per
    // phone and router of the same account in the hub's "aramtek-vpn" chain (see deploy/hub-firewall.rsc).
    wgFirewall: env.WG_ADAPTER === 'ubuntu' || env.WG_FIREWALL === '1',
    vpnSweepSeconds: Math.max(5, num(env.VPN_SWEEP_SECONDS, 60) || 60),
    onlineSeconds: num(env.ONLINE_SECONDS, 180),
    // Ed25519 key that signs licence tokens. Created on first start.
    licenceKeyPath: env.LICENCE_KEY_PATH || './data/licence-signing.pem',
    // Public site: download link for the Android app and the owner's WhatsApp number (digits, with country code).
    apkUrl: env.APK_URL || '',
    ownerWhatsapp: '963937017967',
    // Public contact e-mail (optional) and the plans and refund window shown on the website.
    contactEmail: EMAIL.test(env.CONTACT_EMAIL || '') ? env.CONTACT_EMAIL : '',
    plans: parsePlans(env.PLANS),
    // Days after a payment during which a full refund can be asked for. 0 = no refunds after activation.
    refundDays: (() => { const n = num(env.REFUND_DAYS, 7); return Number.isFinite(n) && n >= 0 ? Math.min(60, Math.trunc(n)) : 7; })(),
    // APK releases uploaded from the owner panel. Files are stored here as plain data, never executed.
    apkSignerSha256: env.APK_SIGNER_SHA256 || '',
    androidToolsDir: env.ANDROID_TOOLS_DIR || '/usr/bin',
    apkDir: env.APK_DIR || './data/apk',
    apkMaxBytes: num(env.APK_MAX_MB, 100) * 1024 * 1024,
    // Router backups (RSC exports and binary backups) uploaded by the routers. Stored gzipped and
    // encrypted with MASTER_KEY, because an export holds passwords.
    routerBackupDir: env.ROUTER_BACKUP_DIR || './data/router-backups',
    rscMaxBytes: num(env.RSC_MAX_MB, 8) * 1024 * 1024,
    binBackupMaxBytes: num(env.BIN_BACKUP_MAX_MB, 32) * 1024 * 1024,
    // Newest backups kept per router and kind. Older ones are deleted.
    routerBackupKeep: num(env.ROUTER_BACKUP_KEEP, 120),
    // Binary backups are large (up to BIN_BACKUP_MAX_MB each), so fewer of them are kept.
    routerBackupKeepBinary: num(env.ROUTER_BACKUP_KEEP_BINARY, 10),
    // A copy is also stored at least this often, even when only subscribers changed. The routers offer a
    // binary backup once a day, so one copy a day is the default.
    routerBackupEveryHours: num(env.ROUTER_BACKUP_EVERY_HOURS, 24),
    // What the app reports about the client's actions, kept per account. Older ones are deleted.
    clientActionsKeep: Math.max(100, num(env.CLIENT_ACTIONS_KEEP, 5000)),
    // Per-IP rate limits (attempts per minute).
    loginPerMinute: num(env.LOGIN_PER_MINUTE, 10),
    ...overrides,
  };
  if (!cfg.masterKey) {
    if (env.NODE_ENV === 'production') throw new Error('MASTER_KEY is required in production');
    cfg.masterKey = devKey();
  }
  if (!/^[0-9a-fA-F]{64}$/.test(cfg.masterKey)) throw new Error('MASTER_KEY must be 64 hex characters');
  if (!cfg.adminKey) {
    if (env.NODE_ENV === 'production') throw new Error('ADMIN_KEY is required in production');
    cfg.adminKey = '';
  } else if (cfg.adminKey.length < 24) {
    throw new Error('ADMIN_KEY must be at least 24 characters');
  }
  return cfg;
}
