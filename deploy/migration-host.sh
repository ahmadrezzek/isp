#!/usr/bin/env bash
# Ubuntu 24.04 amd64. collect on source, prepare and restore ONLY on a fresh lab.
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
umask 077
die() { echo "$*" >&2; exit 1; }
node_ver=22.23.5-1nodesource1
caddy_ver=2.11.9
node_pkg="nodejs_${node_ver}_amd64.deb"
caddy_pkg="caddy_${caddy_ver}_amd64.deb"
check_packages() {
    local file pkg ver
    for file in "$node_pkg" "$caddy_pkg"; do
        pkg=${file%%_*}
        ver=${file#*_}
        [[ -f $file && ! -L $file ]] || die "Missing $file"
        [[ $(dpkg-deb -f "$file" Package) == "$pkg" &&
           $(dpkg-deb -f "$file" Version) == "${ver%_amd64.deb}" &&
           $(dpkg-deb -f "$file" Architecture) == amd64 ]] || die "Unexpected package $file"
    done
}
check_versions() {
    [[ $(dpkg-query -W -f='${Version}' nodejs) == "$node_ver" &&
       $(dpkg-query -W -f='${Version}' caddy) == "$caddy_ver" ]] || die 'Unexpected installed versions'
}
clean_host() {
    local p
    for p in /opt/isp /etc/isp /usr/local/lib/aram-wg /etc/wireguard/wg-isp.conf \
        /etc/systemd/system/{aram-wg.service,isp-server.service,isp-server.service.d,isp-backup.timer,isp-backup.service}; do
        [[ ! -e $p && ! -L $p ]] || die "Refusing existing $p"
    done
}
case ${1:-} in
collect)
    [[ $EUID != 0 ]] || die 'Collect without sudo'
    check_versions
    out=$(mktemp -d "$HOME/aram-packages.XXXXXXXX")
    cd "$out"
    apt-get download "nodejs=$node_ver" "caddy=$caddy_ver"
    check_packages
    sha256sum "$node_pkg" "$caddy_pkg" >SHA256SUMS
    tar -cf "$out.tar" SHA256SUMS "$node_pkg" "$caddy_pkg"
    sha256sum "$out.tar"
    du -h "$out.tar"
    ;;
prepare-lab)
    [[ $EUID == 0 && $# == 3 && $3 =~ ^[0-9a-f]{64}$ ]] || die 'prepare-lab TAR EXPECTED_SHA256'
    grep -qx 'VERSION_ID="24.04"' /etc/os-release || die 'Requires Ubuntu 24.04'
    [[ $(dpkg --print-architecture) == amd64 ]] || die 'Requires amd64'
    clean_host
    if getent passwd isp || getent group isp || [[ -e /etc/caddy || -e /var/lib/caddy ]]; then
        die 'Requires clean lab'
    fi
    archive=$(realpath "$2")
    work=$(mktemp -d)
    trap 'rm -rf -- "$work"' EXIT
    cd "$work"
    cp "$archive" packages.tar
    [[ $(sha256sum packages.tar | cut -d' ' -f1) == "$3" ]] || die 'Incorrect package bundle hash'
    tar -xf packages.tar --no-same-owner -- "$node_pkg" "$caddy_pkg"
    check_packages
    umask 022
    systemctl mask caddy.service caddy-api.service
    apt-get update
    apt-get --no-remove install "./$node_pkg" "./$caddy_pkg" wireguard-tools ufw iptables python3 curl gnupg
    check_versions
    node -e 'require("node:sqlite")'
    id caddy >/dev/null
    useradd --system --user-group --home-dir /opt/isp --no-create-home --shell /usr/sbin/nologin isp
    echo 'Prepared. Disconnect lab network before restoring.'
    ;;
restore-lab)
    [[ $EUID == 0 && $# == 3 && $3 =~ ^[0-9a-f]{64}$ ]] || die 'restore-lab GPG EXPECTED_SHA256'
    clean_host
    check_versions
    [[ $(systemctl is-enabled caddy.service || :) == masked ]] || die 'Caddy must be masked'
    links=$(ip -o link show up)
    [[ -n $links && -z $(printf "%s\n" "$links" | grep -v "^[0-9]*: lo:" || :) ]] || die "Keep only loopback up"
    archive=$(realpath "$2")
    cd /root/aram-migration
    [[ $(stat -c '%u:%a' .) == 0:700 ]] || die 'Private directory required'
    sha256sum -c <<'HASH'
8ab8673625edbdb1835441bcf11b7984588777dd89ccd4c9c73e507c72bfec27  migration.py
b29562600b28b34eebf66267cc23322f5e40827b525acd670dfc95e781db69be  stage-migration.py
HASH
    [[ $(sha256sum "$archive" | cut -d' ' -f1) == "$3" ]] || die 'Incorrect backup hash'
    python3 -I migration.py restore "$archive" "$PWD/lab"
    python3 -I stage-migration.py "$PWD/lab"
    tree=$PWD/lab-ready
    u=/etc/systemd/system
    mkdir -p /usr/local/lib /etc/wireguard
    cp -a "$tree/opt/isp" /opt/
    cp -a "$tree/etc/isp" /etc/
    cp -a "$tree/usr/local/lib/aram-wg" /usr/local/lib/
    cp -a "$tree/etc/wireguard/wg-isp.conf" /etc/wireguard/
    cp -a "$tree$u"/{aram-wg.service,isp-server.service,isp-server.service.d,isp-backup.timer,isp-backup.service} "$u/"
    for dir in etc/caddy var/lib/caddy; do
        [[ ! -e "$PWD/lab/${dir//\//-}.default" ]] || die 'Existing defaults'
        if [[ -d /$dir ]]; then mv "/$dir" "$PWD/lab/${dir//\//-}.default"; fi
        cp -a "$tree/$dir" "/$dir"
    done
    runuser -u isp -- test -w /opt/isp/data/server.db
    runuser -u isp -- test -r /opt/isp/data/licence-signing.pem
    runuser -u isp -- node --check /opt/isp/server/src/index.js
    runuser -u caddy -- test -r /etc/caddy/Caddyfile
    systemd-analyze verify "$u"/{aram-wg.service,isp-server.service,isp-backup.timer,isp-backup.service}
    systemctl daemon-reload
    echo 'Installed offline. No services enabled or started. Network, forwarding and UFW not applied.'
    ;;
*) die 'Use collect, prepare-lab, or restore-lab' ;;
esac
