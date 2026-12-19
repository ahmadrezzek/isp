#!/usr/bin/env bash
# A new, dedicated Ubuntu machine only. No service starts or network edits.
set -euo pipefail
[[ $EUID == 0 && $# == 1 && ${1:-} == --new-host ]] || { echo 'Use only on a new host with --new-host'; exit 1; }
cd "$(dirname "$0")/.."
u=/etc/systemd/system
for p in /opt/isp /etc/isp /usr/local/lib/aram-wg /etc/wireguard/wg-isp.conf "$u"/{isp-server.service,isp-server.service.d,aram-wg.service,isp-backup.timer,isp-backup.service}; do
 if [[ -e $p || -L $p ]]; then echo "Refusing existing $p"; exit 1; fi
done
if getent passwd isp >/dev/null || getent group isp >/dev/null; then echo 'Existing account or group'; exit 1; fi
for t in /usr/bin/{node,python3,wg,wg-quick} /usr/sbin/{iptables,iptables-restore}; do test -x "$t"; done
/usr/bin/node -e 'const [a,b]=process.versions.node.split(".").map(Number);if(a<22||a===22&&b<13)process.exit(1);require("node:sqlite")'
git diff --quiet HEAD -- deploy server || { echo "Refusing modified tracked deployment files" >&2; exit 1; }
[[ -z $(git ls-files --others --exclude-standard -- deploy server) ]] || { echo "Refusing untracked deployment files" >&2; exit 1; }
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
bash deploy/stage-clean.sh "$tmp/root"
trap 'echo "Installation failed after host changes began; keep services inactive and restore the VM snapshot before retrying." >&2' ERR
useradd --system --user-group --home-dir /opt/isp --no-create-home --shell /usr/sbin/nologin isp
install -d /usr/local/lib
cp -a "$tmp/root/opt/isp" /opt/
cp -a "$tmp/root/etc/isp" /etc/
cp -a "$tmp/root/usr/local/lib/aram-wg" /usr/local/lib/
cp -a "$tmp/root$u/"* "$u/"
chown -R isp:isp /opt/isp/{data,backups}
systemd-analyze verify "$u"/{isp-server.service,aram-wg.service,isp-backup.service,isp-backup.timer}
systemctl daemon-reload
trap - ERR
echo 'Installed inactive. Restore private configuration and data before activation.'
