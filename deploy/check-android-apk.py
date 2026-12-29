"""Fail builds with missing Android ABIs or incompatible 64-bit native libraries."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

apk = Path(sys.argv[1])
required = {"armeabi-v7a", "arm64-v8a", "x86", "x86_64"}
with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as tmp:
    native = {}
    for name in archive.namelist():
        match = re.fullmatch(r"lib/([^/]+)/([^/]+\.so)", name)
        if match:
            native.setdefault(match[1], set()).add(match[2])
    if set(native) != required:
        raise SystemExit(f"Expected ABIs {sorted(required)}, found {sorted(native)}")
    for abi in sorted(required):
        if not any("wg" in name.lower() for name in native[abi]):
            raise SystemExit(f"Missing WireGuard native library for {abi}")
    for abi in ("arm64-v8a", "x86_64"):
        for library in sorted(native[abi]):
            binary = Path(tmp) / library
            binary.write_bytes(archive.read(f"lib/{abi}/{library}"))
            headers = subprocess.check_output(["readelf", "-lW", str(binary)], text=True)
            loads = [int(line.split()[-1], 16) for line in headers.splitlines()
                     if line.strip().startswith("LOAD ")]
            if not loads or min(loads) < 16384:
                raise SystemExit(f"16 KB ELF alignment failure: {abi}/{library}: {loads}")
            print(f"{abi}/{library}: ELF alignment OK")

sdk = Path(os.environ["ANDROID_HOME"])
tools = sorted((sdk / "build-tools").glob("*/zipalign"),
               key=lambda p: tuple(int(x) for x in re.findall(r"\d+", p.parent.name)),
               reverse=True)
if not tools:
    raise SystemExit("Android SDK zipalign not found")
subprocess.run([str(tools[0]), "-c", "-P", "16", "4", str(apk)], check=True)
print("Universal APK: four ABIs and 16 KB native alignment verified.")
