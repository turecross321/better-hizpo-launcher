# AUX and CD/DVD on the head unit: findings and integration plan

Research only, from `dump/` (nothing was run on the unit, nothing in `launcher/` was touched). Unit: K2401, Allwinner
`ceres_b3`, Android 10, Peugeot 206 CC with the CAN "Simple" protocol.
Sources: `dump/src/kernel` (the kernel service `com.nwd.kernel`), `dump/device/nwdappconfig/app/*` (the unit's real config),
`dump/device/dumpsys_package.txt`, `dump/device/settings.txt`, `dump/device/logcat_live.txt`, and a jadx decompile of
`dump/apk/all/com.nwd.auxin.apk`.

## 0. What this unit actually has

| Thing | Verdict | Evidence |
|---|---|---|
| **AUX in** (CVBS video + line audio) | **Enabled in the factory config** | `factory_feature=4616` (`settings.txt:183`) = bits 3, 9, 12 = MHL/phone link, CVBS_DVR, **AUX (4096)**. `com.nwd.auxin` is installed (`dumpsys_package.txt:12101`, `/system/app/com.nwd.auxin`). Config in `UpdateConfig.ini`: `camera_aux=1`, `video_signal_aux=1`. |
| **AUX rear (AUX2)** | Off, package gone | bit 16384 not set; `dumpsys_package.txt:17465` "System package com.nwd.auxin.rear no longer exists". |
| **CD/DVD disc drive** | **None** | feature bit `FEATURE_DVD=4` is not set in 4616; **no `com.nwd.dvd`** in the installed package list (only `com.nwd.auxin`, radio, music, video, bt.music, ...); MCU version string ends `-DVD00000000-00` (`settings.txt:156,307`); `default_fun=21512` also has bit 2 clear. |
| Car CD / CD changer over CAN | **None** | CAN app is `peugeot_206to307.simple`, `"hasCarRadio":false` (`settings.txt:81`). The `com.nwd.can.cd` / `can.cdc` sources exist in the kernel table but only serve cars whose protocol feeds a CD changer (Mazda, Ford, GM ...). |
| DVD-SD / DVD-USB sources | Present in config (appid 16 / 17), not disc related | These are the SD/USB media sources (`AppConfig.xml:46-49`), covered by the existing Music/Video screens. |

**Consequence:** build AUX. Treat CD/DVD as "not present on this unit": detect it, keep it hidden, and write nothing that
pretends to control it. There is no CD/DVD binder or broadcast interface in the dump to build on (section 2).

## 1. Source IDs and App IDs

Two different ID spaces. Both are in `kernel/.../source/SourceConstant.java`; the unit's `ApplicationList.xml` (the real one
is in `dump/device/nwdappconfig/app/`) ties them together.

| Source | `appid` (`extra_app_id`, int) | `source id` (`extra_source_id`, **byte**) | Package / activity on this unit | Gate (`DeviceType`, factory bit) |
|---|---|---|---|---|
| **AUX** | **9** | **7** (`SOURCE_AUX`) | `com.nwd.auxin` / `.home_horizontalActivity` | none, bit **4096** |
| AUX rear | 31 | 26 | `com.nwd.auxin.rear` (not installed) | bit 16384 |
| TV | 11 | 5 | `com.nwd.tv` / `.home_horizontalActivity` | bit 8192 |
| **DVD disc** | **5** | **1** (`SOURCE_DVD`) | `com.nwd.dvd` / `.home_horizontalActivity` (**not installed**) | `DISK`, bit **4** |
| CDC (disc changer) | 7 | 3 | `com.nwd.cdc` / `.CDCActivity` (not installed) | `CDC` |
| DVD-SD / DVD-USB | 16 / 17 | 9 / 10 | `com.nwd.dvd.sd`, `com.nwd.dvd.usb` | `SD` / `USB` |
| CAN CD / CAN CDC / CAN AUX | 231 / 230 / 229 | 18 / 19 / 20 | `com.nwd.can.cd`, `.cdc`, `.auxin` | none, CAN-box media (car radio protocol) |
| Radio | 8 | 4 | `com.nwd.radio` | none |
| ARM music / video | 2 / 3 | -128 / -127 | `com.nwd.android.music.ui` / `.video.ui` | none |
| Android (nothing) / launcher | 4 | 0 | | |

The kernel never has a "CD" source of its own: a disc is `DVD` (appid 5 / source 1); the changer is `CDC`. Source property
for both AUX and DVD is 3 (audio and video).

### The three broadcasts, and who sends what

The task text mixes these up. In the vendor code:

| Action | Direction | Extras | Use |
|---|---|---|---|
| `com.nwd.action.ACTION_APP_IN_OUT` | **request** (what `KernelUtils.appStart(ctx, appid)` sends; the CAN app uses it for AUX: `KernelUtils.appStart(ctx, 9)`) | `extra_app_id` int, `extra_app_operation` int (1 = in), `extra_app_event` int (0) | Kernel runs the full source rule: starts the app's activity **and** switches the MCU source. Ignored unless MCU state is ACC on. |
| `com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE` | **request** (`KernelUtils.requestChangeSourceDirect`) | `extra_source_id` **byte** | Switches the MCU source **without starting any activity** (`DirectChangeSourceRule`, `setEntity(false)`). `0` hands back to Android. This is what `RadioController` uses. |
| `com.nwd.action.ACTION_CHANGE_SOURCE` | **notification** (kernel sends it after a switch; `SourceMgr.java:755`, `MCUDeviceManager.java:572`) | `extra_source_id` byte | Listen to it. Sending it from the launcher (as `RadioController.activateAudio` does) changes nothing in the kernel, it only tells other listeners. |
| `com.nwd.ACTION_MEDIA_PLAY` | **announcement** "this appid now owns the audio" | `extra_app_id` int | Consumers: `AWRadioManager` (leaves FM unless appid is 8), `BTManager` (mutes A2DP), widgets. |

Gates the kernel applies before it switches (`AbsChangeSourceRule.isNeedStartApp`): factory feature bit on, package
installed, no lock screen, no RDS popup, priority not lower than the current source, and for `DeviceType` sources the
device must be ready. Hence an AUX switch fails silently if `factory_feature` loses bit 4096, and a DVD switch fails
without a disc (and the package is not there anyway).

### Possible bug found in the launcher (verify before relying on it)

`RadioController.java:29` and `LocalMedia.java:37` put the appid under **`extra_appid`**. The vendor's constant is
`KernelConstant.EXTRA_APPID = "extra_app_id"` (`KernelConstant.java:100`); the vendor senders (`ProcessManager`,
`MCUKeyReceiver`, `AWRadioManager.SendArmFmMediaPlay`) write it and the consumers (`AWRadioManager` lines 83-86,
`nwdwidgetexchange`) read it. The stock music app's own broadcast
shows as `MEDIA_PLAY appId=2` in `logcat_live.txt:2963`. With `extra_appid` the consumers read `-1`, so the radio's
`MEDIA_PLAY` may be doing less than intended (the source change itself goes through `REQUEST_CHANGE_SOURCE` and works).
Check with one `logcat | grep "MEDIA_PLAY appId"` on the unit; if confirmed, use `extra_app_id` in the new AUX code.

## 2. Vendor packages, services, binder interfaces

### AUX: no binder, no service

`com.nwd.auxin` v1.0.0.21 is a single activity, `home_horizontalActivity` (`singleTask`, shared uid `android.uid.systemui`,
CAMERA permission), with **no service, receiver or provider**. Its UI is a skin file (`assets/home_horizontal.dat`:
`SurfaceView1`, sliders and buttons for picture adjust) plus `UiName.ini` with one flag, `ShowBrakeInNoSignal=1`. So there is
nothing to bind. The pieces that matter:

* **Audio**: analog, routed inside the MCU. The kernel sends the source id (7) to the MCU over UART
  (`ActionProtocalUtil.requestChangeSource`). Android does nothing for the audio; volume is the normal system/MCU volume,
  gain trim is the `mcu_gain_aux` setting (`SettingTableKey.java:34`).
* **Video**: a CVBS input captured through the camera stack and drawn on a `SurfaceView`. The CAN app's head-unit
  activity has an AUX/camera view (`HeadUnitActivity.java:1190-1215`, it also calls `appStart(9)`) that shows the mechanism: it reads `camera_aux` from `UpdateConfig.ini`
  (value **1** here) and `video_signal_aux` (value **1**), and picks `A20CvbsInCameraManager` / `T3CvbsInCameraManager` /
  `NewCvbsInCameraManager(cameraId)` by platform. `NewCvbsInCameraManager` is the Camera2 variant (`CameraDevice` +
  `CameraCaptureSession`). The launcher's `ReverseCamera` already previews CVBS (`Camera.open(0)`, NV21 callback, "lost
  frames" detection), so an in-launcher AUX preview is the same code on a different camera id. **The id is not certain:**
  reverse uses `camera_ccd=3` in the config but `Camera.open(0)` works, so the config number is a channel, not necessarily
  the camera index. Probe on the unit (`dumpsys media.camera`, then try ids 0..3 with AUX plugged) rather than assume 1.
* **Plug/signal state** (all written by the kernel from MCU UART frames):
  * `Settings.System mcu_aux_state` (byte from AUX protocol type 2) and a broadcast
    `com.nwd.action.ACTION_AUX_STATE_CHANGE` with **no extras** (`MCUDeviceManager.java:855-860`).
  * `Settings.System mcu_video_signal` (public protocol, `DeviceState.setVideoSignal`). `UpdateConfig.ini` names a signal
    "bit" per input (`video_signal_aux=1`, `ccd=3`, `tv=2`, `dvr=4`), so AUX presence is probably bit 1 of that byte.
  * Neither key is in `settings.txt` (the dump was taken with nothing plugged and on another source), so their values and
    meaning are **unverified**; it is the first thing to read live (section 4, step 0).
  * `mcu_current_source` (already read by `NowPlaying`/`LocalMedia`) is `7` while AUX is the source;
    `com.nwd.action.ACTION_CHANGE_SOURCE` fires on every switch.
* **Brake rule**: `ShowBrakeInNoSignal` suggests the vendor app shows a brake warning for video while moving. The launcher
  should keep AUX video off while driving unless the user opts in (see 3.4).

### CD / DVD: nothing to bind (and nothing in the dump)

`com.nwd.dvd` and its service are **not in `dump/`** (the unit has none). What the dump does contain, all from the kernel:

* Package/activity: `com.nwd.dvd` / `com.nwd.dvd.home_horizontalActivity` (device `ApplicationList.xml:54`); protected
  service `com.nwd.dvd.service` (`AppConfig.xml:190`); popup `com.nwd.ACTION_TIPS_INSERT_DISK` (`AppConfig.xml:259`).
* Disc presence: MCU UART frame type `0xFD` -> `DeviceState.setDiskInsertState` (1 = auto-inserted, 2 = user put)
  (`DvdProtocalUtil`, `DeviceState.java:43-44,118`); device bit `DEVICE_TYPE_DISK = 128` in `Settings.System
  mcu_device_state`; broadcast `com.nwd.action.ACTION_DEVICE_CHANGE` (no extras) when any device bit changes
  (`SourceMgr.java:202`).
* Keys (MCU key codes, `KernelConstant.McuKeyValue`): `DVD=3`, `EJECT=12`, `DVD_MENU=49`, `DVD_TITLE=48`, `DVD_SUB_TITLE=50`,
  `DVD_ANGLE=51`, `DVD_PTN=52`, `DVD_PROG=53`, `DVD_GOTO=54`, `DVD_OSD=55`, `DVD_SETTING/STEP=56`, plus generic
  `PLAY_PAUSE=7`, `NEXT=5`, `PREVIOUS=6`, `SEEK_INCREASE=16`, `SEEK_DECREASE=17`, `REPEAT=33`, `RANDOM=32`, `INTRO=61`. They
  are sent as `com.nwd.action.ACTION_KEY_VALUE` (`extra_key_value` byte). **Never send these with `adb`** (blanks the
  screen, see AGENTS.md).
* Track number, time, folder/chapter: **no source exists in the dump.** On a DVD unit those live in `com.nwd.dvd.service`
  talking to the MCU. The only generic announcement format is `com.nwd.action.send_media_play_info`
  (`extra_media_app_id`, `extra_media_current_position`, `extra_media_total_size`, `extra_media_name`,
  `extra_media_artist`, `extra_media_folder_name`, `extra_media_folder_index`, `extra_media_source`; from
  `OuterBroadcastSender`), which the launcher's `NowPlaying.vendor()` already parses for appids 0 and 1. A disc app *might*
  publish through it, unverified.
* Software eject: no command in the dump. The `EJECT` key is the MCU panel key; there is nothing to call.

**Do not design controls for an interface that cannot be seen.** If a unit with a drive ever appears, dump
`com.nwd.dvd*.apk` and `com.nwd.dvd.service` first (same procedure as `dump/apk/all`), then fill in section 3.5.

## 3. Integration plan (launcher side)

Principle: **nothing shows up that cannot work.** Two gates, kept separate:
*supported* (config, static) and *present* (live signal/disc).

### 3.1 A small capability reader (`SourceCaps`, new file, nothing blocking)

Read from `Settings.System` and `PackageManager`; re-read on resume and with a `ContentObserver` on the keys (the same pattern
as `CallOverlay`/`StalkKeys.registerContentObserver`). All reads are cheap `getInt`s, off the GL thread.

| Question | Test |
|---|---|
| AUX supported | `getPackageInfo("com.nwd.auxin")` succeeds **and** `factory_feature & 4096 != 0` |
| Disc supported | `getPackageInfo("com.nwd.dvd")` succeeds **and** `factory_feature & 4 != 0` |
| AUX plugged / signal | `mcu_aux_state`, `mcu_video_signal` bit, else live frame check (3.3). Verify first. |
| Disc inserted | `mcu_device_state & 128` (re-read on `ACTION_DEVICE_CHANGE`) |
| AUX is the active source | `mcu_current_source == 7` (listen to `ACTION_CHANGE_SOURCE` for the instant) |

On this unit: AUX supported = true, disc supported = false, for good.

### 3.2 Showing the source only when it can work

AUX is "supported" for almost every unit (the factory default `default_fun=21512` has bit 12 set) but on most cars nothing is
plugged in. So "supported" must not mean "shown":

* **Auto (default):** the AUX entry appears when supported **and** a signal/plug is seen, stays while AUX is the current
  source, and goes away ~10 s after the signal is lost and AUX is not selected.
* **Always / Never**: one three-way setting in `SettingsSheetView` ("AUX input: Auto / Always / Never"), stored with the
  other prefs. "Always" is for the user who wants the entry for the no-signal explainer.
* **Unsupported**: no entry, no setting row. The user without the hardware sees nothing different.
* **Disc**: the same rule with "present" = disc inserted. Not supported on this unit, so the row never exists here. Build
  it as a second `SourceCaps` entry with zero UI until a unit has the drive.

Where it lives (smallest change that does not disturb the layout):

* **Rail**: `RailView` has no room by accident: the four views end at y=382 and the separator is at 444, a 62 px gap
  (`TOPS`/`HEIGHTS`, `RailView.java:18-19`). A 5th view button at `top=388`, `height=52` fits when AUX is visible; with it
  hidden the rail is exactly as today. This needs a `Screen.AUX` and the 6-button arrays in `RailView` turned into a list.
* **Cheaper first step (recommended)**: a **source chip strip** at the top of the Radio/Music/Video panels
  (`Radio · Music · Video · AUX`) and an "AUX" tile in the bento media card. No rail change, no new screen: tapping AUX
  opens the AUX panel. Add the rail button only if the chips feel hidden.

### 3.3 The AUX panel, states, and "No signal"

A panel in the card style of `RadioPanelView` (not a vendor activity: the launcher keeps the screen). Switching uses the
**direct source request**, as `RadioController` does, so the vendor activity never comes up:

```
enter:  send ACTION_MEDIA_PLAY       extra_app_id = 9 (int)      // others (FM, BT audio) step aside
        send ACTION_REQUEST_CHANGE_SOURCE  extra_source_id = (byte) 7
        open the CVBS camera preview                       // see 2, id from a probe
leave:  close the camera, then ACTION_REQUEST_CHANGE_SOURCE (byte) 0, as RadioController.pauseAudio does
```

Fallback if the direct request proves not to route audio/video: `ACTION_APP_IN_OUT` appid 9 (what the CAN app does), which
brings up the vendor `com.nwd.auxin` screen; the launcher then only shows the "AUX is open" card. Test both on the unit.

States of the panel:

| State | Shown |
|---|---|
| Idle (not selected) | tile/chip only: "AUX" with "No signal" or "Connected" caption. **Camera closed**: the CVBS input is single-owner and reverse must always get it. |
| Active, signal | live video in the same rounded card as the reverse camera; audio is automatic (MCU). |
| Active, no signal | dark card, plug icon, "No signal", hint "Connect a source to the AUX input"; camera stays open, the frame check keeps running so the picture returns by itself. |
| Reverse engaged | AUX camera closed immediately (the existing `state.reverse` path); reopen on exit if AUX is still the source. |
| Driving (speed > 0) | video hidden behind "Video is off while driving" with audio still playing, unless the user turns that off (the vendor app has the same idea: `ShowBrakeInNoSignal`). Gate with the handbrake (`mcu_hand_break`, unverified on this car per `can-api.md`) or GPS speed; pick whichever `HomeState` already carries. |

No-signal detection (cheapest first, so verify in step 0): the MCU bit; else reuse `ReverseCamera`'s "lost rows" check
(already tolerant, it holds the last good frame); the Camera2/`Camera` error callbacks are the last resort.

### 3.4 Now Playing card, stalk keys

* **Now Playing**: `NowPlaying.read()` gets a branch **before** the bluetooth fallback (and before `radioPlaying()` checks):
  when `mcu_current_source == 7`, return `json("AUX", signal ? "Line input" : "No signal", true, false, "com.nwd.auxin")`.
  `controls=false` so the card shows no next/prev (there is nothing to skip). `HomeActivity.openMediaSource()` gets
  `"com.nwd.auxin" -> go(Screen.AUX)`, `RailView.setPlaying` gets a 4th flag for the badge. No metadata exists for AUX,
  and `NowPlaying.control()` must stay a no-op for it (it would otherwise fall to the bluetooth or radio branch).
  A session left paused from earlier must not win while AUX is selected: the same rule as `sessionWins` for the radio.
* **Stalk keys** (`StalkKeys`, `HomeActivity.openFromStalk`):
  * New action `("aux", "AUX input", CAT_SCREENS)`; `openFromStalk` maps `"aux"` to `Screen.AUX` (only if supported and
    present, else a toast "AUX not connected" and nothing happens).
  * "Next screen" (`cycle`) stays home -> radio -> music; add AUX to the loop only when it is present, so an unplugged AUX is
    never in the rotation.
  * Vendor default for the source key (`KeyRuleConfig.xml`, key 23 `MODE`, start mode 2): the kernel loops appids
    `2, 3, 8, 9, 11, 15` = music, video, radio, **AUX**, TV, BT music, skipping what cannot start. With no takeover the
    car's Source button therefore **does** step into the vendor AUX screen on this unit even with nothing plugged in.
    That is a reason to offer the takeover default: it can skip AUX when there is no signal.
  * Next/previous/play-pause with AUX active: do nothing and show no toast (volume and mute still work, they are system
    level). The physical `AUX` key (code 70, appid 9) is not wired on this car.
  * Testing: `--es open aux`, like the other stalk targets. **Never** `ACTION_KEY_VALUE` over adb.

### 3.5 Disc (when a unit has the drive; not buildable now)

Same shape, different gate: chip only while "disc inserted"; states `No disc` / `Loading` / `Playing`. Switch with
`ACTION_APP_IN_OUT` appid 5 (the kernel refuses it without a disc), the vendor `com.nwd.dvd` screen does playback.
Now Playing: a card from `com.nwd.action.send_media_play_info` if the vendor app publishes it (track, folder, time),
otherwise just "Disc". Next/prev/play-pause via media keys (`KEYCODE_MEDIA_*`), the generic path the launcher already has.
Eject: not available from software. Leave it out.

## 4. Order of work, and what to check on the unit first

0. **Live probe, no UI (one session, cable in and out):** `settings get system mcu_aux_state`, `mcu_video_signal`,
   `mcu_device_state`, `mcu_current_source` with AUX unplugged, plugged but idle, plugged with video, and AUX selected from
   the stock UI. `logcat -s nwdapp_SourceMgr` for the switch, `dumpsys media.camera` for the camera ids. Decide the signal
   source and the camera id from this, nothing else in the plan depends on the answers.
   Also check `logcat | grep "MEDIA_PLAY appId"` for the `extra_appid` question in section 1.
1. `SourceCaps` + settings row + unit tests (pure functions over `factory_feature`, package list, signal byte).
2. AUX panel with the direct source request and the CVBS preview, "No signal" state, reverse pre-emption. Needs a
   head-unit run: 60 fps must hold with the preview and the map idle, no parsing or allocation on the main/GL thread (the
   `ReverseCamera` preview path is the model; it already draws NV21 without that).
3. Now Playing branch, source chips, stalk action, stalk cycle rule.
4. Disc: only after a unit with a drive is dumped (2).

Risk notes: the CVBS input is single-owner (reverse camera and the vendor AUX/camera apps), so close it on every
`onPause`, on reverse, and on leaving AUX. Leave `dev.hizpo.launcher/.HomeActivity` in the foreground after tests and
reset the debug overrides as `AGENTS.md` says. Do not run two agents that install to the unit at once.

## 5. Evidence index

| Claim | Where |
|---|---|
| appid/source constants | `dump/src/kernel/sources/com/nwd/kernel/source/SourceConstant.java` (`APPID_AUX=9`, `SOURCE_AUX=7`, `APPID_DVD=5`, `SOURCE_DVD=1`) |
| Unit app table | `dump/device/nwdappconfig/app/ApplicationList.xml` (AUX line 124, DVD line 54) |
| Factory bits | `dump/src/can/sources/com/nwd/factory/FeatureSettingUtil.java:24-47`; value `settings.txt:183`; `FactoryConfig.ini:11-12` |
| Request/notify intents | `SourceMgr.java:755,820`, `MCUDeviceManager.java:572`, `KernelUtils.java:94,252` |
| Gate logic | `AbsChangeSourceRule.java:60-138`, `DirectChangeSourceRule.java`, `DeviceStateChangeSourceRule.java` |
| Source key loop | `dump/device/nwdappconfig/app/KeyRuleConfig.xml` key 23 and key 70 |
| AUX state and disc state | `MCUDeviceManager.java:855-865`, `AuxProtocalUtil.java`, `DvdProtocalUtil.java`, `DeviceState.java` |
| AUX video mechanism | `dump/src/can/.../HeadUnitActivity.java:1190-1215`, `.../tv/camera/*CvbsInCameraManager.java`, `UpdateConfig.ini` `[camera]` |
| AUX app contents | jadx of `com.nwd.auxin.apk` (manifest: one activity, no service; `assets/home_horizontal.dat`, `UiName.ini`) |
| Real `MEDIA_PLAY appId=` format | `dump/device/logcat_live.txt:2956-2963`, `AWRadioManager.java:83-86` |
