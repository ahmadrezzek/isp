#!/usr/bin/env bash
# Only for independently trusted pre-manifest archives: ARAM_ALLOW_LEGACY=1
set -euo pipefail
umask 077
[[ $# == 2 ]] || { echo 'Usage: restore-bundle.sh INPUT.gpg NEW_DIRECTORY' >&2; exit 64; }
input=$(realpath -e -- "$1")
parent=$(realpath -e -- "$(dirname -- "$2")")
name=$(basename -- "$2")
[[ "$name" != . && "$name" != .. && "$name" != / ]] || exit 64
dest="$parent/$name"
[[ ! -e "$dest" && ! -L "$dest" ]] || exit 64
# Require a private parent to prevent destination races.
[[ $(stat -c '%a:%u' "$parent") == "700:$(id -u)" ]] || { echo 'Destination parent must be private and owned by caller' >&2; exit 64; }
stage=$(mktemp -d -- "$parent/.aram-restore.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
script=$(realpath -- "$(dirname -- "$0")/extract-recovery.py")
gpg --batch --no-tty --decrypt "$input" | python3 "$script" "$stage"
mv -T --no-clobber -- "$stage" "$dest"
[[ ! -e "$stage" ]] || exit 64
echo 'Recovery staged; no services or production paths modified.'
