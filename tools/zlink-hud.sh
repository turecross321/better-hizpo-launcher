#!/usr/bin/env bash
# Usage: tools/zlink-hud.sh patch | restore
# Patches libzjL10001.so in com.zjinnova.zlink (5.5.8 / 505008 only) so is_hud_enable() returns 1
# so the AA service discovery registers navigation/media; Z-Link then serves them on 0.0.0.0:1555 (Metadata_loop)
# (7722 is dashboard_loop, a different feed).
set -euo pipefail
cd "$(dirname "$0")/.."
unit=${HEAD_UNIT:-192.168.1.143}:5555
pkg=com.zjinnova.zlink
orig=dump/zlink/libzjL10001.so.orig
patched=dump/zlink/libzjL10001.so.patched
orig_sha="7f7876af46e75d5682d7c868ff91c8f6f160cb042cef40a97a7432a945db1b71"
patched_sha="63a8e38874733dbca783cb4c7ac342c39a4e61cc19a52f821d0d57534060351c"

adb() { command adb -s "$unit" "$@"; }

check_version() {
  local info
  info=$(adb shell dumpsys package "$pkg" | grep -E 'versionCode=|versionName=' || true)
  if ! echo "$info" | grep -q 'versionCode=505008' || ! echo "$info" | grep -q 'versionName=5.5.8'; then
    echo "ABORT: $pkg is not 5.5.8 (505008). Found: $info" >&2
    exit 1
  fi
}

find_lib_path() {
  local p
  p=$(adb shell pm path "$pkg" | sed 's/^package://' | tr -d '\r' | head -n1)
  if [[ -z "$p" ]]; then
    echo "ABORT: cannot find APK path for $pkg" >&2
    exit 1
  fi
  echo "$(dirname "$p")/lib/arm/libzjL10001.so"
}

verify_sha() {
  local file=$1 expected=$2
  local actual
  actual=$(sha256sum "$file" | awk '{print $1}')
  if [[ "$actual" != "$expected" ]]; then
    echo "ABORT: $file SHA-256 mismatch: $actual != $expected" >&2
    exit 1
  fi
}

case ${1:-} in
  patch)
    command adb connect "$unit" >/dev/null
    check_version
    lib_path=$(find_lib_path)
    verify_sha "$orig" "$orig_sha"
    python3 -c "
with open('$orig', 'rb') as f:
    b = bytearray(f.read())
assert b[0x9c580:0x9c588] == bytes.fromhex('00482de904b08de2'), 'Unexpected bytes at 0x9c580'
b[0x9c580:0x9c588] = bytes.fromhex('0100a0e31eff2fe1')
with open('$patched', 'wb') as f:
    f.write(b)
"
    verify_sha "$patched" "$patched_sha"
    adb push "$patched" "$lib_path"
    adb shell "chmod 755 '$lib_path' && chown system:system '$lib_path' && am force-stop $pkg"
    echo "Patched $lib_path (Z-Link $pkg 5.5.8). Launch Z-Link to start ports 1555 (metadata) and 7722 (dashboard)."
    ;;
  restore)
    command adb connect "$unit" >/dev/null
    check_version
    lib_path=$(find_lib_path)
    verify_sha "$orig" "$orig_sha"
    adb push "$orig" "$lib_path"
    adb shell "chmod 755 '$lib_path' && chown system:system '$lib_path' && am force-stop $pkg"
    echo "Restored $lib_path."
    ;;
  *)
    echo "usage: $0 patch | restore" >&2
    exit 2
    ;;
esac
