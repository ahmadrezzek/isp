/**
 * RouterOS 7 scripts generated for one router. The customer pastes the enrollment script into a terminal on the router.
 *
 * What the enrollment script does on the router:
 *   1. creates the wg-isp interface (RouterOS generates the private key; it never leaves the router),
 *   2. adds the hub as a peer and gives the router its tunnel address,
 *   3. sends its PUBLIC key to the server with the one-time enroll token,
 *   4. stores the long-term router token it receives, and schedules a heartbeat every minute.
 *
 * Heartbeat reports CPU and memory, and it authenticates with the long-term token only.
 *
 * A second scheduler, "aramtek-backup", exports the configuration (with passwords, because a backup that cannot
 * restore logins is not a backup) and uploads the file to the server with the same long-term token, in pieces of
 * 4000 bytes (RouterOS "/tool fetch" cannot upload a file over HTTP; see uploadLoop). It runs
 * often, but the SERVER decides whether a copy is worth keeping (see router-backups.js): it stores the copy only
 * when the configuration changed, or when the last copy is older than a few hours. Subscribers added to the
 * hotspot or to PPP alone do not count as a change. The export file stays on the router as well.
 *
 * A third scheduler, "aramtek-backup-bin", saves a binary backup once a day and uploads it the same way (base64 pieces).
 */

/** Escape text for use inside a RouterOS double-quoted string literal. */
export function rsEscape(s) {
  return String(s).replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\$/g, '\\$');
}

// Values come from the server. Tokens are base64url, so they contain no quotes, no $ and no spaces.
const safeToken = (v) => {
  if (!/^[A-Za-z0-9_-]+$/.test(String(v))) throw new Error('unsafe token');
  return String(v);
};
const safeNumber = (v) => {
  if (!Number.isInteger(Number(v))) throw new Error('unsafe number');
  return String(Number(v));
};
const safeIp = (v) => {
  if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(String(v))) throw new Error('unsafe address');
  return String(v);
};
const safeKey = (v) => {
  if (!/^[A-Za-z0-9+/=]{20,64}$/.test(String(v))) throw new Error('unsafe key');
  return String(v);
};
const safeUrl = (v) => {
  if (!/^https:\/\/[a-z0-9.-]+$/i.test(String(v))) throw new Error('unsafe url');
  return String(v);
};

/**
 * The heartbeat code that runs every minute. It is built once here, then stored in the router's
 * scheduler with the long-term token inserted at run time. The token itself is not in the paste script.
 */
function heartbeatSource(baseUrl, routerId) {
  return [
    ':local arWatch ""',
    ':do {',
    '  :foreach arId in=[/tool netwatch find where disabled=no and status="down"] do={',
    '    :local arNote [/tool netwatch get $arId comment]',
    '    :local arKind ""',
    '    :if ($arNote~"^[Ss][Ee][Cc][Tt][Oo][Rr] ") do={:set arKind "S"}',
    '    :if ([:pick $arNote 0 6]="Dish |") do={:set arKind "D"}',
    '    :if ([:len $arKind]>0) do={:set arWatch ($arWatch . $arKind . [:tostr $arId] . ",")}',
    '  }',
    '  :if ([:len $arWatch]>28000) do={:set arWatch "unknown"}',
    '} on-error={:set arWatch "unknown"}',
    ':local c [/system resource get cpu-load]',
    ':local f [/system resource get free-memory]',
    ':local t [/system resource get total-memory]',
    // $RTOKEN is replaced by the literal "<token>" (quoted) once the real token is known, so the
    // stored scheduler script holds a real string literal, not a bare word RouterOS would try to parse.
    `/tool fetch url="${baseUrl}/routers/${routerId}/heartbeat" http-method=post http-header-field=("Authorization: Bearer " . "$RTOKEN" . ",Content-Type: application/json") http-data=("{\\"cpu\\":" . $c . ",\\"mem_free\\":" . $f . ",\\"mem_total\\":" . $t . ",\\"watch\\":\\"" . $arWatch . "\\"}") output=none check-certificate=yes`,
  ].join('\n');
}

/**
 * The upload loop of both backup schedulers. RouterOS "/tool fetch" cannot upload a file over HTTP ("only [s]ftp
 * modes support upload", seen on 7.24; and with upload=yes it also refuses output=none), and http-data holds about
 * 4 KB at most. So the file is read in small pieces with /file read and every piece is posted on its own:
 *
 *   POST .../backups/part?kind=..&trigger=auto&total=<file size>&up=<random id>&seq=<0,1,2..>&last=<0|1>
 *
 * The server puts the pieces together and refuses the file if its size is not exactly `total` (see router-backups.js).
 * `chunk` is in bytes of the FILE. For the binary backup each piece is turned into base64 first (a string cannot be
 * trusted to carry arbitrary bytes), so `chunk` is a multiple of 3 and every piece decodes on its own.
 */
function uploadLoop(baseUrl, routerId, { kind, file, chunk, base64, comment }) {
  const url = `${baseUrl}/routers/${routerId}/backups/part?kind=${kind}&trigger=auto${base64 ? '&enc=base64' : ''}`;
  const data = base64 ? '[:convert ($d->"data") from=raw to=base64]' : '($d->"data")';
  return [
    `:local f "${file}"`,
    ':local size [/file get [/file find name=$f] size]',
    ':local up [:tostr [:rndnum from=1 to=2000000000]]',
    ':local ver [/system resource get version]',
    ':local off 0',
    ':local seq 0',
    ':while ($off < $size) do={',
    `:local d [/file read file=$f offset=$off chunk-size=${chunk} as-value]`,
    ':local last 0',
    `:if (($off + ${chunk}) >= $size) do={:set last 1}`,
    // The router log shows only "failure: Status 409, Conflict" for a refused piece, so say which piece it was.
    ':do {',
    `/tool fetch url=("${url}&total=" . $size . "&up=" . $up . "&seq=" . $seq . "&last=" . $last) http-method=post http-header-field=("Authorization: Bearer " . "$RTOKEN" . ",Content-Type: text/plain,X-RouterOS-Version: " . $ver) http-data=${data} output=none check-certificate=yes`,
    '} on-error={:log error ("aramtek backup: the server refused piece " . $seq . " (byte " . $off . " of " . $size . ")"); :error ("aramtek backup stopped at piece " . $seq)}',
    `:set off ($off + ${chunk})`,
    ':set seq ($seq + 1)',
    '}',
    ':log info ("aramtek backup: " . $f . " sent, " . $size . " bytes in " . $seq . " pieces")',
  ];
}

/** Bytes of the export per request: under the 4096 bytes http-data holds. */
const RSC_CHUNK = 4000;
/** Bytes of the binary backup per request (a multiple of 3): its base64 is 3996 characters. */
const BIN_CHUNK = 2997;

/**
 * The backup code that runs on a schedule. Same technique as the heartbeat: the token is spliced in at run
 * time inside its own quotes. The export is written first, then uploaded piece by piece.
 * The file keeps the same name every time, so the router holds one copy, not a growing pile.
 */
function backupSource(baseUrl, routerId) {
  return [
    '/export show-sensitive file="aramtek-auto"',
    ':delay 3s',
    ...uploadLoop(baseUrl, routerId, { kind: 'rsc', file: 'aramtek-auto.rsc', chunk: RSC_CHUNK, base64: false }),
  ].join('\n');
}

/**
 * The binary backup (.backup), offered once a day. It restores the whole router, passwords and certificates
 * included, which an export cannot. The file keeps one name, so the router holds one copy at a time.
 * dont-encrypt=yes: the server stores it encrypted, and an encrypted file would need a password that
 * nobody keeps.
 */
function backupBinarySource(baseUrl, routerId) {
  return [
    '/system backup save name="aramtek-auto" dont-encrypt=yes',
    ':delay 5s',
    ...uploadLoop(baseUrl, routerId, { kind: 'backup', file: 'aramtek-auto.backup', chunk: BIN_CHUNK, base64: true }),
  ].join('\n');
}

/** How often the router offers its export. The server keeps a copy only when it is worth keeping. */
const BACKUP_POLL = '30m';
function checked(v){
  v=v??{poll:BACKUP_POLL,binary:BACKUP_BINARY_POLL};
  const beat=v.beat??'1m',keepalive=v.keepalive??'25s';
  if(!['30s','1m'].includes(beat)||!['15s','20s','25s','30s'].includes(keepalive))throw Error('invalid network schedule');
  if(!['15m','30m','1h','2h'].includes(v.poll)||!['12h','1d','2d'].includes(v.binary))throw Error('invalid schedule');
  return {...v,beat,keepalive};
}
/** The binary backup is offered once a day. */
const BACKUP_BINARY_POLL = '1d';

/**
 * Turn scheduler source with one $RTOKEN placeholder into a RouterOS expression that builds the stored
 * script at run time: ("<before>" . $rtoken . "<after>"). The literal pieces carry the quote characters, so
 * the token ends up inside its own string literal in the stored script, never as a bare word.
 */
function spliceToken(src) {
  const parts = src.split('$RTOKEN');
  if (parts.length !== 2) throw new Error('scheduler source needs exactly one token placeholder');
  return `("${rsEscape(parts[0])}" . $rtoken . "${rsEscape(parts[1])}")`;
}

/**
 * The three ARAM-TEK schedulers, with a $RTOKEN placeholder in each on-event. The enrollment script builds them
 * from these, and the app repairs a router's schedulers from the same text (GET /routers/:id/schedulers), so
 * there is one place to change them. `policy` is what the scheduler needs and nothing more: the app's limited
 * user can only create schedulers whose policy it holds itself.
 */
function trafficSource(id, hub, port) {
  const url = 'http://' + safeIp(hub) + ':' + safeNumber(port) + '/routers/' + safeNumber(id) + '/traffic'
  const send = last => '/tool fetch url="' + url + '" http-method=post http-max-redirect-count=0 output=none http-data=($stamp . "|" . $part . "|' + last + '\\n" . $buf)'
  return [
    ':if ([:len [/interface wireguard find where name="wg-isp" and running=yes]] = 0) do={:return}',
    ':if ([:len [/ip route find where dst-address="10.99.0.0/16" and gateway="wg-isp" and active=yes]] = 0) do={:return}',
    ':local stamp [:tostr [:timestamp]]',
    ':local part 0', ':local buf ""',
    ':foreach item in=[/interface print stats as-value where type="pppoe-in" and running=yes] do={',
    ':local nm ($item->"name")',
    ':if (([:pick $nm 0 7] = "<pppoe-") && ([:pick $nm ([:len $nm] - 1) [:len $nm]] = ">")) do={',
    ':local un [:pick $nm 7 ([:len $nm] - 1)]',
    ':local row (($item->"tx-byte") . "|" . ($item->"rx-byte") . "|" . ($item->".id") . "|" . $un . "\\n")',
    ':if (([:len $buf] + [:len $row]) > 3800) do={',
    send(0), ':set part ($part + 1)', ':set buf ""', '}',
    ':set buf ($buf . $row)', '}', '}', send(1)
  ].join('\n')
}

export function schedulerSpecs(baseUrl, routerId, hub='10.99.0.1', port=8080, schedule=null) {
  const base = safeUrl(baseUrl);
  const rid = safeNumber(routerId);
  return [
    { name: 'aramtek-heartbeat', interval: checked(schedule).beat, policy: 'read,write,test', onEvent: heartbeatSource(base, rid) },
    { name: 'aramtek-backup', interval: checked(schedule).poll, policy: 'ftp,read,write,test,sensitive', onEvent: backupSource(base, rid) },
    { name: 'aramtek-backup-bin', interval: checked(schedule).binary, policy: 'ftp,read,write,test,sensitive', onEvent: backupBinarySource(base, rid) },
    { name: 'aramtek-traffic', interval: '10s', policy:'read,write,test', onEvent:trafficSource(rid,hub,port) },
  ];
}

// Whole tunnel network. The router accepts packets from the hub and from phones that reach it through the hub.
// Must match the hub's WireGuard network (10.99.0.0/16).
const TUNNEL_NET = '10.99.0.0/16';

export function buildEnrollScript({ routerId, enrollToken, serverPublicKey, endpoint, endpointPort, serverTunnelIp, tunnelIp, baseUrl, trafficPort=8080, schedule=null }) {
  const base = safeUrl(baseUrl);
  const rid = safeNumber(routerId);
  const tok = safeToken(enrollToken);
  const serverKey = safeKey(serverPublicKey);
  const ep = safeIp(endpoint);
  const port = safeNumber(endpointPort);
  const hubTunnel = safeIp(serverTunnelIp);
  const ownTunnel = safeIp(tunnelIp);

  // Each scheduler source is split around $RTOKEN, then escaped once for the string literal that builds it.
  const evExpr = spliceToken(heartbeatSource(base, rid));
  const evbExpr = spliceToken(backupSource(base, rid));
  const evbBinExpr = spliceToken(backupBinarySource(base, rid));

  return [
    '# ARAM-TEK enrollment for this router. Paste the whole block into a terminal on the router.',
    '# Warning: running this script removes any previous ARAM-TEK setup on this router (scheduler,',
    '# tunnel address, peer, wg-isp interface), then builds everything fresh with a new key pair.',
    `:local base "${base}"`,
    `:local rid ${rid}`,
    `:local enrollToken "${tok}"`,
    '# --- clean up any previous ARAM-TEK setup on this router -----------------------------------',
    '/system scheduler',
    ':if ([:len [find name="aramtek-heartbeat"]] > 0) do={remove [find name="aramtek-heartbeat"]}',
    ':if ([:len [find name="aramtek-backup"]] > 0) do={remove [find name="aramtek-backup"]}',
    ':if ([:len [find name="aramtek-backup-bin"]] > 0) do={remove [find name="aramtek-backup-bin"]}',
    '/ip address',
    ':if ([:len [find interface="wg-isp"]] > 0) do={remove [find interface="wg-isp"]}',
    '/interface wireguard peers',
    ':if ([:len [find interface="wg-isp"]] > 0) do={remove [find interface="wg-isp"]}',
    '/interface wireguard',
    ':if ([:len [find name="wg-isp"]] > 0) do={remove [find name="wg-isp"]}',
    '# --- fresh setup ----------------------------------------------------------------------------',
    'add name="wg-isp" listen-port=13231 comment="ARAM-TEK - Management Tunnel"',
    ':local pub [/interface wireguard get [find name="wg-isp"] public-key]',
    '/interface wireguard peers',
    `add interface="wg-isp" public-key="${serverKey}" endpoint-address=${ep} endpoint-port=${port} allowed-address=${TUNNEL_NET} persistent-keepalive=${checked(schedule).keepalive} comment="ARAM-TEK - Management Tunnel"`,
    '/ip address',
    `add address=${ownTunnel}/32 interface="wg-isp" comment="ARAM-TEK - Management Tunnel"`,
    ':if ([:len [/ip route find where comment="ARAM-TEK return"]] > 0) do={/ip route remove [/ip route find where comment="ARAM-TEK return"]}',
    `:if ([:len [/ip route find where dst-address="${TUNNEL_NET}" and gateway="wg-isp"]] = 0) do={/ip route add dst-address=${TUNNEL_NET} gateway=wg-isp comment="ARAM-TEK - Management Tunnel - Return"}`,
    // The server's answer is saved to a file and read back. "output=user as-value" returns an EMPTY data field when
    // the script is run over REST (the setup wizard does that; seen on 7.24: "It said: []"), and a file works the same
    // in a terminal, a scheduler and REST. The file holds the router token for a moment, so it is removed at once.
    ':local file "aramtek-enroll.txt"',
    ':do {/file remove [/file find name=$file]} on-error={}',
    '/tool fetch url=($base . "/routers/" . $rid . "/ping") http-method=post http-header-field=("Authorization: Bearer " . $enrollToken . ",Content-Type: application/json") http-data=("{\\"public_key\\":\\"" . $pub . "\\"}") dst-path=$file check-certificate=yes',
    ':local raw ""',
    ':local tries 0',
    ':while ([:len $raw] = 0 && $tries < 8) do={:set tries ($tries + 1); :delay 1s; :do {:set raw [/file get [/file find name=$file] contents]} on-error={}}',
    ':do {/file remove [/file find name=$file]} on-error={}',
    ':local rtoken ""',
    ':local tag "\\"router_token\\":\\""',
    ':local at [:find $raw $tag]',
    ':if ([:typeof $at] = "num") do={:local from ($at + [:len $tag]); :local to [:find $raw "\\"" $from]; :if ([:typeof $to] = "num") do={:set rtoken [:pick $raw $from $to]}}',
    ':if ([:len $rtoken] = 0) do={:do {:local j [:deserialize from=json value=$raw]; :set rtoken ($j->"router_token")} on-error={}}',
    ':if ([:len $rtoken] = 0) do={:local shown [:tostr $raw]; :if ([:len $shown] > 160) do={:set shown [:pick $shown 0 160]}; :error ("enrollment failed: the server answer had no router token. It said: [" . $shown . "]. Check the router clock and that the enrollment script is a fresh one.")}',
    '/system scheduler',
    ':if ([:len [find name="aramtek-traffic"]] = 0) do={',
    `add name="aramtek-traffic" interval=10s policy=read,write,test comment="ARAM-TEK - PPP Traffic Statistics" on-event="${rsEscape(trafficSource(rid,hubTunnel,trafficPort)).replaceAll('\n','\\n')}"`,
    '}',
    `:local ev ${evExpr}`,
    `add name="aramtek-heartbeat" interval=${checked(schedule).beat} on-event=$ev`,
    `:local evb ${evbExpr}`,
    `add name="aramtek-backup" interval=${checked(schedule).poll} on-event=$evb`,
    `:local evbb ${evbBinExpr}`,
    `add name="aramtek-backup-bin" interval=${checked(schedule).binary} on-event=$evbb`,
    'set [find name="aramtek-heartbeat"] comment="ARAM-TEK - Server Heartbeat"',
    'set [find name="aramtek-backup"] comment="ARAM-TEK - Automatic Backup"',
    'set [find name="aramtek-backup-bin"] comment="ARAM-TEK - Automatic Backup - Binary"',
    `:put "ARAM-TEK: enrolled fresh. Heartbeat runs every ${checked(schedule).beat}; the configuration is backed up to the server when it changes (checked every ${checked(schedule).poll}) and a full binary backup is sent every ${checked(schedule).binary}."`,
    '',
  ].join('\n');
}
