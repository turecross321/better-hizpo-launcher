# CAN box APIs on the head unit

Peugeot 206 CC (2003), unit `K2401`, Android 10, CAN app `com.nwd.can.setting`
`v.25.08.22A_3.0[1157]`. Found by decompiling the app and from one live recording on
2026-12-07. `recorder/` has since run on the unit: log reading, the binder unlock and its car info
air and door callbacks work. Nothing has written to the box. A short low speed drive the same day
(max 23 km/h by GPS) showed no frame types other than `0x01` and `0x20`.

## Chain

    VAN bus -> CAN box -> /dev/ttyS4 (38400 8N1) -> com.nwd.can.setting -> broadcasts / binder

The app is configured as Peugeot 206, protocol "Simple" (`0x2E` frames), handler
`...carcase.peugeot_206to307.simple`.

## What you can get, and from where

| Data | Binder | Broadcast | Raw frame |
|---|---|---|---|
| Doors, boot, bonnet | yes | no (app-local only) | `0x01` |
| Outside temperature | no | yes | `0x01` |
| Trip computer (avg speed, range, distance, consumption) | **no** | **no** | `0x01` |
| Stalk buttons | no | yes (translated) | `0x20` |
| Trip button | no | no usable one | `0x20` |
| Speed | GPS speed only | no | not sent |
| Reverse, headlights | no | yes (from the head unit, not the CAN box) | not sent |

RPM, real road speed, indicators and climate do not appear in this app's handling of this car.

## 1. Broadcasts (easiest)

Register at runtime; no permission needed.

| Action | Extra | Notes |
|---|---|---|
| `com.nwd.action.ACTION_KEY_VALUE` | `extra_key_value` (byte) | see key table |
| `com.nwd.android.ACTION_STATUSBAR_STRING` | `extra_string` | outside temp, e.g. `5℃`; only on change |
| `com.android.action.ACTION_BACKCAR_STATE_CHANGE` | `extra_back_state` | also `Settings.System` `mcu_backcar_state` |
| `com.nwd.ACTION_ILL_STATE_CHANGE` | `extra_ill_state` | headlights/sidelights |
| `com.nwd.action.ACTION_HAND_BREAK_STATE_CHANGE` | `extra_hand_break_state` | in code, not seen live |

Reverse and light extras were confirmed on the drive. The handbrake extra comes from the code;
neither its broadcast nor `mcu_hand_break` changed during the drive.

| Button | Raw code | `extra_key_value` |
|---|---|---|
| Volume up | `01` | 14 |
| Volume down | `02` | 15 |
| Source | `05` | 23 |
| Scroll, one way | `04` | 5 |
| Scroll, other way | `03` | 6 |
| Trip button | `80` | none; the vendor app opens its own screen (`tools/launcher.sh default` stops that) |

Held volume buttons repeat. The system still acts on these keys; listening does not consume them.

## 2. Binder service

Intent: action `com.nwd.can.service.ACTION_CAN_SERVICE`, package `com.nwd.can.setting`.
Exported, no permission. Interfaces are in [`../aidl`](../aidl).

After binding, unlock callbacks with the vendor's hardcoded third-party credential:

    initSdkCfg("nwdthirdapp", "d39df3d908cf7136227987e37d5b2c7d", (byte) 0, "")

Then register, e.g. `addDoorCallBack`. Callbacks fire on change only, with no replay of the
current state. Packets are `6E, type, length, data..., FF`.

| Type | Callback | Content for this car |
|---|---|---|
| 2 | `addCarInfoCallBack` | mostly empty; speed is filled from GPS |
| 3 | `addDoorCallBack` | one byte: bit7 FL, 6 FR, 5 RL, 4 RR, 3 boot, 2 bonnet |

The front door bits are **swapped** compared with the raw frame. The air, radar, steering
angle, camera and volume callbacks exist but this car's handler does not feed them.
`addCanDataCallBack` does not deliver raw frames: nothing in the app sends them there.

`doCheckSumAndWriteData2Uart4CanBox(frame)` writes to the CAN box. It needs no unlock,
so any installed app can use it. Do not experiment with it blindly.

## 3. Raw frames

Format: `2E, type, length, data..., checksum`, where
`checksum = (sum(type..last data byte) & 0xFF) ^ 0xFF`. The app answers each frame with `FF`.

`0x01`, status, about every 220 ms, 13 data bytes:

| Offset | Meaning | Example |
|---|---|---|
| 0 | average speed, km/h | 53 |
| 1-2 | range, km | 326 |
| 3-4 | distance, km (vendor calls it "total mileage") | 862 |
| 5-6 | instant consumption x10, `FFFF` = none | none |
| 7-8 | average consumption x10, L/100 km | 7.3 |
| 9 | outside temperature, °C | 5 |
| 10 | bit7 FR, 6 FL, 5 RR, 4 RL, 3 boot, 2 bonnet | |
| 11-12 | ignored by the app, **meaning unknown**, changes while the car is in use | `03 FF` |

Seen in bytes 11-12: byte 11 `03`, `13`, `04`, `14`; byte 12 `FF`, `18`, `19`, `45`.

Check the trip values against the car's display. The app reads temperature as unsigned,
so freezing temperatures may show wrong.

`0x20`, key: `code, state` (1 pressed, 2 held, 0 released).
`0x30`, box version (not seen in the recording). On start the app sends type `0x81`, data `01`.

### Getting raw frames into our own app

- **Read the log.** The app logs every frame. `pm grant <package> android.permission.READ_LOGS`,
  then parse `logcat`. Keeps the vendor app working; breaks if an update stops the logging.
  `tools/canframes.py` does this from a computer.
- **Replace the vendor app.** Disable `com.nwd.can.setting` and open `/dev/ttyS4` yourself
  (world read/write, SELinux permissive). Full control, but you must then handle ACKs,
  buttons, door popups and anything else the app did. Do not read the port while the app
  runs: the two would steal each other's bytes.

## Testing without the car doing anything

The app accepts injected frames (checksum added for you). The unit only needs to be powered.

    adb shell am broadcast -a com.nwd.can.ACTION_DEBUG_CMD \
      --es can_data_no_check 2E010D350146035EFFFF0049054003FF

This sends "front left door open". Not yet tried.

## Taking the stalk buttons over

The buttons cannot be listened to alone: the CAN app maps a frame's raw code (`SWCKeyMap`: 1 to 1, 2 to 2,
3 to 4, 4 to 3, 5 to 7, 0x80 to 56), `CarKeyEventManager` turns that into a vendor key (14 and 15 volume, 5 and 6
scroll, 23 source) and the kernel acts on it (`KeyRuleConfig.xml`: key 23 loops through sources) before it
broadcasts `ACTION_KEY_VALUE`, which the radio (`handlePanelKey`), the Bluetooth player (5 and 6 are next and
previous) and others act on too. A broadcast cannot be consumed.

The CAN app's own key learning stops it at the first step: the preferences file
`/data/user/0/com.nwd.can.setting/shared_prefs/swc_map_db.xml` holds `swc_map_json`, `{"study0":"raw:key",...}`
(raw as a signed byte, no gaps in the numbering), loaded when the app starts. A key of 0 is dropped in
`handleKeyEvent`, so nothing is sent. `tools/stalk-takeover.xml` does this for all six buttons and
`tools/launcher.sh default` installs it and sets `Settings.System hizpo_stalk` to 1; the launcher
(`StalkKeys`) then reads the type `0x20` frames from the log and does everything itself.
`tools/launcher.sh restore` puts the buttons back (restart the unit for either).

Do not fake `ACTION_KEY_VALUE` with `am broadcast` to test this: the vendor receives it as well and switches the
screen off.
