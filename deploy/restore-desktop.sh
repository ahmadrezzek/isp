#!/usr/bin/env bash
# Explicit post-migration step on a clean, restored desktop. No automatic activation.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"
[[ $EUID == 0 && -n ${SUDO_USER:-} && $SUDO_USER != root && -t 0 ]] || {
  echo 'Run with sudo from the desktop account' >&2; exit 1; }
source_tree=/root/aram-migration/lab
units=/etc/systemd/system
[[ -d $source_tree && -f /opt/isp/data/server.db && -f $source_tree/manifest.json ]]
cmp migration.py /root/aram-migration/migration.py
for path in /etc/aram-local /usr/local/lib/aram-health.py "$units"/aram-{local,health}.{service,timer}; do
  [[ ! -e $path && ! -L $path ]] || { echo "Already installed: $path"; exit 1; }
done
# Reinstall the reviewed code from the kit, never execute scripts from the archive.
python3 -I local-backup.py install
python3 -I aram-health.py install
dropin=$units/caddy.service.d/90-aram-recovery.conf
if [[ -f $source_tree$dropin && ! -e $dropin && ! -L $dropin ]]; then
  install -d -m 0755 "$units/caddy.service.d"
  printf '%s\n' '[Unit]' 'StartLimitIntervalSec=60' 'StartLimitBurst=5' '[Service]' 'Restart=on-failure' 'RestartSec=5' > "$dropin"
fi
systemctl daemon-reload
systemd-analyze verify "$units"/aram-{local,health}.{service,timer}
echo 'Installed only. Test both services before enabling timers.'
if [[ -f $source_tree/etc/UPower/UPower.conf ]]; then
  echo 'Review battery policy in /root/aram-migration/lab/etc/UPower/UPower.conf before applying on new hardware.'
fi
