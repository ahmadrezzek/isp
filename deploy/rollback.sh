#!/bin/bash
set -euo pipefail
cd "$(dirname "$(realpath "$0")")"
[[ $EUID == 0 && -f READY && -s wg-isp.conf && -s server.env && -d src ]]
systemctl stop isp-server
systemctl disable --now aram-wg.service || true
systemctl stop wg-quick@wg-isp
install -m600 wg-isp.conf /etc/wireguard/wg-isp.conf
install -m600 server.env /etc/isp/server.env
mv /opt/isp/server/src "updated-src-$(date +%s)"
cp -a src /opt/isp/server/src
for pair in INPUT:ARAM_IN FORWARD:ARAM_FWD; do
 base=${pair%:*}
 chain=${pair#*:}
 while iptables -w 3 -C "$base" -i wg-isp -j "$chain" 2>/dev/null; do
   iptables -w 3 -D "$base" -i wg-isp -j "$chain"
 done
 if iptables -w 3 -S "$chain" >/dev/null 2>&1; then
   iptables -w 3 -F "$chain"
   iptables -w 3 -X "$chain"
 fi
done
rm -f /etc/systemd/system/aram-wg.service /usr/local/lib/aram-wg/{hub.py,stop.sh}
rmdir /usr/local/lib/aram-wg 2>/dev/null || true
systemctl daemon-reload
systemctl start wg-quick@wg-isp
systemctl start isp-server
echo "Restored previous code, config and static peers. Database retained."
