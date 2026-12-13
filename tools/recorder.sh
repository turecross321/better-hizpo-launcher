#!/usr/bin/env bash
# Usage: tools/recorder.sh install | pull
# HEAD_UNIT overrides the head unit's address.
set -euo pipefail
cd "$(dirname "$0")/.."
unit=${HEAD_UNIT:-192.168.1.143}:5555
pkg=dev.hizpo.recorder
adb() { command adb -s "$unit" "$@"; }

command adb connect "$unit" >/dev/null
adb get-state >/dev/null

case ${1:-} in
  install)
    adb install -r recorder/app/build/outputs/apk/debug/app-debug.apk
    adb shell pm grant $pkg android.permission.READ_LOGS
    adb shell pm grant $pkg android.permission.ACCESS_FINE_LOCATION
    adb shell am force-stop $pkg   # so that READ_LOGS takes effect
    adb shell am start -n $pkg/.MainActivity
    ;;
  pull)
    mkdir -p dump/drives
    adb pull /sdcard/Android/data/$pkg/files/. dump/drives/
    ;;
  *) echo "usage: $0 install | pull" >&2; exit 2 ;;
esac
