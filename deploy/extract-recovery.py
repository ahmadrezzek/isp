#!/usr/bin/env python3
"""Extract a decrypted recovery tar into a private, empty staging directory."""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import sys
import tarfile

root = Path(sys.argv[1])
seen = set()
hashes = {}
with tarfile.open(fileobj=sys.stdin.buffer, mode="r|") as archive:
    for member in archive:
        name = PurePosixPath(member.name)
        if name.is_absolute() or ".." in name.parts:
            raise ValueError("Unsafe archive path")
        if not name.parts and member.isdir():
            continue
        if not name.parts or name in seen:
            raise ValueError("Duplicate or empty archive path")
        seen.add(name)
        target = root.joinpath(*name.parts)
        if member.isdir():
            target.mkdir(mode=0o700, parents=True, exist_ok=True)
        elif member.isfile():
            target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            digest = hashlib.sha256()
            with archive.extractfile(member) as source, target.open("xb") as output:
                while chunk := source.read(1024 * 1024):
                    digest.update(chunk)
                    output.write(chunk)
            hashes[str(name)] = digest.hexdigest()
        else:
            raise ValueError("Unsupported archive member")
for name in ("etc/isp/server.env", "etc/wireguard/wg-isp.conf", "opt/isp/data/licence-signing.pem"):
    if not (root / name).is_file() or not (root / name).stat().st_size:
        raise ValueError("Missing required file")
for name in ("opt/isp/data/apk", "opt/isp/data/router-backups", "opt/isp/backups"):
    if not (root / name).is_dir():
        raise ValueError("Missing required directory")
if not any(p.is_file() and p.stat().st_size for p in (root / "opt/isp/backups").glob("server-*.db.enc")):
    raise ValueError("Missing encrypted database")
for name in ("server.db", "server.db-wal", "server.db-shm"):
    if (root / "opt/isp/data" / name).exists():
        raise ValueError("Unexpected live database")
# Consume tar padding so GPG can finish its integrity check even on large streams.
while sys.stdin.buffer.read(1048576):
    pass
manifest = root / ".recovery-sha256.json"
if manifest.is_file():
    hashes.pop(manifest.name)
    if manifest.read_bytes() != json.dumps(hashes, sort_keys=True).encode():
        raise ValueError("Recovery manifest mismatch")
elif os.environ.get("ARAM_ALLOW_LEGACY") == "1" and not manifest.exists():
    print("WARNING: legacy bundle without original hashes", file=sys.stderr)
else:
    raise ValueError("Missing recovery manifest")
