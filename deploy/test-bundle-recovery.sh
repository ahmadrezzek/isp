#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export GNUPGHOME="$tmp/gpg"
mkdir -m700 "$GNUPGHOME" "$tmp/snapshot" "$tmp/restored"
gpg --batch --passphrase '' --quick-generate-key 'ARAM CI <ci@example.invalid>' rsa2048 encr 1d
src="$tmp/snapshot"
mkdir -p "$src"/{etc/isp,etc/wireguard,opt/isp/data/apk,opt/isp/data/router-backups,opt/isp/backups}
for p in etc/isp/server.env etc/wireguard/wg-isp.conf opt/isp/data/licence-signing.pem opt/isp/data/apk/test.apk opt/isp/data/router-backups/test.enc opt/isp/backups/server-20261219-000000.db.enc; do
  printf 'synthetic fixture %s\n' "$p" > "$src/$p"
done
bash deploy/bundle-recovery.sh "$src" "$tmp/recovery.gpg" ci@example.invalid
test "$(stat -c '%a' "$tmp/recovery.gpg")" = 600
gpg --batch --decrypt "$tmp/recovery.gpg" | tar -xf - -C "$tmp/restored"
diff -r "$src" "$tmp/restored"
before=$(sha256sum "$tmp/recovery.gpg")
if bash deploy/bundle-recovery.sh "$src" "$tmp/recovery.gpg" ci@example.invalid; then exit 1; fi
test "$before" = "$(sha256sum "$tmp/recovery.gpg")"
ln -s /etc/passwd "$src/unsafe"
if bash deploy/bundle-recovery.sh "$src" "$tmp/unsafe.gpg" ci@example.invalid; then exit 1; fi
test ! -e "$tmp/unsafe.gpg"
rm "$src/unsafe" "$src/etc/isp/server.env"
if bash deploy/bundle-recovery.sh "$src" "$tmp/missing.gpg" ci@example.invalid; then exit 1; fi
test ! -e "$tmp/missing.gpg"
echo 'Encrypted bundle round trip and refusal checks OK.'
