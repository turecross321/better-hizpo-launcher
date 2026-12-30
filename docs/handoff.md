# Session Handoff — better-hizpo-launcher

_Updated: 2026-12-10_

## Workflow Preference
- **Antigravity agents** going forward: **Gemini 4 Neon** plans, **Gemini 4 Hydrogen** executes.

## Current Workspace State
- An interrupted Sonnet agent left partial edits in three files:
  - `launcher/app/src/main/java/dev/hizpo/launcher/MapTileStore.java`
  - `launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java`
  - `launcher/app/src/test/java/dev/hizpo/launcher/RouteCorpusTest.java`
- `cd launcher && ./gradlew testDebugUnitTest -q` currently reports **89 tests, 1 failure**:
  - `NavMatcherTest.exitsPastWhichTheRouteGoesStraightAreBlockedEvenWithoutAWall`: `ramp, side street east and west expected:<3> but was:<2>`
- Nothing has been committed in git (`launcher/` and `tools/` are untracked; `README.md` has local edits).
- Benchmark tile cache: `dump/maptiles` (40 OpenFreeMap z14 `.pbf` tiles).
  - Run unit tests: `cd launcher && ./gradlew testDebugUnitTest -q`
  - Run 5-seed benchmark: `MVT_DIR=dump/maptiles tools/route_bench.sh`
  - Build & install on unit: `cd launcher && ./gradlew assembleDebug -q && cd .. && adb connect 192.168.1.143:5555 && ./tools/launcher.sh install`

## Already Done
- **Real GPS OSM map + NFS chevron guidance wall** in Driving View (`MvtDecoder`, `RoadGraph`, `NavMatcher`, `MapMesh`, `MapTileStore`, `MapStageLayer`, `map_roads.mat`, `nfs_wall.mat`, 400 MB disk cache + 7 km prefetch + `tools/map_prefetch.py`).
- **AA protocol findings (legacy `docs/zlink.md`, now handled by `aa-receiver/`, `docs/navigation-map.md`)**: `NavFeed` uses port `1555` (`Metadata_loop`); AA sends only maneuver metadata (`NaviStatus`, `NavigationNextTurnEvent`, `NavigationNextTurnDistanceEvent`, `InstrumentClusterInput`), no route geometry, warnings, closures, or search.
- **25-route OSRM corpus + 5-seed benchmark** (`tools/route_bench.sh`): 0 wrong walls and 0 guard-route overlaps across all 5 seeds; worst-seed matcher coverage ~80.4%, modeled screen coverage ~74.7%.
- **Red crosses replaced by blue animated arrow guards** (currently ~35.5% worst-seed junction coverage; cap 12 guards).
- **Settings "Route test" card**: 25 bundled routes running offline with speed multiplier, start/stop, live wall counters, and summary.
- **Bottom-right swipeable nav/trip card**: dots hidden when nav is inactive, visible during active nav.
- **Media/Radio/Settings fixes**:
  - Now Playing `0:00` stuck seek bar decoupled from 3D `busy` flag (`BentoView`, `HomeActivity`, `NavFeed`).
  - Instant `"Disconnecting…"` / `"Connection lost"` feedback in `SettingsSheetView.LinkCard`.
  - Music remembers user-paused state across restarts (`LocalMedia` — built, not yet live-tested).
  - Radio preset skip after auto-resume (`RadioController` — installed, not yet live-tested).
  - Map fades out after 3 s parked (`CarStageView` — not yet live-tested).

## Remaining Work (Priority Order)

### 1. Stabilize Interrupted Edits
- Audit and fix/reconcile partial edits in `NavMatcher.java`, `MapTileStore.java`, and `RouteCorpusTest.java`.
- Restore green unit suite (`./gradlew testDebugUnitTest`) and green 5-seed benchmark (`MVT_DIR=dump/maptiles tools/route_bench.sh`) with **0 wrong walls** and **0 guard-route overlaps**.

### 2. Driving View Navigation Polish (Current Milestone)
- **Blue arrow guards at every junction & side-road mouth**: improve coverage well beyond 35.5% along the known/predicted route ahead (never blocking the route or guessing past an unknown next turn) and make guards taller, clearly visible, and smoothly faded at their edges.
- **Arrows vanishing mid-turn**: stop walls from dropping during turns (~7% of modeled frames; 38/219 frames in an on-device turn log) while keeping all safety tests intact.
- **Sharp-turn car tracking**: per-frame step ratio was clamped to ~1.67×, but hairpin routes still showed large errors vs. truth path; make car path-following smooth and road-locked through tight turns.
- **Turn overview camera**: currently off by default because it shrank the car and framed poorly. Rework framing so car, junction, and exit stay clearly visible and unobstructed by the right-side cards/rail, verify with live frames across turns on the unit, then re-enable by default.

### 3. On-Device Verification (`192.168.1.143:5555`)
- Visually check on device: road seams, white flashes (grow-in animation fix), and yellow roads drawing in front of buildings (depth bug — still inconclusive).
- Verify live: smooth turn countdown in the bottom-right nav card, music staying paused across restart, radio preset skip after auto-resume, map fade-out after 3 s parked & return on move, night-mode styling for map/buildings/walls, and locked ~60 fps.
- Live road test with real Android Auto phone + in-car GPS (all nav testing so far is simulated/replayed).

### 4. Future Milestone — Full Nav App Replacement & Car Electronics
- Universal search bar (choose which nav app to search through), navigation warnings/hazards, closed-road overlays (like Waze), and optional Google Directions API routes (if `GOOGLE_MAPS_API_KEY` is provided).
- **Car Electronics & Windshield Risk LED ("206 IO Hub")** — Planned / deferred (not implemented yet); full hardware BOM, USB-CDC protocol, Phase 1 windshield risk LED, and Phase 2 bidirectional 12 V I/O architecture documented in [`docs/car-electronics-plan.md`](car-electronics-plan.md).
