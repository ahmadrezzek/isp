#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
cd "$(dirname "$(realpath "$0")")"
# This historical script copies only a subset of now interdependent modules.
# It cannot deploy the cumulative hardening release safely.
if [[ -f ../server/src/router-lifecycle.js || -f ../server/src/apk-storage.js ]]; then
  echo 'Legacy partial deployment retired. See docs/release-readiness-ar.md for full code staging.' >&2
  exit 64
fi
src=/opt/isp/server/src
data=/opt/isp/data
[[ $EUID == 0 && ( ${1:-} == --check || ${1:-} == --apply ) ]] || { echo 'sudo bash deploy/update-site.sh --check or --apply'; exit 1; }
systemctl is-active --quiet isp-server
systemctl is-active --quiet aram-wg
test "$(systemctl show isp-server -p User --value)" = isp
grep -qx 'DB_PATH=/opt/isp/data/server.db' /etc/isp/server.env
test -s "$data/licence-signing.pem"
test -s /etc/wireguard/wg-isp.conf
test -s "$src/traffic.js"
test -s "$src/owner.js"
test -s "$src/owner-ui/app.js"
test -s "$src/app.js"
test -s "$data/server.db"
ip -4 addr show dev wg-isp | grep -q 'inet 10.99.0.1/16 '
for f in server/src/push.js server/src/routeros-script.js server/src/config.js server/src/router-backups.js server/src/app.js server/src/db.js server/src/owner-ui/app.js server/src/owner-ui/index.html server/src/owner.js server/src/removal.js server/src/site-strings.js server/src/site.js server/src/slots.js server/src/ubuntu.js server/src/vpn.js server/src/web-ui/pages/about.ar.html server/src/web-ui/pages/about.en.html server/src/web-ui/pages/guide.ar.html server/src/web-ui/pages/guide.en.html server/src/web-ui/pages/landing.ar.html server/src/web-ui/pages/landing.en.html server/src/web-ui/pages/pricing.ar.html server/src/web-ui/pages/pricing.en.html server/src/web-ui/pages/privacy.ar.html server/src/web-ui/pages/privacy.en.html server/src/web-ui/pages/terms.ar.html server/src/web-ui/pages/terms.en.html server/src/web-ui/site.css server/src/web.js; do test -s "../$f"; done
for f in push.js routeros-script.js config.js router-backups.js app.js db.js owner-ui/app.js owner-ui/index.html owner.js removal.js site-strings.js site.js slots.js ubuntu.js vpn.js web-ui/pages/about.ar.html web-ui/pages/about.en.html web-ui/pages/guide.ar.html web-ui/pages/guide.en.html web-ui/pages/landing.ar.html web-ui/pages/landing.en.html web-ui/pages/pricing.ar.html web-ui/pages/pricing.en.html web-ui/pages/privacy.ar.html web-ui/pages/privacy.en.html web-ui/pages/terms.ar.html web-ui/pages/terms.en.html web-ui/site.css web.js web-ui/dashboard.html web-ui/dashboard.js web-ui/signup.html web-ui/signup.js web-ui/login.html web-ui/login.js; do
  if [[ -f "../server/src/$f" && $f == *.js ]]; then node --check "../server/src/$f"; fi
  if [[ -f "$src/$f" ]] && ( ! test -f "../server/src/$f" || ! cmp -s "$src/$f" "../server/src/$f" ); then
    hash=$(sha256sum "$src/$f"|cut -d' ' -f1)
    grep -Fqx "$hash  $f" site-base.sha256 || { echo "Local changes in $f. Stopped."; exit 1; }
  fi
done
node -e 'require("node:sqlite")'
curl -fsS --max-time 6 http://10.99.0.1:8080/health >/dev/null
echo 'Preflight OK'
[[ $1 == --apply ]] || exit 0
backup=$(mktemp -d /root/aram-site-XXXXXXXX)
echo "Backup: $backup"
cp -a "$src" "$backup/src"
cp -a "$data/licence-signing.pem" /etc/isp/server.env /etc/wireguard/wg-isp.conf "$backup/"
cat >"$backup/rollback.sh" <<'END'
#!/usr/bin/env bash
set -eu
cd "$(dirname "$(realpath "$0")")"
test -f src/app.js
systemctl stop isp-server
for f in push.js routeros-script.js config.js router-backups.js app.js db.js owner-ui/app.js owner-ui/index.html owner.js removal.js site-strings.js site.js slots.js ubuntu.js vpn.js web-ui/pages/about.ar.html web-ui/pages/about.en.html web-ui/pages/guide.ar.html web-ui/pages/guide.en.html web-ui/pages/landing.ar.html web-ui/pages/landing.en.html web-ui/pages/pricing.ar.html web-ui/pages/pricing.en.html web-ui/pages/privacy.ar.html web-ui/pages/privacy.en.html web-ui/pages/terms.ar.html web-ui/pages/terms.en.html web-ui/site.css web.js web-ui/dashboard.html web-ui/dashboard.js web-ui/signup.html web-ui/signup.js web-ui/login.html web-ui/login.js; do
  if [[ -f src/$f ]]; then cp -a "src/$f" "/opt/isp/server/src/$f"; else rm -f "/opt/isp/server/src/$f"; fi
done
systemctl start isp-server
END
echo "Rollback: sudo bash $backup/rollback.sh"
trap 'trap - ERR; bash "$backup/rollback.sh"; exit 1' ERR
systemctl stop isp-server
python3 - "$backup" <<'PY'
import sqlite3,sys
a=sqlite3.connect("file:/opt/isp/data/server.db?mode=ro",uri=True)
b=sqlite3.connect(sys.argv[1]+"/server.db")
a.backup(b)
assert b.execute("PRAGMA quick_check").fetchone()==("ok",)
PY
for f in push.js routeros-script.js config.js router-backups.js app.js db.js owner-ui/app.js owner-ui/index.html owner.js removal.js site-strings.js site.js slots.js ubuntu.js vpn.js web-ui/pages/about.ar.html web-ui/pages/about.en.html web-ui/pages/guide.ar.html web-ui/pages/guide.en.html web-ui/pages/landing.ar.html web-ui/pages/landing.en.html web-ui/pages/pricing.ar.html web-ui/pages/pricing.en.html web-ui/pages/privacy.ar.html web-ui/pages/privacy.en.html web-ui/pages/terms.ar.html web-ui/pages/terms.en.html web-ui/site.css web.js; do install -m644 "../server/src/$f" "$src/$f"; done
for f in web-ui/dashboard.html web-ui/dashboard.js web-ui/signup.html web-ui/signup.js web-ui/login.html web-ui/login.js; do rm -f -- "$src/$f"; done
systemctl start isp-server
curl -fsS --retry 8 --retry-connrefused --retry-delay 1 --max-time 5 http://10.99.0.1:8080/health | python3 -c 'import sys,json;assert json.load(sys.stdin)["database"]=="ok"'
cmp "$backup/licence-signing.pem" "$data/licence-signing.pem"
cmp "$backup/server.env" /etc/isp/server.env
cmp "$backup/wg-isp.conf" /etc/wireguard/wg-isp.conf
systemctl is-active --quiet aram-wg
python3 - <<'PYVERIFY'
import sqlite3
db=sqlite3.connect("file:/opt/isp/data/server.db?mode=ro",uri=True)
for table in ("support_chat","bulletin","backup_origin","demo_used"): db.execute("SELECT 1 FROM "+table+" LIMIT 1")
db.execute("SELECT device FROM push_devices LIMIT 1")
db.execute("SELECT plans FROM storefront LIMIT 1")
db.execute("SELECT state FROM removal_grant LIMIT 1")
db.execute("SELECT pending_days FROM licences LIMIT 1")
PYVERIFY
for path in / /pricing /guide /owner; do curl -fsS --max-time 6 "http://10.99.0.1:8080$path" >/dev/null; done
for path in /login /signup /dashboard /web/api/dashboard; do
  code=$(curl -sS --max-time 6 -o /dev/null -w '%{http_code}' "http://10.99.0.1:8080$path")
  test "$code" = 404
done
trap - ERR
echo "Support, pricing and restore update OK"
