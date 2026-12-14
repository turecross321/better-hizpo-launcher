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
  # Gradle handles up-to-date checks. An existing APK can predate the source.
  (cd aa-receiver && {
    if [[ "$OSTYPE" == msys* ]]; then
      ../launcher/gradlew.bat assembleDebug -q
    else
      ./gradlew assembleDebug -q
    fi
  })
  adb -s "$DEVICE" install -r -g "$APK"
  adb -s "$DEVICE" shell appops set "$PKG" WRITE_SETTINGS allow
  adb -s "$DEVICE" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
  echo "Installed $PKG"
  cmd_enable
}

# Use the same package filter for suppression and recovery, including hidden
# packages from older installs. A failed package query must never count as success.
manage_packages() {
  adb -s "$DEVICE" shell "mode=$1;" '
    list_packages() {
      raw=$(pm list packages "$@" --user 0) || return 1
      printf "%s\n" "$raw" | tr -d "\r" | sed -n "s/^package://p"
    }
    zlink_packages() {
      grep -iE "^(com[.]zjinnova|([a-z0-9_]+[.])*zlink[0-9]*)([.]|$)" | grep -iv "^dev[.]hizpo[.]"
    }
    all=$(list_packages -u) || exit 1
    [ -n "$all" ] || { echo "ERROR: Cannot read installed packages" >&2; exit 1; }
    pkgs=$(printf "%s\n" "$all" com.zjinnova.zlink | zlink_packages | sort -u)
    if [ "$mode" = restore ]; then
      # Keep the launcher from binding AaService and immediately suppressing Z-Link again.
      pm disable-user --user 0 dev.hizpo.aa >/dev/null || exit 1
      am force-stop dev.hizpo.aa || exit 1
    fi
    for p in $pkgs; do
      if [ "$mode" = restore ]; then
        pm unhide "$p" >/dev/null 2>&1 || su -c "pm unhide $p" >/dev/null 2>&1 || true
        pm enable --user 0 "$p" >/dev/null 2>&1 || su -c "pm enable --user 0 $p" >/dev/null 2>&1 || true
        continue
      fi
      am broadcast -a com.zjinnova.zlink.action.DISCONNECT -p "$p" >/dev/null 2>&1 || true
      am broadcast -a com.zjinnova.zlink.action.POWER_OFF -p "$p" >/dev/null 2>&1 || true
      am force-stop "$p" >/dev/null 2>&1 || su -c "am force-stop $p" >/dev/null 2>&1 || true
      pm disable-user --user 0 "$p" >/dev/null 2>&1 || su -c "pm disable-user --user 0 $p" >/dev/null 2>&1 || true
    done
    enabled=$(list_packages -e) || exit 1
    [ -n "$enabled" ] || { echo "ERROR: Cannot verify enabled packages" >&2; exit 1; }
    if [ "$mode" = restore ]; then
      if ! printf "%s\n" "$enabled" | grep -Fxq com.zjinnova.zlink ||
          printf "%s\n" "$enabled" | grep -Fxq dev.hizpo.aa; then
        echo "ERROR: Could not switch from AA receiver to Z-Link" >&2
        exit 1
      fi
      su -c "setprop rw.zlink.conn.bg true" >/dev/null 2>&1 || true
      exit 0
    fi
    if printf "%s\n" "$enabled" | zlink_packages >/dev/null; then
      echo "ERROR: Z-Link package is still enabled!" >&2
      exit 1
    fi
    su -c "setprop ctl.stop z-link 2>/dev/null || true; for pid in \$(pidof z-link com.zjinnova.zlink 2>/dev/null); do kill -9 \$pid 2>/dev/null || true; done; killall -9 z-link 2>/dev/null || true; setprop zj.phonelink.type none; setprop rw.zlink.conn.bg false" >/dev/null 2>&1 || true
    if pidof com.zjinnova.zlink >/dev/null 2>&1; then
      echo "ERROR: Z-Link app is still running!" >&2
      exit 1
    fi
    if pidof z-link >/dev/null 2>&1; then
      echo "Note: native init daemon z-link is still running (requires root to stop ctl.stop z-link); Z-Link app is disabled." >&2
    fi
    pm enable --user 0 dev.hizpo.aa >/dev/null || exit 1
  '
}

cmd_enable() {
  ensure_adb
  manage_packages enable
  adb -s "$DEVICE" shell "am start-foreground-service -a $PKG.action.START -n $PKG/.AaService"
  echo "Enabled $PKG and disabled Z-Link"
}

cmd_restore_zlink() {
  ensure_adb
  manage_packages restore
  adb -s "$DEVICE" shell "am broadcast --include-stopped-packages -a zjinnova.android.intent.action.START_DAEMON_SERVICE -p com.zjinnova.zlink"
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
