/**
 * RouterOS export (.rsc) tools: parse, fingerprint, compare two versions, classify and mask secrets.
 *
 * An export is a list of sections ("/ip firewall filter") each followed by commands ("add chain=input ...").
 * Long commands are wrapped with a trailing backslash; they are joined back into one logical line first.
 *
 * Secrets: a compare result NEVER carries passwords. Values of password-like keys are replaced by ***
 * in every output (JSON, CSV). When only a secret changed, the item says so with `secret_changed`.
 * The stored export itself is a backup and keeps the real values (it is encrypted at rest).
 */
import { createHash } from 'node:crypto';

// ---- secrets ----------------------------------------------------------------------------

// A whole argument name is matched, so "public-key" and "group-key-update" are left alone while "preshared-key"
// (WireGuard peers), "tcp-md5-key" (BGP), "authentication-key" (OSPF) and a bare "key" are masked.
const SECRET_PAIR = /(?<![\w-])((?:[\w-]*(?:password|secret|passphrase|pre-?shared-key|private-key|psk|md5-key|auth(?:entication)?-key)[\w-]*)|key)=("(?:[^"\\]|\\.)*"|\S+)/gi;

/** Replace the value of every password-like key with ***. */
export function maskSecrets(text) {
  return String(text).replace(SECRET_PAIR, '$1=***');
}

export const hasSecret = (text) => String(text).search(SECRET_PAIR) >= 0;

// ---- parsing ----------------------------------------------------------------------------

// Only these words start a command in an export. Everything before them is the section path.
const VERBS = new Set(['add', 'set', 'remove', 'enable', 'disable', 'unset', 'move']);
const PATH_WORD = /^[A-Za-z0-9_-]+$/;

/** Logical lines of an export: comments dropped, wrapped lines joined, CRLF tolerated. */
export function logicalLines(text) {
  const out = [];
  let carry = null;
  for (const rawLine of String(text).split(/\r?\n/)) {
    let line = rawLine.replace(/\s+$/, '');
    if (carry !== null) {
      line = `${carry} ${line.replace(/^\s+/, '')}`;
      carry = null;
    }
    if (line.endsWith('\\')) { carry = line.slice(0, -1).replace(/\s+$/, ''); continue; }
    const t = line.trim();
    if (t === '' || t.startsWith('#')) continue;
    out.push(t);
  }
  if (carry !== null && carry.trim() !== '') out.push(carry.trim());
  return out;
}

/** Split a logical line that starts with "/" into its section path and, when present, a command. */
function splitPathLine(line) {
  const tokens = line.split(/\s+/);
  let i = 1;
  while (i < tokens.length && !VERBS.has(tokens[i]) && PATH_WORD.test(tokens[i])) i++;
  const section = tokens.slice(0, i).join(' ');
  const rest = tokens.slice(i).join(' ');
  return { section, command: rest };
}

/** Entries in file order: [{ section, text }]. */
export function parseRsc(text) {
  const entries = [];
  let section = '/';
  for (const line of logicalLines(text)) {
    if (line.startsWith('/')) {
      const { section: s, command } = splitPathLine(line);
      section = s;
      if (command) entries.push({ section, text: command });
    } else {
      entries.push({ section, text: line });
    }
  }
  return entries;
}

/** True when the text looks like a RouterOS export and not, say, an HTML error page or a binary file. */
export function looksLikeRsc(text) {
  if (text.includes('\u0000')) return false;
  const lines = logicalLines(text);
  return lines.length >= 1 && lines.some((l) => l.startsWith('/'));
}

// ---- subscribers and categories ---------------------------------------------------------

// Adding a hotspot card or a broadband customer is daily business and must not create a "change" backup.
const SUBSCRIBER_SECTIONS = new Set(['/ip hotspot user', '/ppp secret']);
export const isSubscriberSection = (section) => SUBSCRIBER_SECTIONS.has(section);

const CATEGORY_RULES = [
  ['/user', 'users'],
  ['/ip hotspot', 'hotspot'],
  ['/ip pool', 'ip_pools'],
  ['/ip firewall', 'firewall'],
  ['/ipv6 firewall', 'firewall'],
  ['/interface pppoe-server', 'pppoe'],
  ['/ppp', 'pppoe'],
  ['/interface wireless', 'wireless'],
  ['/interface wifi', 'wireless'],
  ['/interface wifiwave2', 'wireless'],
  ['/interface', 'interfaces'],
  ['/ip route', 'routes'],
  ['/ipv6 route', 'routes'],
  ['/routing', 'routes'],
  ['/ip address', 'network'],
  ['/ip dhcp-server', 'network'],
  ['/ip dhcp-client', 'network'],
  ['/ip dns', 'network'],
  ['/ipv6', 'network'],
  ['/queue', 'queues'],
  ['/system', 'system'],
  ['/snmp', 'system'],
  ['/tool', 'system'],
  ['/certificate', 'system'],
];

/** The categories a client can filter by. "passwords" is virtual: it tags any line that carries a secret. */
export const CATEGORIES = ['users', 'passwords', 'interfaces', 'firewall', 'ip_pools', 'hotspot', 'pppoe', 'routes', 'network', 'wireless', 'queues', 'system', 'other'];

export function categoryOf(section) {
  for (const [prefix, cat] of CATEGORY_RULES) {
    if (section === prefix || section.startsWith(`${prefix} `)) return cat;
  }
  return 'other';
}

// ---- fingerprints -----------------------------------------------------------------------

const sha = (s) => createHash('sha256').update(s).digest('hex');

/**
 * Two fingerprints of an export. `full` covers everything. `config` leaves out the subscriber sections,
 * so a new hotspot card or broadband customer does not change it.
 */
export function fingerprints(entries) {
  const full = createHash('sha256');
  const config = createHash('sha256');
  for (const e of entries) {
    const line = `${e.section}\t${e.text}\n`;
    full.update(line);
    if (!isSubscriberSection(e.section)) config.update(line);
  }
  return { full: full.digest('hex'), config: config.digest('hex') };
}

// ---- line diff (Myers) ------------------------------------------------------------------

const MAX_EDIT_DISTANCE = 1500;

/**
 * Shortest edit script between two arrays of strings. Returns ops [{ t: '=' | '-' | '+', s }] in order,
 * or null when the arrays differ by more than MAX_EDIT_DISTANCE edits (the caller then falls back).
 */
function myers(a, b) {
  const N = a.length;
  const M = b.length;
  const MAX = Math.min(N + M, MAX_EDIT_DISTANCE);
  const off = MAX + 1;
  const v = new Int32Array(2 * MAX + 3);
  const trace = [];
  let found = false;
  for (let d = 0; d <= MAX && !found; d++) {
    trace.push(v.slice(off - (d + 1), off + (d + 1) + 1));
    for (let k = -d; k <= d; k += 2) {
      let x;
      if (k === -d || (k !== d && v[off + k - 1] < v[off + k + 1])) x = v[off + k + 1];
      else x = v[off + k - 1] + 1;
      let y = x - k;
      while (x < N && y < M && a[x] === b[y]) { x++; y++; }
      v[off + k] = x;
      if (x >= N && y >= M) { found = true; break; }
    }
  }
  if (!found) return null;

  const ops = [];
  let x = N;
  let y = M;
  for (let d = trace.length - 1; d >= 0; d--) {
    const vd = trace[d];
    const at = (k) => vd[k + (d + 1)];
    const k = x - y;
    const prevK = (k === -d || (k !== d && at(k - 1) < at(k + 1))) ? k + 1 : k - 1;
    const prevX = at(prevK);
    const prevY = prevX - prevK;
    while (x > prevX && y > prevY) { ops.push({ t: '=', s: a[x - 1] }); x--; y--; }
    if (d > 0) {
      if (x === prevX) ops.push({ t: '+', s: b[prevY] });
      else ops.push({ t: '-', s: a[prevX] });
    }
    x = prevX;
    y = prevY;
  }
  return ops.reverse();
}

/** When the sections differ too much for Myers: lines only in `a` are removed, only in `b` are added. */
function setDiff(a, b) {
  const left = new Map();
  for (const s of a) left.set(s, (left.get(s) ?? 0) + 1);
  const common = new Map();
  for (const s of b) {
    const n = left.get(s) ?? 0;
    if (n > 0) { left.set(s, n - 1); common.set(s, (common.get(s) ?? 0) + 1); }
  }
  const ops = [];
  const keepA = new Map(common);
  for (const s of a) {
    const n = keepA.get(s) ?? 0;
    if (n > 0) keepA.set(s, n - 1); else ops.push({ t: '-', s });
  }
  const keepB = new Map(common);
  for (const s of b) {
    const n = keepB.get(s) ?? 0;
    if (n > 0) keepB.set(s, n - 1); else ops.push({ t: '+', s });
  }
  return ops;
}

/** Diff two arrays of lines. Returns only the changed hunks: [{ del: [...], ins: [...] }]. */
function diffHunks(a, b) {
  let start = 0;
  while (start < a.length && start < b.length && a[start] === b[start]) start++;
  let endA = a.length;
  let endB = b.length;
  while (endA > start && endB > start && a[endA - 1] === b[endB - 1]) { endA--; endB--; }
  const A = a.slice(start, endA);
  const B = b.slice(start, endB);
  if (A.length === 0 && B.length === 0) return [];
  const ops = myers(A, B);
  if (!ops) {
    const rough = setDiff(A, B);
    return [{ del: rough.filter((o) => o.t === '-').map((o) => o.s), ins: rough.filter((o) => o.t === '+').map((o) => o.s) }];
  }

  const hunks = [];
  let cur = null;
  for (const op of ops) {
    if (op.t === '=') { cur = null; continue; }
    if (!cur) { cur = { del: [], ins: [] }; hunks.push(cur); }
    (op.t === '-' ? cur.del : cur.ins).push(op.s);
  }
  return hunks;
}

// ---- modified lines ---------------------------------------------------------------------

const nameToken = (t) => t.split(/\s+/).find((w) => w.startsWith('name='));
const tokenSet = (t) => new Set(t.split(/\s+/));

function similarity(x, y) {
  const nx = nameToken(x);
  if (nx && nx === nameToken(y)) return 1;
  const a = tokenSet(x);
  const b = tokenSet(y);
  let common = 0;
  for (const w of a) if (b.has(w)) common++;
  return common / (a.size + b.size - common);
}

const MAX_PAIRING_WORK = 250_000;

/** Match removed lines with added lines that are really the same item edited. */
function pairModified(dels, inss) {
  const pairs = [];
  const usedDel = new Set();
  const usedIns = new Set();
  if (dels.length * inss.length <= MAX_PAIRING_WORK) {
    for (let j = 0; j < inss.length; j++) {
      let best = -1;
      let bestScore = 0.5;
      for (let i = 0; i < dels.length; i++) {
        if (usedDel.has(i)) continue;
        const s = similarity(dels[i], inss[j]);
        if (s >= bestScore) { best = i; bestScore = s; }
      }
      if (best >= 0) { usedDel.add(best); usedIns.add(j); pairs.push({ old: dels[best], text: inss[j] }); }
    }
  }
  return {
    modified: pairs,
    removed: dels.filter((_, i) => !usedDel.has(i)),
    added: inss.filter((_, j) => !usedIns.has(j)),
  };
}

// ---- compare ----------------------------------------------------------------------------

const zero = () => ({ added: 0, removed: 0, modified: 0 });

function itemFor(type, section, cat, text, old) {
  const secretLine = hasSecret(text) || (old !== undefined && hasSecret(old));
  const item = {
    type,
    categories: secretLine ? [cat, 'passwords'] : [cat],
    text: maskSecrets(text),
  };
  if (type === 'modified') {
    item.old = maskSecrets(old);
    // Same visible line before and after: the only thing that changed is a secret.
    if (item.old === item.text) item.secret_changed = true;
  }
  return item;
}

/** Count items per section and per category, and in total. */
export function summarize(sections) {
  const total = zero();
  const categories = {};
  const outSections = [];
  for (const s of sections) {
    const c = zero();
    for (const it of s.changes) {
      const k = it.type === 'added' ? 'added' : it.type === 'removed' ? 'removed' : 'modified';
      c[k]++;
      total[k]++;
      for (const cat of it.categories) {
        categories[cat] ??= zero();
        categories[cat][k]++;
      }
    }
    outSections.push({ section: s.section, category: s.category, ...c });
  }
  return { ...total, total: total.added + total.removed + total.modified, sections: outSections, categories };
}

/**
 * Compare two exports. Returns { summary, sections: [{ section, category, changes: [...] }] }.
 * Every text in the result is masked; see the note at the top of this file.
 */
export function diffRsc(oldText, newText) {
  const group = (entries) => {
    const m = new Map();
    for (const e of entries) {
      if (!m.has(e.section)) m.set(e.section, []);
      m.get(e.section).push(e.text);
    }
    return m;
  };
  const before = group(parseRsc(oldText));
  const after = group(parseRsc(newText));
  const names = [...after.keys(), ...[...before.keys()].filter((k) => !after.has(k))];

  const sections = [];
  for (const section of names) {
    const hunks = diffHunks(before.get(section) ?? [], after.get(section) ?? []);
    if (!hunks.length) continue;
    const cat = categoryOf(section);
    const changes = [];
    for (const h of hunks) {
      const p = pairModified(h.del, h.ins);
      for (const t of p.removed) changes.push(itemFor('removed', section, cat, t));
      for (const m of p.modified) changes.push(itemFor('modified', section, cat, m.text, m.old));
      for (const t of p.added) changes.push(itemFor('added', section, cat, t));
    }
    sections.push({ section, category: cat, changes });
  }
  return { summary: summarize(sections), sections };
}

/** Keep only the items in the given categories (an item in "passwords" also matches when it carries a secret). */
export function filterDiff(diff, categories) {
  const want = new Set(categories);
  if (!want.size) return diff;
  const sections = [];
  for (const s of diff.sections) {
    const changes = s.changes.filter((c) => c.categories.some((x) => want.has(x)));
    if (changes.length) sections.push({ ...s, changes });
  }
  return { summary: summarize(sections), sections };
}

/** At most `max` items, cutting from the end. Reports whether anything was cut. */
export function limitDiff(diff, max) {
  let left = max;
  const sections = [];
  let truncated = false;
  for (const s of diff.sections) {
    if (left <= 0) { truncated = true; continue; }
    if (s.changes.length > left) { sections.push({ ...s, changes: s.changes.slice(0, left) }); left = 0; truncated = true; } else { sections.push(s); left -= s.changes.length; }
  }
  return { summary: diff.summary, sections, truncated };
}

// ---- CSV (opens in Excel) ---------------------------------------------------------------

// A cell that starts with = + - @ (or a control character) can be read as a formula. Prefix it.
function cell(v) {
  let s = String(v ?? '');
  if (/^[=+\-@\t\r]/.test(s)) s = `'${s}`;
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

/** Excel-friendly CSV of a compare result. Secrets are already masked in the diff. */
export function diffToCsv(diff) {
  const rows = [['section', 'category', 'change', 'old', 'new', 'secret_changed']];
  for (const s of diff.sections) {
    for (const c of s.changes) {
      rows.push([
        s.section, c.categories.join('+'), c.type,
        c.type === 'removed' ? c.text : (c.old ?? ''),
        c.type === 'removed' ? '' : c.text,
        c.secret_changed ? 'yes' : '',
      ]);
    }
  }
  return `﻿${rows.map((r) => r.map(cell).join(',')).join('\r\n')}\r\n`;
}

export { sha as sha256Hex };

/** Exposed for tests only. */
export const _internals = { myers, setDiff, diffHunks, MAX_EDIT_DISTANCE };
