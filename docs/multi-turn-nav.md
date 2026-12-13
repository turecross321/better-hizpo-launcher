# Multi-Turn & Rapid Back-to-Back Navigation Analysis

Investigation and architectural plan for how the 206 Home Launcher handles rapid back-to-back maneuvers (20–40 m apart), why it currently shows only one turn at a time, where frames/meters are lost during Turn 1 → Turn 2 handoffs, and concrete designs for both **Android Auto / Z-Link** (single-maneuver protocol) and **multi-turn sources** (`RouteSim`, OsmAnd AIDL, future phone companion).

---

## Executive Answer

**Will the launcher only show one turn at a time?**

- **Under Android Auto / Z-Link (today's primary car source): Yes — one turn at a time is a hard protocol limit.** Z-Link's `Metadata_loop` (`127.0.0.1:1555`) forwards Android Auto's legacy Instrument Cluster protobufs (`NavigationNextTurnEvent` + `NavigationNextTurnDistanceEvent`), which carry **only a single next maneuver**. Under the strict **0-wrong-wall** rule, the launcher must never guess Turn 2 before AA announces it.
- **However, today's Turn 1 → Turn 2 handoff is much slower than necessary — and can completely drop Turn 2 when turns are 20–35 m apart at 40–50 km/h.** A combination of `NavFeed` split-packet emission, `NavMatcher`'s `expect < 12 m` new-lock guard, `WallGate`'s `0.4 s` warm-up (`HOLD_S`), `CarStageView`'s `200 ms` off-path cache, `MapStageLayer`'s `260 ms` fade-in, and `DriveCam`'s `HOLD_AFTER_M = 22 m` vs. `OVERVIEW_MIN_M = 18 m` mismatch can eat **0.58–1.28 s (5–18 m)** — or cause a **100% wall blackout** and an abrupt camera zoom-in right inside Turn 2.
- **What we can build:**
  1. **Tier 1 (AA / Z-Link, zero guessing):** Cut Turn 1 → Turn 2 wall handoff to **< 150 ms** (typically 25–130 ms), eliminate the `expect < 12 m` chained-turn blackout, and chain `DriveCam` smoothly through back-to-back turns without zooming back in.
  2. **Tier 2 (multi-turn sources: `RouteSim`, OsmAnd AIDL, future phone companion / Directions API):** Add an optional `secondary` maneuver to `NavFeed.NavInfo`, render a **single continuous chained ribbon** in `NavMatcher` when Turn 2 is ≤ 45 m after Turn 1 (zero extra GL draw calls), and show a compact **`"Then left"`** sub-pill in `NavCardView`.

---

## 1. Current Behavior on Rapid Back-to-Back Turns (20–40 m Apart)

### 1.1 Protocol Limit: Android Auto / Z-Link (`NavFeed.java`)

Confirmed from `NavFeed.java` (lines 28–32, 410–466) and `docs/nav-integration-research.md` §1.1 (disassembly of `libzjL10001.so.orig`):

| Packet Type | Z-Link Handler | Fields Sent | Multi-Turn Support? |
|---|---|---|---|
| `32` (`TYPE_AA_NAVI_STATUS`) | `navi_status_handle` | `status` (`0=UNAVAIL, 1=ACTIVE, 2=INACTIVE`) | No |
| `2` (`TYPE_AA_TURN`) | `NavigationNextTurnEvent_handle` | `road`, `turn_side`, `event`, `image`, `turn_number`, `turn_angle` | **Single maneuver only** |
| `3` (`TYPE_AA_DISTANCE`) | `NavigationNextTurnDistanceEvent_handle` | `distance_meters`, `time_to_turn_seconds` (ignored), `display_distance_e3`, `display_distance_unit` | **Single distance only** |

- AA sends no `secondary_maneuver`, no maneuver list, and no "then turn X" string on port 1555.
- **Split-packet hazard in `NavFeed.handlePacket()` (lines 266–286):** `TYPE_AA_TURN` and `TYPE_AA_DISTANCE` arrive as two separate TCP frames, and `emitIfChanged()` runs after *each* frame. When AA flips from Turn 1 to Turn 2, `TYPE_AA_TURN` updates `road`/`turnEvent`/`turnSide` to Turn 2 **while `distanceMeters` still holds Turn 1's stale `0–10 m`**. That emits a transient `(Turn 2, 0..10 m)` `NavInfo` snapshot before `TYPE_AA_DISTANCE` arrives with `25 m`.

### 1.2 Pipeline Trace & Bottlenecks

Tracing every stage from `NavFeed` to screen when Turn 2 is 25 m after Turn 1:

#### 1. `MapTileStore.java` — Tick Scheduling & `shownWall` Hold
- **Dispatch (`setGuidance()`, line 407):** Calls `bg.post(this::ensureTick)`, which invokes `tick()` immediately on the `MapMatch` thread rather than waiting for `MATCH_PERIOD_MS = 250 ms`. However:
  - Between `setGuidance()` calls (1 Hz GPS), re-evaluation waits up to **`250 ms`** (avg `125 ms`).
  - `bg` is shared with `build()` (100 m snapshot rebuilds, ~30–120 ms on Allwinner), so a `setGuidance()` post can queue behind a rebuild.
- **Wall hold vs. `wallFarAhead()` (`tick()`, lines 691–698, 730–734):**
  ```java
  && (wall == null ? WallHold.reasonAllowsHold(matcher.reason) : wallFarAhead(wall, g))
  ```
  - `wallFarAhead()` checks whether the new wall's start point `xy[0..1]` is `> 35.0 m` from the car.
  - Because Turn 2's wall starts `APPROACH_M = 18 m` before Turn 2, when Turn 2 is 25 m past Turn 1, Turn 2's wall start is only `~7 m` past Turn 1 (`<= 35 m`). **Good news:** if `NavMatcher` succeeds (`wall != null`), `wallFarAhead()` is `false` and `MapTileStore` switches to Turn 2 immediately — it does *not* block Turn 2.
  - **Bad news:** if `NavMatcher` returns `null` (e.g. transient `0 m` packet, `expect < 12 m`, or GPS not yet on Turn 1's exit edge), `WallHold.reasonAllowsHold()` is `true` for `"maneuver too close"`, `"no matching junction"`, `"maneuver already passed"`, and `"distance"`. `MapTileStore` therefore keeps Turn 1's wall (`EXIT_M = 26 m` past Turn 1!) alive until `1.5 m` before its end — which **literally spans the entire 25 m segment right through Turn 2's junction**.
- **Guards (`holdGuards()`, line 755):** Clears old guards immediately when `navKey` changes and `distanceMeters < 45 m`. (Works well.)

#### 2. `NavMatcher.java` — The `expect < 12 m` Blackout & 1 Hz GPS Edge Lag
- **Maneuver flip resets all lock state (lines 168–174):** Changing `lockKey` clears `lastLockedWall = null`, `hypTracks.clear()`, and `matchTick = 0`.
- **1 Hz GPS edge lag:** If AA flips to Turn 2 while the car's latest 1 Hz GPS fix is still on Turn 1's *approach* edge (just before or inside Turn 1), `updateHmm()` snaps to Turn 1's approach edge. `searchAhead()` follows `continuation()` straight past Turn 1 instead of turning onto `predictedExitEdge`, so `NavMatcher` returns `"no matching junction"` until the next GPS fix lands on Turn 1's exit edge (**0–1000 ms**, avg **500 ms**).
- **Critical blackout — `expect < 12 m` new-lock guard (lines 284–291):**
  ```java
  if (expect < 12f) {
      ...
      if (!best.track.wasLocked) return refuse("maneuver too close for new lock");
  }
  ```
  On a 25 m spacing at 40–50 km/h (11.1–13.9 m/s), if Turn 2 isn't matched within the first ~1.0 s (11–14 m), `expect` drops below `12 m`. Because Turn 2 has never been locked (`wasLocked == false`), **`NavMatcher` permanently refuses Turn 2 — 0 frames of Turn 2 wall are ever shown.**
- **Unnamed-competitor delay (line 308):** If an unnamed side street is within `tol` (~15–20 m), `NavMatcher` requires `seenCount >= 2`, which only increments on distinct `in.navMs` updates (+1.0 s at 1 Hz AA distance updates).

#### 3. `CarStageView.java` + `WallGate.java` — 200 ms Off-Path Cache & 400 ms `HOLD_S` Warm-Up
- In `onWall()` (lines 328–330), `wallCheckMs = 0L` forces an immediate `distanceToPathAhead()` check on the next frame.
- **Instant gate closure on 1-frame gap (`CarStageView.java:1998`, `WallGate.java:42`):**
  ```java
  wallAllowed = wallGate.step(elapsedMs / 1000f, wallTrackCertain, wallInfo != null ? wallOffPath : 999f)
  ```
  If `wallInfo` is `null` for **even 1 frame (16.7 ms)** during the Turn 1 → Turn 2 transition, `999f > CLEAR_OFF_PATH_M (18 m)` **immediately closes `WallGate`** (bypassing `GRACE_S = 0.5 s`).
- **200 ms stale off-path penalty (`CarStageView.java:1991`):** If `onWall()` arrives 1 frame before `CarTrack` finishes turning onto Turn 1's exit edge, the immediate check computes `wallOffPath > 18 m` (closing `WallGate`) and caches that stale reading for **`200 ms` (12 frames)**.
- **400 ms warm-up (`WallGate.HOLD_S = 0.4f`):** Once closed, `WallGate` refuses to show Turn 2's wall for **`400 ms` (24 frames)** of consecutive good frames.

#### 4. `MapStageLayer.java` — Wall Fade-In / Fade-Out Constants
- `wallFade` uses exponential easing (line 355):
  - Fade-out: $\tau_{\text{out}} = 140\text{ ms}$ (drops to ~6% alpha during a 400 ms gate closure).
  - Fade-in: $\tau_{\text{in}} = 260\text{ ms}$ → **180 ms (11 frames)** to reach 50% alpha, **418 ms (25 frames)** to reach 80% alpha.
- If `WallGate` never closed, `wallFade` stays at `1.0` (0 ms fade delay, instant mesh swap). If `WallGate` closed, the driver pays `HOLD_S` + fade-in sequentially.

#### 5. `DriveCam.java` — Overview Cliff (`HOLD_AFTER_M = 22 m` vs. `OVERVIEW_MIN_M = 18 m`)
Look at `DriveCam.java` lines 17–19 and 250–289:
- `OVERVIEW_START_M = 40 m`, `OVERVIEW_MIN_M = 18 m`, `HOLD_AFTER_M = 22 m`.
- **Bug A — Failed re-arm:** `armed` only resets when `distM > REARM_M (100 m) || distM < 0 || distM > lastDistM + 15f`. If Turn 1's last reported distance was `10 m` and Turn 2 is `20–25 m` away, `distM > 10 + 15` is **false** — `DriveCam` never knows a new maneuver started!
- **Bug B — Guaranteed zoom-in cliff for any spacing `< 40 m`:**
  1. Turn 1 triggers overview at 40 m before Turn 1 (`holdUntilM = 40 + 22 = 62 m`).
  2. At `travelled = 40 m`, the car passes Turn 1 and AA flips to Turn 2 (`25 m` away). While `travelled` counts from `40 m` to `62 m`, `planOverview()` actually starts framing Turn 2 and the springs (`SPRING_W = 2.0 rad/s`) smoothly glide toward it.
  3. At `travelled = 62 m` (**22 m past Turn 1 — only 3 m before Turn 2!**), `travelled >= holdUntilM` fires and checks:
     ```java
     if (canStart && armed && distM <= OVERVIEW_START_M && distM >= OVERVIEW_MIN_M && ...)
     ```
     Because `distM = 3 m < OVERVIEW_MIN_M (18 m)`, the check **fails** and sets `active = false`.
  4. **Mathematical consequence:** Because `HOLD_AFTER_M + OVERVIEW_MIN_M = 22 + 18 = 40 m`, **every Turn 2 closer than 40 m after Turn 1 forces `DriveCam` to abort overview and zoom back into chase view right as the car enters Turn 2** (3 m before a 25 m turn, 13 m before a 35 m turn).

---

### 1.3 Quantitative Loss Table (Two Turns 25 m Apart)

Total time available between Turn 1 and Turn 2 (25 m):
- **30 km/h (8.33 m/s):** `3.00 s` (180 frames @ 60 fps)
- **40 km/h (11.11 m/s):** `2.25 s` (135 frames @ 60 fps)
- **50 km/h (13.89 m/s):** `1.80 s` (108 frames @ 60 fps)

| Scenario | Latency Breakdown (to 50% wall alpha) | Total Time Lost | Frames Lost (60 fps) | Meters Lost @ 30 km/h | Meters Lost @ 40 km/h | Meters Lost @ 50 km/h |
|---|---|---|---|---|---|---|
| **Best case** (GPS on exit edge, gate stays open) | ~25 ms thread/match + 0 ms gate + 0 ms fade | **~25–40 ms** | 2–3 | 0.2–0.3 m (1%) | 0.3–0.4 m (2%) | 0.3–0.6 m (2%) |
| **Gate-closed case** (1-frame null or `wallOffPath > 18 m`) | 0–200 ms check + 400 ms `HOLD_S` + 180 ms fade-in | **580–780 ms** | 35–47 | 4.8–6.5 m (19–26%) | 6.4–8.7 m (26–35%) | 8.1–10.8 m (32–43%) |
| **Typical 1 Hz GPS lag + gate closed** | ~500 ms GPS fix + 0–200 ms check + 400 ms `HOLD_S` + 180 ms fade-in | **1,080–1,280 ms** | 65–77 | 9.0–10.7 m (36–43%) | **12.0–14.2 m → BLACKOUT*** | **15.0–17.8 m → BLACKOUT*** |

*\*Blackout: Once `> 13 m` of the 25 m segment has elapsed before first match, `expect < 12 m` triggers `NavMatcher`'s new-lock guard and Turn 2 receives **0 frames (100% lost)**, while `WallHold` keeps Turn 1's 26 m exit wall on screen right through Turn 2.*

---

## 2. Architectural Improvements

### 2.1 Tier 1: Near-Instantaneous Turn 1 → Turn 2 Handoff Under AA / Z-Link (`< 150 ms`, 0 Wrong Walls)

No guessing of Turn 2 before AA sends it. Every change preserves `0` wrong walls and `0` guard-route overlaps.

#### Change 1 — Coalesce Split Turn/Distance Packets in `NavFeed`
- **Problem:** `TYPE_AA_TURN` arrives before `TYPE_AA_DISTANCE`, emitting `(Turn 2, stale 0–10 m)` which resets `NavMatcher`, trips `expect < 12 m`, and flashes `0 m` on `NavCardView`.
- **Design (`NavFeed.java`):**
  - When `decodeTurnEvent()` changes `(turnEvent, turnSide, turnNumber, road)`, invalidate `distanceMeters = -1; distance = "";` and hold emission for up to **40 ms** (or until `TYPE_AA_DISTANCE` arrives on the same socket loop — on localhost TCP they arrive `< 5 ms` apart).
  - If `TYPE_AA_DISTANCE` arrives within 40 ms, emit the complete `(Turn 2, 25 m)` snapshot atomically. If not (e.g., destination/depart with no distance), emit after 40 ms.

#### Change 2 — Priority Match Tick on Maneuver Flip (`MapTileStore`)
- **Problem:** `setGuidance()` posts to the tail of `bg`, which can queue behind `onPosition()` / `build()`, and periodic re-ticks wait `MATCH_PERIOD_MS = 250 ms`.
- **Design (`MapTileStore.java`):**
  - Track `lastGuidanceNavKey` inside `setGuidance()`. When the maneuver key changes, cancel any pending `ensureTick` callback and post `bg.postAtFrontOfQueue(this::ensureTick)` so Turn 2 matches immediately (~5 ms) ahead of non-urgent tile bookkeeping.
  - While `nav.active && nav.distanceMeters >= 0 && nav.distanceMeters <= 45`, shorten `MATCH_PERIOD_MS` from `250 ms` to **`100 ms`** (matching is `< 1 ms` CPU on the `MapMatch` background thread; zero GL/main-thread impact).

#### Change 3 — Safe Chained-Turn Matching in `NavMatcher` (Eliminate 1 Hz GPS Lag & `expect < 12 m` Blackout)
- **Problem:** (a) When AA flips to Turn 2 while the last 1 Hz GPS fix is still on Turn 1's approach edge, `searchAhead()` walks straight past Turn 1 instead of along Turn 1's locked exit edge; (b) if Turn 2 is `< 12 m` away when first seen, `expect < 12 m` permanently refuses it.
- **Design (`NavMatcher.java`):**
  1. **Seed `searchAhead()` through `predictedExitEdge`:** Keep `lastTurnNode` and `predictedExitEdge` from the previously locked Turn 1 (valid for `<= 4 s` after Turn 1 was locked). When `lockKey` changes to Turn 2 and `snap.edge` is still Turn 1's approach edge within `18 m` of `lastTurnNode`, add a walk seed into `pq` starting at `predictedExitEdge` with initial distance `distToTurn1Node + predictedExitEdge.lengthM`. Because Turn 1 was already locked with high posterior, walking `approach → predictedExitEdge → Turn 2` is deterministic and matches Turn 2 **up to 1 full second earlier** without waiting for the next GPS fix.
  2. **Lower new-lock floor from `12 m` to `4 m` for chained turns only:** Track `boolean chainedFromLock` (true for the first 3 s after `lockKey` flips from a locked Turn 1). When `chainedFromLock` is true and `best` lies on `predictedExitEdge` (or its unambiguous continuation) with `best.posterior >= 0.80f` (or `best.nameMatch >= 1`), allow locking down to `expect >= 4f` instead of `12f`. Unchained maneuvers keep the strict `12 m` floor.

#### Change 4 — Smarter `WallHold` Release on Close Turn 2 (`MapTileStore`)
- **Problem:** When Turn 2 is `< 35 m` away and momentarily unmatched (`wall == null`), `WallHold` keeps Turn 1's `EXIT_M = 26 m` wall alive right through Turn 2's junction.
- **Design (`MapTileStore.java`):**
  - When `navKey` has flipped to a new maneuver with `distanceMeters >= 0 && distanceMeters < 35`, only hold `shownWall` (Turn 1) while the car is still turning through Turn 1's corner (e.g., remaining length along `shownWall` `> 12 m` — i.e., drop Turn 1's straight exit tail once the car has exited the apex so Turn 1's wall never overlaps Turn 2's intersection).

#### Change 5 — Zero-Warmup Chained Handoff in `WallGate` + 50 ms Off-Path Recheck in `CarStageView`
- **Problem:** A 1-frame `wallInfo == null` or 1-frame `wallOffPath > 18 m` closes `WallGate`, costing `200 ms` (stale off-path cache) + `400 ms` (`HOLD_S`) + `180 ms` (fade-in to 50%) = **780 ms**.
- **Design (`WallGate.java`, `CarStageView.java`, `MapStageLayer.java`):**
  1. **`WallGate` chained-turn handoff:** Add `private float closedSinceOpenS = 999f;` (tracks how long ago the gate was last `open`). When `good` (`trackCertain && wallStartOffPathM <= MAX_OFF_PATH_M`) and `closedSinceOpenS <= 0.6f`, use a reduced `CHAIN_HOLD_S = 0.05f` (3 frames) instead of `HOLD_S = 0.4f`. Still close immediately on `!trackCertain` or `wallStartOffPathM > CLEAR_OFF_PATH_M` — **zero relaxation of spatial/track certainty**.
  2. **`CarStageView` fast off-path recheck:** Change line 1991 from `200L` to **`50L` whenever `!wallAllowed`** (keep `200L` once the gate is open and steady). `track.distanceToPathAhead()` is a short polyline scan (~0.02 ms), completely negligible at 20 Hz while acquiring a wall.
  3. **`MapStageLayer` snappier re-fade:** When `wallFade` is rising and was recently active (within 0.6 s), use $\tau_{\text{in}} = 120\text{ ms}$ (50% alpha in **83 ms**, 80% in **193 ms**) instead of `260 ms`.

#### Change 6 — Seamless `DriveCam` Overview Chaining
- **Problem:** `HOLD_AFTER_M (22 m) + OVERVIEW_MIN_M (18 m) = 40 m` guarantees `DriveCam` exits overview and zooms back to chase view right inside any Turn 2 closer than 40 m, and `distM > lastDistM + 15f` misses Turn 2 re-arming when Turn 2 is 20–25 m away.
- **Design (`DriveCam.java`, `CarStageView.java`):**
  1. Pass `int maneuverKey` (hash of `turnEvent, turnSide, turnNumber, road`) into `DriveCam.stepOverview()`. Set `armed = true` whenever `maneuverKey != lastManeuverKey` (in addition to the existing distance re-arm).
  2. **Chain while already in overview:** Inside the `else` (`active == true`) branch, **before** waiting for `travelled >= holdUntilM`, check:
     ```java
     if (canStart && armed && distM <= OVERVIEW_START_M && distM >= 5f) {
         armed = false;
         startDistM = distM;
         travelled = 0f;
         holdUntilM = distM + HOLD_AFTER_M;
         ageS = Math.min(ageS, 15f); // prevent 40 s timeout across 3-4 chained turns
         failS = 0f;
     }
     ```
     - `OVERVIEW_MIN_M = 18 m` remains unchanged for *entering* overview from chase view (prevents late zoom-out).
     - When **already in overview**, any Turn 2 between `5 m` and `40 m` smoothly extends `holdUntilM` and lets the critically damped springs (`SPRING_W = 2.0 rad/s`) glide directly to Turn 2 with zero zoom-in/zoom-out bounce.

#### Expected Result After Tier 1 (25 m spacing, 30–50 km/h)
- `NavFeed` coalescing: `5–30 ms`
- `MapTileStore` front-of-queue tick + `predictedExitEdge` search: `5–20 ms` (no 1 Hz GPS wait)
- `WallGate` chained handoff: `0 ms` (stays open) or `50 ms` (recheck + 50 ms chain hold)
- `MapStageLayer` fade: `0 ms` (stays at `1.0`) or `83 ms` (50% alpha at $\tau = 120\text{ ms}$)
- **Total Turn 1 → Turn 2 handoff: `25–140 ms` (2–9 frames, `0.3–1.9 m` at 50 km/h), 0% blackouts, smooth continuous overview camera.**

---

### 2.2 Tier 2: Showing 2 Turns at Once for Multi-Turn Sources

Applies to `RouteSim` / `RouteReplay` (bundled test routes), OsmAnd AIDL, and a future phone-companion / Google Directions API feed. Android Auto leaves the secondary field `null` and is unaffected.

#### 1. Data Model: Optional `NextTurn` on `NavFeed.NavInfo`
Add an immutable, nullable `secondary` field to `NavFeed.NavInfo` (preserving all existing constructors and `equals`/`hashCode`):

```java
static final class NextTurn {
    final int turnEvent, turnSide, turnNumber, turnAngle;
    final int gapMeters; // distance from primary maneuver to this maneuver
    final String road;
    // immutable constructor, equals, hashCode
}
```
- `NavInfo` gets `final NextTurn secondary;` (nullable; `null` for AA/Z-Link).
- **`RouteSim` / `RouteReplay` integration:** Add `RouteSim.nextTwo(float d)` (or `nextAfter(Maneuver m)`): if `m2.atM - m1.atM <= 150f`, attach `NextTurn(m2.event, m2.side, m2.number, 0, Math.round(m2.atM - m1.atM), m2.road)` to `NavInfo`.

#### 2. 3D Guidance: Chained Continuous Ribbon in `NavMatcher`
- **When to chain:** Only when:
  1. Primary Turn 1 is confidently locked (`best1.posterior >= MIN_POSTERIOR`), AND
  2. `nav.secondary != null` with `nav.secondary.gapMeters <= 45` (the exact range where Turn 1's `EXIT_M = 26 m` and Turn 2's `APPROACH_M = 18 m` overlap!).
- **Matching Turn 2:**
  - Run `searchAhead()` starting from `best1.exit` (at `dist = best1.exit.lengthM`) with `expect = secondary.gapMeters` and tighter tolerance `tol2 = 6f + 0.12f * secondary.gapMeters`.
  - Score Turn 2 with the same Bayesian posterior, requiring `best2.posterior >= 0.78f` (stricter than primary) and passing the unnamed-competitor check.
  - **Fail-safe rule:** If Turn 2 is ambiguous or below `0.78f`, ignore Turn 2 and build Turn 1's normal wall alone. Never degrade or risk Turn 1.
- **Chained ribbon geometry (`buildChainedPath(best1, best2)`):**
  - Concatenate: `APPROACH_M (18 m)` before Turn 1 → Turn 1 ring/junction → connecting edges between Turn 1 and Turn 2 → Turn 2 ring/junction → `EXIT_M (26 m)` past Turn 2.
  - Smooth with Chaikin (2 iters) + 2.0 m resample, same as `buildPath()`.
  - **Offset handling on S-turns (Left → Right or Right → Left):** Compute offset side at Turn 1 (`off1 = ±WALL_OFFSET_M`) and Turn 2 (`off2 = ±WALL_OFFSET_M`). If `off1 == off2` (e.g. Right → Right), use constant offset. If `off1 != off2` (chicane), smoothly linearly interpolate the lateral offset across the connecting segment (or keep the ribbon on the **outside of Turn 1** through Turn 1 and smoothly cross to the **outside of Turn 2** mid-straight — or simply emit two sub-strips in the same `MapMesh` with a 4 m clean break at the midpoint of the connecting straight so the wall never cuts diagonally across the driver's lane!).
    - **Recommended:** **Two non-overlapping strips in one `MapMesh`** when `off1 != off2` (Turn 1 wall clipped at midpoint of connecting straight; Turn 2 wall starts at midpoint + 2 m on the opposite side), and **one continuous strip** when `off1 == off2`. That guarantees the wall **never crosses the drivable lane** and uses **zero extra GL entities, zero new shaders, and zero extra draw calls** (60 fps locked).
- **Guards/blockers safety (`NavMatcher.guards()`):**
  - When a chained Turn 2 is active, add Turn 2's connecting chain, ring, and `best2.exit` (plus `beyond2`) to `routeEdges` and `route` in `guards()`. This guarantees Turn 1's side-road guards **never** block Turn 2's exit road (`0` guard-route overlaps preserved).
- **For gaps `45–150 m`:** Do **not** draw a second 3D wall yet (keeps the 3D scene uncluttered and avoids ambiguity about which turn is first); show Turn 2 in `NavCardView`'s `"Then ..."` sub-pill only, and seamlessly hand off the 3D wall via Tier 1 as Turn 1 completes.

#### 3. HUD: `"Then left"` Sub-Pill in `NavCardView`
- **Trigger:** `info.active && info.secondary != null && info.secondary.gapMeters <= 150`.
- **Layout inside `NavCardView` (`WIDTH = 332`, zero allocations in `onDraw()`):**
  - Place a compact pill (`height = 28 px`, corner radius `14 px`) in the **top-right header row** aligned with the `"NEXT TURN"` eyebrow (`y ≈ 14..42`), or directly below the progress bar if vertical space permits. Top-right opposite `"NEXT TURN"` is ideal because it requires **zero card height change** and sits right next to the primary maneuver's eye-line!
  - Contents:
    - Mini vector arrow (`16×16` scaled from `Maneuver.of(secondary)` into pre-allocated `Path thenActive, thenHead` fields — zero `onDraw` allocations).
    - Short label: `"Then left"`, `"Then right"`, `"Then 2nd exit"`, etc. (plus `"· 25 m"` if width fits, ellipsized via `Ui.fit()`).
  - Colors: `Theme.fill` pill background, `Theme.ink` / `Theme.ink2` arrow and text.
  - When `info.secondary == null` (AA / Z-Link), the pill is hidden and `NavCardView` is pixel-identical to today.

---

## 3. Prioritized Implementation & Verification Plan

| Phase | Scope | Files Touched (when implemented) | Risk | Verification Gate |
|---|---|---|---|---|
| **P1 (Quick wins, biggest real-car impact)** | `DriveCam` maneuver-key re-arm + continuous overview chaining; `WallGate` chained-turn handoff; `CarStageView` 50 ms off-path recheck while closed; `MapStageLayer` 120 ms re-fade | `DriveCam.java`, `WallGate.java`, `CarStageView.java`, `MapStageLayer.java` | Very low | `DriveCamTest` (25 m & 35 m back-to-back turns stay in overview), `WallGateTest` (chained handoff opens in ≤ 50 ms, still closes immediately on `uncertain`/`> 18 m`) |
| **P2 (Eliminate AA blackout & 1 Hz lag)** | `NavFeed` 40 ms turn+distance coalescing; `MapTileStore` front-of-queue tick + 100 ms near-turn tick + `WallHold` apex release; `NavMatcher` `predictedExitEdge` lookahead + `4 m` chained-turn floor | `NavFeed.java`, `MapTileStore.java`, `NavMatcher.java` | Low–Med | 5-seed corpus benchmark (`MVT_DIR=dump/maptiles tools/route_bench.sh`): **0 wrong walls, 0 guard-route overlaps**; new `NavMatcherTest` rapid-turn (20 m / 25 m) cases |
| **P3 (True 2-turn display for multi-turn sources)** | `NavFeed.NavInfo.secondary` (`NextTurn`); `RouteSim` / `RouteReplay` populating `secondary`; `NavMatcher` chained ribbon (`<= 45 m`, split-strip on S-turns) + guard route-edge protection; `NavCardView` `"Then ..."` sub-pill | `NavFeed.java`, `RouteSim.java`, `RouteReplay.java`, `NavMatcher.java`, `NavCardView.java` | Low | `RouteCorpusTest` (0 wrong walls, 0 guard overlaps with chained ribbons), `ManeuverTest`, on-device 60 fps check via `render fps` log |

### Key Invariants to Verify in Benchmarks
1. **0 wrong walls and 0 guard-route overlaps** across all 5 seeds (`MVT_DIR=dump/maptiles tools/route_bench.sh`) — non-negotiable.
2. **Synthetic rapid-turn suite:** Add 20 m, 25 m, and 35 m `LR` (chicane) and `RR` (double-right) test cases at 30, 40, and 50 km/h:
   - Tier 1 (AA single-turn mode): Turn 2 wall visible within `< 150 ms` of AA flip, `0` Turn 2 blackouts, `DriveCam.overviewActive()` remains `true` continuously across both turns.
   - Tier 2 (multi-turn mode): Chained ribbon covers both turns cleanly without crossing the drivable lane on `LR` chicanes.
3. **Locked 60 fps on head unit:** Zero new `.mat` shaders, zero per-frame allocations in `NavCardView.onDraw()` or `MapStageLayer.step()`, single `MapMesh` for chained walls.
