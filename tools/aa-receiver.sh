#!/usr/bin/env bash
# Manage the custom Android Auto receiver (dev.hizpo.aa) on the K2401 head unit (192.168.1.143:5555).
set -euo pipefail

cd "$(dirname "$0")/.."
DEVICE="${ADB_DEVICE:-192.168.1.143:5555}"
APK="aa-receiver/app/build/outputs/apk/debug/app-debug.apk"
PKG="dev.hizpo.aa"

ensure_adb() {
  adb connect "$DEVICE" >/dev/null 2>&1 || true
  adb -s "$DEVICE" get-state >/dev/null
}

cmd_whitelist() {
  ensure_adb
  adb -s "$DEVICE" shell '
    set -e
    DIR=/data/nwdappconfig/app
    backup_once() { [ -f "$1.bak" ] || cp "$1" "$1.bak"; }
    append_line() {
      local f="$1" line="$2"
      [ -f "$f" ] || return 0
      backup_once "$f"
      grep -qxF "$line" "$f" || printf "\n%s\n" "$line" >> "$f"
    }

    append_line "$DIR/SkipAppWhenAudioStart.ini" "dev.hizpo.launcher"
    append_line "$DIR/SkipAppWhenAudioStart.ini" "dev.hizpo.aa"

    append_line "$DIR/BackgroundManager.ini" "white:dev.hizpo.launcher"
    append_line "$DIR/BackgroundManager.ini" "white:dev.hizpo.aa"

    append_line "$DIR/PromotionAppAdjList.ini" "dev.hizpo.launcher"
    append_line "$DIR/PromotionAppAdjList.ini" "dev.hizpo.aa"

    if [ -f "$DIR/OneClearConfig.xml" ]; then
      backup_once "$DIR/OneClearConfig.xml"
      for pkg in dev.hizpo.launcher dev.hizpo.aa; do
        if ! grep -q "powernotkill.$pkg" "$DIR/OneClearConfig.xml"; then
          sed -i "s|</Root>|  <ProcessItem PackName=\"powernotkill.$pkg\"></ProcessItem>\n</Root>|" "$DIR/OneClearConfig.xml"
        fi
      done
    fi

    if [ -f "$DIR/TaskWhitelist.xml" ]; then
      backup_once "$DIR/TaskWhitelist.xml"
      for pkg in dev.hizpo.launcher dev.hizpo.aa; do
        if ! grep -q "name=\"$pkg\"" "$DIR/TaskWhitelist.xml"; then
          sed -i "s|</packages>|  <package name=\"$pkg\"/>\n</packages>|" "$DIR/TaskWhitelist.xml"
        fi
      done
    fi
    echo "Whitelisted dev.hizpo.launcher and dev.hizpo.aa (reboot required for system_server to reload)."
  '
}

cmd_install() {
  ensure_adb
  [ -f "$APK" ] || (cd aa-receiver && ./gradlew assembleDebug -q)
  adb -s "$DEVICE" install -r -g "$APK"
  adb -s "$DEVICE" shell appops set "$PKG" WRITE_SETTINGS allow
  adb -s "$DEVICE" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
  echo "Installed $PKG"
  cmd_enable
}

cmd_enable() {
  ensure_adb
  adb -s "$DEVICE" shell "am force-stop com.zjinnova.zlink || true"
  adb -s "$DEVICE" shell "pm disable-user --user 0 com.zjinnova.zlink || true"
  adb -s "$DEVICE" shell "am start-foreground-service -n $PKG/.AaService"
  echo "Enabled $PKG and disabled Z-Link"
}

cmd_restore_zlink() {
  ensure_adb
  adb -s "$DEVICE" shell "am force-stop $PKG || true"
  adb -s "$DEVICE" shell "pm enable com.zjinnova.zlink"
  adb -s "$DEVICE" shell "am broadcast -a zjinnova.android.intent.action.START_DAEMON_SERVICE -p com.zjinnova.zlink"
  echo "Restored Z-Link"
}

case "${1:-}" in
  whitelist) cmd_whitelist ;;
  install) cmd_install ;;
  enable) cmd_enable ;;
  restore-zlink) cmd_restore_zlink ;;
  *)
    echo "Usage: $0 {whitelist|install|enable|restore-zlink}" >&2
    exit 1
    ;;
esac
