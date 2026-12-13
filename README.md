<img src="assets/icon.svg" width="64" height="64" alt="">

# better-hizpo-launcher

A custom 3D car launcher and native wireless Android Auto receiver for Hizpo (NWD K2401,
Android 10) head units and their CAN box interface. Stock Z-Link is replaced with our own
`aa-receiver` module. CAN API notes: [docs/can-api.md](docs/can-api.md).

## Features

- **Live 3D car stage (60 fps):** Filament-rendered 3D car model driven in real time by CAN bus
  data (doors, boot, bonnet, headlights, indicators, brake/reverse lights, wheel spin, and custom
  license plate), with day/night themes and `ksmd` tuning.
- **Wireless Android Auto (`aa-receiver`, replacing Z-Link):** Native wireless AA receiver
  (`dev.hizpo.aa`) handling Bluetooth/SoftAP bootstrap, video projection, audio/mic, and streaming
  turn-by-turn metadata (`NavFeed`) to the launcher.
- **Offline 3D driving map & guidance walls:** Renders cached OpenStreetMap vector tiles around
  the car and places glowing chevron guidance walls and junction guards when GPS, map geometry,
  and Android Auto's next-turn metadata agree.
- **FM Radio, Music & Cinema:** Native FM radio with RDS station logos and track detection, local
  music & video players, live audio FFT visualizer, and `NowPlaying` media card.
- **Split-screen reverse camera & call overlay:** Replaces the stock full-screen reverse camera,
  floating call window, and volume popup; supports steering-wheel / stalk-button takeover directly
  from CAN frames.
- **Trip computer:** Live estimated range, average fuel consumption, average speed, and trip
  distance.

## Installation

### Prerequisites

- **Android SDK:** set `ANDROID_HOME` (or `sdk.dir=...` in `launcher/local.properties`,
  `aa-receiver/local.properties`, and `recorder/local.properties`).
- **Head unit over ADB:** connect the head unit to the same Wi-Fi with root ADB enabled. Scripts
  default to `192.168.1.143:5555` — override with `HEAD_UNIT=<ip>` (`launcher.sh`, `recorder.sh`)
  and `ADB_DEVICE=<ip>:5555` (`aa-receiver.sh`).
- **3D car model:** place your `.glb` in `launcher/app/src/main/assets/model/` (e.g., `car.glb`;
  see [Using your own car model](#using-your-own-car-model)).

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
> before driving offline (see [docs/navigation-map.md](docs/navigation-map.md)).

## Home Launcher

The whole interface is native Android views drawn on a canvas (no WebView, no JS): the rail, the
bento cards, and the radio, music, videos, settings and apps panels, plus the cinema player, the
call window and the volume dial. `Theme.java` holds the day and night palettes, `Ui.java` the
fonts, easings and animation helpers, and `HomeActivity.java` ties it together. Icons are vector
drawables made by `tools/gen_icons.py`.

### Using your own car model

The launcher automatically loads the `.glb` in `launcher/app/src/main/assets/model/` (e.g.,
`car.glb`, gitignored due to model licensing — provide your own `.glb` locally before building).
`launcher/app/src/main/assets/ghost.png` is the silhouette placeholder shown while the model loads
— replace it with a matching silhouette of your car model.

1. **Optimize textures:** Run `python3 tools/optimize_glb.py your_car.glb` (needs `Pillow`) to
   shrink textures over 1024 px and deduplicate embedded images.
2. **Simplify geometry (recommended for 60 fps):** Keep the model around ~42,000 triangles. You
   can run `python3 tools/simplify_glb.py your_car.glb launcher/app/src/main/assets/model/car.glb`
   (needs `numpy` and `meshoptimizer`).
3. **Rigging & material names (optional — missing ones are skipped):**
   - **Wheels:** nodes named `wheel_FL`, `wheel_FR`, `wheel_RL`, `wheel_RR`
   - **Animations:** clips named `open_door_left`, `open_door_right`, `open_bonnet`, `open_boot`
     (and optionally `window_left`, `window_right`, `quarter_left`, `quarter_right`, `roof`)
   - **Lamps & plate:** materials named `light_head`, `light_tail`, `light_brake`,
     `light_reverse`, `light_fog_front`, `light_fog_rear`, `light_indicator_left`,
     `light_indicator_right`, and `number_plate`

### Wireless Android Auto (`aa-receiver`, replacing Z-Link)

Stock Z-Link (`com.zjinnova.zlink`) is replaced by `aa-receiver/` (`dev.hizpo.aa`), which implements
wireless Android Auto directly on the unit (Bluetooth/SoftAP bootstrap, TLS/protocol framing, H.264
video projection, audio/mic, and `IAaReceiver` / `IAaCallback` AIDL IPC with the launcher).
During a Bluetooth hands-free call `CallOverlay.java` shows `CallView.java` in place of the stock
floating window (minimised: a card on the home screen, a small bar elsewhere); Android Auto calls
are handled by Android Auto.

### Driving view map and guidance walls

The driving view draws the real roads around the car (OpenStreetMap vector tiles, cached for offline use) and, while
Android Auto navigates, a glowing chevron wall at the turn or roundabout exit it asks for, only when the map, GPS and
Android Auto's distance, side and road name all agree. Android Auto itself only sends the next maneuver and the distance
to it, no geometry. `tools/map_prefetch.py` loads tiles for places the unit has not been online in (it has no internet
in the car). See [docs/navigation-map.md](docs/navigation-map.md).

### Shaders & performance

Filament's shaders are in `launcher/materials` (`tools/materials.sh` compiles them). The frame rate
is limited by filling pixels, not by draw calls, so the shaders do their own much simpler lighting
(`car.glsl`, which holds the light and exposure values) and the car is drawn at full resolution,
with 4x anti-aliasing done by its surface (Filament's own costs twice as much). `tools/bench.sh`
measures the frame rate of a moving car on the unit.

### Debug hook

A debuggable build accepts extras on the launch intent, to show any screen or state without the car:

    adb shell am start -n dev.hizpo.launcher/.HomeActivity \
      --es view radio \
      --es event "lights=1;;reverse=1" \
      --es call "'active:Alex:5550100:75:mf'" \
      --es volume 14:23:40:0

`view` is home, radio, music, video, settings, apps or cinema; `call` takes `off` to clear and the
flags m (muted), p (phone), f (folded), n (night). `map 1`, `nav`, `gps` and `sim` (a moving fake GPS) show the
map and the guidance wall without the car, see [docs/navigation-map.md](docs/navigation-map.md). On a real unit,
avoid long pressing a radio preset: it overwrites the saved station.

## Drive recorder (diagnostics)

Records raw CAN frames, head unit events, GPS and the vendor service's callbacks to one
file per session. It only listens.

    cd recorder && ./gradlew testDebugUnitTest assembleDebug && cd ..
    tools/recorder.sh install   # head unit powered and on the same Wi-Fi
    tools/recorder.sh pull      # afterwards; files land in dump/drives/

Recordings contain GPS positions, so `dump/` is not in git.

## Open questions

- Handbrake, and what status frame bytes 11-12 mean (see [docs/can-api.md](docs/can-api.md)).
