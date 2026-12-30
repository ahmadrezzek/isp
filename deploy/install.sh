#!/bin/bash
set -Eeuo pipefail
cd "$(dirname "$(realpath "$0")")"
# This historical script copies only a subset of now interdependent modules.
# It cannot deploy the cumulative hardening release safely.
if [[ -f ../server/src/router-lifecycle.js || -f ../server/src/apk-storage.js ]]; then
  echo 'Legacy partial deployment retired. See docs/release-readiness-ar.md for full code staging.' >&2
  exit 64
fi
[[ $EUID == 0 ]] || { echo 'Use sudo'; exit 1; }
case "${1:-}" in --check|--apply) ;; *) echo 'Choose --check or --apply'; exit 1;; esac
trap 'echo "Preflight failed at line $LINENO. Check the listed prerequisite." >&2' ERR
envfile=/etc/isp/server.env
wgfile=/etc/wireguard/wg-isp.conf
app=/opt/isp/server
for tool in /usr/bin/{wg,node,python3} /usr/sbin/{iptables,iptables-restore}; do test -x "$tool" || { echo "Missing $tool"; exit 1; }; done
systemctl is-enabled --quiet wg-quick@wg-isp
systemctl is-active --quiet wg-quick@wg-isp
systemctl is-active --quiet isp-server
test "$(systemctl show isp-server -p User --value)" = isp
test "$(sysctl -n net.ipv4.ip_forward)" = 1
test "$(wg show wg-isp listen-port)" = 51820
ip -4 addr show dev wg-isp | grep -q 'inet 10.99.0.1/16 '
grep -qx 'DB_PATH=/opt/isp/data/server.db' "$envfile"
test -s /opt/isp/data/licence-signing.pem
test ! -e /etc/systemd/system/aram-wg.service
test ! -e /usr/local/lib/aram-wg
grep -q '^WG_ENDPOINT=.' "$envfile" || { echo 'Set WG_ENDPOINT in server.env first'; exit 1; }
grep -q '^\[Interface\]' "$wgfile"
if ! wg show wg-isp preshared-keys | awk '$2!="(none)" {bad=1} END{exit bad}'; then echo 'PSK requires manual review'; exit 1; fi
for chain in ARAM_IN ARAM_FWD; do
 if iptables -S "$chain" >/dev/null 2>&1; then echo "Chain $chain already exists"; exit 1; fi
done
if grep -Eiq '^[[:space:]]*(SaveConfig|PreUp|PostUp|PreDown|PostDown|PresharedKey)[[:space:]]*=' "$wgfile"; then
 echo 'Custom wg-quick hooks, SaveConfig or PSK detected. Manual review required.'; exit 1
fi
manifest="$PWD/original.sha256"
(cd "$app"; sha256sum --quiet -c "$manifest") || { echo "Source mismatch. No deployment."; exit 1; }
hubkey=$(wg show wg-isp public-key)
test "$hubkey" = "$(awk '/^PrivateKey[[:space:]]*=/{print $3;exit}' "$wgfile" | wg pubkey)"
python3 -B test_hub.py
python3 -B test_socket.py
diff -q <(awk '/^PublicKey[[:space:]]*=/{print $3}' "$wgfile" | sort) <(wg show wg-isp peers | sort) || { echo 'Static and live peers differ'; exit 1; }
wg show wg-isp allowed-ips | node check.mjs
# Check syntax in the current iptables backend without committing rules.
python3 -B - <<'PY'
import hub,subprocess
orig=hub.run
def check(*args,data=None):
    if data:
        return orig(*args,'--test',data=data)
    return orig(*args)
hub.run=check
hub.firewall([dict(ip='10.99.0.2',role='router',owner=1),dict(ip='10.99.200.2',role='phone',owner=1)])
PY
echo "Preflight OK. This controller owns ALL wg-isp peers."
[[ "$1" == --apply ]] || exit 0
umask 077
backup=$(mktemp -d /root/aram-wg-XXXXXXXX)
echo "Rollback: sudo bash $backup/rollback.sh"
trap - ERR
cp rollback.sh "$backup/"
cp -a "$app/src" "$envfile" "$wgfile" "$backup/"
systemctl stop isp-server
trap 'systemctl start isp-server' ERR
python3 - "$backup" <<'PY'
import sqlite3,sys
src=sqlite3.connect('file:/opt/isp/data/server.db?mode=ro',uri=True)
dst=sqlite3.connect(sys.argv[1]+'/server.db')
src.backup(dst)
assert dst.execute('PRAGMA quick_check').fetchone()==('ok',)
PY
wg show wg-isp allowed-ips | node check.mjs
touch "$backup/READY"
trap 'trap - ERR; bash "$backup/rollback.sh"; exit 1' ERR
install -d -m755 /usr/local/lib/aram-wg
install -m644 hub.py /usr/local/lib/aram-wg/
install -m755 stop.sh /usr/local/lib/aram-wg/
install -m644 aram-wg.service /etc/systemd/system/
for file in app.js push.js slots.js router-backups.js web.js site.js site-strings.js owner-ui/index.html web-ui/site.css web-ui/pages/about.ar.html web-ui/pages/about.en.html web-ui/pages/contact.ar.html web-ui/pages/contact.en.html web-ui/pages/guide.ar.html web-ui/pages/guide.en.html web-ui/pages/landing.ar.html web-ui/pages/landing.en.html web-ui/pages/pricing.ar.html web-ui/pages/pricing.en.html web-ui/pages/privacy.ar.html web-ui/pages/privacy.en.html web-ui/pages/refund.ar.html web-ui/pages/refund.en.html web-ui/pages/terms.ar.html web-ui/pages/terms.en.html removal.js traffic.js db.js config.js index.js owner.js owner-ui/app.js routeros-script.js ubuntu.js vpn.js wg.js; do
 install -m644 "../server/src/$file" "$app/src/$file"
done
sed -i -E '/^(WG_ADAPTER|WG_FIREWALL|WG_INTERFACE|WG_SERVER_PUBLIC_KEY|WG_SERVER_ADDRESS|WG_PORT|TUNNEL_BASE|VPN_BASE)=/d' "$envfile"
printf '\nWG_ADAPTER=ubuntu\nWG_FIREWALL=1\nWG_INTERFACE=wg-isp\nWG_SERVER_PUBLIC_KEY=%s\nWG_SERVER_ADDRESS=10.99.0.1\nWG_PORT=51820\nTUNNEL_BASE=10.99.0.0\nVPN_BASE=10.99.200.0\n' "$hubkey" >> "$envfile"
chmod 600 "$envfile"
# Keep the interface, private key and live handshakes. Restore peers from SQLite at boot.
awk '/^[[:space:]]*\[Peer\]/{exit} {print}' "$backup/wg-isp.conf" > "$wgfile"
chmod 600 "$wgfile"
wg-quick strip wg-isp >/dev/null
systemctl daemon-reload
systemd-analyze verify /etc/systemd/system/aram-wg.service
systemctl enable --now aram-wg
systemctl start isp-server
sleep 10
systemctl is-active --quiet aram-wg
systemctl is-active --quiet isp-server
iptables -C FORWARD -i wg-isp -j ARAM_FWD
iptables -C INPUT -i wg-isp -j ARAM_IN
wg show wg-isp allowed-ips | node check.mjs --exact
trap - ERR
echo "Ubuntu controller active. Rollback: sudo bash $backup/rollback.sh"
