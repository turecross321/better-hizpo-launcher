#!/usr/bin/env bash
# Installs the launcher and runs its frame rate test (Bench.java), printing the
# frame rate and how busy the GPU was. The log goes to dump/bench/.
# The head unit needs to be on for about a minute.
set -euo pipefail
cd "$(dirname "$0")/.."
unit=${HEAD_UNIT:-192.168.1.143}:5555
out=dump/bench/$(date +%Y%m%d-%H%M%S)
adb() { command adb -s "$unit" "$@"; }

tools/launcher.sh install
mkdir -p "$out"
sleep 12 # let the car finish arriving
adb logcat -c
# The GPU load can only be read as root, so the shell logs it between the app's own lines
adb shell 'am start -n dev.hizpo.launcher/.HomeActivity --ez bench true >/dev/null 2>&1
  i=0
  while [ $i -lt 60 ] && ! logcat -d -s 206Bench:I | grep -q "206Bench.*done"; do
    log -t 206Bench "gpu $(grep Utilisation /sys/kernel/debug/pvr/status | cut -d: -f2)"
    sleep 1; i=$((i+1))
  done'
# Filament and crash lines are kept too, to tell why a run failed
adb logcat -d -s 206Bench:I Filament:W AndroidRuntime:E DEBUG:F >"$out/log.txt"
awk '/206Bench/ && / gpu / { n++; load[n] = $NF + 0 }
     /206Bench/ && /result/ { sub(/.*result /, ""); s = 0; for (i = n - 4; i < n; i++) s += load[i]
                              printf "%s gpu=%d%%\n", $0, s / 4 }' "$out/log.txt"
echo "saved to $out"
