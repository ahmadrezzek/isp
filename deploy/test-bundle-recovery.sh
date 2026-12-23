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
unset ARAM_ALLOW_LEGACY
lic=opt/isp/data/licence-signing.pem
wg=etc/wireguard/wg-isp.conf
openssl genpkey -algorithm ED25519 -out "$src/$lic"
openssl pkey -in "$src/$lic" -pubout > "$tmp/license.pub"
openssl genpkey -algorithm X25519 -out "$tmp/wg.pem"
openssl pkey -in "$tmp/wg.pem" -pubout -outform DER > "$tmp/wg.pub"
printf '[Interface]\nPrivateKey = %s\n' "$(openssl pkey -in "$tmp/wg.pem" -outform DER | tail -c 32 | base64)" > "$src/$wg"
bash deploy/bundle-recovery.sh "$src" "$tmp/recovery.gpg" ci@example.invalid
test "$(stat -c '%a' "$tmp/recovery.gpg")" = 600
gpg --batch --decrypt "$tmp/recovery.gpg" | tar -xf - -C "$tmp/restored"
diff -r -x .recovery-sha256.json "$src" "$tmp/restored"
bash deploy/restore-bundle.sh "$tmp/recovery.gpg" "$tmp/staged"
echo synthetic > "$tmp/payload"
openssl pkeyutl -sign -rawin -inkey "$tmp/staged/$lic" -in "$tmp/payload" -out "$tmp/signature"
openssl pkeyutl -verify -rawin -pubin -inkey "$tmp/license.pub" -in "$tmp/payload" -sigfile "$tmp/signature"
# Rebuild X25519 PKCS#8 from the restored WireGuard private key.
{ openssl pkey -in "$tmp/wg.pem" -outform DER | head -c 16
  awk '/^PrivateKey/ {print $3}' "$tmp/staged/$wg" | base64 -d
} | openssl pkey -inform DER -pubout -outform DER | cmp - "$tmp/wg.pub"
python3 - "$src" "$tmp/staged" <<'PY'
import hashlib, json, pathlib, sys
src, dst = map(pathlib.Path, sys.argv[1:])
expected = {str(p.relative_to(src)): hashlib.sha256(p.read_bytes()).hexdigest() for p in src.rglob("*") if p.is_file()}
assert json.loads((dst / ".recovery-sha256.json").read_text()) == expected
for name, digest in expected.items():
    assert hashlib.sha256((dst / name).read_bytes()).hexdigest() == digest
PY
if bash deploy/restore-bundle.sh "$tmp/recovery.gpg" "$tmp/staged"; then exit 1; fi
head -c 100 "$tmp/recovery.gpg" > "$tmp/corrupt.gpg"
if bash deploy/restore-bundle.sh "$tmp/corrupt.gpg" "$tmp/corrupt"; then exit 1; fi
test ! -e "$tmp/corrupt"
mkdir -m700 "$tmp/empty-keyring"
if GNUPGHOME="$tmp/empty-keyring" bash deploy/restore-bundle.sh "$tmp/recovery.gpg" "$tmp/wrong-key"; then exit 1; fi
test ! -e "$tmp/wrong-key"
test -z "$(find "$tmp" -maxdepth 1 -name '.aram-restore.*' -print -quit)"
repack() {
  tar -C "$tmp/restored" -cf - . | gpg --batch --trust-model always -r ci@example.invalid -e > "$tmp/check.gpg"
  if bash deploy/restore-bundle.sh "$tmp/check.gpg" "$tmp/rejected"; then exit 1; fi
  test ! -e "$tmp/rejected"
}
echo changed >> "$tmp/restored/$wg"
repack
cp "$src/$wg" "$tmp/restored/$wg"
rm "$tmp/restored/.recovery-sha256.json"
repack
ARAM_ALLOW_LEGACY=1 bash deploy/restore-bundle.sh "$tmp/check.gpg" "$tmp/legacy"
diff -r "$src" "$tmp/legacy"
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
