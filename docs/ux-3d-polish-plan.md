# UX & 3D Driving Stage Polish — Implementation Plan

Concrete, implementation-ready engineering plan for Gemini 4 Hydrogen covering 7 launcher UX, audio, 3D driving stage, and head-unit hardware polish items in `/home/ture/.t3/projects/hizpo-re`.

## Engineering Invariants (Non-Negotiable)

1. **Locked 60 fps on head unit** (`192.168.1.143:5555`, Allwinner Android 10, PowerVR GE8300):
   - No heavy shaders, no Filament post-processing / ACES tone mapping on map materials.
   - Zero per-frame heap allocations on the UI thread (`onDraw`) or GL thread (`doFrame`, `MusicVisualizerAudio`, `MusicVisualizerLayer`, `MapStageLayer`).
   - Recompile edited `.mat` shaders via `./tools/materials.sh` before building/testing.
2. **Zero misleading navigation arrows**:
   - `0` wrong walls and `0` guard-route overlaps across all 5 benchmark seeds (`MVT_DIR=dump/maptiles tools/route_bench.sh` and `RouteCorpusTest`).
   - Fail safe (draw nothing) whenever route matching or lock is uncertain.
3. **Offline-first**: all map tiles, bundled routes, radio logos, and classifiers must work with zero internet connectivity.
4. **No git commits** unless explicitly requested.

## Prerequisite Before Starting Item 6

Per [docs/handoff.md](../docs/handoff.md), an earlier interrupted edit left uncommitted changes in `MapTileStore.java`, `NavMatcher.java`, and `RouteCorpusTest.java` with 1 failing unit test (`NavMatcherTest.exitsPastWhichTheRouteGoesStraightAreBlockedEvenWithoutAWall`: expected 3 blockers, got 2). Run `./gradlew :app:testDebugUnitTest --tests dev.hizpo.launcher.NavMatcherTest` first and resolve that blocker placement regression (check `tryBlockerOnEdge` / `sideMinAngle` clearance around the 24° `rampLine` exit) before modifying `NavMatcher.java` for Item 6.

## Recommended Implementation Order

Execute in independent, testable batches (compile + unit test after each batch; never run concurrent builds or installs):

| Phase | Items | Primary Files | Shaders / Bench |
|---|---|---|---|
| **A — Home UI Polish** | Item 1 (Now Playing transitions), Item 3 (AA Voice visibility & animation) | `BentoView.java`, `HomeActivity.java` | Unit tests |
| **B — Audio & Visualizer** | Item 2 (BPM-driven wind lines), Item 4d-A (Acoustic music/speech classifier fix) | `MusicVisualizerAudio.java`, `MusicVisualizerLayer.java`, `MusicVisualizerTest.java` | Unit tests |
| **C — Radio UX & Scanner** | Item 4a (first-open animation), 4b (delete confirm anim), 4c (4th transport skip-to-music + multi-station scan), 4d-B (Radio audio probe / RDS classifier) | `Ui.java`, `HomeActivity.java`, `RadioPanelView.java`, `BentoView.java`, `RadioStationStoreTest.java` | Unit tests + on-device audio probe |
| **D — 3D Driving Stage** | Item 5 (Overview framing & exit timing), Item 6a–d (Wall pop-in/out, side profile, narrow-street width, distant road AA) | `DriveCam.java`, `CarStageView.java`, `MapStageLayer.java`, `MapTileStore.java`, `MapMesh.java`, `NavMatcher.java`, `WallGate.java`, `nfs_wall.mat`, `map_roads.mat` | `./tools/materials.sh`, `RouteCorpusTest`, `route_bench.sh` |
| **E — Head Unit LED Cycle** | Item 7 (Adjustable LED cycle speed, colors & mode) | `HeadUnitSettings.java`, `HardwareSettingsCard.java`, `SettingsSheetView.java`, `HomeActivity.java`, `HeadUnitSettingsTest.java` | Unit tests + on-device LED test |

---

## 1. Now Playing Card Smooth Song Transitions

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/BentoView.java` (`MediaCard`, lines 541–677)
- `launcher/app/src/main/java/dev/hizpo/launcher/NowPlaying.java` (read-only verification: `NowPlaying` never recycles previously published `artBitmap` objects — only temporary `raw`/`soft`/`full` bitmaps at lines 496, 640, 660; `RadioLogoStore` also caches without recycling)

### Verified Current Behavior & Root Cause
- `BentoView.MediaCard.set(HomeState.Media m)` (lines 595–638) immediately overwrites `source`, `titleText`, `subText`, `artKey`, `hasArt`, `fallback`, and `thumbPaint.setShader(...)`, then calls `invalidate()`.
- Every track change snaps instantaneously with no transition, whereas sibling `BentoView.AutoCard` (lines 216–436) already uses the launcher's standard zero-allocation `ValueAnimator` + `prev*` snapshot crossfade idiom (`300 ms`, `Ui.OUT`).
- **Important timing nuance:** Album art frequently arrives 100–350 ms *after* title/artist metadata (Z-Link AA metadata, Spotify, and `RadioLogoStore`). Coupling text and art into a single animator either stalls text or restarts the text animation when art arrives.

### Concrete Design & Code-Level Changes

Decouple **text transitions** and **album-art transitions** inside `BentoView.MediaCard`:

1. **Pre-allocated animation state fields in `MediaCard`** (zero `onDraw` allocations):
   - **Text transition (`textAnim`, 280 ms, `Ui.OUT`):**
     - `private String prevSource = "", prevTitle = "", prevSub = "";`
     - `private float textAnimT = 1f;` (`0..1`; `1f` = idle)
     - `private int textSlideDir = 1;` (`+1` = forward/next, `-1` = backward/prev, `0` = neutral vertical slide)
     - `private long lastSkipTapMs; private int pendingSkipDir;` — set in `prev`/`next` click wrappers (or `BentoView` via `mediaCard.hintDirection(-1 / +1)` with a 2.5 s expiry window) so tapping Next slides text right-to-left (`±14 px`), tapping Prev slides left-to-right, and natural auto-advance slides subtly vertically (`+8 px → 0` incoming, `0 → -6 px` outgoing).
     - `private final RectF textClip = new RectF(TEXT_X - 2, 30, 316, 90);`
     - `private final RectF eyebrowClip = new RectF(17, 10, 290, 29);`
   - **Album art transition (`artAnim`, 300 ms, `Ui.OUT`):**
     - `private final Paint prevThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);`
     - `private Bitmap currentThumbBmp, prevThumbBmp;`
     - `private boolean prevHasArt;`
     - `private Drawable prevFallback;`
     - `private float artAnimT = 1f;`
   - **Theme base colors stored separately** (`eyebrowColor`, `titleColor`, `subColor`) so `onDraw` can modulate alpha cleanly via `Paint.setAlpha(Math.round(Color.alpha(base) * factor))` without mutating or losing theme alpha.
   - `private boolean boundOnce;` — first `set()` call snaps immediately (`textAnimT = 1f`, `artAnimT = 1f`).

2. **Change detection in `MediaCard.set(HomeState.Media m)`:**
   - Compute `nextSource`, `nextTitle`, `nextSub`, `nextFallback`, and resolve `nextBmp = NowPlaying.art(m.art)` (if `m.art` changed or `!hasArt && !m.art.isEmpty()`).
   - **Ignore playhead/play-state-only ticks:** Only trigger `textAnim` when `boundOnce && isShown()` AND (`!nextTitle.equals(titleText) || !nextSub.equals(subText) || !nextSource.equals(source)`).
     - Guard against blank-title flicker during brief source switches: if `titleText` was non-empty and `nextTitle` changed, snapshot `prevSource = source; prevTitle = titleText; prevSub = subText;`, apply new values, and start `textAnim` (`0f → 1f`, `280 ms`, `Ui.OUT`).
     - Compute `textSlideDir`: if `SystemClock.uptimeMillis() - lastSkipTapMs <= 2500L`, use `pendingSkipDir` (`±1`) and clear `lastSkipTapMs = 0`; else `0` (gentle vertical glide).
   - Only trigger `artAnim` when `boundOnce && isShown()` AND (`nextBmp != currentThumbBmp || (nextBmp == null && nextFallback != fallback)`):
     - Snapshot `prevHasArt = hasArt`, `prevThumbBmp = currentThumbBmp`, `prevFallback = fallback`, copy `thumbPaint.getShader()` to `prevThumbPaint.setShader(...)`.
     - Build new `BitmapShader` for `nextBmp` (same `thumbMatrix` scale/translate) on `thumbPaint`.
     - Start `artAnim` (`0f → 1f`, `300 ms`, `Ui.OUT`). On animation end (`AnimatorListenerAdapter.onAnimationEnd`), clear `prevThumbBmp = null; prevThumbPaint.setShader(null); prevFallback = null;` so old bitmaps are eligible for GC immediately.
   - If `!boundOnce || !isShown()`, snap immediately (`cancel()` animators, `textAnimT = 1f`, `artAnimT = 1f`, clear `prevThumbBmp`).

3. **Zero-allocation `MediaCard.onDraw(Canvas c)`:**
   - **Eyebrow (`source`):** If `textAnimT < 1f && !prevSource.equals(source)`, clip to `eyebrowClip`, draw `prevSource` fading out (`alpha = 1 - clamp01(textAnimT * 2f)`) and `source` fading in (`alpha = clamp01((textAnimT - 0.2f) / 0.8f)`). Otherwise draw `source` at full alpha.
   - **Title & Artist:**
     - If `textAnimT >= 1f`: draw directly at `(TEXT_X, 56)` and `(TEXT_X, 77)` (fast path, identical to today).
     - If `textAnimT < 1f`:
       - `c.save(); c.clipRect(textClip);`
       - Outgoing factor: `float outA = Ui.clamp(1f - textAnimT * 1.9f, 0f, 1f);`
       - Incoming factor: `float inA = Ui.clamp((textAnimT - 0.15f) / 0.85f, 0f, 1f);`
       - Offsets: if `textSlideDir != 0`, `outDx = -textSlideDir * 14f * textAnimT`, `inDx = textSlideDir * 14f * (1f - textAnimT)`, `outDy = inDy = 0`; else `outDx = inDx = 0`, `outDy = -7f * textAnimT`, `inDy = 8f * (1f - textAnimT)`.
       - Draw `prevTitle` / `prevSub` when `outA > 0.01f`, then `titleText` / `subText` when `inA > 0.01f`, restoring paint alphas afterwards.
       - `c.restore();`
   - **Album art (`thumb`):**
     - Guard bitmap liveness: `boolean prevOk = prevHasArt && prevThumbBmp != null && !prevThumbBmp.isRecycled();` and `boolean curOk = hasArt && currentThumbBmp != null && !currentThumbBmp.isRecycled();`.
     - If `artAnimT < 1f`:
       - Draw previous art (or `prevFallback` on `thumbFill`) at full alpha (`1f - artAnimT` or `1f` underneath).
       - Draw incoming art (or `fallback` on `thumbFill`) with alpha `Math.round(255 * artAnimT)` on top inside the same `11 px` rounded rect, plus subtle scale punch (`0.96f → 1.0f` on incoming cover via `c.save()/scale(..., cx, cy)`).
       - Draw `thumbBorder` once on top if `curOk || prevOk`.
     - Reset `thumbPaint.setAlpha(255)` and `prevThumbPaint.setAlpha(255)` after draw.
   - **Cleanup:** Override `onDetachedFromWindow()` to cancel `textAnim` and `artAnim` and null out `prevThumbBmp` / `prevThumbPaint.setShader(null)`.

### Edge Cases & Verification
- Rapid Next/Next/Next taps: cancelling an in-flight `ValueAnimator` starts cleanly from the current displayed state without jumping or accumulating views.
- Progress bar toggling (`bar` true/false) or play/pause toggle does NOT re-trigger song crossfade.
- Theme switch (`applyTheme`) updates base colors (`eyebrowColor`, `titleColor`, `subColor`) cleanly mid-animation.
- On-device verification: switch songs in Spotify / AA / Local Music / FM Radio (including rapid skips and delayed art load) and verify smooth 60 fps crossfade with no flicker or clipped text.

---

## 2. BPM-Driven 3D Visualizer Wind-Line Speed

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/MusicVisualizerAudio.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/MusicVisualizerLayer.java`
- `launcher/app/src/test/java/dev/hizpo/launcher/MusicVisualizerTest.java`

### Verified Current Behavior & Root Cause
1. **Unscaled hardcoded ribbon velocity (`MusicVisualizerLayer.java:552–554`):**
   ```java
   float baseSpeed = 1.66f + 0.06f * (i % 2);
   gustSpeed[i] = (baseSpeed + 0.48f * energy + 0.28f * beat) * gustSpeedScale[i];
   ```
   Even during a calm 65 BPM ballad (`energy = 0.25, beat = 0`), `gustSpeed` is ~`1.84 u/s` across `1.38` path units → **0.75 s traversal** (ribbons whipping across the car at highway speed).
2. **Unscaled hardcoded spark velocity (`MusicVisualizerLayer.java:243, 737–741`):**
   `sparkSpeedZ[i] = 4.6f..7.45f m/s` multiplied by `zBoost = 1.0f + 0.36f * beat + 0.30f * treble` — sparks ALWAYS streak past at `>= 4.6 m/s` even on slow ambient songs.
3. **Inter-onset intervals already exist in `MusicVisualizerAudio.java:640–666` but are discarded:**
   `bassOnsetTimes[RHYTHM_HISTORY]` (8 entries, 4.0 s window) computes `meanIoi` solely for `rhythmScore`, and never exports BPM or tempo cadence to `Snapshot`. Furthermore, a 4.0 s window with only bass onsets misses ballads (`60 BPM` = 1.0 s/beat; 8 entries need ~6 s and benefit from mid/snare onsets too).

### Concrete Design & Code-Level Changes

#### A. Tempo / BPM Estimator in `MusicVisualizerAudio.java`
1. **Snapshot fields (`MusicVisualizerAudio.Snapshot`):**
   - Add `public float bpm;` (smoothed estimated BPM, `55..175`, default `96f`).
   - Add `public float tempoFactor;` (normalized `0f..1f` speed drive, default `0.45f` so existing tests constructing `new Snapshot()` without setting `tempoFactor` still behave sensibly; see test notes).
2. **Zero-allocation onset & IOI estimator:**
   - Increase onset history: `TEMPO_HISTORY = 12`, `TEMPO_WINDOW_S = 6.5f`, `MIN_ONSET_GAP_S = 0.24f` (max 250 BPM double-time rejection), `MAX_IOI_S = 1.25f` (down to 48 BPM).
   - Pre-allocate `private final float[] tempoOnsetTimes = new float[TEMPO_HISTORY];` and `private final float[] ioiScratch = new float[TEMPO_HISTORY];` (zero allocations).
   - **Capture both kick and snare/vocal-percussive beats:** Trigger a tempo onset when `(bassFlux > 0.11f || midFlux > 0.14f)` AND `onsetGap >= MIN_ONSET_GAP_S` (using a lightweight adaptive threshold `flux > meanFlux * 1.55f + 0.06f` tracked with an EMA `tau = 1.2 s` so quiet acoustic tracks still register gentle beats without false triggers on noise).
   - **Median / trimmed-mean IOI calculation (robust against missed beats & double hits):**
     - Collect all consecutive intervals `dt = t[k] - t[k-1]` inside `[0.24f, 1.25f]` from entries within `TEMPO_WINDOW_S` into `ioiScratch[0..n-1]`.
     - Insertion-sort `ioiScratch[0..n-1]` in place (`n <= 11`, < 30 comparisons, zero allocation).
     - Take the **median** `medIoi = ioiScratch[n / 2]` (or average of middle 2–3 elements) and compute `instBpm = 60f / medIoi`.
     - **Conservative octave folding:** Only fold extreme outliers: `if (instBpm < 54f) instBpm *= 2f; else if (instBpm > 172f) instBpm *= 0.5f;`. Crucially, do **NOT** fold `60–85 BPM` up to `120–170 BPM` — ballads MUST remain slow!
     - Compute `bpmConfidence = clamp01((n - 2) / 5f) * (1f - clamp01(madIoi / (medIoi * 0.45f)))` where `madIoi` is median absolute deviation from `medIoi`.
   - **Beatless / slow ambient fallback (CRITICAL):**
     - When `n < 3` or `bpmConfidence < 0.25f` (e.g., slow piano/strings/ambient with no sharp drum transients): do **NOT** default to 120 BPM! Instead target `fallbackBpm = 62f + 28f * clamp01(smoothEnergy * 1.1f + onsetDensity * 0.35f)` (ranges `~62–88 BPM` depending on energy and onset density).
     - Blend `targetBpm = lerp(fallbackBpm, instBpm, bpmConfidence)`.
   - **Synthetic fallback (`fillSyntheticBands`, line 480):**
     - Line 482 already derives `float bpm = 94f + (seed % 39);` — feed this exact `bpm` directly into `targetBpm` when `syntheticMix > 0.5f` so synthetic mode reflects the seed tempo cleanly.
   - **Asymmetric smoothing & track-change responsiveness:**
     - Smooth `estimatedBpm` toward `targetBpm` with `tau = 1.6 s` rising, `tau = 2.4 s` falling.
     - On `trackSeed` change (`setTrackContext`), decay `tempoOnsetCount = 0` and briefly accelerate smoothing (`tau = 0.6 s` for 2.5 s) so switching from a 140 BPM track to a 65 BPM ballad slows down within ~1.5 seconds instead of dragging for 6 seconds.
   - **Map BPM to `tempoFactor` (`0..1`):**
     ```java
     // 60 BPM -> 0.0 (gentle glide), 108 BPM -> 0.5 (cruising), 156+ BPM -> 1.0 (energetic surge)
     float tempoFactor = clamp01((estimatedBpm - 60f) / 96f);
     ```

#### B. Velocity Scaling in `MusicVisualizerLayer.java`
1. Add `private float smoothTempo = 0.45f;` smoothed per frame toward `audio.tempoFactor` (`tau = 0.55 s`).
2. **Scale wind ribbon gust speed & cadence (`update`, lines 540–565):**
   - `float speedMult = 0.34f + 0.96f * smoothTempo;` (`0.34×` at 60 BPM → `0.82×` at 108 BPM → `1.30×` at 156 BPM)
   - `float cooldownMult = 1.65f - 0.85f * smoothTempo;` (fewer, longer-breathing gusts on slow ballads; tighter, punchier waves on fast EDM/rock)
   - `gustSpeed[i] = (baseSpeed + 0.42f * energy + 0.28f * beat) * gustSpeedScale[i] * speedMult;`
     - At 65 BPM, `energy=0.25`: `gustSpeed ≈ 0.68 u/s` → ~2.0 s gentle silk glide over the car.
     - At 145 BPM, `energy=0.80, beat=0.7`: `gustSpeed ≈ 2.65 u/s` → ~0.52 s high-energy rush.
   - Also scale existing in-flight gust advancement smoothly with `speedMult` (or store `gustBaseSpeed[i]` and multiply by `speedMult` every frame in `gustPos[i] += gustBaseSpeed[i] * speedMult * dt`) so a tempo drop slows already-visible ribbons immediately without waiting for them to respawn!
3. **Scale wave undulation, lateral whip, and hue drift (`MusicVisualizerLayer.java:510–540`):**
   - `waveVel` multiplier: `0.45f + 0.85f * smoothTempo`
   - `headVel` / `hueScroll` multiplier: `0.50f + 0.80f * smoothTempo`
   - `whipRate` on ribbons: scale with `0.55f + 0.70f * smoothTempo` so ribbons undulate lazily during ballads.
4. **Scale wake sparks (`MusicVisualizerLayer.java:730–755`):**
   - `float sparkTempo = 0.30f + 0.95f * smoothTempo;` (`0.30×` at 60 BPM → `1.25×` at 156 BPM)
   - `float zBoost = sparkTempo * (1.0f + 0.36f * beat + 0.30f * treble);`
   - At 65 BPM, sparks drift past at `~1.5–2.3 m/s` instead of `4.6–7.5 m/s`; at 150 BPM they streak at `~6–10 m/s`.

### Unit Tests (`MusicVisualizerTest.java`)
- Feed synthetic 65 BPM periodic pulses (`dt = 0.923 s`) into `MusicVisualizerAudio` and assert `snap.bpm` converges within `[58, 72]` and `snap.tempoFactor < 0.18f`.
- Feed synthetic 145 BPM periodic pulses (`dt = 0.414 s`) and assert `snap.bpm` converges within `[136, 154]` and `snap.tempoFactor > 0.78f`.
- Feed sustained beatless pad energy (no sharp onsets) and assert `snap.bpm <= 90f` (does NOT default to 120 BPM).
- Step `MusicVisualizerLayer` with `tempoFactor = 0.05f` vs `tempoFactor = 0.95f` and assert gust advancement speed and spark Z displacement are `> 2.5×` faster at high tempo than slow tempo.
- Verify all existing tests in `MusicVisualizerTest` remain green.

---

## 3. Android Auto Voice Button Visibility & Animation

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/HomeActivity.java` (`StageQuickBar`, lines 2450–2682; `updateQuickBarVisibility` / `syncQuickBar`, lines ~930–980; `onVoiceTap`, lines ~1290–1315)

### Verified Current Behavior & Root Cause
- Note: `StageQuickBar` is a static inner class inside `HomeActivity.java` (lines 2450–2682), not a separate file.
- `micBtn` (line 2592) is ALWAYS visible (`GONE` is never set); `setAaConnected(boolean connected)` merely dims its icon color to `ink2`.
- `slotBtns[i]` sit at fixed `leftMargin = STRIDE + i * STRIDE` (`STRIDE = 52`), leaving a dead 52 px gap on the left even if `micBtn` were hidden.
- Tapping `micBtn` fires `ZLink.sendMediaKey(..., 1500)` with only a static press scale (`0.90f`) and no listening/triggered feedback.

### Concrete Design & Code-Level Changes

1. **Smooth AA connection show/hide without layout thrash (`StageQuickBar`):**
   - Place `slotBtns[i]` at base `leftMargin = i * STRIDE` (`0, 52, 104, 156`), and control their horizontal shift via **`translationX`** (`targetSlotShift = aaConnected ? STRIDE : 0f`) instead of mutating `LayoutParams`.
   - Give `StageQuickBar` an `aaShown` boolean and a `boolean laidOutOnce` guard:
     - **On `!isShown()` / initial bind:** snap `micBtn` (`VISIBLE`/`GONE`, `alpha = 1/0`, `scale = 1/0.72f`) and each `slotBtns[i].setTranslationX(aaConnected ? STRIDE : 0f)` immediately.
     - **When disconnecting (`aaConnected == false`):**
       - Stop any active listening pulse immediately (`stopListeningPulse()`).
       - Animate `micBtn`: `alpha → 0f`, `scaleX/Y → 0.72f` (`180 ms`, `Ui.IN`), `withEndAction(() -> { if (!aaConnected) micBtn.setVisibility(GONE); })`.
       - Simultaneously animate visible `slotBtns[i]` `translationX → 0f` (`240 ms`, `Ui.OUT`), gliding the shortcut buttons smoothly left into the vacated space.
     - **When connecting (`aaConnected == true`):**
       - Set `micBtn.setVisibility(VISIBLE); micBtn.setAlpha(0f); micBtn.setScaleX(0.72f); micBtn.setScaleY(0.72f);`
       - Animate `slotBtns[i]` `translationX → STRIDE` (`240 ms`, `Ui.OUT`).
       - Animate `micBtn`: `alpha → 1f`, `scaleX/Y → 1f` (`240 ms`, `Ui.POP`, slight 40 ms start delay so slots clear first).
   - **Hide whole bar when empty:** In `HomeActivity.updateQuickBarVisibility()`, check `boolean anyVisible = state.linked() || !quickItems.isEmpty();` — hide `quickBar` when AA is disconnected AND user has 0 quick-launch shortcuts.

2. **Voice Trigger & Listening Ripple Animation (`StageQuickBar.VoiceBtn` or enhanced `MicBtn`):**
   - Expand `micBtn`'s view frame by `PAD = 8 px` on each side (`60×60` placed at `leftMargin = -8, topMargin = -8`, with `StageQuickBar.setClipChildren(false)` and `setClipToPadding(false)` — verify parent `stage` / `home` containers already allow overflow or shift `quickBar` margin by 8 px and place slots at `8 + i * STRIDE` so zero clipping occurs even inside clipped parents!).
     - **Safer zero-clip layout:** Move `quickBar` left by `8 px` and top by `8 px` (`width += 16`, `height += 16`), place `micBtn` at `(0, 0, 60, 60)` with its `44×44` circular pill drawn centered at `(8, 8, 52, 52)`, and place `slotBtns[i]` at `(8 + i * STRIDE, 8, 44, 44)`. This guarantees ripples NEVER clip regardless of ancestor `clipChildren`.
   - **Pre-allocated paints (zero `onDraw` allocations):**
     - `ripplePaint` (`STROKE`, `ANTI_ALIAS_FLAG`, `strokeWidth = 2.2f`, `theme.accent`)
     - `glowPaint` (`FILL`, `ANTI_ALIAS_FLAG`, `theme.accentSoft`)
   - **Trigger animation (`triggerListening()`):**
     - Called from `micBtn` click listener (in `HomeActivity.onVoiceTap()` when `state.linked()` is true).
     - **Tap punch:** quick springy bounce on the mic icon (`scale 0.90 → 1.08 → 1.0` over `220 ms`).
     - **Concentric sonar ripples + breathing glow (`ValueAnimator.ofFloat(0f, 1f)`, `1100 ms`, `repeatCount = 3` → ~4.4 s total listening window):**
       - Ring 1 phase `p1 = t`, Ring 2 phase `p2 = (t + 0.5f) % 1f`.
       - Radius: `r = 22f + 8f * p` (`22 → 30 px`, stays strictly inside the `60×60` bounds).
       - Alpha: `sin(p * PI)` or `(1f - p) * (1f - p) * 0.58f` (smooth fade-in/out; attenuate smoothly on the final cycle's last 30% so it never snaps off!).
       - Inner breathing fill: blend `card` background subtly toward `theme.accentSoft` (`alpha = 0.25f + 0.35f * 0.5f * (1 - cos(t * 2π))`) and tint mic icon `theme.accent` while active.
     - **Cancellation & Lifecycle:** Cancel animator on `stopListeningPulse()` when: AA disconnects, `HomeActivity.onPause()` / `onStop()`, `onDetachedFromWindow()`, or user taps again (restarts cleanly).

### Verification
- Toggle AA linked/unlinked via `HomeState` / Z-Link connect/disconnect: confirm `micBtn` pops in/out smoothly and shortcut pills glide left/right with 0 layout jumps.
- Tap `micBtn` while linked: verify dual concentric accent ripples + icon tint pulse for ~4.4 s at 60 fps and stop cleanly on disconnect or leaving Home.

---

## 4. Radio UI Smoothness, Deletion Prompt, 4th-Button Skip-to-Music & Music/Speech Detector

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/Ui.java` (`panelIn`, lines 93–104)
- `launcher/app/src/main/java/dev/hizpo/launcher/HomeActivity.java` (`addPanel`, `ensureRadio`, `panel`, `skipRadioToMusic`, lines 506–513, 640–685, 1009–1012, 1256–1264, 1319–1334)
- `launcher/app/src/main/java/dev/hizpo/launcher/RadioPanelView.java` (transport row lines 197–216, `startFindMusic`/`tuneMusicStep`/`evaluateMusicStep` lines 543–636, `updateSmartPill` lines 857–920, `Row` lines 2131–2316, `MusicFinder` lines 2319–2434)
- `launcher/app/src/main/java/dev/hizpo/launcher/BentoView.java` (`MediaCard.skipMusic`, lines 576, 628–629)
- `launcher/app/src/main/java/dev/hizpo/launcher/MusicVisualizerAudio.java` (acoustic music/speech classifier, lines 125–155, 375–420, 588–675)
- `launcher/app/src/test/java/dev/hizpo/launcher/RadioStationStoreTest.java`, `MusicVisualizerTest.java`

---

### 4a. Fix Radio Page First-Open Not Animating Smoothly

#### Verified Root Causes
1. `HomeActivity.addPanel()` sets `v.setVisibility(View.GONE)`. Until the first tap on Radio, `radioPanel` has **never been measured or laid out** (`width == 0, height == 0`, so `pivotX = 0, pivotY = 0` — scaling anchors to top-left corner instead of center!).
2. `ensureRadio()` is deferred 5 seconds behind `startRest()`'s `IdleHandler`. If opened early, `new RadioPanelView(...)` constructs 20+ child views and synchronously decodes Tier 1 logos inside `go(Screen.RADIO)` right before calling `Ui.panelIn(radioPanel)`.
3. `Ui.panelIn(View v)` (`Ui.java:93–104`) calls `v.animate()...withLayer().start()` **immediately** in the same frame `setVisibility(VISIBLE)` is called. Android spends ~140–240 ms on the very first measure + layout + HWUI display-list build + hardware layer texture upload — burning almost the entire 300 ms `ViewPropertyAnimator` clock before frame 1 even hits the display! Thus the panel snaps/pops in.
   - Notably, `Ui.afterFirstFrame(View v, Runnable r)` (`Ui.java:139`) was already written for this exact problem, but `Ui.panelIn` does not use it!
4. Additionally, `RadioPanelView.refreshList()` posts a `100 ms` delayed `smoothScrollTo` during the initial reveal, colliding with the entrance animation.

#### Concrete Fix
1. **Fix `Ui.panelIn(View v)` globally (fixes Radio, Media, Apps, and Aux/CD first-open in one place):**
   - Track a pending pre-draw listener via view tag (e.g., `R.id.tag_panel_predraw` or a tiny static `WeakHashMap<View, ViewTreeObserver.OnPreDrawListener>` / private view tag key) so calling `panelOut(v)` cancels any pending `panelIn` cleanly!
   - When `panelIn(v)` is called:
     - Cancel any running animator and any pending pre-draw listener on `v`.
     - Set `v.setAlpha(0f); v.setScaleX(0.985f); v.setScaleY(0.985f); v.setTranslationY(10f); v.setVisibility(View.VISIBLE);`
     - If `!v.isLaidOut() || v.getWidth() == 0`:
       - Register an `OnPreDrawListener` that removes itself on the first pre-draw (after measure/layout finishes!), sets `v.setPivotX(v.getWidth() * 0.5f); v.setPivotY(v.getHeight() * 0.5f);`, and `v.postOnAnimation(...)` starts the 300 ms `ViewPropertyAnimator` (`alpha(1).scaleX(1).scaleY(1).translationY(0).setDuration(300).setInterpolator(OUT).withLayer()`). Returning `true` on that frame draws `alpha = 0` (triggering HWUI layer upload cleanly off-screen) so frame 2 starts the 300 ms glide at `t = 0 ms`!
     - If already laid out: still set center pivot and defer animator start by `postOnAnimation` only on first display (or start directly if already warm).
2. **Pre-warm `radioPanel` early without blocking startup:**
   - In `HomeActivity.ensureRadio()`, build `radioPanel` when `startRest()` fires (reduce `startRest()` delay or build `radioPanel` inside `ensureRadio()` eagerly after first home frame via `Ui.afterFirstFrame`).
   - In `RadioPanelView.refreshList(boolean scrollToCurrent)`, when called while `!isShown()`, jump scroll position instantaneously (`scroll.scrollTo(0, targetY)`) instead of scheduling a `postDelayed(..., 100)` `smoothScrollTo`.

---

### 4b. Smooth Long-Press Station Deletion Confirmation Prompt

#### Verified Current Behavior & Root Cause
- `RadioPanelView.Row.setConfirm(boolean on)` (lines 2210–2215) flips `boolean confirm = on;` and calls `invalidate()`, causing `Row.onDraw` (lines 2243–2260) to instantaneously hard-swap between the normal station row and the `"Remove station?"` + red `"Remove"` pill overlay.

#### Concrete Fix (`RadioPanelView.Row`)
1. Add animation fields to `Row`:
   - `private float confirmT = 0f;` (`0f` = normal station row, `1f` = delete confirm UI)
   - `private ValueAnimator confirmAnim;`
2. Update `setConfirm(boolean on)` (plus optional `setConfirmImmediate(boolean on)` used when binding a different station in `set(...)`):
   - If `confirm == on`, return.
   - `confirm = on;`
   - If `!isShown()`: snap `confirmT = on ? 1f : 0f; invalidate(); return;`
   - Cancel existing `confirmAnim`, start `ValueAnimator.ofFloat(confirmT, on ? 1f : 0f)` (`220 ms` `Ui.OUT` when opening, `180 ms` `Ui.IN` when dismissing), updating `confirmT` and calling `invalidate()`.
   - In `onDetachedFromWindow()`, cancel `confirmAnim`.
3. Update `Row.onDraw(Canvas c)` (zero allocations):
   - When `confirmT < 0.99f`: draw normal row (logo/badge, station name, frequency/subtitle, star) faded by `normA = Ui.clamp(1f - confirmT * 1.85f, 0f, 1f)` with subtle leftward slide `dx = -10f * confirmT`.
   - When `confirmT > 0.01f`:
     - Draw rounded `surface2` confirm backdrop scaled slightly vertically/horizontally (`0.96 → 1.0`) with alpha `confirmT`.
     - Fade `"Remove station?"` and `"Tap elsewhere to keep"` in with `textA = Ui.clamp((confirmT - 0.15f) / 0.85f, 0f, 1f)` and slide from `dx = 10f * (1f - confirmT)`.
     - Slide the red `"Remove"` pill (`delPill`) in from the right (`pillDx = 28f * (1f - confirmT)`) with alpha `Ui.clamp((confirmT - 0.08f) / 0.92f, 0f, 1f)`.
     - Always restore all Paint alphas to `255` (or theme base alpha) before returning.
4. Keep hit-testing (`onTouchEvent`) guarded by `confirm` (tapping `"Remove"` works immediately once triggered; tapping outside dismisses smoothly).

---

### 4c. 4th-Button "Skip to Music" Matching Transport Row + Continuous Multi-Station Scanning

#### Verified Current Behavior & Root Cause
- `RadioPanelView` currently has 3 transport buttons (lines 202–204) in the left card (`LX = 16, LW = 452`):
  - `seekDown`: `x = 74, y = 442, w = 92, h = 76, r = 38`
  - `playPause`: `x = 194, y = 432, w = 96, h = 96, r = 48`
  - `seekUp`: `x = 318, y = 442, w = 92, h = 76, r = 38`
- `"Skip to music"` lives separately in `SmartPill` at `y = 334`, looking completely different from the transport icons AND appearing even on `UNKNOWN` stations (line 887: `classify(...) != MUSIC`).
- **Multi-station scanning was accidentally disabled:** `startFindMusic(boolean forward)` (lines 543–561) only tunes `order.get(0)` once and stops! The existing `PH_MUSIC` multi-step loop (`tuneMusicStep()` / `evaluateMusicStep()` at lines 563–636) is **dead code**! Same single-hop bug in `HomeActivity.skipRadioToMusic()` (lines 1319–1334).

#### Concrete Design & Code-Level Changes

1. **4th Transport Icon Button (`skipMusicBtn`) Matching the 3 Existing Transport Buttons:**
   - Remove the `"Skip to music"` branch from `SmartPill` (`SmartPill` stays cleanly dedicated to: transient feedback toast, `"Open in Spotify"` when a song is spotted, and `"Finding music…"` / cancel status if scanning).
   - Add `private final Btn skipMusicBtn;` in `RadioPanelView`:
     - Uses the exact same `Btn` pill geometry & styling as `seekDown` / `seekUp`: icon button with radius `38`, height `76`, icon size `30–32` (use `R.drawable.ic_music` or a crisp new vector drawable `ic_skip_music.xml` combining a music note + forward chevron, matching the stroke weight of `ic_seek_up.xml`).
     - Normal state colors: `theme.accentSoft` fill, `theme.fillActive` pressed, `theme.accent` icon (clearly distinct as the smart music-skip action while matching the transport row pill language). While actively scanning (`phase == PH_MUSIC`), tint solid `theme.accent` with `theme.onAccent` icon (or subtle breathing alpha pulse) and tapping it cancels the scan.
   - **Smooth 3 ↔ 4 Button Morph Geometry (zero `requestLayout()`):**
     - Left card spans `x = [16, 468]` (`LW = 452`, center `cx = 242`).
     - Use uniform fixed widths so buttons NEVER stretch/re-layout during animation — only `translationX` animates!
       - `seekDown`: `w = 84, h = 76`
       - `playPause`: `w = 92, h = 92` (`y = 434`, centered vertically with `y = 442, h = 76`)
       - `seekUp`: `w = 84, h = 76`
       - `skipMusicBtn`: `w = 84, h = 76`
     - **3-button centered resting positions** (gap `24 px`, total width `84 + 24 + 92 + 24 + 84 = 308`, margins `72 px` each side inside `LW = 452`):
       - `seekDown`: `x = 16 + 72 = 88`
       - `playPause`: `x = 88 + 84 + 24 = 196`
       - `seekUp`: `x = 196 + 92 + 24 = 312`
     - **4-button centered positions** (gap `16 px`, total width `84 + 16 + 92 + 16 + 84 + 16 + 84 = 392`, symmetric margins `30 px` each side inside `LW = 452`):
       - `seekDown`: `x = 16 + 30 = 46` (`translationX = -42f`)
       - `playPause`: `x = 46 + 84 + 16 = 146` (`translationX = -50f`)
       - `seekUp`: `x = 146 + 92 + 16 = 254` (`translationX = -58f`)
       - `skipMusicBtn`: placed at `x = 254 + 84 + 16 = 354`, `y = 442` (animates `alpha 0→1`, `scaleX/Y 0.78→1`, `translationX 18→0`).
     - **Visibility rule:** Show `skipMusicBtn` **ONLY** when:
       - `phase == PH_MUSIC` (scan in progress, so user can see/stop it), **OR**
       - Tuner is actively playing (not muted/paused, not band-scanning, `store.size() > 1`) **AND** the classifier reports **`NON_MUSIC` (speech / talk / ads)** with hysteresis (require `>= 1.5 s` continuous non-music before appearing, and clear immediately when music is confirmed or user manually tunes/seeks).
     - Animate the 3 ↔ 4 transition (`260 ms`, `Ui.OUT` in / `200 ms`, `Ui.IN` out); snap immediately when `!isShown()`.

2. **Re-enable Continuous Multi-Station "Skip to Music" Scanning (`PH_MUSIC`):**
   - Restore `PH_MUSIC` in `RadioPanelView.startFindMusic(boolean forward)`:
     1. Build candidate list via `MusicFinder.buildSearchOrder(store.all(), curBand, curFreq, forward, currentList)`.
     2. If empty, show transient feedback `"No other saved stations"`.
     3. Set `phase = PH_MUSIC`, `queue = order`, `qi = 0`, `savedFreq = curFreq`, `savedBand = curBand`, `musicScanStartMs = uptimeMillis()`.
     4. Call `tuneMusicStep()`: tunes `queue.get(qi)`, updates `SmartPill` (`"Checking " + stationLabel + " (" + (qi+1) + "/" + queue.size() + ")"`) and `banner` with Cancel button.
   - **Per-station evaluation (`evaluateMusicStep()`):**
     - Wait `MUSIC_SETTLE_MS = 900 ms` after tuning for RDS/audio to stabilize, then evaluate every `400 ms` up to `MUSIC_DWELL_MS = 3200 ms` per station:
       - **Early ACCEPT (stop scanning!):**
         - `MusicFinder.classify(...) == MUSIC` (song parsed via `SongSpotter` or confirmed music RDS), **OR**
         - Acoustic classifier (when live FM PCM is available; see §4d) reports `MUSIC` with high confidence (`>= 0.68f` sustained for `>= 1.0 s`).
       - **Early REJECT (immediately skip to `qi + 1`!):**
         - `MusicFinder.classify(...) == TALK_OR_AD` (talk/news station, ad/promo/slogan/news/traffic RT, or talk RDS PTY), **OR**
         - Acoustic classifier (when live FM PCM is available) reports `SPEECH` (`<= 0.30f` sustained for `>= 1.2 s`).
       - **Timeout (`elapsed >= MUSIC_DWELL_MS`) with `UNKNOWN`:**
         - If station is a known music-format station (not in talk list and has no talk RT) and acoustic capture is unavailable: treat as fallback candidate (record `firstUnknownIdx`) and keep checking remaining stations first if any have verified music, OR stop on the first non-talk music station when no acoustic capture exists so the user isn't stuck scanning forever!
         - If acoustic capture IS live and still uncertain after `MUSIC_DWELL_MS`: keep scanning forward to `qi + 1`; if the entire queue finishes with no confirmed music, tune back to `firstUnknownIdx` (or `savedFreq`) and show `"No music found right now"`.
   - **Also unify Home `MediaCard.skipMusic` (`BentoView.java:628`, `HomeActivity.java:1319`):**
     - Show `MediaCard.skipMusic` ONLY when FM radio is playing AND non-music is detected (not unconditionally on every radio station!).
     - Route `HomeActivity.skipRadioToMusic()` through the same multi-station `PH_MUSIC` scanner (ensure `radioPanel` or a headless `RadioMusicScanner` runs the exact same queue + dwell + skip-if-non-music state machine even when Radio panel isn't open).

---

### 4d. Root-Cause Diagnosis & Fix: Why the Music/Speech Detector Thinks Everything Is Music

#### Root Cause Analysis (3 Independent Bugs Found!)

1. **Bug #1 — Hardware Audio Routing on FM Radio (`Visualizer(0)` gets all-zero silence!):**
   - On the Allwinner/NWD K2401 head unit (`mcu_current_source == 4`), analog FM/AM tuner audio routes directly through the hardware audio IC / MCU analog mux, **bypassing Android's `AudioFlinger` mix** (already documented in `MusicVisualizerTest.java:631`: *"Analog FM/AM radio has no AudioFlinger FFT"*).
   - When `Visualizer(0)` receives all zeros:
     - Path A (`MusicVisualizerAudio.java:594–596`): `syntheticMix > 0.5f` forces `musicConfidence = moveExp(musicConfidence, 1f, ...)` → **100% MUSIC!**
     - Path B (`MusicVisualizerAudio.java:134, 599–629`): if `liveAttached && callbacksReceived` (zero-filled FFT frames), `hasLiveSignal` is `false`, `signalEnv` stays `0`, so `bassPresenceAvg` stays stuck at its initial value of **`1f`** (line 134!), `continuityScore = 1f`, yielding `rawMusicScore = 0.40 * 1 + 0 + 0.25 * 1 = 0.65` → `targetConf = 0.25 + 0.75 * clamp01((0.65 - 0.15) / 0.42) = 1.0` → **100% MUSIC EVEN ON TOTAL SILENCE!**
   - Furthermore, `MusicVisualizerAudio` is only ticked inside `CarStageView.doFrame()` — which is **paused whenever `RadioPanelView` is open** (`HomeActivity.java:629, 1114`), and `RadioPanelView` never queries `MusicVisualizerAudio` at all!

2. **Bug #2 — Broken Acoustic Features & Thresholds in `MusicVisualizerAudio.updateMusicConfidence()` (Lines 599–629) EVEN FOR DIGITAL AUDIO (AA / Spotify / Podcasts / BT):**
   - **Male voice lands inside "sub-bass"!** At 48 kHz / 1024-pt FFT (`fMin = 46.875 Hz`, `fMax = 23520 Hz`, 16 log bands):
     - Band 0 = `47–69 Hz`, Band 1 = `69–102 Hz`, Band 2 = `102–151 Hz`.
     - `bandRangeEnergy(targetBands, 0, 3)` sums bands 0–2 (`47–151 Hz`) — **male speech fundamental F0 (85–180 Hz) sits right inside bands 1–2!**
     - Then line 608 multiplies by **`2.2f`**: `instantBassRatio = clamp01((gatedSubBass / (gatedSubBass + gatedMid * 0.85f + 0.01f)) * 2.2f)`. Any male podcast/talk host with 25% energy at 85–150 Hz saturates `instantBassRatio` to **`0.80–1.0`**!
   - **Log compression flattens speech vs music contrast:** `processFftBytes` (lines 375–415) applies `log1p(agg * 0.25) / log1p(32)` *before* computing `gatedSubBass` and `gatedMid`, compressing loud vocal formants and boosting quiet low-frequency rumble/hum.
   - **Broken scoring curve:** `rawMusicScore = 0.40 * bassPresenceAvg + 0.35 * rhythmScore + 0.25 * continuityScore`. Even with **`rhythmScore = 0`** (zero beat!) and `continuityScore = 0.50`, `bassPresenceAvg = 0.80` gives `rawMusicScore = 0.445`, mapped by line 628 `(0.445 - 0.15) / 0.42 = 0.70` → `targetConf = 0.78`. Then `MusicVisualizerLayer.java:484` applies `smoothstep(0.25, 0.68, 0.78) = 1.0` (**100% FULL MUSIC ON PURE SPEECH!**).
   - **Broadband `signalEnv` misses broadcast speech pauses:** Radio DJs & commercials use heavy multiband compression so `livePeakEnergy` rarely drops below `signalEnv * 0.30f` long enough to dent `continuityScore`.

3. **Bug #3 — RDS-Only `MusicFinder.classify()` Gaps (`RadioPanelView.java:2344–2358`):**
   - `MusicFinder.classify` only catches a tiny regex of talk stations (`P1|YLE PUHE|BBC R4|NPR...`) and a narrow `TALK_RT_PATTERN`. Commercial music stations during ads or DJ banter often broadcast station slogans, web URLs, phone/SMS numbers, presenter names, or empty RT — all of which fall into `UNKNOWN` (and previously were either misclassified or triggered the button indiscriminately).

#### Concrete Two-Tier Fix

##### Tier A — Fix Acoustic Music/Speech Classifier in `MusicVisualizerAudio.java` (Digital Audio + Any Live PCM Path)
Extract **4 orthogonal, zero-allocation linear-magnitude features** inside `processFftBytes` (BEFORE `log1p` compression!) and fix the silence bug:

1. **Explicit signal-availability state on `Snapshot`:**
   - Add `public boolean audioSignalAvailable;` (`true` ONLY when live FFT has active non-zero signal `hasLiveSignal && liveAttached && syntheticMix < 0.25f`).
   - When `!audioSignalAvailable`: NEVER report `musicConfidence = 1.0` to the Radio speech detector! (Keep visualizer drive working on synthetic fallback inside `MusicVisualizerLayer` via `syntheticMix`, while exposing `public float liveMusicConfidence;` = `-1f` when no live audio signal exists!)
2. **4 Discriminative Linear-Domain Features (computed inside `processFftBytes`, zero allocations):**
   - **Feature 1 — True Sub-Bass & High-Shimmer Bandwidth (`bandExtremesScore`, 0..1):**
     - Compute linear RMS magnitudes directly from FFT bins:
       - `linSub` = bins `40–85 Hz` (STRICTLY below male speech F0!)
       - `linVocal` = bins `250–3200 Hz` (core speech formants)
       - `linHigh` = bins `5000–14000 Hz` (cymbals, hi-hats, musical harmonics; FM radio rolls off around 15 kHz, speech drops steeply above 4–5 kHz except brief `/s/` sibilants)
     - `subRatio = linSub / (linVocal + 1e-4f)` → `subScore = clamp01((subRatio - 0.06f) / 0.24f)`
     - `highScore = clamp01((linHigh / (linVocal + 1e-4f) - 0.04f) / 0.16f)`
     - `bandExtremes = 0.60f * subScore + 0.40f * highScore` (smoothed with `tau = 2.5 s`, initialized to **`0.5f`**, NOT `1.0f`!).
   - **Feature 2 — 4 Hz Syllabic Modulation Energy (`speechModScore`, 0..1; HIGH = speech, LOW = music):**
     - Speech fluctuates strongly at 3–6 Hz (syllables) with sharp energy valleys (`Low-Energy Frame Ratio` / high coefficient of variation in the 250–3200 Hz vocal envelope).
     - Maintain a 32-slot circular buffer (`~1.6 s` at 20 Hz FFT callback rate) of normalized `linVocal` frame energies (`float[32]`, pre-allocated).
     - Compute `lowEnergyFrac` = fraction of frames `< 0.50f * meanVocal` AND `modDepth = stdDevVocal / (meanVocal + 1e-4f)`.
     - Speech yields `lowEnergyFrac ≈ 0.25–0.50`, `modDepth ≈ 0.60–1.10`; continuous music yields `lowEnergyFrac ≈ 0.02–0.12`, `modDepth ≈ 0.18–0.42`.
     - `steadinessScore = 1f - clamp01((lowEnergyFrac - 0.10f) / 0.28f) * 0.55f - clamp01((modDepth - 0.35f) / 0.55f) * 0.45f`.
   - **Feature 3 — Beat Regularity (`rhythmScore`, 0..1):**
     - Computed strictly from sub-bass (`< 100 Hz`) + high-band (`> 4 kHz`) percussive flux — NOT vocal midrange onsets — using the median-trimmed IOI regularity from Item 2 (`1f - madIoi / (0.35f * medIoi)` when `n >= 3`).
   - **Feature 4 — Spectral Flux Stability / Harmonic Sustain (`sustainScore`, 0..1):**
     - Track tonal peak persistence across consecutive frames in `100–4000 Hz` (music sustains pitched chords/notes across 4–10 frames; speech formants shift rapidly every 2–3 frames).
3. **Calibrated Scoring Formula:**
   ```java
   float rawMusicScore = 0.35f * bandExtremes
                       + 0.30f * steadinessScore
                       + 0.25f * rhythmScore
                       + 0.10f * sustainScore;
   // Calibrated so pure speech (raw ~0.15-0.30) -> targetConf ~0.05-0.25,
   // music (raw ~0.55-0.85) -> targetConf ~0.70-1.00.
   float targetConf = clamp01((rawMusicScore - 0.28f) / 0.40f);
   ```
   - Smooth with `tau = 1.6 s` falling (responsive drop when speech starts) and `tau = 2.0 s` rising (prevents brief music jingles inside an ad from flipping back to music).
   - Expose `boolean isSpeechLikely()` (`audioSignalAvailable && liveMusicConfidence <= 0.32f`) and `boolean isMusicLikely()` (`audioSignalAvailable && liveMusicConfidence >= 0.62f`).

##### Tier B — FM Radio Hardware Audio Probe + Upgraded Hybrid `RadioAudioClassifier` / `MusicFinder`
Because FM radio on Allwinner/NWD head units bypasses `AudioFlinger` (`Visualizer(0)` receives zeros):

1. **Step 1 — Mandatory 1-minute on-device hardware probe (by Gemini 4 Hydrogen during Phase C):**
   - Check `/proc/asound/pcm`, `tinymix` / `dumpsys media.audio_flinger`, and test whether `AudioRecord` with `MediaRecorder.AudioSource.RADIO_TUNER` (or `REMOTE_SUBMIX` / `UNPROCESSED`) receives non-zero PCM while `com.nwd.radio` is playing.
   - **Case 1: `AudioRecord` receives live FM PCM:**
     - Create `RadioAudioClassifier` (background daemon thread, active ONLY while `mcu_current_source == 4` and radio unmuted, paused on ACC-off / `onDestroy`), reading 512-sample blocks at 16 kHz (32 ms frames, ~0.2% CPU), running an in-place radix-2 512-pt real FFT (pre-allocated `float[512]` buffers, zero GC) feeding the exact same 4 Tier-A linear features (`bandExtremes`, `4 Hz syllabic modulation`, `percussive rhythm`, `harmonic sustain`).
     - Fuse acoustic verdict with RDS:
       - `SongSpotter` active song → `MUSIC` (unless acoustic speech sustained `>= 6 s`, which catches stale RDS stuck on the previous song during an ad break!).
       - Explicit talk/ad/promo/slogan RT or talk station → `NON_MUSIC`.
       - Acoustic `SPEECH` sustained `>= 2.0 s` → `NON_MUSIC` (shows 4th Skip-to-Music button!).
       - Acoustic `MUSIC` sustained `>= 1.5 s` → `MUSIC`.
   - **Case 2 (most likely on K2401): FM audio is purely analog-muxed straight to the TDA7729/DSP with NO digital PCM capture path (except cabin mic, which must NOT be used due to road/engine/passenger noise):**
     - Document this hardware fact clearly in `docs/radio-ui-redesign.md` / `RadioPanelView` javadoc.
     - Upgrade `RadioPanelView.MusicFinder` + `RadioController` so RDS-based detection is dramatically smarter and has **zero false positives**:
       1. **Check RDS PTY / TA / TP flags in vendor `RadioFeature` / `RadioController`:** Inspect whether `RadioController` receives RDS `PTY` (Program Type: e.g. `1 = News`, `2 = Current Affairs`, `3 = Information`, `4 = Sport`, `5 = Education`, `6 = Drama`, `8 = Science`, `9 = Varied/Talk`, `16 = Weather`, `17 = Finance`, `20 = Religion`, `21 = Phone-In`, `24 = Jazz`, `10 = Pop`, `11 = Rock`, etc.) or `TA` (Traffic Announcement active!). If exposed by `com.nwd.radio`, PTY talk/news codes and active `TA` give instant, 100% accurate `NON_MUSIC` detection!
       2. **Expand `TALK_RT_PATTERN` & ad/promo/slogan heuristics** (offline, zero allocation):
          - Detect phone numbers (`\b0\d{2,3}[- ]?\d{5,}\b`, `\b\d{4,5}\b` SMS shortcodes), URLs (`\.fi\b`, `\.com\b`, `\.se\b`, `www\.`, `@\w+`, `instagram|facebook|tiktok|whatsapp`), ad/commercial keywords (`tarjous|alennus|kampanja|mainos|uutiset|sää|liikenne|sponsor|promo|call now|text |sms |kuuntele|juontaja|aamu|iltapäivä|show|podcast|haastattelu`), and station-self-promo slogans matching the station's own PS/name without a `" - "` song separator.
       3. **Temporal RT-transition detector (catches ad breaks on music stations!):**
          - Track per-station `boolean hasEverParsedSong` and `long lastSongChangeMs`.
          - If a station *previously* broadcast `Artist - Title` RT (proving it sends live song RT), and its RT transitions to a non-song string (slogan / promo / show title / blank for `> 12 s` after a song), classify it as **`NON_MUSIC`** (ad break or DJ talk)!
       4. **Strict 4th-button rule:** Show `skipMusicBtn` **ONLY** on confirmed `NON_MUSIC` (`TALK_OR_AD`, talk PTY, active TA, RT-transition-to-non-song, or acoustic `SPEECH` if PCM works) — NEVER on `UNKNOWN` silent-RDS music stations!

### Unit Tests & Verification
- Add `MusicVisualizerTest` cases simulating:
  1. Pure male-voice speech spectrum (`85–180 Hz` fundamental + `400–2500 Hz` formants + 4 Hz syllabic pauses) → assert `liveMusicConfidence <= 0.30f` within 3 s.
  2. Full-band music spectrum (`55 Hz` kick + `200–3000 Hz` harmony + `7 kHz` hi-hat + steady energy + 120 BPM beat) → assert `liveMusicConfidence >= 0.72f` within 3 s.
  3. All-zero silence (`Visualizer(0)` on analog FM) → assert `audioSignalAvailable == false` and `liveMusicConfidence < 0f` (never `1.0`!).
- Add `RadioStationStoreTest` / `MusicFinderTest` cases for: ad/URL/phone/slogan RT, temporal transition from `"Artist - Song"` → `"Station Slogan"` returning `TALK_OR_AD`, silent-RDS station returning `UNKNOWN` (hiding 4th button), and multi-station `PH_MUSIC` skipping over 2 consecutive talk stations to land on the 3rd music station.

---

## 5. Overview Camera Framing & Exit Timing

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/DriveCam.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/CarStageView.java` (`planOverview`, lines 1738–1805; `doFrame` overview update, lines 2345–2415)
- `launcher/app/src/test/java/dev/hizpo/launcher/DriveCamTest.java`

### Verified Current Behavior & Exact Root Causes

1. **Why overview zooms out backwards behind the car:**
   - **Shallow elevation (`37°`, `DriveCam.java:10`):** Camera sits at `focus - dir * range * cos(37°)`. At `range = 36 m`, the camera pulls **28.8 m behind the focus point** — way back behind the car, making the turn small and distant.
   - **Backward-biased focus (`fa0 = minA + 0.45f * (maxA - minA)`, `DriveCam.java:244`) & vertical centering (`targetCy = 0.5f * (mHigh - mLow)`, line 287):** Centers the route vertically in the viewport, putting the car high in the frame with wasted empty road behind it instead of anchoring the car near the bottom-third and looking *forward* into the intersection.
   - **Premature entry while `reachM` clips off the turn!** `DriveCam.dynamicStartM()` (`L462–473`) triggers overview at **`36..88 m`** before the turn, while `CarStageView.planOverview()` (`CarStageView.java:1760`) clamps `reachM = Math.min(junctionM + 12f, 44f)`! Whenever `distM > 44 m` (common at 40–60 km/h!), **the actual turn isn't even inside `ovPts`** when overview enters — the camera pulls way back behind the car staring at straight approach road!
2. **Why the car OR the turn/exit falls off-screen:**
   - **Destructive tail-chopping fallback (`DriveCam.java:295–301`):**
     ```java
     if (n <= 3) { fx = ...; range = maxR; break; }
     n = Math.max(3, n - Math.max(1, n / 8));
     ```
     When car + approach + junction + exit exceeds `MAX_RANGE_M = 40f` (which happens whenever `distM > 30 m` at `37°`!), the `while (true)` loop **literally chops the exit and junction points off the end of `pts`** until only a stub near the car remains, OR hits `n <= 3` and gives up!
   - **Frozen world anchor (`DriveCam.java:104–117, 561–642`):** Once `active && ovAnchored`, `setTargetsInternal()` hits `return true;` at line 116 and **completely ignores every subsequent `solve()` update** for the rest of the turn! With `OV_DEADBAND_M = 12f` and `OV_DRIFT_TAU_S = 3.0f`, the camera stays glued to where overview *entered* (30–50 m behind the turn) while the car drives into and through the junction — letting the car or exit drift right off the screen!
3. **Why overview switches back to chase cam too late after the turn:**
   - `HOLD_AFTER_M = 10f`, `dynamicHoldM` (`L475–485`) returns **`8..16 m`** (+4 m for roundabouts = up to **`20 m`**!).
   - `holdUntilM = startDistM + holdAfterM` where `startDistM` is often 5–10 m larger than true junction distance (AA 10 m step quantization + GPS latency).
   - THEN after `active` finally flips `false`, `EXIT_S = 1.85f` seconds (quintic ease) adds **another 1.85 s (~15–25 m of driving)** before chase cam returns! Total lag past the turn: **25–45 meters**.
   - There is no early turn-completion check (heading aligned with exit road / maneuver advanced to a far-away next turn).

### Concrete Design & Code-Level Changes

#### A. Forward-Biased, Higher-Elevation Framing (Stop Pulling Behind the Car)
1. **Raise elevation & camera range headroom (`DriveCam.java`):**
   - `ELEV_DEG`: `37f` → **`50f`** (roundabout: `44f` → **`56f`**).
     - At `50°`, horizontal pullback behind focus is `cos(50°) = 0.643` vs `0.799` at `37°` — **20% less pullback behind the car** AND much clearer top-down intersection geometry!
   - `MIN_RANGE_M`: `20f` → `22f`; `MAX_RANGE_M`: `40f` → **`58f`** (roundabout `56f` → **`74f`**).
   - **Dynamic elevation fallback inside `solve()`:** If `pts` still exceed screen margins at `MAX_RANGE_M` with `elevDeg = 50°`, step elevation smoothly up to **`60°`** (`50° → 55° → 60°`) before ever trimming any post-exit tail!
2. **Forward-biased vertical framing (car low, turn prominent ahead):**
   - Change initial focus along-bias: `fa0 = minA + 0.56f * (maxA - minA)` (forward of midpoint instead of `0.45`).
   - Change vertical target center in `solve()` (`DriveCam.java:287`): instead of centering vertically (`targetCy = 0.5f * (mHigh - mLow)`), bias the solved bounding box slightly lower so the car sits in the lower portion of the unobstructed viewport (`car sy ≈ -0.60..-0.40`), keeping the turn/exit comfortably in the upper-middle unobstructed area (`sy ∈ [-0.15, +0.62]`) — never pushing the car up into the middle with empty road behind it.
   - Tighten `dynamicStartM` (`DriveCam.java:462–473`): enter overview closer so the turn is big and immediately readable:
     - `MIN_START_M = 28f`, `MAX_START_M = 56f` (speed lookahead `speedMps * 3.0f`, clamped `[28, 56]`; roundabout `+8f` → `[34, 64]`).
   - **Fix `CarStageView.planOverview()` `reachM` clamp (`CarStageView.java:1760`):**
     - `float reachM = Math.max(18f, Math.min(Math.max(0f, junctionM) + 16f, 76f));` — NEVER clamp `reachM` below `junctionM + 12f`! Also explicitly append the exact **junction point** and **exit point (12–16 m past junction)** so `solve()` always has them even on long approaches.

#### B. Strict Guarantee: BOTH Car AND Turn/Exit Always On Screen
1. **Replace blind tail-chopping in `DriveCam.solve()` (`DriveCam.java:236–310`):**
   - Pass `int mustKeepCount` (or mark anchor indices: index `0` = car `(0,0)`, `junctionIdx`, `exitAnchorIdx` at ~12 m past junction).
   - **Stage 1:** Solve `(fx, fz, range, elevDeg)` for all `n` points with `range ∈ [minR, maxR]`, trying `elevDeg`, then `elevDeg + 5°`, then `elevDeg + 10°` (capped at `62°`).
   - **Stage 2 (only if an unusually long post-exit tail still doesn't fit):** Trim ONLY points **beyond `exitAnchorIdx`** (`while (n > exitAnchorIdx + 1)`). **NEVER** drop the car `(0,0)`, the junction, or the exit anchor!
   - **Stage 3 (final safety clamp):** If even the mandatory `{car, junction, exitAnchor}` span exceeds `maxR` at `62°` (e.g. a 70 m approach), allow `range` to expand slightly above `maxR` (up to `maxR * 1.25f`) rather than cropping the car or turn off-screen!
2. **Fix world-stabilized overview so car + turn NEVER drift off-screen (`DriveCam.java:104–117, 561–642`):**
   - Keep world-space yaw stabilization (no jarring camera spin mid-turn!), **but DO NOT freeze the entry-time target forever:**
     - Store `ovAnchorWorldX, ovAnchorWorldZ` (the junction + exit anchor in world coords) when overview starts.
     - Every frame while `active`, re-project BOTH the current car position AND the stored turn/exit anchor points through the current world-stabilized camera `(camWorldX, camWorldZ, range, elevDeg, ovYaw)`.
     - Allow `setTargetsInternal()` to continuously refine `(targetRange, targetElev, targetFocus)` via the critically damped spring whenever:
       - The car OR the turn/exit comes within `0.08` NDC of any safe margin (`mLeft, mRight, mLow, mHigh`), OR
       - The car has advanced closer to the turn so the camera can gently glide **forward** toward the intersection (shrinking excess pullback as `distM` shrinks, rather than sitting 40 m behind the car!).
     - Reduce `OV_DEADBAND_M` from `12f` → **`4.5f`** and `OV_DRIFT_TAU_S` from `3.0f` → **`1.2f`** (keeping smooth low-pass damping so there is zero jitter, while actively tracking the car through the turn).

#### C. Earlier Return to Chase Cam After Completing the Turn
1. **Tighten post-turn hold & exit glide (`DriveCam.java`):**
   - `HOLD_AFTER_M`: `10f` → **`3.5f`**
   - `dynamicHoldM(speedMps, roundabout)`: `clamp(2.5f + speedMps * 0.22f, 3.0f, 6.5f)` (roundabout `+2.0f` → `5.0..8.5 m`, down from `12..20 m`!).
   - `EXIT_S`: `1.85f` → **`1.10f`** (still smooth quintic ease, finishes ~0.75 s earlier — ~10–15 m sooner at city speeds!).
2. **Add early turn-completion trigger in `DriveCam.update(...)` (or `DriveCam.noteTurnProgress(...)`):**
   - Pass live `float headingDeg` (car heading) and `float exitBearingDeg` (exit road bearing from `NavMatcher` / `CarStageView.planOverview`) into `DriveCam`.
   - Once `travelled >= startDistM - 3f` (car is at/past the junction):
     - **Heading-aligned early exit:** if `angleDiff(headingDeg, exitBearingDeg) < 16°` AND `travelled >= startDistM + 2.5f`, exit overview immediately (`active = false`) instead of waiting for full `holdUntilM`!
     - **Next-maneuver jump early exit:** if AA/nav advances `distM` to a new distant maneuver (`distM > startThresholdM + 15f` while `travelled >= startDistM * 0.72f` and `prevDistM <= 18f`), shorten remaining hold to `<= 3.0f m` from current `travelled` so overview exits promptly right after clearing the corner.
   - Keep the existing `REARM_M` hysteresis so overview cannot flicker back on immediately.

### Unit Tests (`DriveCamTest.java`)
- Update constant/timing assertions for the new elevation (`50°`), `MAX_RANGE_M` (`58f`), `HOLD_AFTER_M` (`3.5f`), `EXIT_S` (`1.10f`).
- **New framing invariant test (`carAndTurnExitStayOnScreenThroughEntireTurn`):** Simulate a 90° right turn, 90° left turn, sharp 120° turn, and 45 m roundabout from `distM = 60 m` down to `-10 m` past the junction, projecting BOTH `(car)` AND `(junction, exit@12m)` on every frame and asserting **100% of frames keep both car and junction/exit inside `[mLeft, mRight] × [mLow, mHigh]`**!
- **New early-exit test (`exitsPromptlyAfterTurnAligned`):** Assert overview transitions to exit within `<= 4 m` past the junction once car heading aligns with the exit road, and completes chase-cam return within `1.2 s`.

---

## 6. 3D Nav Arrow Walls & Distant Road Anti-Aliasing

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/MapStageLayer.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/MapTileStore.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/WallGate.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/CarStageView.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/MapMesh.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java`
- `launcher/materials/nfs_wall.mat`
- `launcher/materials/map_roads.mat`
- Tests: `MapStageLayerTest.java`, `MapMeshTest.java`, `NavMatcherTest.java`, `RouteCorpusTest.java`

---

### 6a. Permanently Fixing Nav Arrow Walls Popping In/Out While On Screen

#### Verified Root Causes (4 Compounding Bugs Found!)

1. **Bug #1 — `MapStageLayer.wallSignature()` resets `wallVis = 0f` on EVERY snapshot origin shift or minor vertex change (`MapStageLayer.java:449–462, 563–571`):**
   ```java
   long sig = wallSignature(wall.active);
   if (!hasWallSig || sig != wallSig) {
       wallSig = sig; hasWallSig = true; wallVis = 0f;
   }
   ```
   `wallSignature` hashes `Math.round(s.originXm)`, `Math.round(s.originYm)`, `Math.round(s.lengthM)`, and `s.indexCount`. Every ~100 m (or whenever a tile loads), `MapTileStore.build()` creates a new snapshot with a **new `(originXm, originYm)`**! Even for the **exact same physical turn wall**, `originXm/Ym` changes (or `lengthM` shifts by 1 m / `indexCount` changes by 12) → `wallSignature` changes → `MapStageLayer` **hard-resets `wallVis = 0f`**, popping the wall out and regrowing it from the ground!
2. **Bug #2 — Changing side-road blockers unnecessarily rebuilds and re-stages the turn wall (`MapTileStore.java:1885–1892`):**
   ```java
   if (wallChanged || blockersChanged) {
       ...
       listener.onWall(wallMesh, blockerMesh, wall);
   }
   ```
   Every time a side-road guard enters or leaves range, `MapTileStore` rebuilds `wallMesh` and re-uploads it to `MapStageLayer.setWall()`, triggering `stagingDelayFrames = 1` + `wallCommitted` + potential signature reset!
3. **Bug #3 — `WallGate` slams shut on a single frame of `renderLagM > 2.0 m` (`WallGate.java:63`, `CarStageView.java:2166`, `CarTrack.java:166`):**
   - `CarTrack.uncertainBits() & 39` includes bit `32` (`renderLagM > 2.0 m` — a momentary GPS fix delay while cruising cleanly on the locked road!).
   - `WallGate.step` executes `if (open && (!trackCertain || ...)) open = false;` **immediately with 0 ms grace** and resets `sinceOpenS = 1e9f` (forcing a full `HOLD_S = 0.4 s` re-open hold!). That causes the wall to hit `HIDE_GRACE_S = 0.22 s`, fade out, then fade back in 0.4 s later!
4. **Bug #4 — `MapTileStore.sameWall()` compares snapshot-local coordinates (`MapTileStore.java:1968`)** rather than world coordinates, so a snapshot rebuild ALWAYS looks like a "different" wall.

#### Concrete Fix (Zero Regression on `RouteCorpusTest` 0-Wrong Invariant!)

1. **World-space geometric wall identity in `MapStageLayer.java`:**
   - Extend `MapMesh.MeshData` (and `MapStageLayer.Slot`) with world-space anchor coordinates of the wall: `float worldStartX, worldStartZ, worldMidX, worldMidZ, worldEndX, worldEndZ` (computed as `originXm + localX`, `originYm + localZ` in `MapMesh.buildWall()`).
   - Replace `wallSignature(Slot)` with `boolean samePhysicalWall(Slot a, Slot b)`:
     - Returns `true` if `hypot(a.worldMidX - b.worldMidX, a.worldMidZ - b.worldMidZ) <= 14.0f` **AND** the wall start→end direction angle differs by `<= 35°` (or endpoints overlap within 14 m).
   - When `wallCommitted`:
     - If `hadPrevWall && samePhysicalWall(prevWallAnchor, wall.active)`: **PRESERVE `wallVis`** (do NOT reset `wallVis = 0f`!).
     - Only reset `wallVis = 0f` when `wallVis <= 0.02f` (coming from hidden) OR `!samePhysicalWall(...)` (genuinely new junction > 14 m away).
   - Store `prevWallAnchor` whenever `wall.active` is valid and `wallVis > 0.02f` (remembering it for `<= 1.5 s` across brief hide frames so a momentary hiccup doesn't trigger a fresh pop-in).
2. **Decouple `wall` and `blockers` updates in `MapTileStore.java` & `MapStageLayer.java`:**
   - Compare `wall` in **world coordinates** (`originXm + pt.x, originYm + pt.y`) inside `MapTileStore.sameWall(...)` so snapshot origin shifts don't spuriously mark `wallChanged = true`! (Still rebuild `wallMesh` when snapshot origin itself changed so local coordinates stay aligned to the new snapshot, OR pass `boolean samePhysical` so `MapStageLayer` swaps silently without touching `wallVis`.)
   - Split listener delivery or pass `boolean updateWall, boolean updateBlockers` (`onWall(wallMesh, updateWall, blockerMesh, updateBlockers, wall)`): when ONLY `blockersChanged`, **do not re-build or re-stage `wall`** at all!
   - In `MapStageLayer.Slot.set(...)`, ensure when swapping an already-visible wall/blocker with a replacement mesh, the old `active` entity remains attached in the scene until the exact frame the new `staged` entity is committed (it already swaps atomically in `tick()` — preserving `wallVis` makes the swap 100% invisible!).
3. **Separate hard uncertainty from transient GPS render-lag in `WallGate.java` & `CarStageView.java`:**
   - Keep **hard uncertainty** (`bits 1 | 2 | 4`: off-road, candidate-road, misses) **zero-grace instant close** — preserving the exact 0-wrong-wall safety guarantee!
   - Handle **bit 32 (`renderLagM > 2.0 m`)** separately in `WallGate.step(...)`: pass `boolean hardCertain` (`(bits & 7) == 0`) and `boolean lagOk` (`(bits & 32) == 0`).
     - Opening (`!open`) STILL requires BOTH `hardCertain && lagOk`.
     - Staying open (`open`): `!hardCertain` closes **immediately** (`open = false`, zero grace!). `!lagOk` alone increments `badS` (reusing the existing `GRACE_S = 0.5f` debounce) so a brief 150–350 ms late GPS fix while locked to the route never blinks the wall off!
     - Also keep `wallStartOffPathM > CLEAR_OFF_PATH_M` immediate close as before.

---

### 6b. Side-Profile Appearance of Arrow Walls

#### Verified Current Behavior & Root Cause
- `MapMesh.extrudeWallPrism()` (`MapMesh.java:488–568`) builds a `0.36 m` thick box (`WALL_HALF_THICK_M = 0.18f`) with `blending: transparent`, `depthWrite: false`, **`doubleSided: true`, `culling: none`** (`nfs_wall.mat:7–10`), and identical UVs on all 6 faces:
  1. **4× transparent overdraw & double-chevron ghosting:** At any oblique or side-profile viewing angle, BOTH the left and right faces (`0.36 m` apart) render with parallax offset — splitting the animated chevrons and bottom glow strip into a blurred double-vision ghost!
  2. **Edge-on bright blue vertical stripe:** Looking down a wall's side profile stacks front + back + end-cap transparent faces 2×–4× on top of each other, creating a harsh glowing vertical slab/blob.
  3. **Wasted geometry:** The top cap (`v = 0`) is 100% transparent (`smoothstep(0.0, 0.34, 0.0) = 0`) and start/end caps (`u = 0` / `length`) are faded to 0 by `endFade` — dead triangles!

#### Concrete Fix (`MapMesh.java`, `nfs_wall.mat`, `MapStageLayer.java`)

1. **Sleek tapered holographic fin + single-sided exterior faces (`MapMesh.java`):**
   - Replace the thick `0.36 m` opaque-style box with a **tapered thin holographic prism** (`BASE_HALF_THICK_M = 0.09f` at ground `y = 0`, tapering smoothly to `TOP_HALF_THICK_M = 0.02f` at `y = height`):
     - Gives subtle physical thickness and a crisp luminous ground footprint without any double-chevron parallax split!
     - Emit **outward-facing normals** (consistent CCW winding on left & right faces, plus a clean narrow angled **ground glow foot strip** along `y = 0.02 m`, `±0.28 m` wide, optional or integrated via base brightness).
     - **Drop dead top-cap and start/end-cap triangles** (saves ~15% wall vertices/triangles and eliminates end-cap alpha stacking!).
   - Encode face normal direction or require `normal` / `tangents`? Even cheaper on PowerVR GE8300 (zero extra vertex attributes!): use `culling: back`, `doubleSided: false` in `nfs_wall.mat`!
     - Wait — verify winding! For a closed-side ribbon (left outward face + right outward face with outward CCW winding), `culling: back` renders **ONLY the camera-facing side** of the wall at every angle — **instantly cutting overdraw in half (2× faster!) AND completely eliminating double-chevron ghosting!**
2. **Smooth side-profile grazing attenuation (`nfs_wall.mat`):**
   - Keep `quality: low`, `shadingModel: unlit`, `blending: transparent`, `depthWrite: false`, `culling: back`, `doubleSided: false`.
   - Pass a single `uv1` or pack normal XZ? Actually Filament `unlit` + `requires: [uv0, tangents]` OR simply compute the triangle face normal from `dFdx(p)` / `dFdy(p)` in the fragment shader (`vec3 n = normalize(cross(dFdx(p), dFdy(p)));` — standard GLES 3.0 derivative, 3 ALU ops, ZERO extra vertex attributes!).
   - Compute `float ndotv = abs(dot(n, normalize(getWorldCameraPosition() - p)));`
   - Soften extreme edge-on slivers gently: `float profile = smoothstep(0.06, 0.28, ndotv);` (or keep a faint glowing rim `mix(0.22, 1.0, smoothstep(0.04, 0.26, ndotv))`) so as a wall turns edge-on to the camera, it dissolves into a sleek luminous holographic edge instead of a harsh aliased sliver or doubled slab!
   - Parameterize chevron period in `nfs_wall.mat` via a `float period` uniform (default `4.2` for main turn wall, `2.8` for narrow guards — see §6c!) instead of hardcoding `uv.x * 4.2` at line 26!
   - Recompile with `./tools/materials.sh`!
3. **Sharper chevron texture (`MapStageLayer.chevronBitmap()`, lines 630–686):**
   - Increase crisp contrast between the bright cyan/white chevron core and the dark translucent negative space between arrows, and give the bottom ground-edge strip (`up ∈ [0.88, 1.0]`) a clean crisp neon foot glow so walls look anchored to the asphalt from both front and oblique angles.

---

### 6c. Wider Arrow Walls on Narrow Intersections (Eliminating Short Blue Blobs)

#### Verified Current Behavior & Root Cause
- In `NavMatcher.tryBlockerOnEdge()` (`NavMatcher.java:1268–1305`):
  - On narrow residential / one-way side streets (`CLS_MINOR`, `oneway=true`), `baseHalf = 3.1 * 0.7 = 2.17 m` → `compactHalf = max(2.4f, 1.74f) = 2.4 m` → **total width = `4.8 m`**.
- In `MapMesh.buildGuards()` (`MapMesh.java:429–470`):
  - `GUARD_END_FADE_M = 1.0 m` eats `2.0 m` off a `4.8 m` guard → only **`2.8 m` of visible wall**!
  - With `CHEVRON_PERIOD_M = 4.2 m` and `BLOCKER_HEIGHT_M = 3.5 m`, a `2.8 m × 3.5 m` guard is taller than it is wide and fits **less than ONE chevron** — reading visually as an unreadable short blue blob!

#### Concrete Fix (Preserving `0` Guard-Route Overlaps!)

1. **Wider guards + asymmetric far-side extension in `NavMatcher.tryBlockerOnEdge()` (`NavMatcher.java:1268–1325`):**
   - Raise target half-widths while keeping `BLOCK_CLEARANCE_M = 4.6f` (and `RouteCorpusTest`'s 11-point `>= 4.0 m` check) strictly enforced:
     - `fullHalf = Math.max(4.6f, baseHalf + 1.4f)` (≥ 9.2 m wide where clear)
     - `parallelHalf = Math.max(3.8f, Math.min(5.2f, baseHalf + 1.2f))` (≥ 7.6 m wide)
     - `compactHalf = Math.max(3.3f, baseHalf * 0.95f)` (≥ 6.6 m wide)
   - **Asymmetric extension when one side is pinched by the main route:**
     - Add `tryPlaceBlockerAsym(out, cx, cy, nx, ny, leftHalf, rightHalf, ...)` checking the exact same `distToRoute(...) >= BLOCK_CLEARANCE_M` safety gate at all sample points (`0.0, 0.25, 0.5, 0.75, 1.0` along the segment).
     - When symmetric `±fullHalf` fails clearance on an angled narrow mouth, probe which side (`+n` or `-n`) is farther from `route`: keep the route-facing side at `compactHalf` (or safe clearance `>= 2.2 m`) and extend the far side to `fullHalf + 1.8 m` (up to `5.8 m`)! Result: total width reaches **`8.0–9.0 m`** on narrow angled side streets with **zero encroachment toward the driving route**!
   - Also allow stepping slightly further down the side road (`d` up to `24 m` for narrow streets) if an earlier `d` only fit `compactHalf` while a slightly deeper `d` fits `fullHalf`.
2. **Proportional height, tighter end-fade & guard chevron period (`MapMesh.java`, `MapStageLayer.java`, `nfs_wall.mat`):**
   - Lower `BLOCKER_HEIGHT_M` from `3.5f` → **`2.7f`** (main turn wall stays `3.8f` / `4.0f`). Guards immediately read as sleek horizontal chevron barriers instead of tall blue blocks!
   - Tighten `GUARD_END_FADE_M` from `1.0f` → **`0.55f`** (`1.1 m` total fade instead of `2.0 m`).
   - Use **`GUARD_CHEVRON_PERIOD_M = 2.8f`** for blockers (via the new `period` uniform on `blockerMat` in `MapStageLayer` and `u = dist / 2.8f` in `MapMesh.buildGuards()`). Even a minimum `6.6 m` narrow-street guard now displays **`~2.0` complete, crisp, unmistakable chevrons** instead of half a blue blob!

---

### 6d. Distant Road Flashing / Anti-Aliasing

#### Verified Current Behavior & Root Causes
1. **ZERO anti-aliasing while driving (`CarStageView.java:381–388, 523, 2400–2408`):**
   - `view.setAntiAliasing(View.AntiAliasing.NONE)` (no FXAA), AND `setAa(false)` turns **4× MSAA OFF on every single driving frame** (`moving == true`).
   - Simultaneously `DynamicResolutionOptions` (`minScale = 0.72f`, line 526) scales internal resolution down as low as 72% — causing thin distant road ribbons and `0.9 m` dark casings to pop in and out of pixel centers violently.
2. **Severe Depth-Buffer Z-Fighting at Distance (`CarStageView.java:2866`, `MapMesh.java:20–24`):**
   - `camera.setProjection(fov, aspect, 0.15f, 260f, Camera.Fov.VERTICAL)` uses an ultra-close **`near = 0.15 m`**! On a perspective depth buffer, `0.15 m` wastes ~99% of depth precision in the first 15 meters!
   - At `70–150 m` distance (viewed at ~5° grazing elevation), `MapMesh`'s **`1–2 cm` layer spacing** (`Y_CASING = -0.08`, `Y_CASING_MAJOR = -0.07`, `Y_MINOR = -0.06`, `Y_MID = -0.04`, `Y_MAJOR = -0.02`, `Y_CONSTRUCTION = -0.015`, `Y_BORDER = -0.01`) collapses to ~1 ULP of depth precision → **casings and road fills Z-fight and flash rapidly in the distance!**
3. **Sub-pixel high-contrast dark casings stay at 100% contrast out to 95 m (`map_roads.mat:43`):**
   - `float far = 1.0 - smoothstep(95.0, 172.0, length(p.xz));` keeps razor-sharp `0.9 m` dark casings (which project to `< 0.4 px` wide!) at full contrast all the way to 95 m — textbook sub-pixel geometric shimmering!

#### Concrete 60-fps-Safe Fixes (Zero Post-Processing, Zero ACES!)

1. **Fix Depth-Buffer Precision (0% GPU cost — largest single win!):**
   - In `CarStageView.updateCameraProjection()` (`CarStageView.java:2866`): raise `near` from `0.15f` → **`0.75f`** (closest camera-to-car-bumper distance in parked mode is `~6.5 m`, driving mode `~7.5 m`, so `0.75 m` has > 8× safety margin and NEVER clips the car, while boosting distant depth precision by **5.0×** across the entire road network!).
   - In `MapMesh.java:20–24`: widen vertical layer spacing by ~2.5× (imperceptible at driving angles, +2.5× depth margin → **~12.5× combined Z-fighting elimination**):
     ```java
     static final float Y_WATER        = -0.26f;
     static final float Y_CASING       = -0.19f;
     static final float Y_CASING_MAJOR = -0.15f;
     static final float Y_MINOR        = -0.11f;
     static final float Y_MID          = -0.065f;
     static final float Y_MAJOR        = -0.025f;
     static final float Y_CONSTRUCTION = -0.014f;
     static final float Y_BORDER       = -0.006f;
     ```
2. **Distance-Adaptive Casing & Horizon Attenuation in `map_roads.mat` (~3 ALU ops, 0% fps drop):**
   - Look at `MapMesh` palette slots: casings occupy distinct palette `u` coordinates (`SLOT_CASING = 0`, `SLOT_CASING_MAJOR = 1` — verify exact slot constants in `MapMesh.java`!).
   - In `map_roads.mat` fragment shader:
     - Compute `highp float dist = length(p.xz);`
     - Soften overall horizon contrast earlier: `float far = 1.0 - smoothstep(68.0, 152.0, dist);`
     - **Fade sub-pixel casings out much earlier (`40–85 m`)** by checking `u` against the casing slot range (e.g., pass `float casingMaxU` uniform or check `step(uv.x, casingMaxU)` — if it's a casing pixel, multiply `far` by `1.0 - smoothstep(38.0, 82.0, dist)`!). Near the car (`< 40 m`), roads keep crisp dark outlines; in the distance (`> 65 m`), sub-pixel dark casings melt smoothly into the background so thin 1 px roads NEVER strobe black/white!
   - Recompile `map_roads.filamat` via `./tools/materials.sh`.
3. **Tighten Dynamic Resolution Floor & Benchmark 2× MSAA While Driving (`CarStageView.java`):**
   - Raise `DynamicResolutionOptions.minScale` from `0.72f` → **`0.85f`** so distant roads never get crushed to low-res aliasing soup under brief frame spikes.
   - **Device benchmark step for Gemini 4 Hydrogen:** Test **`2x MSAA`** (`sampleCount = 2` on `MultiSampleAntiAliasingOptions`, keeping `setPostProcessingEnabled(false)` and `AntiAliasing.NONE` — NO FXAA/ACES!) during driving on `192.168.1.143:5555`. PowerVR GE8300 is a TBDR GPU where on-chip 2× MSAA resolve is dramatically cheaper than 4× MSAA. Keep 2× MSAA while driving ONLY if frame pacing stays locked at 60 fps (`avg frame time < 13 ms`, zero jank); otherwise keep `moving -> MSAA off` and rely on fixes #1 + #2 + `minScale = 0.85f` (which alone eliminate Z-fighting and sub-pixel casing shimmer!).

### Unit Tests & Benchmark Gates
- `./tools/materials.sh` succeeds cleanly and updates `nfs_wall.filamat` + `map_roads.filamat`.
- `./gradlew :app:testDebugUnitTest` — **100% pass**, including:
  - `MapStageLayerTest`: add test verifying snapshot origin shift (`originXm += 100`) on the same physical world-space wall preserves `wallVis == 1f` (no pop/reset!).
  - `WallGateTest` (or `MapStageLayerTest`): verify brief `lagOk == false` (`< 0.5 s`) keeps open gate open, while `hardCertain == false` closes immediately on frame 1!
  - `MapMeshTest`: verify tapered prism vertex count/winding, `GUARD_CHEVRON_PERIOD_M`, and wider Y layer constants.
  - `RouteCorpusTest`: **0 wrong walls, 0 guard-route overlaps**.
- `MVT_DIR=dump/maptiles tools/route_bench.sh`: **0 wrong walls and 0 guard-route overlaps across all 5 seeds**, and verify guard hit rate / width does not regress.

---

## 7. Adjustable LED Cycle Colors & Speed

**Files:**
- `launcher/app/src/main/java/dev/hizpo/launcher/HeadUnitSettings.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/HardwareSettingsCard.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/SettingsSheetView.java`
- `launcher/app/src/main/java/dev/hizpo/launcher/HomeActivity.java` (ACC-off / screen-off / destroy lifecycle)
- `launcher/app/src/test/java/dev/hizpo/launcher/HeadUnitSettingsTest.java`

### Verified Hardware Mechanism & Capabilities (`MemorySettingService.java` & `docs/head-unit-settings.md`)

- **Physical hardware API:** `android.os.Hardware.setthreeLedenable(int color)` (static JNI method, already called via reflection in `HeadUnitSettings.java:527–529`):
  - `0 = Off, 1 = Red, 2 = Green, 3 = Blue, 4 = Yellow, 5 = Purple, 6 = Cyan, 7 = White` (discrete 3-bit RGB LED states).
- **How vendor `LED_CYCLE` (`color == 8`) works (`MemorySettingService.java:185, 198–209, 384–400, 1722`):**
  - Reads `delay_loop_three_lamp_time` ONCE at service startup from `UpdateConfig.ini` (`3000 ms` on unit; code default `15000 ms`). It has **NO runtime speed intent extra**.
  - On `ACTION_NOTITY_LOOP_THREE_LAMP` with `extra_three_lamp_color >= 8`, it starts its own `Handler` calling `Hardware.setthreeLedenable(1..7)` every `DELAYED_LOOP_TIME` ms.
  - On `ACTION_NOTITY_LOOP_THREE_LAMP` with `extra_three_lamp_color < 8`, it **stops** its handler loop (`removeMessages(1)`).
- **What IS feasible (and unlocks full customization):**
  - Because our launcher can stop the vendor loop (by broadcasting `extra_three_lamp_color = 0` or first active color `< 8`) AND call `Hardware.setthreeLedenable(1..7)` directly, **our launcher can own the cycle loop directly!**
  - Feasible controls:
    1. **Adjustable Cycle Speed:** continuous `500 ms` – `10,000 ms` (`0.5 s` – `10.0 s`, step `0.5 s`, default `3.0 s`).
    2. **Customizable Color Palette (multi-select subset of colors `1..7`):** 7-bit bitmask (`PREF_LED_CYCLE_MASK`, bit `k` = color `k + 1`, default `0x7F` = all 7 colors; enforce at least 1–2 selected colors so mask is never 0). Users can craft custom palettes (e.g., Red + Yellow + White for classic Peugeot 206 warm amber/red, Blue + Cyan + Purple for cool neon, or all 7).
    3. **Cycle Order Mode:** `Sequential` (1→2→3→4→5→6→7 wrapped to selected mask) vs `Random` (non-repeating random pick from selected mask).
- **What is NOT feasible on this hardware (do not promise in UI):**
  - Smooth PWM RGB fading, arbitrary 24-bit RGB colors, or LED brightness dimming — `setthreeLedenable` is strictly discrete 3-bit RGB (`0..7`), and `setTriColor` MCU frame gets no response on this unit (`docs/head-unit-settings.md` §2.2–2.3, §8).

### Concrete Design & Code-Level Changes

#### A. Launcher-Owned LED Cycle Engine in `HeadUnitSettings.java`
1. **New persisted preferences & constants:**
   - `PREF_LED_CYCLE_MS = "led_cycle_ms"` — `LED_CYCLE_MIN_MS = 500`, `LED_CYCLE_MAX_MS = 10000`, `LED_CYCLE_STEP_MS = 500`, `LED_CYCLE_DEFAULT_MS = 3000`.
   - `PREF_LED_CYCLE_MASK = "led_cycle_mask"` — 7-bit mask (`0x01..0x7F`), default `LED_CYCLE_DEFAULT_MASK = 0x7F` (bits 0..6 correspond to `LED_RED (1)` .. `LED_WHITE (7)`).
   - `PREF_LED_CYCLE_RANDOM = "led_cycle_random"` — `boolean`, default `false` (Sequential).
   - Static accessors + clamping helpers (pure Java, testable on JVM!):
     - `clampLedCycleMs(int ms)`, `ledCycleMs(Context)`, `setLedCycleMs(Context, int ms)`
     - `sanitizeLedCycleMask(int mask)` (returns `mask & 0x7F`, falling back to `0x7F` if `0`), `ledCycleMask(Context)`, `setLedCycleMask(Context, int mask)`
     - `ledCycleRandom(Context)`, `setLedCycleRandom(Context, boolean random)`
     - `nextCycleColor(int currentColor, int mask, boolean random, int randomIndex)` (pure deterministic helper for unit testing!)
2. **Thread-safe cycle scheduler (zero leaks, zero fighting with vendor service):**
   - Use a single lazily-created `Handler(Looper.getMainLooper())` (or single-thread daemon `ScheduledExecutorService` so it runs off the UI thread — **prefer a dedicated single-thread `HandlerThread` / `ScheduledExecutorService`** because `Hardware.setthreeLedenable` is a Binder/JNI call and shouldn't block the UI thread!).
   - Keep `private static volatile int activeCycleColor = LED_OFF;` and `private static ScheduledFuture<?> cycleTask;`.
   - **When `setLedColor(ctx, LED_CYCLE)` (or `reapplyLedColor(ctx)` when stored color is `LED_CYCLE`) is called:**
     1. Persist `PREF_LED_COLOR = LED_CYCLE` (and write vendor setting `Settings.System` = `LED_CYCLE` OR first color? **Important:** write `PREF_LED_COLOR = LED_CYCLE`, and broadcast `ACTION_NOTITY_LOOP_THREE_LAMP` with `extra_three_lamp_color = firstSelectedColor` (`< 8`) so **`MemorySettingService` explicitly cancels its own 3 s timer** and never collides with our custom timer!).
     2. Immediately apply the first active color from `mask` via `invokeSetThreeLed(firstColor)` (fails safe silently if reflection unavailable).
     3. Schedule repeating task every `ledCycleMs(ctx)` ms: picks next color in `mask` (sequential or non-repeating random), calls `invokeSetThreeLed(nextColor)`.
     4. If `Integer.bitCount(mask) == 1`, apply that single color and do not schedule a timer.
   - **When `setLedColor(ctx, color)` is called with any non-cycle color (`0..7`):**
     - Cancel `cycleTask` immediately (`stopLedCycle()`), broadcast `ACTION_NOTITY_LOOP_THREE_LAMP` with `color`, and call `invokeSetThreeLed(color)`.
   - **When speed / mask / random changes while `ledColor(ctx) == LED_CYCLE`:**
     - Reschedule `cycleTask` cleanly with the new interval / palette immediately so the user sees the new speed/colors live!
   - **ACC-off / Screen-off / Destroy lifecycle (`HomeActivity.java`):**
     - Call `HeadUnitSettings.stopLedCycle()` on `ACTION_MCU_ACC_OFF`, `ACTION_SCREEN_OFF`, and `HomeActivity.onDestroy()`.
     - Existing `HeadUnitSettings.reapplyLedColor(this)` calls on `onCreate`, `onResume`, and `triggerWakeArrival()` automatically restart the cycle on wake!

#### B. Expandable LED Cycle Controls in `HardwareSettingsCard.java` & `SettingsSheetView.java`
1. **Dynamic card height in `SettingsSheetView.java` (lines 93, 130–141):**
   - Currently `private final int systemY;` is `final` (line 93), computed once at construction.
   - Refactor `hardwareY` as a `final int` (starting Y of `hardwareCard`), and replace `systemY` with computed helpers `deviceY()`, `systemY()`, `aboutY()` plus `relayoutFromHardware()` (called via `hardwareCard.onHeightChanged(this::relayoutFromHardware)`):
     - Updates `hardwareCard` height, repositions `deviceCard`, `systemCard`, `aboutCard`, and updates `content.getLayoutParams().height = contentHeight()`.
2. **Collapsible Cycle Config Sub-Section in `HardwareSettingsCard.java`:**
   - Placed between `ledRow` (`LED_Y = 636`, `LED_ROW_H = 86`) and `screenOffBtn`:
     - Collapsed height (`ledColor != LED_CYCLE`): `CYCLE_EXTRA_H = 0` → `CARD_H` unchanged!
     - Expanded height (`ledColor == LED_CYCLE`): `CYCLE_EXTRA_H = 148 px`:
       - **Row 1 (y + 0, h = 68):** `"Cycle speed"` label (left) + live `"3.0 s"` value (right) + `SliderView` (`500..10000`, step `500`, `19..313`).
       - **Row 2 (y + 72, h = 72):** `"Cycle colors"` label (left) + compact `"Order"` / `"Random"` pill toggle button (right, `w = 80, h = 28, r = 14`), and underneath: **7 interactive color toggle chips** (Red, Green, Blue, Yellow, Purple, Cyan, White — `34×34` touch targets, `24 px` color dots with accent ring + tiny white checkmark when included in mask, dimmed `0.25` alpha when excluded; tapping toggles bit in `PREF_LED_CYCLE_MASK`, blocking unchecking if only 1 color remains!).
   - Reposition `screenOffBtn` via `Ui.move(screenOffBtn, 19, SCREEN_OFF_Y + extraH, 294, 44)` whenever Cycle expands/collapses, and fire `onHeightChanged` so `SettingsSheetView` reflows smoothly.
   - Apply full day/night theme support in `applyTheme(Theme t)` and refresh from `HeadUnitSettings` in `refresh()`.

### Unit Tests & On-Device Verification
- `HeadUnitSettingsTest.java`:
  - Test `clampLedCycleMs` (bounds `500..10000`, step rounding).
  - Test `sanitizeLedCycleMask` (`0 → 0x7F`, high bits masked off, single-bit preserved).
  - Test `nextCycleColor` sequential wrapping across sparse masks (e.g. Red + Blue + White = `0b1000101` → `1 → 3 → 7 → 1`) and random mode never repeating the immediately previous color when `bitCount >= 2`.
- **On-device verification (`192.168.1.143:5555`):**
  - Verify `SettingsSheetView` scrolls cleanly when LED Cycle expands/collapses with zero card overlap.
  - Select `LED_CYCLE`, adjust speed to `0.5 s` and `5.0 s`, toggle subset of colors (e.g. Red + Blue), verify via logcat / physical button LEDs that vendor `MemorySettingService` does NOT interfere and LEDs cycle at the configured speed & palette.
  - Verify `stopLedCycle()` cleanly stops the timer on screen-off / destroy.

---

## Final Verification & Head-Unit Testing Checklist

After all phases are implemented:

1. **Shaders:**
   ```bash
   ./tools/materials.sh
   ```
2. **Full JVM Unit Tests:**
   ```bash
   cd launcher && ./gradlew :app:testDebugUnitTest
   ```
   All tests must pass (including `DriveCamTest`, `MusicVisualizerTest`, `MapStageLayerTest`, `MapMeshTest`, `NavMatcherTest`, `RouteCorpusTest`, `RadioStationStoreTest`, `HeadUnitSettingsTest`).
3. **5-Seed Offline Route Benchmark (Mandatory Safety Gate):**
   ```bash
   MVT_DIR=dump/maptiles tools/route_bench.sh
   ```
   Verify **`0` wrong walls** and **`0` guard-route overlaps** across all 5 seeds.
4. **Head-Unit Install & Visual/FPS Verification (`192.168.1.143:5555`):**
   - `adb connect 192.168.1.143:5555 && ./tools/launcher.sh install`
   - Never send `ACTION_KEY_VALUE` via `adb`; test stalk keys via `--es open` only.
   - Verify 60 fps during driving simulation (`--es sim ...`), checking:
     - Overview framing (elevated, forward-biased, car + turn + exit always on screen, crisp early exit after turn).
     - Nav arrow walls (zero pop-in/out across snapshot shifts & blocker changes, clean side profile with zero double-chevron ghosting, wide readable chevrons on narrow side streets).
     - Distant roads (no flashing/z-fighting/casing strobing).
     - Music visualizer wind-line speed (slow ballad vs upbeat track).
     - Now Playing smooth text + art crossfades.
     - AA Voice button smooth connect/disconnect hide + listening ripple animation.
     - Radio first-open smooth animation, smooth long-press delete confirm, 4th transport skip-to-music button (only on non-music) + multi-station scan.
     - Settings → Hardware → LED Cycle speed slider, color chips, Order/Random toggle.
   - **Mandatory cleanup after testing:** reset all debug overrides (`--es sim off --es nav off --es gps off --es map 0`) and leave `dev.hizpo.launcher/.HomeActivity` in the foreground.
