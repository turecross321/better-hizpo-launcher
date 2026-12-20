#!/usr/bin/env bash
# Usage: tools/launcher.sh install | default | restore | tune
#   install  install and open the launcher (the old home screen stays the default)
#   default  make it the home screen
#   restore  go back to the head unit's own theme
#   tune     stop the kernel's page merging (ksmd), which used a fifth of a core all day; it starts again
#            when the head unit restarts, and `install` does this too
set -euo pipefail
cd "$(dirname "$0")/.."
unit=${HEAD_UNIT:-192.168.1.143}:5555
pkg=dev.hizpo.launcher
volume_popup=com.android.launcher/com.launcher.FloatBar # the stock one
backcar=com.nwd.backcar # the stock full-screen reverse camera
call_window=com.nwd.android.phone/com.nwd.android.phone.FloatBar # the stock floating call window
stock_radio=com.nwd.radio/com.nwd.radio.home_horizontalActivity # the stock radio UI (com.nwd.radio.service stays active)
keys=/data/user/0/com.nwd.can.setting/shared_prefs/swc_map_db.xml # the CAN app's remapped stalk buttons
key_rule=/data/nwdappconfig/app/KeyRuleConfig.xml # kernel hardware key launch rules (e.g. Key 30/1 stock EQ)
adb() { command adb -s "$unit" "$@"; }

command adb connect "$unit" >/dev/null
adb get-state >/dev/null

# Kernel same-page merging scans memory forever (ksmd was at 15-25% of a core) to save ~90 MB. The
# frames of the car and the reverse camera need that core more than the memory. Root shell only.
tune() { adb shell 'echo 0 > /sys/kernel/mm/ksm/run' || echo "could not stop ksmd" >&2; }

case ${1:-} in
  tune) tune ;;
  install)
    adb install -r launcher/app/build/outputs/apk/debug/app-debug.apk
    adb shell cmd package compile -m speed -f $pkg >/dev/null # or it starts interpreted, and slowly
    adb shell pm grant $pkg android.permission.READ_LOGS
    adb shell pm grant $pkg android.permission.RECORD_AUDIO || true # live Visualizer(0) FFT for the music visualizer
    adb shell pm grant $pkg android.permission.ACCESS_FINE_LOCATION
    adb shell pm grant $pkg android.permission.READ_EXTERNAL_STORAGE
    adb shell pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE || true
    adb shell pm grant $pkg android.permission.CAMERA
    adb shell pm grant $pkg android.permission.READ_CONTACTS || true
    adb shell appops set $pkg SYSTEM_ALERT_WINDOW allow # the volume bar and call screen
    adb shell appops set $pkg WRITE_SETTINGS allow # lets Disconnect stop the hotspot wireless Android Auto runs on
    adb shell cmd notification allow_listener $pkg/$pkg.MediaListener || true # to see what is playing
    tune
    adb shell pm disable $stock_radio >/dev/null 2>&1 || true # never let stock radio UI steal wake foreground
    adb shell am force-stop com.nwd.radio >/dev/null 2>&1 || true
    adb shell am force-stop $pkg
    adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME -n $pkg/.HomeActivity
    ;;
  # The vendor's package manager picks the home screen from this property, ignoring Android's default
  # car_config_door_not_show turns off the CAN app's own door popup; the door data still arrives
  default)
    adb shell setprop persist.nwd.launcher.default $pkg
    adb shell settings put system car_config_door_not_show 1
    adb shell pm disable $volume_popup # ours takes over
    adb shell pm disable $backcar # ours shows it in split view instead
    adb shell pm disable $call_window # ours shows calls instead
    adb shell pm disable $stock_radio # ours shows radio instead (service package stays enabled)
    adb shell settings put system can_backcar_fun_enable_warnning_title 0 # "Please check the situation around"
    # The stalk buttons (source, scroll, volume, trip) are the launcher's: the CAN app is told to ignore
    # them, and the launcher reads the frames itself (StalkKeys). Buttons learned by hand are left alone,
    # and then the launcher does not take over (hizpo_stalk stays 0), or nothing would act on them.
    if ! adb shell test -e $keys || adb shell cat $keys | cmp -s - tools/trip-button-off.xml; then
      adb push tools/stalk-takeover.xml $keys
      adb shell "chown system:system $keys && chmod 660 $keys && restorecon $keys"
    fi
    if adb shell cat $keys | cmp -s - tools/stalk-takeover.xml; then
      adb shell settings put system hizpo_stalk 1
    else
      adb shell settings put system hizpo_stalk 0
      echo "stalk buttons left as they were: $keys already holds something else" >&2
    fi
    # Remove Key="30" (EQ -> com.nwd.audioset) and Key="1" (TONE) so com.nwd.kernel broadcasts
    # ACTION_KEY_VALUE to our launcher on right-knob press (keeping com.nwd.audioset enabled for DspServices).
    if adb shell test -e "$key_rule"; then
      adb shell "if [ ! -e ${key_rule}.bak ]; then cp -p $key_rule ${key_rule}.bak; fi"
      tmp_rule=$(mktemp)
      adb shell cat "${key_rule}.bak" | python3 -c '
import re, sys
data = sys.stdin.buffer.read()
out = re.sub(
    rb"[ \t]*<KeyItem\b[^>]*\bKey=\"(?:30|1)\"[^>]*>.*?</KeyItem>[ \t]*\r?\n?",
    b"",
    data,
    flags=re.DOTALL,
)
sys.stdout.buffer.write(out)
' > "$tmp_rule"
      adb push "$tmp_rule" "$key_rule" >/dev/null
      rm -f "$tmp_rule"
      adb shell "chown system:system $key_rule && chmod 777 $key_rule && restorecon $key_rule"
    fi
    echo "restart the head unit for the stalk button change to take effect"
    ;;
  restore)
    adb shell setprop persist.nwd.launcher.default com.android.launchertheme
    adb shell settings put system car_config_door_not_show 0
    adb shell pm enable $volume_popup # back after the head unit restarts
    adb shell pm enable $backcar
    adb shell pm enable $call_window
    adb shell pm enable $stock_radio
    adb shell settings put system can_backcar_fun_enable_warnning_title 1
    # (the trip-button-only file is what an earlier version put there)
    if adb shell cat $keys 2>/dev/null | cmp -s - tools/stalk-takeover.xml \
        || adb shell cat $keys 2>/dev/null | cmp -s - tools/trip-button-off.xml; then adb shell rm $keys; fi
    adb shell "if [ -e ${key_rule}.bak ]; then mv ${key_rule}.bak $key_rule && chown system:system $key_rule && chmod 777 $key_rule && restorecon $key_rule; fi"
    adb shell settings put system hizpo_stalk 0
    echo "restart the head unit for the stalk buttons to come back"
    ;;
  *) echo "usage: $0 install | default | restore | tune" >&2; exit 2 ;;
esac
