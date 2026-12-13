<img src="assets/icon.svg" width="64" height="64" alt="">

# better-hizpo-launcher

Reverse engineering a Hizpo (NWD K2401, Android 10) head unit and its CAN box link to a
Peugeot 206 CC. API notes: [docs/can-api.md](docs/can-api.md).

## Drive recorder

Records raw CAN frames, head unit events, GPS and the vendor service's callbacks to one
file per session. It only listens.

    cd recorder && ./gradlew testDebugUnitTest assembleDebug && cd ..
    tools/recorder.sh install   # head unit powered and on the same Wi-Fi
    tools/recorder.sh pull      # afterwards; files land in dump/drives/

Recordings contain GPS positions, so `dump/` is not in git.

## 206 Home (launcher)

A home screen with a live 3D 206 CC: doors, boot, bonnet, lights and reverse follow the car.
The whole screen is native Android views drawn on a canvas (no WebView, no JS): the rail, the
bento cards, and the radio, music, videos, settings and apps panels, plus the cinema player, the
call window and the volume dial. `Theme.java` holds the day and night palettes, `Ui.java` the
fonts, easings and animation helpers, and `HomeActivity.java` ties it together. Icons are vector
drawables made by `tools/gen_icons.py`.

    cd launcher && ./gradlew assembleDebug && cd ..
    tools/launcher.sh install    # then `default`, or `restore` to undo

The car is `launcher/app/src/main/assets/model/peugeot_206cc_lite.glb` (gitignored due to model
licensing — provide your own `.glb` locally before building), drawn natively by `CarStageView.java` (Filament);
`assets/ghost.png` is the placeholder shown while it loads. Its doors, bonnet, boot and lamps are
driven from the car's data.
A now playing card appears when an app on the unit reports a track (`NowPlaying.java`); whether
Android Auto does so is untested.
During a Bluetooth hands free call `CallOverlay.java` shows `CallView.java` in place of the stock
floating window (minimised: a card on the home screen, a small bar elsewhere) (`tools/launcher.sh default`
switches that off); Android Auto calls are left to Android Auto.
After dropping in a new model export, run `tools/optimize_glb.py` on it, copy the result to
`dump/model/peugeot_206cc_lite.orig.glb` and make the lite model from it with `tools/simplify_glb.py`.

Filament's shaders are in `launcher/materials` (`tools/materials.sh` compiles them). The frame rate
is limited by filling pixels, not by draw calls, so the shaders do their own much simpler lighting
(`car.glsl`, which holds the light and exposure values), the model is kept to about 42,000 triangles
and the car is drawn at full resolution, with 4x anti-aliasing done by its surface (Filament's own
costs twice as much). `tools/bench.sh` measures the frame rate of a moving car on the unit.
Building needs `ANDROID_HOME` or `launcher/local.properties`.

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
