<img src="assets/icon.svg" width="64" height="64" alt="">

# better-hizpo-launcher

A custom launcher, drive recorder, and wireless Android Auto receiver for Hizpo (NWD K2401,
Android 10) head units and their CAN box interface. API notes: [docs/can-api.md](docs/can-api.md).

## Installation

### Prerequisites

- **Android SDK:** set `ANDROID_HOME` (or `sdk.dir=...` in `launcher/local.properties`,
  `aa-receiver/local.properties`, and `recorder/local.properties`).
- **Head unit over ADB:** connect the head unit to the same Wi-Fi with root ADB enabled. Scripts
  default to `192.168.1.143:5555` — override with `HEAD_UNIT=<ip>` (`launcher.sh`, `recorder.sh`)
  and `ADB_DEVICE=<ip>:5555` (`aa-receiver.sh`).
- **3D car model:** place your `.glb` at `launcher/app/src/main/assets/model/peugeot_206cc_lite.glb`
  (see [Using your own car model](#using-your-own-car-model)).

### 1. Whitelist packages on the unit (first time only)

NWD firmware kills background apps and pauses audio unless they are in `/data/nwdappconfig/app/`:

    tools/aa-receiver.sh whitelist

### 2. Build & install the Android Auto receiver (`aa-receiver`)

Replaces Z-Link with our native wireless Android Auto receiver (`dev.hizpo.aa`):

    cd aa-receiver && ./gradlew assembleDebug && cd ..
    tools/aa-receiver.sh install
    tools/aa-receiver.sh enable     # disables Z-Link and starts AaService (`restore-zlink` to undo)

### 3. Build & install the launcher

    cd launcher && ./gradlew assembleDebug && cd ..
    tools/launcher.sh install       # installs, grants permissions/appops, compiles AOT, stops ksmd
    tools/launcher.sh default       # sets default home, disables stock popups, takes over stalk keys (`restore` to undo)

### 4. Reboot

Restart the head unit so the NWD whitelist and stalk-button changes take effect.

> **Optional — Offline maps:** run `tools/map_prefetch.py` to pre-cache OpenStreetMap vector tiles
> before driving offline (see `docs/navigation-map.md`).

## Drive recorder

Records raw CAN frames, head unit events, GPS and the vendor service's callbacks to one
file per session. It only listens.

    cd recorder && ./gradlew testDebugUnitTest assembleDebug && cd ..
    tools/recorder.sh install   # head unit powered and on the same Wi-Fi
    tools/recorder.sh pull      # afterwards; files land in dump/drives/

Recordings contain GPS positions, so `dump/` is not in git.

## Home Launcher

A home screen with a live 3D car model: doors, boot, bonnet, lights and reverse follow the car.
The whole screen is native Android views drawn on a canvas (no WebView, no JS): the rail, the
bento cards, and the radio, music, videos, settings and apps panels, plus the cinema player, the
call window and the volume dial. `Theme.java` holds the day and night palettes, `Ui.java` the
fonts, easings and animation helpers, and `HomeActivity.java` ties it together. Icons are vector
drawables made by `tools/gen_icons.py`.

    cd launcher && ./gradlew assembleDebug && cd ..
    tools/launcher.sh install    # then `default`, or `restore` to undo

### Using your own car model

The launcher loads `launcher/app/src/main/assets/model/peugeot_206cc_lite.glb` (gitignored due to
model licensing — provide your own `.glb` locally before building, or change the path in
`CarStageView.java`). `launcher/app/src/main/assets/ghost.png` is the silhouette placeholder shown
while the model loads — replace it with a matching silhouette of your car model.

1. **Optimize textures:** Run `python3 tools/optimize_glb.py your_car.glb` (needs `Pillow`) to
   shrink textures over 1024 px and deduplicate embedded images.
2. **Simplify geometry (recommended for 60 fps):** Keep the model around ~42,000 triangles. You
   can copy the optimized export to `dump/model/peugeot_206cc_lite.orig.glb` and run
   `python3 tools/simplify_glb.py` (needs `numpy` and `meshoptimizer`).
3. **Rigging & material names (optional — missing ones are skipped):**
   - **Wheels:** nodes named `wheel_FL`, `wheel_FR`, `wheel_RL`, `wheel_RR`
   - **Animations:** clips named `open_door_left`, `open_door_right`, `open_bonnet`, `open_boot`
     (and optionally `window_left`, `window_right`, `quarter_left`, `quarter_right`, `roof`)
   - **Lamps & plate:** materials named `light_head`, `light_tail`, `light_brake`,
     `light_reverse`, `light_fog_front`, `light_fog_rear`, `light_indicator_left`,
     `light_indicator_right`, and `number_plate`

A now playing card appears when an app on the unit reports a track (`NowPlaying.java`); whether
Android Auto does so is untested.
During a Bluetooth hands free call `CallOverlay.java` shows `CallView.java` in place of the stock
floating window (minimised: a card on the home screen, a small bar elsewhere) (`tools/launcher.sh default`
switches that off); Android Auto calls are left to Android Auto.

Filament's shaders are in `launcher/materials` (`tools/materials.sh` compiles them). The frame rate
is limited by filling pixels, not by draw calls, so the shaders do their own much simpler lighting
(`car.glsl`, which holds the light and exposure values) and the car is drawn at full resolution,
with 4x anti-aliasing done by its surface (Filament's own costs twice as much). `tools/bench.sh`
measures the frame rate of a moving car on the unit. Building needs `ANDROID_HOME` or
`launcher/local.properties`.

### Driving view map and guidance walls

The driving view draws the real roads around the car (OpenStreetMap vector tiles, cached for offline use) and, while
Android Auto navigates, a glowing chevron wall at the turn or roundabout exit it asks for, only when the map, GPS and
Android Auto's distance, side and road name all agree. Android Auto itself only sends the next maneuver and the distance
to it, no geometry. `tools/map_prefetch.py` loads tiles for places the unit has not been online in (it has no internet
in the car). See `docs/navigation-map.md`.

### Debug hook

A debuggable build accepts extras on the launch intent, to show any screen or state without the car:

    adb shell am start -n dev.hizpo.launcher/.HomeActivity \
      --es view radio \
      --es event "lights=1;;reverse=1" \
      --es call "'active:Alex:5550100:75:mf'" \
      --es volume 14:23:40:0

`view` is home, radio, music, video, settings, apps or cinema; `call` takes `off` to clear and the
flags m (muted), p (phone), f (folded), n (night). `map 1`, `nav`, `gps` and `sim` (a moving fake GPS) show the
map and the guidance wall without the car, see `docs/navigation-map.md`. On a real unit, avoid long pressing a radio
preset: it overwrites the saved station.

## Open questions

- Handbrake, and what status frame bytes 11-12 mean (see docs/can-api.md).
