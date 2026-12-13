# 3D Music Visualizer — Architectural Critique & Redesign

**Target:** Peugeot 206 Showcase Stage (`CarStageView` / Filament 1.70.0) on Allwinner Android 10 head unit (`1024×600`, PowerVR GE8300, locked 60 fps, zero per-frame allocations).  
**Scope:** Critique of the current implementation (`MusicVisualizerAudio.java`, `MusicVisualizerLayer.java`, `HomeActivity.java`, `fx_unlit.mat`) and concrete blueprint for a true audio-reactive, 3D-choreographed long-exposure light-painting visualizer with speech/talk-radio awareness and Settings controls.

---

## 1. Why the Current Visualizer Felt Underwhelming (Root Causes)

Live testing on the head unit surfaced three clear complaints: *not moving to the music enough*, *not moving in and out of the scene / around the car*, and *weird behavior during talk radio*. Every one of these traces directly to concrete defects in the current code:

### 1.1 Audio Pipeline Is Silently Starved (100% Fake Loop on Device)
- `MusicVisualizerAudio.initVisualizer()` gates `new Visualizer(0)` on `Manifest.permission.RECORD_AUDIO` being granted.
- **Permission gap:** `tools/launcher.sh` grants `READ_LOGS`, `ACCESS_FINE_LOCATION`, `READ_EXTERNAL_STORAGE`, and `CAMERA` — **never `RECORD_AUDIO`**. `HomeActivity.java` also omits `RECORD_AUDIO` from `requestPermissions(...)`.
- Consequently, `initVisualizer()` returns silently on every 3 s retry, `lastLiveEnergy` stays `0`, and after `0.6 s` `syntheticMix` ramps to `1.0`. **The head unit has never run on real FFT data** — only `fillSyntheticBands()`'s fixed 94–132 BPM 4-on-the-floor loop.
- **No AGC or dynamic range tracking:** Even once `RECORD_AUDIO` is granted, `processFftBytes()` uses a fixed log scale (`log1p(agg * 0.25) / log1p(32)`). Quiet tracks or low phone BT/AA volume sit below the `bass > 0.14f` beat gate and barely move; loud mastered tracks saturate near `1.0` and lose punch.
- **Slow smoothing & bass-only onset:** `smoothBands` uses `tau = 0.14 s` decay and beat detection only watches bass (`bands[0..3]`), missing snares, claps, hi-hats, and vocal/synth transients that make music *feel* alive.

### 1.2 Speech / Talk Radio / Podcast Handling Is Too Blunt
- `HomeActivity.java` currently hard-mutes `"com.nwd.radio"` and treats every other playing source as music.
- That kills FM music stations completely while doing nothing for podcasts, audiobooks, news, or talk shows played over Spotify, YouTube, Android Auto (Z-Link), or Bluetooth. Without spectral/rhythmic classification, spoken voices either trigger jittery mid-band spikes or (when hardware DSP bypasses AudioFlinger) run a fake nightclub beat over a news anchor.

### 1.3 Static, Boxed-In Geometry & Camera Framing Mismatch
- In `CarStageView`, the parked camera sits at `yaw = 0.8 rad` (~46° front-right 3/4 view), `range ≈ 9.16 m`, `fov = 30°`, with the right `360 px` occupied by HUD cards. At the car origin (`z = 0`), the visible viewport spans roughly **5.4 m wide × 4.9 m tall**.
- **Ribbon 1** is pinned to a fixed rear circular arc (`r = 3.2..4.2 m`, `-140°..+140°` around `-Z`). It never enters or leaves the scene; it only undulates vertically in place like a curtain, and its tips clip off the viewport edges.
- **Ribbon 2** is trapped on a narrow cylinder (`r = 2.85..3.50 m`, `y = 0.40..1.60 m`). It never swoops close over the 206's roofline, never dives toward the foreground past the bumper, and never recedes into deep studio depth.
- **16 static vertical bars** at `r = 4.55 m` read as a dated 2D equalizer wall rather than long-exposure light painting, competing visually with the ribbons.
- **World-locked vs. camera-relative:** Because `-Z` is hardcoded as "behind the car," dragging to orbit the 206 puts the rear arc right between the camera and the car.

### 1.4 Day/Night Contrast & Shader Overhead (`fx_unlit.mat`)
- Day studio clear color is `#f2f2f7` (95% white); night is `#0a0b0e` (near black).
- `buildRibbonTexture()` mixes the core 88% toward pure white (`lerp(hue, 1f, 0.88f)`), and `fx_unlit.mat` uses standard alpha blending (`blending : transparent`) + full per-pixel ACES tone mapping (`display()`).
- **By day:** White-core ribbons over `#f2f2f7` vanish into low-contrast pastel smears.
- **By night:** Standard alpha blending occludes overlapping trails instead of accumulating light like a real long-exposure photograph, and ACES desaturates neon peaks.
- **No floor glow / reflection:** Real light-painting car photography pops because the ribbons cast colored light onto the studio floor around the car's shadow.

---

## 2. Audio Reactivity & Music vs. Speech/Radio Classification

### 2.1 Fixing Real-Time Audio Capture & Source Reality
1. **Grant `RECORD_AUDIO` automatically:**
   - Add `adb shell pm grant $pkg android.permission.RECORD_AUDIO` to `tools/launcher.sh` (install path).
   - Add `Manifest.permission.RECORD_AUDIO` to the runtime permission request in `HomeActivity` (gracefully optional if denied).
2. **Audio routing matrix on this head unit:**
   - **AudioFlinger-routed (live `Visualizer(0)` FFT works):** Local Music (`com.nwd.android.music.ui`), Android apps (Spotify, YT Music, podcasts), and Z-Link (Android Auto / CarPlay decodes audio through Android `AudioTrack`).
   - **MCU/DSP-bypassed (AudioFlinger sees zeros):** Analog FM/AM radio (`com.nwd.radio`) and occasionally raw MCU Bluetooth A2DP sink (`mcu_current_source`).
   - **Rule:** Never pretend a dead FFT is live music with a fake 120 BPM drumbeat on radio/unknown sources. When live FFT is silent for `> 0.6 s` while playing:
     - If source is **FM/AM Radio** or **known spoken-word app**, enter **Calm Ambient** mode (slow breathing studio aura, zero fake beats).
     - If source is a **known music source** with confirmed hardware-DSP bypass (e.g., BT A2DP when `livePeakEnergy == 0`), fall back to a *subtle, slow-flowing* light-painting drift rather than aggressive fake kicks — and log a one-shot diagnostic so we know which sources actually deliver live FFT on-device.

### 2.2 Per-Band Automatic Gain Control (AGC) + Multi-Band Onset Detection
Replace raw fixed-scale FFT normalization in `MusicVisualizerAudio` with a zero-allocation 4-stage pipeline:

1. **Noise Floor + Fast/Slow AGC (per macro-band: sub-bass `40–110 Hz`, bass `110–250 Hz`, mid `250–2.4 kHz`, treble `2.4–12 kHz`):**
   - Track a slow peak envelope `agcPeak` per macro-band: fast attack (`tau = 0.08 s`), very slow release (`tau = 4.5 s`), floor-clamped at `0.12` (so silence never boosts noise).
   - Track a slow noise floor `noiseFloor` (20th-percentile-like slow downward tracker, `tau = 3.0 s`).
   - Normalized band value: `norm = clamp01((raw - noiseFloor) / max(0.12f, agcPeak - noiseFloor))`.
   - Apply a gentle power curve (`pow(norm, 1.35)`) to carve out dynamic contrast between quiet passages and hits.
2. **Half-Wave Spectral Flux (True Musical Transients):**
   - Compute positive bin-by-bin difference across the 16 bands:
     - `bassFlux = sum_{b=0..3} max(0, raw[b] - prevRaw[b])`
     - `midFlux  = sum_{b=4..9} max(0, raw[b] - prevRaw[b])`
     - `highFlux = sum_{b=10..15} max(0, raw[b] - prevRaw[b])`
   - Maintain an adaptive threshold `fluxAvg` (`tau = 0.45 s`). Trigger:
     - **`kickBeat` (0..1):** `bassFlux > fluxAvgBass * 1.45 && bass > 0.18` (cooldown `0.15 s`, decay `tau = 0.11 s` — snappier than current `0.17 s`).
     - **`snareHit` (0..1):** `midFlux > fluxAvgMid * 1.55 && mid > 0.20` (cooldown `0.12 s`, decay `tau = 0.09 s`).
     - **`shimmer` (0..1):** `highFlux` smoothed (`tau = 0.06 s`) for ribbon tip sparkle and speed bursts.
3. **Snappier Band Envelope:**
   - Attack `tau = 0.018 s` (1 frame at 60 fps), release `tau = 0.085 s` (down from `0.14 s`), so ribbons visibly *snap* on every kick and snare instead of floating lazily.

### 2.3 Music vs. Speech / Talk Radio Classifier (`speechConfidence ∈ [0, 1]`)
Run a lightweight, zero-allocation classifier on the live FFT stream (~20–30 Hz callback rate, ~50 ops/frame) combined with media metadata:

| Feature | Music Signature | Speech / Podcast / Talk Radio Signature |
|---|---|---|
| **Vocal-to-Bass Ratio (`VBR`)** | Balanced; sub-bass (`40–160 Hz`) regularly carries ≥25% of total energy | Strongly mid-heavy (`300–3000 Hz`); sub-bass (`<140 Hz`) is weak (`<12%`) |
| **Pause / Syllabic Modulation (`pauseRate`)** | Continuous harmonic bed; RMS rarely drops to near-zero between phrases | Frequent micro-silences (100–400 ms breaths/word gaps) + 3–6 Hz syllabic amplitude envelope |
| **Beat Periodicity (`rhythmScore`)** | Consistent inter-onset intervals (IOI variance low over a 4 s ring buffer of last 8 `bassFlux` peaks, 65–175 BPM) | Irregular onsets; high IOI variance or <2 bass onsets per 4 s |
| **Spectral Flux Variance** | Sustained harmonic/percussive floor with periodic spikes | High burstiness (zero between words, sharp mid-only bursts during speech) |
| **Metadata Prior** | Music apps (`spotify`, `music`, `tidal`, `apple`, `youtube.music`) | Known podcast/talk hints: `source` in podcast/audiobook packages (e.g. `pocketcasts`, `audible`, `antenna`, `radio`), or `duration > 15 min` (900,000 ms) on `HomeState.Media`! |

**Decision & Hysteresis (zero flickering):**
- Compute instantaneous `musicScore ∈ [0, 1]` from weighted `rhythmScore` (0.40), `bassPresence` (0.25), `continuity` (0.20), and `metadataPrior` (0.15).
- Smooth with asymmetric hysteresis (`tau = 1.8 s` toward speech, `tau = 0.9 s` back toward music) into `out.musicConfidence ∈ [0, 1]`.
- **Visual behavior by state:**
  - `musicConfidence > 0.55` (**Music**): Full reactive 3D light-painting choreography.
  - `musicConfidence < 0.35` (**Speech / Talk / Podcast**): Smoothly crossfade (over ~1.5 s) into **Calm Ambient Glow** — ribbons slow down by 80%, flatten into a single serene low-contrast halo breathing gently behind the 206 (`energy` clamped to `0.15`), beat flybys and shockwaves suppressed. Talk radio stops looking like a nightclub without harshly popping off.

---

## 3. 3D Spatial Choreography ("Moving In & Out of the Scene and Around the Car")

Replace the static rear curtain + equalizer bars with a true **camera-relative, depth-sweeping 3D light-painting system** inspired by long-exposure automotive photography.

### 3.1 Coordinate Frame & Car Clearance Volume
- **Camera-relative yaw anchor (`camYaw`):** Pass `carStage`'s current `yaw` into `MusicVisualizerLayer.step(...)`. Anchor the spatial choreography relative to `camYaw` so that even when the user drags to orbit the 206, ribbons still enter from deep behind the car, sweep around its flanks, and exit cleanly past the foreground — never awkwardly blocking the camera lens.
- **206 Exclusion Ellipsoid:** The Peugeot 206 CC occupies roughly `|x| ≤ 1.05 m`, `y ∈ [0, 1.48 m]`, `|z| ≤ 2.15 m`. Every ribbon centerline enforces a smooth radial push-out if `(x/1.35)² + ((y-0.75)/1.05)² + (z/2.45)² < 1.0`, guaranteeing trails skim dramatically close to the bodywork and roofline without ever clipping through the mesh.

### 3.2 Three Choreographed 3D Light-Painting Layers (Replacing Bars + Static Arc)

1. **Layer A — Hero Depth-Sweeping Ribbon ("The Light Wand", 56 segments)**
   - Instead of a fixed circle, drive the ribbon head along a **3D Lissajous / figure-8 orbital spline** that physically travels **from deep background (`d = 7.5 m` behind the car) → sweeps in tight around the car's flanks (`r = 2.0–2.6 m`) → arches over the roofline (`y = 2.1–2.7 m`) → dips low across the front fender (`y = 0.35 m`, in front of the bumper at `z = +2.8 m`) → and exits out to deep space (`d = 8.0 m`)** on the opposite side before looping back in.
   - **Audio binding:**
     - **Travel speed** along the path accelerates on `mid + bass` and surges forward on `kickBeat` (`v = vBase * (1 + 1.8*energy + 2.4*kickBeat)`).
     - **Path perturbation:** Normal/binormal displacement along the ribbon history is driven by the live 16-band spectrum *stamped into a ring buffer at the ribbon head* as it moves!
     - **Why a head-stamped ring buffer changes everything:** Right now, `computeRibbon1Center` evaluates `sampleBand(bands, t)` across the entire ribbon simultaneously, making it look like a vibrating jump rope. Stamping `(pos, width, hue, energy)` at the moving head each frame and shifting it down the trail makes bass hits and snare transients **physically travel down the light trail in 3D space** like real light painting!

2. **Layer B — Counter-Orbiting Flyby Streaks (2 agile ribbons, 40 segments each)**
   - Triggered on strong `kickBeat` / `snareHit` (with alternating entry sides: left-deep → right-foreground, right-deep → left-foreground).
   - **Trajectory:** Parametric cubic Bézier curve entering from off-screen depth (`r = 8.5 m`, `y = 0.25–2.2 m`), banking tightly around the 206 (`r = 1.9–2.3 m`, curving cleanly around the exclusion ellipsoid), and whipping out toward the foreground edge (`r = 6.5 m`, `y = 0.5–1.6 m`) over `0.9–1.4 s` (tempo-scaled).
   - **Taper:** Sharp comet head (`t = 1`), long tapered glowing tail (`t = 0`), thickness pulsing with `kickBeat`. Gives the exact *"moving in and out of the scene"* sensation the user asked for.

3. **Layer C — Ground Reflection & Bass Underglow (Replaces Static 16-Bar Wall)**
   - **Drop the 16 static radial pillar bars** in the default Light Painting mode (keep them available only in a "Full" or "Pulse" preset if desired — they add 16 draw calls and break the long-exposure illusion).
   - **Dynamic Floor Glow Pool (1 ground quad, `y = 0.006`):** Tracks the XZ projection of the Hero Ribbon's bright head (smoothed), casting a soft colored light pool onto the studio floor that sweeps across the ground as the ribbon orbits the car.
   - **Expanding Bass Shockwave Rings (keep 2–3 rings, tighter & punchier):** Triggered strictly on real `kickBeat` (no fake 1.15 s ambient timer during speech), with radius `1.5 m → 6.2 m` and sharper rim falloff.
   - **Subtle Treble Sparks (8–10 motes, optional in Full mode):** Spawned directly along the Hero Ribbon's wake on `shimmer` peaks so particles feel shed *by* the light wand rather than floating randomly.

### 3.3 Day vs. Night Visual Balance (Fixing the White-on-White Washout)
- **Night (`night = 1`, `#0a0b0e` floor):**
  - Use a dedicated lightweight **additive unlit material** (`fx_vis_add.mat`, `blending : add`, `depthWrite : false`, `quality : low`, **no ACES `display()` call** — direct linear-to-sRGB or pre-graded sRGB texture). Overlapping ribbons naturally bloom into white-hot intersections like real long-exposure photography.
  - Palette: electric cyan → cobalt → ultraviolet → hot magenta → amber-gold accents (modulated by track album-art accent when available).
- **Day (`night = 0`, `#f2f2f7` studio floor):**
  - Additive blending over 95% white clips to invisible white. Instead, crossfade the material/blend behavior to **saturated deep-pigment translucent ribbons** (`fx_unlit` alpha blend with dark-rimmed saturation: deep cobalt `#0044DD`, royal violet `#5B18E0`, crimson-magenta `#D9006C`, teal `#008B9A`, **no 88% white-mix core**!).
  - Replace the white-hot core in day mode with a **high-saturation dark-core / vivid-edge** tint (`dayCoreScale = 0.65`, `dayHaloAlpha = 0.72`) so the ribbons read like crisp automotive studio light-bars against the bright cyclorama.

---

## 4. Settings Configurability

Currently, `DriveOptions` exposes only a single boolean (`3D music visualizer`) inside the Driving card (`SettingsSheetView.java`). Promote this to a compact, touch-friendly **Visualizer** section (or sub-controls directly under the existing toggle) backed by `SharedPreferences` with static volatile fields for zero-allocation render-thread reads:

| Setting | Type / Values | Default | Behavior |
|---|---|---|---|
| **Visualizer Mode** | Segmented pill: `Off` / `Light Painting` / `Pulse` / `Full` | `Light Painting` | `Off`: completely disabled (0 GPU cost, `Visualizer` released). `Light Painting`: Hero depth ribbon + beat flybys + floor glow (cleanest, highest fps). `Pulse`: Ground bass rings + underglow only (ultra-minimal). `Full`: Light Painting + treble wake sparks + subtle rear spectrum arc. |
| **Reactivity / Intensity** | 3-step pill or slider: `Subtle` / `Balanced` / `Vivid` (0.6× / 1.0× / 1.45×) | `Balanced` | Scales ribbon width, opacity, displacement amplitude, and flyby frequency. |
| **Calm on Talk / Radio** | Toggle (`true` / `false`) | `true` | When `true`, speech/podcast detection and FM talk radio smoothly settle into a serene slow breathing aura instead of dancing. |
| **Match Theme / Album Art** | Toggle (`true` / `false`) | `true` | Tints the aurora palette toward the active track's accent color vs. pure neon studio palette. |

*Note:* Keep the existing `drivingFactor` attenuation (`computeDrivingAttenuation`) unconditional across all modes so the driving map, roads, and navigation guidance walls remain 100% unobstructed when driving.

---

## 5. Strict 60 fps Budget & Phased Implementation Plan

### 5.1 PowerVR GE8300 Performance Budget (Locked 60 fps)
The redesign actually **reduces** GPU draw calls and fragment cost compared to the current implementation:

| Metric | Current (`MusicVisualizerLayer`) | Proposed (`Light Painting` default) | Proposed (`Full`) |
|---|---|---|---|
| **Draw calls** | 37 (4 ribbons + 16 bars + 3 rings + 14 sparks) | **9** (3 ribbons × 2 layers + 1 floor glow + 2 rings) | **25** (+8 sparks + 8 sparse bars) |
| **Dynamic vertex upload / frame** | 2 ribbons × 114 cols × 4 verts = ~9.1 KB | 3 ribbons × 48 cols × 4 verts = **~11.5 KB** (triple-buffered `FloatBuffer`, 0 allocs) | ~11.5 KB |
| **Fragment shader cost** | `fx_unlit.mat` (runs ACES `display()` + `pow()` per pixel!) | **`fx_vis_add.mat`** (night: 1 tex lookup + multiply, **no ACES**) / `fx_unlit` (day) | Same |
| **Per-frame heap allocations** | 0 bytes | **0 bytes** (fixed ring buffers for ribbon history + IOI beat buffer) | 0 bytes |
| **Idle / Paused / Driving cost** | 0 fps (render-on-demand stops) | **0 fps** (all entities removed from scene, `Choreographer` stops) | 0 fps |

### 5.2 Actionable Implementation Steps (for Hydrogen)

1. **Phase 1 — Real Audio Capture & AGC (`tools/launcher.sh`, `HomeActivity.java`, `MusicVisualizerAudio.java`)**
   - Grant `android.permission.RECORD_AUDIO` in `tools/launcher.sh` install step and request it in `HomeActivity.java`.
   - Implement per-macro-band AGC + noise floor + half-wave spectral flux (`kickBeat`, `snareHit`, `shimmer`) in `MusicVisualizerAudio.java` with zero allocations.
   - Add one-shot `Log.i` diagnostics logging whether live FFT is active per media source (`com.nwd.android.music.ui`, Z-Link, BT, `com.nwd.radio`) so we verify on the head unit which sources feed AudioFlinger.
   - Remove the blunt `"com.nwd.radio"` hard-kill in `HomeActivity.java`; pass `source` and `durationMs` into `setMusicPlayback(...)` instead.

2. **Phase 2 — Music vs. Speech Classifier (`MusicVisualizerAudio.java`)**
   - Add the 4-feature zero-allocation classifier (`VBR`, pause/syllabic rate, 4 s IOI rhythm regularity, metadata prior) outputting `out.musicConfidence ∈ [0, 1]` with asymmetric hysteresis.
   - Add JVM unit tests in `MusicVisualizerTest.java` feeding synthetic music FFTs (periodic 120 BPM bass+mid), speech FFTs (irregular mid-only bursts with silences), and silent/bypassed FM radio.

3. **Phase 3 — 3D Depth Choreography & Head-Stamped Trails (`MusicVisualizerLayer.java`, `CarStageView.java`)**
   - Pass camera `yaw` from `CarStageView` into `MusicVisualizerLayer.step(...)`.
   - Replace the static rear curtain with the **head-stamped ring-buffer Hero Ribbon** (3D Lissajous depth-sweep around the 206 exclusion ellipsoid) + **2 beat-triggered Bézier Flyby Streaks** + **1 Dynamic Floor Glow Pool**.
   - Remove the 16 static bars from default mode; fix day-mode contrast (deep saturated pigment palette, drop 88% white-core mix in day mode).
   - *(Optional material pass)* Add `launcher/materials/fx_vis_add.mat` (additive unlit, no ACES) for night-mode neon bloom if material compilation is in scope.

4. **Phase 4 — Settings & Head-Unit Verification (`DriveOptions.java`, `SettingsSheetView.java`)**
   - Add `Visualizer Mode` (`Off` / `Light Painting` / `Pulse` / `Full`), `Intensity`, and `Calm on Talk / Radio` to Settings.
   - Verify on `192.168.1.143:5555`: check `render fps=60.0 (late=0 skipped=0)` in logcat across day/night, Spotify/Z-Link music, spoken podcast, FM talk radio, and driving map transition.
