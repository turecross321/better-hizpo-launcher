# Z-Link on the head unit

`com.zjinnova.zlink` 5.5.8 ("ZLINK5"), Android Auto (and the CarPlay/HiCar/CarLife/mirroring code, mostly
disabled on this build: `rw.zlink.disable.features=hice`). Its dex is packed (Tencent shell, `files/prodexdir`)
and its strings are encrypted, so everything here is from what it leaves outside itself, the vendor apps in
`dump/src` that react to it, and watching the unit (2026-12-09, no phone connected).

## How it reports state

| Signal | Values |
|---|---|
| property `zj.phonelink.type` | `none` or empty when idle; when up: `auto_wired`, `auto_wireless`, `carplay*`, `airplay_wired/wireless`, `android_mirror`, `hicar`, `carlife_wireless`. Z-Link blanks it on its own start; the Bluetooth app sets `none` at boot |
| broadcast `com.zjinnova.zlink` (not package-restricted, an ordinary receiver gets it) | extra `status`: `MAIN_PAGE_SHOW`, `MAIN_PAGE_HIDDEN` (seen); `CONNECTED`, `DISCONNECT`, `PHONE_CALL_ON/OFF`, `SIRI_ON/OFF`, `MAIN_AUDIO_START/STOP`, `ENTER` (from the vendor's handlers). Extra `phoneMode` = the property's values |
| `Settings.System carplay_call_status` | 1 while a Z-Link phone call is on |
| logcat tag `zj` | Z-Link's own log, mostly Chinese and not stable to parse |
| `Settings.System ZLINK_CONN_BG`, property `persist.zlink.bgconn.state` | copy of its Background Connection switch (`true`/`false`) |
| `Settings.System ZLINK_CONNECT_TYPE`, `key_zlink_enable_package`, `phone_connect_style=3` | which link types are allowed (Z-Link logs `activeLinkTypes = 15`) |
| property `rw.zlink.bt.name` | Bluetooth name the phone pairs with (`BC8-Android`) |

There is **no "connecting" signal**. Z-Link goes from nothing to `CONNECTED`. The launcher infers it (CarSource):
a non-baseline USB device (not storage/hub/HID), a phone finishing the Bluetooth link while Background
Connection is on (Z-Link then starts wireless AA itself), and its own `CONNECTED` broadcast arriving ahead of the
property (5 s). **`key_bt_state == 1` / `com.bt.ACTION_BT_CONNECTING` is not a sign of a phone**: the unit's
Bluetooth retries its last phone for ~15 s at a time with nobody in the car (seen 21:25:48-21:26:04).

## Settings

Z-Link's own page (Driver Position L/R, Floating Navigation, Background Connection, Default Connection Type
{Link Mode First, Mirroring Mode First, Last Mode}, Check for Updates, About) lives in
`features.settings.SettingsActivity`, which is **not exported**: only root can start it. The values are in its
private mmkv store (`files/mmkv/ZlinkAppStore`). Background Connection is mirrored to `ZLINK_CONN_BG` and
`persist.zlink.bgconn.state`, but Z-Link does not watch either: writing `ZLINK_CONN_BG` from outside leaves its
switch unchanged (checked). So the launcher shows Background Connection read-only and opens Z-Link for changes
(MainActivity, then the gear at bottom right).

## Launching

The stock launcher sends `act=zjinnova.android.intent.action.ZLINK_MAIN` to
`com.zjinnova.zlink/com.zjinnova.android.zlink.features.main.MainActivity` (exported). The package has a dozen
`MAIN/LAUNCHER` activities (CarPlayActivity, AutoActivity, MirrorActivity...), so `getLaunchIntentForPackage` may
return any of them; `ZLink.open` uses the explicit intent first.

## Open issue on the unit

AppOps `SYSTEM_ALERT_WINDOW` for Z-Link is `ignore` (since the factory), and Z-Link then opens Android's
"Display over other apps" screen every time its main screen resumes, in front of its own UI. Fix (not applied, it
is the user's call; Floating Navigation presumably wants it too):
`adb shell appops set com.zjinnova.zlink SYSTEM_ALERT_WINDOW allow`

## Not tested (needs a phone in the car)

Everything about a real link: the property values actually used, wired vs wireless, how long the wireless start
takes against the 15 s "connecting" window, whether `status=CONNECTED` arrives before or after the property, and
the USB detection with a real phone.

## Navigation and music feed (verified live 2026-12-10, Google Maps + Spotify over wireless AA)

With `tools/zlink-hud.sh patch` (`is_hud_enable()` returns 1) the AA service discovery registers the navigation and
media-playback services, and `libzjL10001.so` re-serves them to a local client:

* **Port 1555** (`Metadata_loop`, 0.0.0.0, one client at a time) is the feed the launcher reads. Port 7722 is a different server
  (`dashboard_loop`, HUD dashboard data), which an earlier version of `NavFeed` wrongly used: it connected, and nothing ever came.
* Packets: little-endian `int32 type, int32 len`, then the raw Android Auto protobuf. `zlink_MetaData_send` (0xa00b0) only sends
  while a client is connected, no handshake. Types: 1 phone status, 2 NavigationNextTurnEvent (road, side 1 left / 2 right / 3 unspecified,
  event, turn number, angle; no image was sent), 3 NavigationNextTurnDistanceEvent (meters, seconds, distance_e3, unit),
  4 MediaPlaybackStatus (**state 1 stopped, 2 playing, 3 paused**, source "Spotify", position in seconds; about 1/s),
  5 MediaPlaybackMetadata (song, artist, album, **album art PNG 256x256**, duration in seconds; once per track), 32 navigation status (1 active).
* Z-Link's own log (`btopt`) prints `AA_NAVI_STATUS_NEXT_TURN_EVENT` every second while a route is active.

## Ending a wireless link (the Disconnect button)

Wireless AA runs on the **unit's hotspot** (`startSoftAp`): its Wi-Fi is "disabled", so ADB over Wi-Fi drops. Android refuses
`WifiManager.setWifiEnabled(true)` from an ordinary app while a hotspot is up ("only Settings can toggle wifi"), and Z-Link's `POWER_OFF`
broadcast does not end a session. What ends it is stopping the hotspot: `ConnectivityManager.stopTethering(0)` (reflection) works with the
`WRITE_SETTINGS` app-op (`tools/launcher.sh install` grants it); Wi-Fi is back after ~2 s and Z-Link blanks `zj.phonelink.type` about 10 s
later (the launcher treats the link as gone for 15 s meanwhile).

## Testing with a live phone

The session takes Wi-Fi (and ADB) down. Always schedule a detached recovery on the unit first:
`adb shell "setsid sh -c 'sleep 60; am broadcast -a com.zjinnova.zlink.action.POWER_OFF -p com.zjinnova.zlink; svc wifi enable' >/dev/null 2>&1 </dev/null &"`,
then tap the Android Auto card (`input tap 842 57`, from the home screen) and reconnect with `adb connect` afterwards. A script on the unit
can drive the rest (screenshots with `screencap`, button positions from `uiautomator dump`: the buttons have content descriptions).
