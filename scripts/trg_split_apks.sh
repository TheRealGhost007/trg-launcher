#!/usr/bin/env bash
# TRG Launcher: turn the per-ABI debug APKs from "gradlew assembleDebug" (with ABI splits)
# into release assets that only contain their own CPU's files, signed with the same debug key.
#
# Usage: scripts/trg_split_apks.sh [output-dir]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IN_DIR="$ROOT/app_pojavlauncher/build/outputs/apk/debug"
OUT_DIR="${1:-$ROOT/../trg-launcher-release}"
SDK="${ANDROID_HOME:-/workspace/android-sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
KEYSTORE="$ROOT/app_pojavlauncher/debug.keystore"

mkdir -p "$OUT_DIR"

for ABI in arm64-v8a armeabi-v7a x86_64; do
  SRC="$IN_DIR/app_pojavlauncher-${ABI}-debug.apk"
  [ -f "$SRC" ] || { echo "Missing $SRC" >&2; exit 1; }
  WORK="$(mktemp -d)"

  case "$ABI" in
    arm64-v8a) JRE_ARCH=arm64 ;;
    armeabi-v7a) JRE_ARCH=arm ;;
    x86_64) JRE_ARCH=x86_64 ;;
  esac

  # Copy every entry except files that belong to another CPU and the old signature.
  # Each entry keeps its original compression (stored/deflated).
  python3 - "$SRC" "$WORK/stripped.apk" "$ABI" "$JRE_ARCH" <<'PY'
import re, sys, zipfile
src, dst, abi, jre_arch = sys.argv[1:5]
abis = {"arm64-v8a", "armeabi-v7a", "armeabi", "x86", "x86_64", "mips", "mips64"}

def drop(n):
    if n.startswith("META-INF/") and re.search(r"\.(SF|RSA|DSA|EC|MF)$", n, re.I):
        return True
    m = re.match(r"lib/([^/]+)/", n)
    if m and m.group(1) != abi:
        return True
    m = re.match(r"assets/components/[^/]+/([^/]+)/", n)
    if m and m.group(1) in abis and m.group(1) != abi:
        return True
    m = re.match(r"assets/components/trg-jre/jre\d+-android-([a-z0-9_]+)\.tar\.xz$", n)
    if m and m.group(1) != jre_arch:
        return True
    return False

dropped = 0
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w") as zout:
    for info in zin.infolist():
        if drop(info.filename):
            dropped += 1
            continue
        data = zin.read(info.filename)
        new = zipfile.ZipInfo(info.filename, date_time=info.date_time)
        new.compress_type = info.compress_type
        new.external_attr = info.external_attr
        zout.writestr(new, data)
print(f"{abi}: dropped {dropped} entries from other CPUs")
PY

  "$BT/zipalign" -p -f 4 "$WORK/stripped.apk" "$WORK/aligned.apk"
  OUT="$OUT_DIR/TRG-Launcher-${ABI}.apk"
  "$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --ks-key-alias androiddebugkey \
      --key-pass pass:android --out "$OUT" "$WORK/aligned.apk"
  "$BT/apksigner" verify --print-certs "$OUT" | grep -m1 'SHA-256 digest'
  rm -rf "$WORK"
  echo "$OUT  $(stat -c %s "$OUT") bytes  sha256=$(sha256sum "$OUT" | cut -d' ' -f1)"
done
