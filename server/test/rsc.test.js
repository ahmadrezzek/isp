/**
 * RouterOS export tools: parsing, fingerprints, compare, categories, secret masking, CSV.
 * Run: node --test test/rsc.test.js
 */
import { test, describe } from 'node:test';
import assert from 'node:assert/strict';
import {
  parseRsc, logicalLines, looksLikeRsc, fingerprints, diffRsc, filterDiff, limitDiff, diffToCsv,
  maskSecrets, hasSecret, categoryOf, isSubscriberSection, _internals,
} from '../src/rsc.js';

const HEADER = '# 2026-12-10 10:00:00 by RouterOS 7.16.1\n# software id = ABCD-1234\n#\n';

const BASE = `${HEADER}/interface bridge
add name=bridge1
/ip pool
add name=pool1 ranges=10.10.0.10-10.10.0.250
/ip firewall filter
add action=accept chain=input protocol=icmp
add action=drop chain=input in-interface=ether1 comment="drop wan"
/ip hotspot user
add name=card1 password=aaa111 profile=default
/ppp secret
add name=ali password=ali-pass profile=pppoe-5m service=pppoe
/user
add group=full name=admin password=admin-secret
`;

describe('parsing', () => {
  test('drops the header comments and keeps sections with their commands', () => {
    const e = parseRsc(BASE);
    assert.equal(e[0].section, '/interface bridge');
    assert.equal(e[0].text, 'add name=bridge1');
    assert.equal(e.filter((x) => x.section === '/ip firewall filter').length, 2);
    assert.ok(e.every((x) => !x.text.startsWith('#')));
  });

  test('joins lines wrapped with a trailing backslash', () => {
    const lines = logicalLines('/ip firewall filter\nadd action=accept chain=forward \\\n    comment="a long one" \\\n    protocol=tcp\n');
    assert.deepEqual(lines, ['/ip firewall filter', 'add action=accept chain=forward comment="a long one" protocol=tcp']);
  });

  test('understands a command written on the same line as its section', () => {
    const e = parseRsc('/ip address add address=192.168.88.1/24 interface=bridge1\n/system identity set name=Tower\n');
    assert.deepEqual(e, [
      { section: '/ip address', text: 'add address=192.168.88.1/24 interface=bridge1' },
      { section: '/system identity', text: 'set name=Tower' },
    ]);
  });

  test('tolerates Windows line endings', () => {
    const e = parseRsc('/ip pool\r\nadd name=p ranges=1.1.1.1-1.1.1.9\r\n');
    assert.equal(e.length, 1);
    assert.equal(e[0].text, 'add name=p ranges=1.1.1.1-1.1.1.9');
  });

  test('recognises exports and refuses other files', () => {
    assert.equal(looksLikeRsc(BASE), true);
    assert.equal(looksLikeRsc('<html><body>502 Bad Gateway</body></html>'), false);
    assert.equal(looksLikeRsc('\u0000\u0001binary'), false);
    assert.equal(looksLikeRsc(''), false);
  });
});

describe('fingerprints', () => {
  const withCard = BASE.replace('add name=card1 password=aaa111 profile=default', 'add name=card1 password=aaa111 profile=default\nadd name=card2 password=bbb222 profile=default');
  const withCustomer = BASE.replace('/user', '/ppp secret\nadd name=omar password=o-pass profile=pppoe-5m service=pppoe\n/user');
  const withRule = BASE.replace('add action=accept chain=input protocol=icmp', 'add action=accept chain=input protocol=icmp\nadd action=accept chain=input protocol=tcp dst-port=8291');

  test('the header timestamp does not matter', () => {
    const later = BASE.replace('2026-12-10 10:00:00', '2027-01-01 00:00:00');
    assert.equal(fingerprints(parseRsc(later)).full, fingerprints(parseRsc(BASE)).full);
  });

  test('a new hotspot card or broadband customer changes the full fingerprint only', () => {
    const base = fingerprints(parseRsc(BASE));
    for (const text of [withCard, withCustomer]) {
      const f = fingerprints(parseRsc(text));
      assert.notEqual(f.full, base.full);
      assert.equal(f.config, base.config);
    }
  });

  test('a real configuration change moves both fingerprints', () => {
    const base = fingerprints(parseRsc(BASE));
    const f = fingerprints(parseRsc(withRule));
    assert.notEqual(f.full, base.full);
    assert.notEqual(f.config, base.config);
  });

  test('which sections count as subscribers', () => {
    assert.equal(isSubscriberSection('/ip hotspot user'), true);
    assert.equal(isSubscriberSection('/ppp secret'), true);
    assert.equal(isSubscriberSection('/ip hotspot user profile'), false);
    assert.equal(isSubscriberSection('/ppp profile'), false);
  });
});

describe('categories', () => {
  test('sections map to the categories the app filters by', () => {
    const want = {
      '/user': 'users', '/user group': 'users',
      '/interface bridge': 'interfaces', '/interface ethernet': 'interfaces',
      '/interface wireless': 'wireless', '/interface pppoe-server server': 'pppoe',
      '/ip firewall filter': 'firewall', '/ip firewall nat': 'firewall',
      '/ip pool': 'ip_pools', '/ip hotspot': 'hotspot', '/ip hotspot user profile': 'hotspot',
      '/ppp secret': 'pppoe', '/ppp profile': 'pppoe',
      '/ip route': 'routes', '/routing ospf instance': 'routes',
      '/ip address': 'network', '/queue simple': 'queues', '/system scheduler': 'system', '/mystery': 'other',
    };
    for (const [section, cat] of Object.entries(want)) assert.equal(categoryOf(section), cat, section);
  });
});

describe('secrets', () => {
  test('values of password-like keys are masked, other values are kept', () => {
    assert.equal(maskSecrets('add name=ali password=ali-pass profile=p1'), 'add name=ali password=*** profile=p1');
    assert.equal(maskSecrets('add name=x password="with spaces" profile=p1'), 'add name=x password=*** profile=p1');
    assert.equal(maskSecrets('set wpa2-pre-shared-key=abc12345 ssid=Home'), 'set wpa2-pre-shared-key=*** ssid=Home');
    assert.equal(maskSecrets('add interface=wg private-key="AAAA="'), 'add interface=wg private-key=***');
    // Key names that are secrets but do not contain "password" or "secret".
    assert.equal(maskSecrets('add interface=wg public-key="PUB=" preshared-key="PSK1="'), 'add interface=wg public-key="PUB=" preshared-key=***');
    assert.equal(maskSecrets('add remote.address=1.2.3.4 tcp-md5-key=hunter2 name=peer1'), 'add remote.address=1.2.3.4 tcp-md5-key=*** name=peer1');
    assert.equal(maskSecrets('add interface=ether1 authentication-key=abc auth-key=def type=md5'), 'add interface=ether1 authentication-key=*** auth-key=*** type=md5');
    assert.equal(maskSecrets('set key=abc123 name=x'), 'set key=*** name=x');
    // Names that merely contain "key" are not secrets and stay readable, so a diff still shows what changed.
    assert.equal(maskSecrets('add public-key=AAA= group-key-update=1h host-key-size=2048'), 'add public-key=AAA= group-key-update=1h host-key-size=2048');
    assert.equal(hasSecret('add public-key=AAA= allowed-address=10.0.0.2/32'), false);
    assert.equal(hasSecret('add preshared-key=abc'), true);
    assert.equal(maskSecrets('add name=ipsec secret=topsecret'), 'add name=ipsec secret=***');
    assert.equal(maskSecrets('add chain=input comment=nothing'), 'add chain=input comment=nothing');
  });

  test('detects whether a line carries a secret', () => {
    assert.equal(hasSecret('add name=a password=b'), true);
    assert.equal(hasSecret('add name=a profile=b'), false);
  });
});

describe('compare', () => {
  const NEW = `${HEADER}/interface bridge
add name=bridge1
add name=bridge2
/ip pool
add name=pool1 ranges=10.10.0.10-10.10.0.200
/ip firewall filter
add action=accept chain=input protocol=icmp
/ip hotspot user
add name=card1 password=aaa111 profile=default
add name=card2 password=bbb222 profile=default
/ppp secret
add name=ali password=CHANGED-pass profile=pppoe-5m service=pppoe
/user
add group=full name=admin password=admin-secret
`;

  const d = diffRsc(BASE, NEW);
  const items = (section) => d.sections.find((s) => s.section === section)?.changes ?? [];

  test('reports added, removed and modified lines with their section', () => {
    assert.deepEqual(items('/interface bridge').map((c) => [c.type, c.text]), [['added', 'add name=bridge2']]);
    assert.deepEqual(items('/ip firewall filter').map((c) => [c.type, c.text]), [['removed', 'add action=drop chain=input in-interface=ether1 comment="drop wan"']]);
    const pool = items('/ip pool');
    assert.equal(pool.length, 1);
    assert.equal(pool[0].type, 'modified');
    assert.equal(pool[0].old, 'add name=pool1 ranges=10.10.0.10-10.10.0.250');
    assert.equal(pool[0].text, 'add name=pool1 ranges=10.10.0.10-10.10.0.200');
  });

  test('sections without changes are left out', () => {
    assert.equal(d.sections.some((s) => s.section === '/user'), false);
  });

  test('the summary counts changes in total, per section and per category', () => {
    // added: bridge2 and card2; removed: the drop rule; modified: the pool range and the ppp secret
    assert.deepEqual([d.summary.added, d.summary.removed, d.summary.modified, d.summary.total], [2, 1, 2, 5]);
    assert.equal(d.summary.sections.length, 5);
    assert.deepEqual(d.summary.categories.firewall, { added: 0, removed: 1, modified: 0 });
    assert.deepEqual(d.summary.categories.ip_pools, { added: 0, removed: 0, modified: 1 });
    assert.deepEqual(d.summary.categories.interfaces, { added: 1, removed: 0, modified: 0 });
  });

  test('a password change is shown without the password, and flagged', () => {
    const ali = items('/ppp secret')[0];
    assert.equal(ali.type, 'modified');
    assert.equal(ali.text, 'add name=ali password=*** profile=pppoe-5m service=pppoe');
    assert.equal(ali.old, ali.text);
    assert.equal(ali.secret_changed, true);
    assert.deepEqual(ali.categories, ['pppoe', 'passwords']);
    assert.doesNotMatch(JSON.stringify(d), /CHANGED-pass|ali-pass|aaa111|bbb222/);
  });

  test('filtering by category keeps only those items and recounts', () => {
    const fw = filterDiff(d, ['firewall']);
    assert.equal(fw.sections.length, 1);
    assert.equal(fw.summary.total, 1);
    const pw = filterDiff(d, ['passwords']);
    // the new card2 line carries a password, and so does the changed ppp secret
    assert.deepEqual(pw.sections.map((s) => s.section).sort(), ['/ip hotspot user', '/ppp secret']);
    assert.equal(filterDiff(d, []).summary.total, 5);
  });

  test('a section that exists only on one side is all added or all removed', () => {
    const gone = diffRsc(`${HEADER}/queue simple\nadd name=q1 target=10.0.0.1/32\nadd name=q2 target=10.0.0.2/32\n`, HEADER);
    assert.deepEqual(gone.sections[0].changes.map((c) => c.type), ['removed', 'removed']);
    const born = diffRsc(HEADER, `${HEADER}/queue simple\nadd name=q1 target=10.0.0.1/32\n`);
    assert.deepEqual(born.sections[0].changes.map((c) => c.type), ['added']);
  });

  test('two identical exports give an empty result', () => {
    const same = diffRsc(BASE, BASE.replace('2026-12-10', '2030-01-01'));
    assert.equal(same.summary.total, 0);
    assert.deepEqual(same.sections, []);
  });

  test('limitDiff cuts the number of items and says so', () => {
    const cut = limitDiff(d, 2);
    assert.equal(cut.sections.reduce((n, s) => n + s.changes.length, 0), 2);
    assert.equal(cut.truncated, true);
    assert.equal(limitDiff(d, 100).truncated, false);
  });
});

describe('CSV export', () => {
  const d = diffRsc(BASE, BASE.replace('add name=pool1 ranges=10.10.0.10-10.10.0.250', 'add name=pool1 ranges=10.10.0.10-10.10.0.200').replace('password=ali-pass', 'password=new-pass'));
  const csv = diffToCsv(d);

  test('starts with a byte order mark so Excel reads Arabic and symbols correctly', () => {
    assert.equal(csv.charCodeAt(0), 0xFEFF);
    assert.match(csv, /^﻿section,category,change,old,new,secret_changed\r\n/);
  });

  test('never contains a password', () => {
    assert.doesNotMatch(csv, /ali-pass|new-pass|admin-secret|aaa111/);
    assert.match(csv, /password=\*\*\*/);
  });

  test('quotes cells with commas and quotes, and defuses formulas', () => {
    const odd = diffRsc(HEADER, `${HEADER}/system note\nset note="a, b ""quoted"""\n/queue simple\n=cmd|' /C calc'!A0\n`);
    const out = diffToCsv(odd);
    assert.match(out, /"set note=""a, b """"quoted"""""""/s);
    assert.match(out, /'=cmd/);
  });
});

describe('line diff engine', () => {
  const { myers, setDiff, diffHunks, MAX_EDIT_DISTANCE } = _internals;
  const rebuild = (ops, keep) => ops.filter((o) => o.t === '=' || o.t === keep).map((o) => o.s);

  // Length of the longest common subsequence, to check the script is as short as it can be.
  function lcs(a, b) {
    const dp = Array.from({ length: a.length + 1 }, () => new Array(b.length + 1).fill(0));
    for (let i = 1; i <= a.length; i++) for (let j = 1; j <= b.length; j++) dp[i][j] = a[i - 1] === b[j - 1] ? dp[i - 1][j - 1] + 1 : Math.max(dp[i - 1][j], dp[i][j - 1]);
    return dp[a.length][b.length];
  }

  test('random inputs: the script rebuilds both sides and is the shortest possible', () => {
    let seed = 12345;
    const rnd = (n) => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed % n; };
    for (let round = 0; round < 300; round++) {
      const a = Array.from({ length: rnd(14) }, () => 'abcde'[rnd(5)]);
      const b = Array.from({ length: rnd(14) }, () => 'abcde'[rnd(5)]);
      const ops = myers(a, b);
      assert.deepEqual(rebuild(ops, '-'), a, `old side of ${a} -> ${b}`);
      assert.deepEqual(rebuild(ops, '+'), b, `new side of ${a} -> ${b}`);
      const edits = ops.filter((o) => o.t !== '=').length;
      assert.equal(edits, a.length + b.length - 2 * lcs(a, b), `shortest for ${a} -> ${b}`);
    }
  });

  test('empty sides', () => {
    assert.deepEqual(myers([], ['x']).map((o) => o.t), ['+']);
    assert.deepEqual(myers(['x'], []).map((o) => o.t), ['-']);
    assert.deepEqual(myers([], []), []);
  });

  test('a huge difference falls back to comparing the sets of lines, and still finishes quickly', () => {
    const n = MAX_EDIT_DISTANCE + 500;
    const a = Array.from({ length: n }, (_, i) => `add name=old${i}`);
    const b = Array.from({ length: n }, (_, i) => `add name=new${i}`);
    assert.equal(myers(a, b), null);
    const t0 = Date.now();
    const h = diffHunks(a, b);
    assert.ok(Date.now() - t0 < 3000, 'fallback must not be slow');
    assert.equal(h.length, 1);
    assert.equal(h[0].del.length, n);
    assert.equal(h[0].ins.length, n);
  });

  test('setDiff counts duplicates', () => {
    const ops = setDiff(['a', 'a', 'b'], ['a', 'b', 'b']);
    assert.deepEqual(ops, [{ t: '-', s: 'a' }, { t: '+', s: 'b' }]);
  });

  test('a long section with one change in the middle is found without scanning everything twice', () => {
    const a = Array.from({ length: 20000 }, (_, i) => `add name=user${i} password=p${i}`);
    const b = [...a];
    b[10000] = 'add name=user10000 password=CHANGED';
    const t0 = Date.now();
    const h = diffHunks(a, b);
    assert.ok(Date.now() - t0 < 1500);
    assert.deepEqual(h, [{ del: ['add name=user10000 password=p10000'], ins: ['add name=user10000 password=CHANGED'] }]);
  });
});
