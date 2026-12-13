# Head-unit hardware settings (research + wiring blueprint)

Research for native Launcher Settings controls: button/panel LEDs, display brightness, beep, audio/DSP, reverse
camera, ACC behaviour. Unit `K2401` (Allwinner, Android 10), firmware `K2401_NWD_S212802.20250807.021254`,
MCU `V3.6-FF01-20250423-A02`.

Written 2026-12-10 from static analysis only. **Nothing here has been run on the unit.** No `adb`, no gradle, no edits
under `launcher/`. Every claim is tagged:

- **[code]** read in the decompiled vendor code (`dump/src/*`)
- **[unit]** seen in the device snapshot (`dump/device/settings.txt`, `nwdappconfig/`, `logcat.txt`)
- **[verify]** inferred, needs a test on the unit before it ships

Decompiled sources used (all under gitignored `dump/src/`):

| Dir | APK | What it is |
|---|---|---|
| `com.nwd.setting.service/` | `com.nwd.setting.service` 4.2.1 | **The settings service.** Implements `SettingFeature`; owns backlight, audio, beep, tri-colour lamp |
| `com.nwd.car.setting-ui/` | `com.android.car.setting` | The vendor Settings UI. Shows which service calls and keys each screen uses |
| `kernel/` | `com.nwd.kernel` 2.3.1 | MCU link, key rules, source manager. Holds `SettingTableKey` (key names) |
| `backcar/` | `com.nwd.backcar` | Reverse camera app, reads the reverse-related keys |
| `services/` | `services.jar` | `NwdManagerService`, does the real screen on/off |
| `ltj/` | launcher theme | `ThreeLampController` (status-bar colour widget) |
| framework | `framework.jar` | `android.os.Hardware` JNI class. Decompiled one class only, to `/tmp` scratch |

The two decompiles `com.nwd.setting.service/` and `com.nwd.car.setting-ui/` were made for this research
(`jadx`, output in `dump/src/`). `com.nwd.audioset` and `com.nwd.factory.setting` were also decompiled and not
needed.

---

## 0. Summary: what to wire first

| # | Setting | Mechanism | Confidence |
|---|---|---|---|
| 1 | **Display brightness, day and night** | Write `Settings.System` (`screen_brightness`, `mcu_back_light_day`, `mcu_back_light_night`). No binder | High |
| 2 | **Screen off (black screen)** | Broadcast `com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH` + `extra_backlight_switch` | High |
| 3 | **Key beep on/off, play a beep** | `setSystemFeature(42, v)` + `arm_bee_switch` + broadcast; play with `com.nwd.action.ACTION_BEEP` | High |
| 4 | **Reverse: mirror, mute vs lower volume, camera exit delay** | `setSystemFeature(50 / 45)`, `backcar_ud_mirror`, `backcar_delay_exit_time` | High |
| 5 | **Navigation volume mix** (way + ratio) and **startup volume cap** | `setGPSPromptVolumeWay`, `setMixedRatio`, `setDefaultVolume` | High |
| 6 | **Balance / fader / bass / mid / treble / EQ preset / 10-band EQ / loudness** | `setAudioParam`, `setDspAudio` | Medium (ranges inferred) |
| 7 | **Button LED on/off and colour** | `Hardware.setthreeLedenable(0..8)`, `Hardware.setPanelLightState` | **Low, hardware may be absent** (section 2) |
| 8 | **Night mode source** (headlight detection) | `setSystemFeature(19, v)` | High |
| 9 | ACC-on app / auto-start navigation at ACC on | `key_acc_on_app`, `arm_auto_start_navi_when_acc_on` | Medium |

**Not available** (searched, found nothing writable): arbitrary RGB values, ACC sleep delay, beep tone or volume,
CAN-box settings for this car (the 206 handler is receive-only), subwoofer crossover, DSP loudness curve. See section 8.

**Architecture in one line:** *read* state from the `Settings.System` mirror (no binder, observable), *write* through
the exported `SettingFeature` binder so the MCU and audio IC are told too. Brightness is the exception: it can be
written directly.

---

## 1. How the vendor stack is wired

```
 our launcher ──Binder──▶ com.nwd.setting.service  (process com.nwd.kernel.setting, sharedUserId com.nwd.kernel.setting)
      │                        │  SettingManager implements SettingFeature.Stub
      │                        ├─▶ KernelService ─▶ /dev/ttyS2 (57600) ─▶ MCU        (frame type 0x0E)
      │                        ├─▶ android.os.Hardware (JNI) ─▶ kernel drivers      (LED, beep, panel light)
      │                        └─▶ Settings.System  (mirror of everything)
      └──Settings.System / broadcasts
```

**[code]** `SettingService` manifest: action `com.nwd.setting.service.ACTION_SETTING_SERVICE`, no `android:permission`,
no `exported` attribute (so exported because of the intent filter). `SettingManager` has no `onTransact` override
and no calling-uid or permission checks. The same pattern as the CAN service in `docs/can-api.md`, except there is
**no credential handshake**. Any app can bind and call it.

**[unit]** Configuration that decides which code path runs on this unit:

| Key / file | Value | Effect |
|---|---|---|
| `UartConfig.ini mcu_set_backLight` | `0` | Backlight is done by Android (`OsBackLightManager`), not the MCU |
| `UartConfig.ini mcu_set_volume` | `1` | Volume nominally by MCU, but see next row |
| `Settings.System arm_ctrl_ic` | `1` | **ARM controls the audio IC**: volume and tone go through `Hardware.setAudioParamArm`, OS volume manager |
| `Settings.System arm_ctrl_dsp` | `0` | Not the "new" DSP path (`NewOsSystemVolumeManager` unused). `dsp_*` / `nwd_navi_vol` keys are inert |
| `Settings.System arm_ctrl_fxp` | `0` | Steering-wheel study is MCU-side |
| `FactoryConfig.ini three_lamp_setting` | `0` | Vendor UI hides the tri-colour lamp page (section 2) |
| `UpdateConfig.ini key_os_min/max_brightness` | `60` / `255` | Raw brightness range |

Consequence: `setAudioParam` for types 0, 1, 2, 5, 7, 12, 13 takes the **ARM branch** (`SettingManager.setAudioParamArm` →
`Hardware.setAudioParamArm(type, value)` + `Settings.System` bookkeeping), not an MCU frame.

### 1.1 Binder interface `SettingFeature`

- Descriptor: `com.nwd.setting.service.SettingFeature`
- Bind: `Intent("com.nwd.setting.service.ACTION_SETTING_SERVICE").setPackage("com.nwd.setting.service")`, `BIND_AUTO_CREATE`
- Parcel: `writeInterfaceToken(descriptor)`, arguments in order, `transact(code, data, reply, 0)`, `reply.readException()`,
  then the return value. `boolean` is written as an `int` (0/1). `byte` is `writeByte`. `int[]` is `createIntArray`.
- Transaction codes come straight from the vendor `Stub` constants (code = AIDL id + 1).

| Code | Method | Args (parcel order) | Returns | Notes |
|---|---|---|---|---|
| 1 | `setWatchDogSwtich` | boolean | | **do not use** |
| 2 | `responseWatchDog` | int | | **do not use** |
| 3 | `setLanguageIndex` | int | | MCU language, not Android locale |
| 4 | `setBackStageManageFunction` | int | | factory menu, **do not use** |
| 5 | `setTirePressureFunctionManage` | int | | TPMS, n/a |
| 6 | `setAudioParam` | int type, int value | | Section 4.1 |
| 7 | `getAudioParam` | int type | int | |
| 8 | `setGainParam` | int source, int gain | | Per-source input gain (4.4) |
| 9 | `getGainParam` | int source | int | |
| 10 | `setMute` | boolean | | Ignored while MCU off or reversing |
| 11 | `setSystemFeature` | int id, int value | | Section 3, 5, 6 bit switches |
| 12 | `setTriColor` | int r, int g, int b | | Section 2, probably unsupported here |
| 13 | `setDefaultVolume` | int 0..40 | | Startup volume cap (4.3) |
| 14 | `setGPSPromptVolumeWay` | int 1/2 | | Nav prompt mode (4.2) |
| 15 | `setATVStandard` | int | | TV, n/a |
| 16 | `setRadioRegion` | int | | n/a |
| 17 | `setMixedRatio` | int 0..10 | | Nav mix ratio (4.2) |
| 18 | `setDayBackLight` | int 0..100 | | Percent, applies to the **current** mode (3.1) |
| 19 | `setBackLightSwitch` | boolean | | Screen on/off (3.2) |
| 20 | `setVideoParam` | int type, int value | | AUX/camera picture, not researched |
| 21 | `setVideoMode` | int | | |
| 22 / 23 | `registCallback` / `unRegistCallback` | IBinder (`SettingCallback`) | | Optional, see 1.2 |
| 24 / 25 | `registAudioCallback` / `unRegistAudioCallback` | IBinder (`AudioSettingCallback`) | | |
| 26 | `getSteerWheelLearningState` | | boolean[] | MCU wheel study, n/a for the CAN box |
| 27 | `setRadarSwitcher` | int | | n/a |
| 28 | `requestOSFactoryReset` | byte | | **NEVER CALL**. Factory reset |
| 29 / 30 | `registCanCallback` / `unRegistCanCallback` | IBinder | | |
| 31 | `setDspAudio` | byte type, byte value | | 10-band EQ (4.1) |
| 32 | `getDspAudio` | byte type | int | |
| 33 | `setAmplifierSwitch` | boolean | | External amp relay (4.5) |
| 34 | `setSmartFanSwitch` | boolean | | Cooling fan auto mode |
| 35 | `getTriColor` | | int[3] | |
| 36 / 37 | `getGSensorSensitivity` / `setGSensorSensitivity` | / int | int | |
| 38 | `setAutoWakeup` | boolean | | `persist.nwd.autowakeup` |
| 39 | `shortMute` | int ms | | Mutes for `ms/10`×10 ms. Useful to hide route-switch pops |

### 1.2 Callbacks (optional, prefer `ContentObserver`)

Every value below also lands in `Settings.System` (section 7), so an observer on the key is simpler than hosting a
Binder callback. If a callback is wanted: it is a Binder whose descriptor is `com.nwd.setting.service.SettingCallback`
(or `...AudioSettingCallback`), and the service calls these codes on it.

`SettingCallback`: 3 `notifyLightState(bool)`, 19 `notifySystemSettingState(int)`, 22 `notifyTriColor(i,i,i)`,
26 `notifyDefaultVolume(int)`, 27 `notifyGPSPromptVolumeWay(int)`, 30 `notifyMixedRatio(int)`, 31 `notifyDayBackLight(int)`,
33 `notifyAmplifierSwitch(bool)`, 20 `notifyVideoSetting(byte,byte)`.
`AudioSettingCallback`: 1 `notifyAudioParam(type,value)`, 2 `notifySingleGainParam(src,gain)`, 3 `notifyDspAudioParam(type,value)`.

### 1.3 AIDL for the subset we need

Same convention as `aidl/com/nwd/can/sdk/outer/adil/ICanRemote4OuterFeature.aidl` (explicit id = code − 1).
Suggested path: `aidl/com/nwd/setting/service/SettingFeature.aidl` (and copy into the app's `src/main/aidl` when wiring).

```aidl
// Reconstructed from com.nwd.setting.service 4.2.1. Explicit ids: code = id + 1.
package com.nwd.setting.service;

interface SettingFeature {
    void setAudioParam(int type, int value) = 5;          // 6
    int  getAudioParam(int type) = 6;                     // 7
    void setGainParam(int source, int gain) = 7;          // 8
    int  getGainParam(int source) = 8;                    // 9
    void setMute(boolean mute) = 9;                       // 10
    void setSystemFeature(int id, int value) = 10;        // 11
    void setTriColor(int r, int g, int b) = 11;           // 12
    void setDefaultVolume(int volume) = 12;               // 13
    void setGPSPromptVolumeWay(int way) = 13;             // 14
    void setMixedRatio(int ratio) = 16;                   // 17
    void setDayBackLight(int percent) = 17;               // 18
    void setBackLightSwitch(boolean on) = 18;             // 19
    void setDspAudio(byte type, byte value) = 30;         // 31
    int  getDspAudio(byte type) = 31;                     // 32
    void setAmplifierSwitch(boolean on) = 32;             // 33
    int[] getTriColor() = 34;                             // 35
    void setAutoWakeup(boolean on) = 37;                  // 38
    void shortMute(int ms) = 38;                          // 39
}
```

Deliberately omitted: 1, 2, 3, 4, 28 (watchdog, language, factory menu, **factory reset**).

---

## 2. Button backlight and RGB LED colour

### 2.1 Panel light (on/off)

**[code]** `SettingManager.setPanelLightState(0|1)` → `Hardware.setPanelLightState` → `NwdPowerManager.setPowerState(NODE_LED, v)`
(a sysfs LED node). It is called from `OsBackLightManager.updateHeadLights()`:

- light detection **on** (`mcu_System_setting_state & 0x8000`): LED = `isLightOn` (lit only with headlights/sidelights)
- light detection **off**: LED always `1`
- ACC off / MCU state 0 or 3: forced `0`

**[unit]** logcat (2026-08-15): `nwdapp_SettingManager: setPanelLightState=0` right after the headlights went off. The
state machine runs. Light detection is on (`0x8000` is set in `mcu_System_setting_state=34880`).

There is no binder method for it. A third-party app would call `android.os.Hardware.setPanelLightState(int)` by
reflection. **[verify]** that it works from a non-system uid; if the node is root-only the call silently does nothing.
Overriding the vendor logic is fragile: the next headlight change resets it. Easiest supported control is the
**light-detection bit** (section 3.3), which decides when the panel LED lights.

### 2.2 Colour, route A: lamp index (what the vendor UI does)

**[code]** `ThreeLampControlSetting.setCurThreeLamp(idx)` →
`android.os.Hardware.setthreeLedenable(int)` (JNI `_setthreeLedenable`).

| idx | Colour (vendor label) | | idx | Colour |
|---|---|---|---|---|
| 0 | off | | 5 | purple |
| 1 | red | | 6 | "light" (vendor name, probably cyan/light blue) **[verify]** |
| 2 | green | | 7 | white |
| 3 | blue | | 8 | "multi": cycles 1..7 |
| 4 | yellow | | | |

- idx 8 is not sent to the OS. After the call, the vendor UI broadcasts
  `com.nwd.car.setting.ACTION_NOTITY_LOOP_THREE_LAMP` with int extra `extra_three_lamp_color` (= idx). The receiver in
  `MemorySettingService` starts/stops a loop for idx ≥ 8 that calls `setthreeLedenable(1..7)` every
  `delay_loop_three_lamp_time` ms (**[unit]** `3000`; code default `15000`). idx < 8 stops it. **So for "rainbow/cycle"
  we only need to send that broadcast with extra 8; the vendor service does the cycling.**
- The choice is persisted by the vendor in `UpdateConfig.ini` key `three_lamp_value` (**[unit]** `7` = white), written
  to the SD card config, not `Settings.System`.
- ACC on: `MemorySettingService.initUserConfig` re-applies colour 7 (white) because the vendor feature switch is off.
  **Our colour will be overwritten at every ACC on** unless we re-apply it after `ACTION_MCU_ACC_ON`.
- ACC off (`ACTION_MCU_STATE_CHANGE` state 0 or 3): service sets idx 0.
- Gate: if `Settings.System can_three_led_color` is non-empty the vendor does nothing ("No operation") because the CAN box
  owns the colour. **[unit]** the key is empty/absent.

**[unit]** `FactoryConfig.ini three_lamp_setting=0`, so the vendor UI **hides** the colour page on this unit. That
only hides the page; the `Hardware` JNI call is still made at boot and logcat shows `setThreeLamp2OS 0 threeLedValue=0`
(return 0, no error). Whether a physical tri-colour LED exists on this panel is **unknown**. The `K2401` generic
board supports it but the 206 CC panel may not.

### 2.3 Colour, route B: true RGB over the MCU

`setTriColor(r,g,b)` (code 12) sends MCU frame type `0x0E`, subtype `3`, data `[r,g,b]`. The MCU would answer with the
same subtype, which the service stores as `mcu_tricolor_red/green/blue` and `getTriColor()` returns.
**[unit]** none of the `mcu_tricolor_*` keys exist in the snapshot, so the MCU never answered. Most likely this MCU
firmware has no RGB control; the vendor UI itself only uses route A. Try it once on the car (it is harmless) and
check `getTriColor()` afterwards. Do not build UI for it first.

### 2.4 Breathing LED

`Hardware.setBreathLedState(0|1)` and `setBreathLedByApp(0|1)` exist (JNI). The vendor service has reflection wrappers
but **no caller**. Semantics unknown, skip unless someone wants to probe by hand.

### 2.5 "Tie to headlights / night mode"

Night mode comes from the **headlight/ILL wire**, exposed as `Settings.System high_beam_state` (`"1"` = lights on).
Despite the name it is the sidelight/ILL input (the launcher already uses it for the night theme).
`OsBackLightManager` observes it, then:

1. sets bit 1 of `mcu_no_source_device_state` (`value & 2`)
2. broadcasts `com.nwd.ACTION_ILL_STATE_CHANGE` (byte extra `extra_ill_state`)
3. switches panel LED and brightness (3.1)

Only active while light detection is on (3.3). To tie the LED colour to night mode, re-apply the colour from our own
observer on `high_beam_state`; the vendor code does not change colour on headlights.

---

## 3. Display brightness, screen off, beep

### 3.1 Brightness (day and night)

**[code]** `OsBackLightManager`, **[unit]** values in brackets.

Raw range `[DIM..MAX]` = `key_os_min_brightness..key_os_max_brightness` = **60..255**
(`key_system_min_backlight=60`, `key_system_max_backlight=255`). The service and vendor UI work in percent 0..100:
`raw = 60 + 195 × pct / 100`; `pct = round(100 × (raw − 60) / 195)`.

| Key (`Settings.System`, int) | Meaning | Unit |
|---|---|---|
| `screen_brightness` | **raw** 60..255. This is what Android's display pipeline obeys | 255 |
| `screen_brightness_mode` | 0 manual, 1 auto. Vendor "auto" calls `Hardware.enableLSCM3232`, **which does not exist in this firmware's `Hardware` class**, so there is no ambient light sensor. Keep 0 | 0 |
| `mcu_back_light_day` | stored day brightness, percent | 100 |
| `mcu_back_light_night` | stored night brightness, percent. Code default `25` | 25 |
| `key_system_true_value_backlight` | current percent (read-only mirror) | 100 |
| `mcu_back_light_state` | 1 screen on / 0 off (read-only mirror) | 1 |

Behaviour:

- The service observes `screen_brightness`. On change it converts to percent and stores it in `mcu_back_light_day`, or
  `mcu_back_light_night` **if the headlights are on at that moment** (`onBackLightChanged`).
- When the headlights go on: new brightness = `min(current, night)`; if `current ≤ night` it uses `current/2` when
  `current < 25`, else `25`. When they go off, it restores the day value captured at the transition.
  So `mcu_back_light_night` is a **cap**, not an absolute value, and only read at the transition. **[unit]** logcat
  (21:10:20): "origin light = 25, after change light = 100".

Two ways to write:

1. **Direct, no binder (recommended).** `Settings.System.putInt(cr, "screen_brightness", raw)` takes effect through
   the stock display pipeline; the vendor observer does the bookkeeping. Needs `WRITE_SETTINGS`, which the launcher
   already has. To change the *other* mode's stored value, write `mcu_back_light_day` / `mcu_back_light_night`
   directly (percent); it is read at the next transition.
2. **Binder** `setDayBackLight(pct)` (code 18). Does the same `screen_brightness` write after clamping. Applies to the current mode
   only, the name notwithstanding. It is deferred up to 1 s if the system has not finished booting.

Percent 0 is raw 60, not black. Use the screen-off switch (3.2) for black.

Also broadcast `com.nwd.action.ACTION_SET_BRIGHTNESS` with int `extra_brightness` (percent) and optional `extra_lcd_num`;
handled by `AbsBackLightManager`, same effect as `setDayBackLight`.

### 3.2 Screen off ("black screen")

**[code]** Any of:

- Broadcast `com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH`, boolean extra `extra_backlight_switch` (true = on). Optional int
  `extra_lcd_num` (0 = main). Handled by the setting service, which forwards to
  `com.nwd.ACTION_SET_OS_BACK_LIGHT_STATE` (`extra_light_state` 0/1) and finally to `NwdManagerService`, which writes
  `/sys/kernel/nwdtest_common/lcd_bl_en`.
- Binder `setBackLightSwitch(boolean)` (code 19), same chain.

State comes back as `Settings.System mcu_back_light_state` and the broadcast
`com.nwd.action.ACTION_BACKLIGHT_SWITCH_CHANGE` (boolean `extra_backlight_switch`).

Notes:

- **This is why `ACTION_KEY_VALUE` is dangerous** (AGENTS.md gotcha): key value **58** is the vendor "screen toggle"
  key (`mMcuKeyReciever`: 58 → `setBackLightSwitch(!current)`; 66 → light-state change). Never fake it. Use the
  switch above, which is explicit rather than a toggle.
- The service re-opens the screen itself for a call, reverse, a Z-Link/360 event and "any key" (`key_any_key_open_backlight=1`).
  Our "screen off" will be undone by those. That is the intended vendor behaviour.
- `Hardware.setLcdBacklightEnable` returned `-1` in logcat. That JNI path is unsupported here. Do not use it.

### 3.3 Light detection (night-mode source) and other vendor bit switches

Most small switches live as **bits in `Settings.System mcu_System_setting_state`** and are changed with
`setSystemFeature(id, value)` (code 11). With `arm_ctrl_ic=1` the service flips the bit locally, notifies, **and** also
sends MCU frame `0x0E/1 [id,value]`.

| Feature id | Bit (mask) | Meaning | Value sent | Unit state (`34880 = 0x8840`) |
|---|---|---|---|---|
| 19 | 15 (`0x8000`) | **Light detection**: headlight wire drives night mode, panel LED and night brightness | 1 on / 0 off | **on** |
| 17 | 14 (`0x4000`) | Handbrake detection (video lock) | 1 / 0 | off |
| 42 | 13 (`0x2000`) | **Key beep** | 1 / 0 | off |
| 45 | 11 (`0x0800`) | **Reverse: lower volume instead of mute** | **inverted**: send 0 for "mute on reverse", 1 for "lower volume" | bit set → *lower volume* |
| 50 | 9 (`0x0200`) | **Reverse camera mirror (left-right)** | 1 / 0 | off |
| 22 | 2 (`0x0004`) | Power on by any key | 1 / 0 | off (not mapped locally, MCU-driven) |

Unknown set bit: `0x0040` (bit 6) is on and unexplained **[verify]**; read-modify-write is never needed because the
service owns the field, but do not write `mcu_System_setting_state` directly.

Reading the state: observe `mcu_System_setting_state` and test the masks above. Writing: always `setSystemFeature`.
A direct `Settings.System` write to the field would flip the local bit but never reach the MCU.

### 3.4 Key-press beep

**[code]** `PublicSetting.setPublicParam(PUBLIC_KEY_BEEP)` does all three:

1. `setSystemFeature(42, v)`
2. `Settings.System arm_bee_switch = v` (the gate the playback code checks; **[unit]** `0`)
3. `sendBroadcast(Intent("com.nwd.action.ACTION_BEEP_SWITCH_CHANGE"))` so the service re-reads the switch

Playing a beep: broadcast `com.nwd.action.ACTION_BEEP` (no extras). `McuAudioManager.beep` plays it only when the MCU
is on (state not 0/3), `arm_bee_switch != 0`, and at least 250 ms since the last one; then MCU frame (`requestBeep`) +
`dspBeep(0)`.
`android.os.Hardware.beep()` (JNI) exists and is ungated, but has no reason to be used.

**No tone or volume control exists.** `mcu_max_bee` is a key name only; there is no setter. It is a fixed MCU beep.
The vendor UI sends the beep request (`KernelUtils.requestBee`) after any settings change: our UI could do the same
on slider release.

---

## 4. Audio

### 4.1 `setAudioParam(type, value)` / `getAudioParam(type)`

Types (`SettingConstant.AudioType`, **[code]**). Ranges from the keys the service writes at boot
(**[unit]** `mcu_max_volume=40`, `mcu_max_balance_fader=14`, `mcu_max_treble_tenor_bass_volume=14`).

| Type | Meaning | Range | Mirror key | Unit |
|---|---|---|---|---|
| 14 | System volume | 0..40 | `mcu_system_volume` | 9 |
| 0 | Treble | 0..14, **7 = flat** | `mcu_treble` | 7 |
| 1 | Mid (tenor) | 0..14, 7 flat | `mcu_tenor` | 7 |
| 2 | Bass | 0..14, 7 flat | `mcu_bass` | 12 |
| 5 | EQ preset | **0..5** on this unit (see below) | `mcu_eq` | 0 |
| 7 | "Heavy bass" (sub-bass boost) **[verify]** | 0..14 | `mcu_heavy_bass` | 0 |
| 12 | Fader | 0..14, 7 centre | `mcu_fader` | 7 |
| 13 | Balance | 0..14, 7 centre | `mcu_balance` | 7 |
| 17 | Loudness ("equal") | 0/1 (code constant `STATE_EQUAL = 2`) **[verify]** | `mcu_state_equal` | 0 |
| 15 / 16 | Nav (GPS) / Bluetooth volume | 0..40 | `mcu_gps_volume` / `mcu_bt_volume` | n/a / 22 |
| 18..25 | MCU DSP (TruBass, SRS, ...) | n/a | `mcu_dsp_*` | all 0, no such DSP on this unit |

EQ preset ids: 0 custom, 1 standard, 2 pop, 3 rock, 4 classical, 5 jazz. The enum also lists 6 dance, 7 movie, 8 hall,
but the ARM path's `ASP_EQ` table has **6 rows**; sending 6..8 would index out of range. **Offer 0..5 only.**
Presets set treble/mid/bass to (7,7,7), (5,11,5), (11,6,11), (10,6,5), (9,5,8) for 1..5. Any direct change to
treble/mid/bass flips the preset to 0 (custom).

Fader and balance: direction (which end is front/left) is not stated in the code **[verify]**. The vendor UI's reset
sets both to `max/2 = 7`.

Direct-observe: the service also publishes `mcu_*` after every change, so the slider can render from `Settings.System`.

### 4.2 Navigation volume mix

- `setGPSPromptVolumeWay(way)` (14): `1` = mix (media is ducked under the prompt, **default**), `2` = other/pause.
  Mirror: `mcu_other_setting_gps_setting_type` (**[unit]** `1`).
- `setMixedRatio(r)` (17): `0..10`. Mirror: `mcu_other_setting_volume_mix` (**[unit]** `5`, also the reset value).
  On this unit's OS path `OsSystemVolumeManager.mixingScaleTransformVolume` maps it to the media level kept during a prompt:

  | ratio | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 |
  |---|---|---|---|---|---|---|---|---|---|---|---|
  | level | 0 | 1 | 1 | 2 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |

  Higher ratio = media stays louder under the prompt. **[verify]** direction by ear.
- `nwd_navi_vol`, `nwd_media_mix_navi_vol`: only used by the `arm_ctrl_dsp=1` path. Inert here.

On this unit both calls also write the `Settings.System` mirror locally (`isArmControlVolume`), so the UI can read them back immediately.

### 4.3 Startup volume cap

`setDefaultVolume(v)` (13), `v` in 0..40. Mirror `mcu_other_setting_default_volume` (**[unit]** `10`).
At boot (`OsSystemVolumeManager.setDefaultSystemVolume`): `if (savedVolume >= default && default != 0) volume = default`,
so it is a **cap** (a lower saved volume is kept), not a fixed start. If the unit is not in "resume volume" mode the
volume is set to `default` outright. A value of 0 disables the cap. The vendor service also clamps `v` to 0..40
when the MCU reports it.

### 4.4 Source gains

`setGainParam(source, gain)` / `getGainParam(source)`; sources: 1 GPS, 2 Bluetooth, 3 DVD, 4 TV, 5 iPod, 6 AUX,
7 radio, 8 CDC, 9 MP5, 10 AUX2, 11 CAN-USB. Range not found **[verify]**; mirror keys `mcu_gain_*` are **absent** from
the snapshot, so this MCU may not implement per-source gain. Not a Settings candidate until probed.

### 4.5 10-band EQ, amplifier, other

- `setDspAudio(type, value)` (31) / `getDspAudio(type)` (32): types **11..20 = 32, 64, 125, 250, 500 Hz, 1, 2, 4, 8, 16 kHz**
  (vendor UI mapping). Mirror keys `dsp_eq_32hz ... dsp_eq_16Khz`. **[unit]** `6 6 6 5 3 3 3 3 3 3`, which implies the scale is
  centred on **3** (all presets use 1..6, "standard" is all 3). Treat the range as 0..6 until the maximum is read from
  a unit. **[verify]** On the data-through path a change forces `mcu_eq` to 0 (custom).
- `setAmplifierSwitch(bool)` (33): external amplifier relay. Mirror `mcu_amplifier_switch`; **[unit]** `car_amp_state=1`,
  `amplifer_control_default_value=on`. Wrong guess = silent car; surface it only as an "Amplifier" switch with
  confirmation and never auto-toggle it.
- `setMute(bool)` (10) and `shortMute(ms)` (39). `mcu_mute_state` mirrors it.

---

## 5. Reverse camera and car behaviour

### 5.1 Switches that exist and work

| Setting | Where | Value | Unit |
|---|---|---|---|
| Mirror left-right | `setSystemFeature(50, v)` | 1 mirrored. Bit `0x0200` read by `BackcarManager` at every reverse | 0 |
| Mirror up-down | `Settings.System backcar_ud_mirror` | 0/1. Read by `BackcarManager` each reverse | 0 |
| Front-view mirror | `Settings.System key_nwd_frontview_mirroring` | 0/1 | n/a |
| Mute vs lower volume on reverse | `setSystemFeature(45, v)` | **send 0 = full mute (amp mute), 1 = cap volume at 10 during reverse then restore.** Inverted compared with the vendor label | bit set → lower volume |
| Camera stays after reverse ends (seconds) | `Settings.System backcar_delay_exit_time` | int seconds; `0` = leave immediately | 5 |
| Auto-switch to front view | `Settings.System backcar_auto_switch_front` | string `"0"` off, `"1"` on, `"2"` default/feature-gated | `2` |
| Video format | `Settings.System backcar_fmt_mode` | 1 default | 1 |
| Camera input | `camera_ccd`, `camera_ccd_front`, `camera_rightview`, `camera_tv` | video input ids; do not change | 5, 2, 1, 0 |

Our launcher has its own `ReverseCamera`/`ReversePill`; the vendor `com.nwd.backcar` activity still starts first on
reverse, so these keys matter for the vendor camera pipeline we reuse. Anything about drawing lines or overlays belongs
to our own prefs, not the vendor keys.

### 5.2 Guidelines: not controllable from here

`factory_backcar_assist_line_switch` and `factory_backcar_track_switch` (**[unit]** both `1`, written by the factory
app) are read by the CAN app. The 206 sends no steering angle, so lines are static
(`backcar_can_control=1`, `can_track_line_reverse=0`). `CarSet_BackLine` / `CarSet_BackTrack` are written by the vendor
Settings UI but **no reader exists** in the decompiled backcar or CAN code **[verify]**. Do not wire guidelines to
vendor keys; keep guideline options in the launcher's own preferences.

### 5.3 ACC and sleep

- **No ACC sleep-delay setting is exposed.** The only knobs are a read-only boot property `ro.boot.AccBlDelay`
  (**[unit]** `0`; ×100 ms delay before the backlight opens after ACC on) and vendor config `key_delay_open_backlight`.
  `sys.nwd.sleep.state` (`wakeup`/`sleep`) is a status property.
- `setAutoWakeup(bool)` (38) / property `persist.nwd.autowakeup` (`enable|disable|none`) is a separate "auto wake up"
  feature, **[verify]** what it does before offering it.
- **Actionable:** `Settings.System key_acc_on_app` (string package, app the kernel starts at ACC on, read by
  `SourceMgr`; empty = vendor default from config) and `arm_auto_start_navi_when_acc_on` (0/1).
  Our launcher is already home; use these only to choose which *app* opens at ACC on.
- Broadcasts the launcher already handles: `com.nwd.action.ACTION_MCU_ACC_ON/OFF`.

### 5.4 CAN box and steering wheel

- **CAN-box settings: none for this car.** `peugeot_206to307/simple` only receives frame types `0x01`, `0x20`, `0x30`
  (see `docs/can-api.md`); there is no sender or setting command. Vendor menu entries in `can_head_menu_name_key`
  (trip, amp, TPMS, ...) are generic and have no effect on this handler.
- **Steering wheel:** stalk mapping is the CAN app's `swc_map_db.xml` (`docs/can-api.md`, `StalkKeys`). The vendor
  `setSystemFeature(4/5)` "study begin/end" is for MCU-wired wheels (`arm_ctrl_fxp=0`) and not relevant.
- `mcu_steering_wheel_state` / `mcu_steering_wheel_state_ex` are read-only status.

---

## 6. Blueprint for `SettingsSheetView`

Nothing below has been implemented. New files only; reuse the existing card/row classes (`ToggleRow`, `SliderView`,
`SysRow`, `Btn`) from `SettingsSheetView`.

### 6.1 `HeadUnit.java` (facade, package `dev.hizpo.launcher`)

```java
final class HeadUnit {
    // reads: Settings.System only, safe on any thread, never throws
    static int backlightDay(Context c);        // mcu_back_light_day, default 100
    static int backlightNight(Context c);      // mcu_back_light_night, default 25
    static boolean nightNow(Context c);        // "1".equals(high_beam_state) && lightDetectionOn
    static boolean lightDetection(Context c);  // (mcu_System_setting_state & 0x8000) != 0
    static boolean keyBeep(Context c);         // (state & 0x2000) != 0
    static boolean reverseMirror(Context c);   // (state & 0x0200) != 0
    static boolean reverseMute(Context c);     // (state & 0x0800) == 0   (inverted)
    // writes: all asynchronous (executor thread), all report success to a callback on the main thread
    static void setBrightnessPercent(Context c, int pct);   // screen_brightness = 60 + 195*pct/100
    static void setNightCap(Context c, int pct);            // mcu_back_light_night
    static void setScreenOn(Context c, boolean on);         // broadcast ACTION_SET_BACKLIGHT_SWITCH
    static void setFeature(int id, int value);              // binder code 11
    static void setAudio(int type, int value);              // binder code 6
    static void setDsp(int band, int value);                // binder code 31 (11..20)
}
```

Binder client rules:

- One `ServiceConnection` bound lazily on first write, `BIND_AUTO_CREATE`, kept for the process lifetime, rebound on
  `onServiceDisconnected`. **Never bind or transact on the main thread**: a hung vendor process would ANR the launcher.
  Use a single background executor and queue at most one pending value per key (sliders send many).
- Debounce slider writes (about 100 ms) and send the final value on release.
- On any `RemoteException`, `SecurityException` or a missing service: do nothing visible, leave the row at its read-back
  value (project rule: fail safe, never show a state we are not sure of). After a write, re-read the mirror key and
  show *that*, not the value we sent.
- Use `Settings.System.putInt` only where this doc says "direct" (brightness keys, `backcar_*`).

### 6.2 New card "Head unit" (or split in two)

Order follows the likely usage; each row names its control and unit key.

1. **Display**: brightness slider (day), brightness slider (night cap), "Screen off" button.
   Hint text when night is active: "Editing night brightness" and bind the main slider to `mcu_back_light_night`.
2. **Sound**: volume cap slider (`setDefaultVolume`), nav mix toggle + ratio, balance / fader, bass / mid / treble,
   EQ preset chips (0..5), loudness toggle; "10-band EQ" can be a second pass.
3. **Reverse**: mirror L-R, mirror U-D, mute vs lower volume, exit delay stepper (0, 3, 5, 10 s).
4. **Button lights**: only after the on-car probe in 6.4 succeeds. A colour-chip row (1..7) + "Cycle" (8) + "Off" (0).
5. **Car**: key beep, light detection (night source).

Slider and chip bounds come from the tables in section 4. Never offer the rows marked **[verify]** until verified.

### 6.3 Observers

Register one `ContentObserver` on `Settings.System` for the key set in section 7; refresh the card on change (this
catches changes made from steering-wheel keys, the vendor UI or MCU responses). Unregister in `onDetachedFromWindow`.

### 6.4 On-car verification checklist (implementer, one short session)

Follow AGENTS.md: no concurrent installs, reset overrides at the end, finish with `dev.hizpo.launcher/.HomeActivity`
foreground, keep ignition time short.

1. Brightness: `settings put system screen_brightness 120`, then confirm `mcu_back_light_day` becomes 31 and the panel dims.
   Restore to 255.
2. Screen off/on via the broadcast (do **not** use `ACTION_KEY_VALUE`). Run it from the launcher, not from `adb`, or have
   a touch ready to wake: `am broadcast -a com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH --ez extra_backlight_switch false`
   then `... true`. The service re-opens the screen on touch.
3. Bind the service from the launcher and call `getAudioParam(14)`; it must equal `mcu_system_volume`. This also proves
   there is no permission wall.
4. `setSystemFeature(42,1)` and check `mcu_System_setting_state` gains `0x2000`; then broadcast `ACTION_BEEP` and listen.
   Restore to 0.
5. Button LED: reflection call `Hardware.setthreeLedenable(1)` .. `(7)`, `(0)`. If nothing lights, the panel has no RGB LED and
   row 4 never ships. Try `setTriColor(255,0,0)` and read `getTriColor()`.
6. Fader/balance direction, EQ range, loudness values, mix ratio direction: by ear, sweep and record.

---

## 7. `Settings.System` mirror keys (read side)

Values are from the snapshot **[unit]**; ints unless noted.

| Area | Keys |
|---|---|
| Brightness | `screen_brightness` 255, `screen_brightness_mode` 0, `mcu_back_light_day` 100, `mcu_back_light_night` 25, `mcu_back_light_max` 100, `mcu_back_light_state` 1, `key_system_true_value_backlight` 100, `key_system_min_backlight` 60, `key_system_max_backlight` 255 |
| Night / lights | `high_beam_state` (string `"0"/"1"`), `mcu_no_source_device_state` (bit 1 = lights on), `mcu_System_setting_state` 34880 |
| Beep | `arm_bee_switch` 0 (and state bit `0x2000`) |
| Volume | `mcu_system_volume` 9, `mcu_max_volume` 40, `mcu_other_setting_default_volume` 10, `mcu_bt_volume` 22, `mcu_mute_state` 0, `volume_music` 15 (Android stream) |
| Tone | `mcu_treble` 7, `mcu_tenor` 7, `mcu_bass` 12, `mcu_heavy_bass` 0, `mcu_eq` 0, `mcu_state_equal` 0, `mcu_balance` 7, `mcu_fader` 7, `mcu_max_balance_fader` 14, `mcu_max_treble_tenor_bass_volume` 14 |
| 10-band EQ | `dsp_eq_32hz` 6, `dsp_eq_64hz` 6, `dsp_eq_125hz` 6, `dsp_eq_250hz` 5, `dsp_eq_500hz` 3, `dsp_eq_1khz` 3, `dsp_eq_2Khz` 3, `dsp_eq_4Khz` 3, `dsp_eq_8Khz` 3, `dsp_eq_16Khz` 3 |
| Nav mix | `mcu_other_setting_gps_setting_type` 1, `mcu_other_setting_volume_mix` 5 |
| Amp | `car_amp_state` 1, `amplifer_control_default_value` `on`, `mcu_amplifier_switch` (absent) |
| Reverse | `mcu_backcar_state`, `backcar_ud_mirror` 0, `backcar_delay_exit_time` 5, `backcar_auto_switch_front` 2, `backcar_fmt_mode` 1, `backcar_screen_width` -1, `backcar_show_loading` 0, `key_nwd_frontview_mirroring` (absent) |
| Car | `mcu_hand_break`, `can_door_show_state`, `car_config_door_not_show` (already set to 1, see memory) |
| Panel colour | `can_three_led_color` (absent = vendor allowed to drive), `mcu_tricolor_red/green/blue` (**absent**) |
| ACC | `key_acc_on_app` (absent = default), `arm_auto_start_navi_when_acc_on` (absent), `key_any_key_open_backlight` 1 |

Privacy note for anyone reusing `dump/device/settings.txt`: it contains the hotspot SSID and password
(`wifi_name`, `wifi_password`) and a phone number (`key_call_num`). They are deliberately not copied here.

---

## 8. Negative results (so nobody searches twice)

- **Arbitrary RGB for button lights:** only the 8-index lamp (2.2) and an MCU `setTriColor` that this MCU appears not to answer (2.3).
- **ACC-off / sleep delay:** not configurable at runtime (5.3).
- **Beep tone or loudness:** none (3.4).
- **CAN-box write commands for the 206:** the handler has no sender; `doCheckSumAndWriteData2Uart4CanBox` is raw
  and not safe to experiment with (see `docs/can-api.md`).
- **Ambient-light auto brightness:** the `Hardware.enableLSCM3232` the vendor calls is absent here. Keep `screen_brightness_mode = 0`.
- **DSP loudness / heavy-bass cutoff / DC bass (`dsp_*` ids 21..32):** belong to a different DSP generation. Their
  mirror keys are absent on this unit, so the calls would do nothing visible.
- **Per-source gain:** methods exist, mirrors absent, unproven (4.4).

## 9. Risks and things to keep out of the UI

- `requestOSFactoryReset` (28), `setWatchDogSwtich`, `setBackStageManageFunction`, `setLanguageIndex`: never expose.
- Do not write `mcu_System_setting_state`, `factory_*`, `can_*`, `camera_*` or `video_signal_*` directly.
- Fading, muting or EQ changes while the unit is reversing: the service ignores `setMute` during reverse and swaps
  volume itself; do not fight it.
- Brightness writes while the unit is waking can be dropped (the service queues them up to 15 s after boot). Re-read
  and re-apply once after ACC on instead of assuming success.
- All values above come from vendor firmware `V3.6-FF01-20250423` / app `4.2.1`. A vendor OTA could renumber
  transaction codes; add one startup sanity probe (`getAudioParam(14)` equals `mcu_system_volume`) and disable the card if it fails.

## 10. Source index

| Topic | File (under `dump/src/`) |
|---|---|
| Binder stub and codes | `com.nwd.setting.service/sources/com/nwd/setting/service/SettingFeature.java` |
| All method implementations | `.../setting/service/SettingManager.java` (`setSystemFeature` ~3919, `setDayBackLight` 3713, `setMixedRatio` 3876, `setDefaultVolume` 3718, `setTriColor` 4008) |
| Backlight, night logic | `.../setting/service/backlight/AbsBackLightManager.java`, `OsBackLightManager.java` |
| Audio param paths, beep | `.../setting/service/audio/McuAudioManager.java`, `OsSystemVolumeManager.java` |
| MCU frames (type 0x0E) | `.../setting/service/protocal/SettingProtocalUtil.java` |
| Tri-colour lamp loop | `.../setting/service/other/MemorySettingService.java` (`setThreeLamp2OS`), `ltj/.../ThreeLampController.java`, `com.nwd.car.setting-ui/.../ThreeLampControlSetting.java` |
| Vendor UI behaviour per screen | `com.nwd.car.setting-ui/sources/com/visualframe/carsetting/` (`BackLightSetting`, `PublicSetting`, `AudioSetting`, `AudioStageSetting`, `NavigationSetting`) |
| Key names | `kernel/sources/com/nwd/kernel/source/SettingTableKey.java`, `kernel/utils/KernelConstant.java` |
| Reverse camera | `backcar/sources/com/nwd/backcar/BackcarManager.java`, `.../factory/BackcarSettingUtil.java` |
| Screen on/off in the framework | `services/sources/com/android/server/NwdManagerService.java` |
| Hardware JNI class | `android.os.Hardware` (decompiled from `dump/apk/framework.jar`) |
| Unit config | `dump/device/settings.txt`, `dump/device/nwdappconfig/app/{UartConfig,UpdateConfig,FactoryConfig}.ini` |
