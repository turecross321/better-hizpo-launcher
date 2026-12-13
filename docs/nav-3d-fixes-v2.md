# 3D Navigation & Camera Fixes v2 — Root-Cause Analysis & Implementation Spec

Concrete, implementation-ready engineering spec for Gemini 4 Hydrogen addressing three verified live-drive defects in `/home/ture/.t3/projects/hizpo-re`.

## Engineering Invariants (Non-Negotiable)

1. **Locked 60 fps on the head unit** (`192.168.1.143:5555`, Allwinner Android 10, PowerVR GE8300):
   - Zero per-frame heap allocations on the GL/render thread (`CarStageView.doFrame`, `CarTrack.step`, `DriveCam`, `MapStageLayer.step`) or UI thread.
   - All road-graph matching, dual-carriageway inference, and mesh building stay on `MapTileStore`'s background threads.
2. **Zero misleading navigation arrows**:
   - Strictly **`0` wrong walls** and **`0` guard-route overlaps** across all 5 seeds in `RouteCorpusTest` (`MVT_DIR=dump/maptiles tools/route_bench.sh`).
   - Fail safe (draw nothing) whenever a junction or carriageway direction is ambiguous.
3. **Offline-first**:
   - All fixes operate purely on local `.pbf` tiles and `.hmap` (`CompactTile`) packs with zero network dependency.
4. **No git commits** unless explicitly requested.

---

## Issue 1: Nav Arrow Telling the Car to Turn Into a Wrong-Way / 5 m-Too-Early Street

> **Live-drive report:** *"a nav arrow told the car to drive on a road going the wrong way instead of driving 5 meters further and driving through the right way."*

### 1.1 How One-Way Edges Are Currently Represented & Traversed

- **`MvtDecoder.java:434, 449, 469–472`:**
  - Reads MVT `transportation` tag `oneway`: `int ow = asInt(v); oneway = ow == 1 || ow == -1; reverse = ow == -1;`.
  - When `reverse == true`, reverses the polyline via `RoadGraph.reversed(xy)`.
  - In the 40-tile Helsinki corpus (`dump/maptiles`), Planetiler/OpenFreeMap emits `oneway` as `sint64(1)` (5,723 features) and reverses OSM `oneway=-1` geometries before encoding.
- **`RoadGraph.java:349–368` (`addEdge`):**
  - If `meta.oneway == true`, creates **only** directed edge `fwd` (`a -> b`, `fwd.reverse = null`, added to `a.out` and `b.in`).
  - If `meta.oneway == false`, creates both `fwd` (`a -> b`) and `rev` (`b -> a`) with `fwd.reverse = rev; rev.reverse = fwd;`.
- **`NavMatcher.java` & `CarTrack.java`:**
  - Graph traversal only iterates `node.out` (never traverses `node.in` backwards), and `updateHmm` / `CarTrack.find` only snap to directed edges in `g.edges` within heading tolerance (`42°` / `45°`).
  - Therefore, when a road **is** accurately tagged `oneway=1` going the opposite way, `node.out` does not contain a wrong-way edge.

### 1.2 Verified Root Causes (6 Mechanisms That Produce a Wrong-Way / 5 m-Too-Early Arrow)

Direct inspection of the code and the 40-tile Helsinki corpus (`dump/maptiles`) revealed **six concrete mechanisms** by which a guidance wall still points into a wrong-way / 5 m-too-early street:

1. **Unfiltered `access=no` (contraflow bus/tram lanes, no-entry exits, gated access mouths) in `MvtDecoder.java:445–473` & `CompactTile.java:240–272`:**
   - Inspection of `dump/maptiles` shows **279 drivable-classed ways tagged `access="no"`** (`service`: 249, `minor`: 23, `primary`: 4, `tertiary`: 3). In Finland/Europe these are frequently contraflow bus/tram cut-throughs, exit-only mouths, or closed/gated lanes sitting 5–8 m alongside the legal carriageway.
   - `MvtDecoder.parseFeature` completely ignores `access`, and `CompactTile.filterAndEmitFeature` drops `access` without filtering `access="no"` (so offline `.hmap` packs lose the tag too).
   - Also in `MvtDecoder.java:449`: `asInt(v)` returns `0` if a tile source encodes `oneway` as `"yes"` or boolean `true`; and `MvtDecoder` ignores `layer` (present in 34/40 tiles), so `RoadGraph.sameLevel()` (`RoadGraph.java:180`) only compares `bridge`/`tunnel` booleans and can falsely X-join stacked `layer` crossings.

2. **Missing `oneway=1` on one side of a divided dual carriageway (and zero RHT carriageway-side awareness in `RoadGraph` / `NavMatcher`):**
   - Inspection of just 10 Helsinki tiles in `dump/maptiles` found **150 opposite-oneway dual-carriageway pairs** (`3.5–12 m` apart), plus **4 mixed pairs** where one carriageway has `oneway=1` and the parallel carriageway `6.8–8.7 m` beside it has `oneway=0` (e.g., `('tertiary', ow=0)` `6.8 m` parallel to `('tertiary', ow=1)`, and `('minor', ow=0, access='no')` `7.9 m` parallel to `('tertiary', ow=1)`), plus **2 both-two-way parallel pairs**.
   - When an opposing near carriageway lacks `oneway=1` in OSM/MVT, `RoadGraph` makes it **two-way**, placing a **wrong-way edge** in `N1.out` 5–8 m before the real `oneway=1` carriageway at `N2`!
   - Neither `RoadGraph` nor `NavMatcher.evalNode()` (`NavMatcher.java:779–844`) uses traffic handedness (`RoadGraph.rightHandTraffic`) or parallel-oneway sibling detection:
     - In right-hand traffic, turning **LEFT** onto the **near** carriageway of a parallel pair (when a parallel carriageway in the same direction sits `3.5–15 m` further ahead) sends the car **the wrong way down the opposing carriageway**.
     - Turning onto an untagged `oneway=0` edge running `3.5–14 m` parallel to an explicit `oneway=1` carriageway of equal/higher class heading the same way on the **wrong side** (to the right of a RHT one-way carriageway = opposing traffic!) is a wrong-way entry.

3. **`MvtDecoder.attachNames()` (`MvtDecoder.java:619–657`) cross-pollutes street names onto 5 m-away wrong-way/service lanes while leaving sibling carriageways unnamed:**
   - `attachNames` probes only **one midpoint** per `RoadWay` against `transportation_name` segments within **`10 m`** (`bestDist2 = 100f`) using `Math.abs(dot) > 0.7f` (ignoring direction and road class).
   - Consequently, a parallel service/exit/`access=no`/opposing lane 5 m away steals the exact target street name (`nameMatch = 2`, `+1.9` log-evidence), while the real carriageway 5 m further can stay unnamed (`nameMatch = 0`) if its single midpoint falls `> 10 m` from the label segment.
   - At a shared node, `anySideName` (`NavMatcher.java:832`) immediately discards the unnamed real exit!

4. **`NavMatcher.searchAhead()` (`NavMatcher.java:636–655`) stops dead on `AMBIGUOUS` inside the distance window — hiding the real junction 5 m further!**
   ```java
   if (ws.dist >= expect - tol) {
       evalNode(node, cur, ...); // evaluates N1 (5 m too early), adds C1
   }
   RoadGraph.Edge next = continuation(node, cur);
   if (next == AMBIGUOUS) {
       if (!ws.viaSlip && ws.dist < expect - tol) routeUncertain = true;
       continue; // BUG: never sets routeUncertain, never visits N2 5 m further!
   }
   ```
   - Because `ws.dist >= expect - tol`, `routeUncertain` is **not** set when `continuation(N1, cur) == AMBIGUOUS`. The search terminates at `N1`, never visiting `N2` 5 m further, leaving the 5 m-early exit `C1` as the **sole** candidate (`posterior ≈ 0.85 > 0.68`)!

5. **Dead-end / wrong-way-trap short stubs & over-eager `viaSlip` matching (`NavMatcher.java:658–703, 828–843`):**
   - `evalNode()` never checks whether a short (`<= 25 m`) turn exit `o` actually has any legal onward continuation at `o.to`. A short two-way crossover/stub that terminates at an **incoming-only one-way street** (`o.to.out` contains only `o.reverse`) is accepted as a valid turn!
   - `searchAhead` slip-lane exploration (`NavMatcher.java:663`) treats any two-way edge with `cur.name.equals(alt.name)` as a slip lane (`!alt.oneway` not rejected), and `resolveSlipLanes` (`NavMatcher.java:693–699`) removes `main` in favor of `slip` whenever `slip.err <= main.err + 6f` and `hypot(main.node, slip.node) < 30f` — allowing a parallel lane 5–6 m early to suppress the true main turn!

6. **`NavMatcher.buildPath()` (`NavMatcher.java:1404–1432`) Chaikin corner-cutting bends the arrow wall 4.5–6 m early across the near carriageway + asymmetric offset sign:**
   - When the approach segment into `N2` has no vertex within `12–18 m` of `N2`, `chaikin(pts, 2)` interpolates `0.25 * P0 + 0.75 * P1`, cutting the corner **4.5–6.0 m before `N2`**. On a divided road with 5–6 m carriageway spacing, even a correctly matched `N2` wall visually bends early across the near wrong-way carriageway!
   - Line 1430 (`float offset = net > 12f ? -WALL_OFFSET_M : WALL_OFFSET_M;`) uses end-to-end `net > 12f`, which places slight right turns (`<= 12°`) or right turns that curve back left onto the **inside** (wrong side) of the turn.

### 1.3 Concrete Implementation Spec (Issue 1)

#### A. `MvtDecoder.java` & `CompactTile.java` — Filter `access=no`, preserve `layer`, harden `oneway` & `attachNames`
1. **`MvtDecoder.java` (`parseFeature`, lines 432–474):**
   - Parse `access` and `layer`:
     - `String access = ""; int layer = 0;`
     - `case "access": access = String.valueOf(v); break;`
     - `case "layer": layer = asInt(v); break;`
   - Harden `oneway` parsing (line 449):
     ```java
     case "oneway": {
         int ow = asInt(v);
         if (ow == 0 && (Boolean.TRUE.equals(v) || "yes".equalsIgnoreCase(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)))) {
             ow = 1;
         }
         oneway = ow == 1 || ow == -1;
         reverse = ow == -1;
         break;
     }
     ```
   - Filter non-drivable access in `isTransport` (right after `service` filter at line 464):
     - Drop features where `"no".equals(access) || "private".equals(access)`.
     - *(Keep `"destination"` and `"permissive"` so residential destinations still route.)*
   - Add `final int layer;` to `MvtDecoder.RoadWay` (default `0` via backward-compatible overload) and `RoadGraph.Line` (default `0` via overload so existing unit tests compile untouched).
2. **`CompactTile.java` (`filterAndEmitFeature`, `LAYER_TRANSPORT`, lines 240–272):**
   - Read `access` and `layer`:
     - If `"no".equals(access) || "private".equals(access)`, `return;` (skip the feature just like `driveway`/`parking_aisle`).
     - Keep `"layer"` tag in `keptKeys`/`keptVals` so `.hmap` packs match raw `.pbf` tiles identically.
3. **`MvtDecoder.java` (`attachNames`, lines 619–657):**
   - Sample up to **3 points** along `rw.xy` (25%, 50%, 75% of arc length) instead of a single midpoint so long dual carriageways don't miss their name label.
   - Tighten matching radius for `CLS_SERVICE` from `10 m` (`100f`) down to **`3.5 m`** (`12.25f`) so parallel service/access lanes 5–9 m from an arterial never steal the arterial's name.
   - For non-service roads, keep `10 m` fallback radius, but score by `d2` (closest perpendicular match wins across the 3 probes; if two labels tie within `1 m`, prefer the one matching more probes).

#### B. `RoadGraph.java` — Exact level matching & Dual-Carriageway One-Way Inference
1. **`RoadGraph.sameLevel(Line a, Line b)` (line 180):**
   - Check `a.layer == b.layer && a.bridge == b.bridge && a.tunnel == b.tunnel;` so stacked grade-separated ways never form fake X-junctions.
2. **Parallel Dual-Carriageway Sibling Inference (`RoadGraph.inferDualCarriagewayOneway()`, called right before `indexEdges()` in `RoadGraph.build()`):**
   - Purpose: Fix broken OSM/OpenFreeMap tags where one carriageway of a divided road is `oneway=1` and its parallel sibling `3.5–13 m` away is missing `oneway=1` (`oneway=0`), without affecting normal two-way streets or frontage roads.
   - For each two-way edge pair `(e, e.reverse)` with `!e.oneway && !e.roundabout && e.roadClass >= MvtDecoder.CLS_MINOR && e.roadClass <= MvtDecoder.CLS_TRUNK && e.lengthM >= 12f`:
     - Query nearby edges (or check `edges` via a lightweight grid pass) for a **parallel `oneway=true` edge `p`** (not `p.roundabout`, not `p.ramp`, `p.lengthM >= 12f`, `Math.abs(p.roadClass - e.roadClass) <= 1`, same `bridge`/`tunnel`/`layer`) such that:
       1. Bearings are parallel or anti-parallel within `15°`: `|angleDiff(e.startBearingDeg, p.startBearingDeg)| <= 15°` (orient `e` to match `p`'s direction; call that `eSame` and its opposite `eOpp`).
       2. Midpoint of `eSame` projects onto `p` (parameter `t ∈ [0.1, 0.9]`) with **perpendicular lateral separation `3.5 m <= perp <= 13.0 m`**, and both endpoints of the overlapping span stay within `±2.5 m` of `perp` (truly parallel, not diverging).
       3. Compute signed side of `eSame` relative to `p`'s travel direction:
          - `side = cross(dir(p), mid(e) - proj_on_p)` (`> 0` means `e` is to the **LEFT** of `p`, `< 0` means `e` is to the **RIGHT** of `p`).
       4. In **Right-Hand Traffic (`rightHandTraffic == true`)**:
          - Traffic on the **LEFT** side of a divided road flows in the **OPPOSITE** direction of `p`!
          - Therefore, if `e` sits to the **LEFT** of `p` (`side > 0` in RHT; `side < 0` in LHT), AND `e` shares the same non-empty name as `p` (or both have `roadClass >= CLS_TERTIARY` and no contradictory different names), mark `eSame` as **`suspectWrongWay = true`** (a new `boolean suspectWrongWay` flag on `RoadGraph.Edge` — **do NOT delete `eSame` from `RoadGraph.edges`** so `CarTrack` can still snap if a car genuinely drives on it, and existing `RoadGraph` edge-count tests remain untouched!).
          - Symmetrically, if `e` sits to the **RIGHT** of `p` in RHT (same direction, e.g. parallel collector lane), `eOpp` (the opposite-direction half) is marked `suspectWrongWay = true`.

#### C. `NavMatcher.java` — Eliminate 5 m-Too-Early / Wrong-Way Matches & Corner-Cut Walls
1. **Reject `suspectWrongWay` exits in `evalNode()` (`NavMatcher.java:783, 828`) and `searchAhead()`:**
   - In `evalNode`: skip `if (o.suspectWrongWay) continue;` (and in `searchAhead` slip-lane exploration: skip `if (alt.suspectWrongWay) continue;`).
   - In `updateHmm` (`NavMatcher.java:412`): apply a `-2.5f` emission penalty to `e.suspectWrongWay` edges so the HMM strongly prefers the legal carriageway.
2. **Reject dead-end / trapped short stubs in `evalNode()` (`NavMatcher.java:828–843`):**
   - Add helper `isTrappedStub(RoadGraph.Edge o)`:
     - Returns `true` if `o.lengthM <= 25f` AND `o.to` has **zero** outgoing edges other than `o.reverse` AND `Math.hypot(o.to.x, o.to.y) < 580f` (not clipped at the `650 m` snapshot boundary).
   - In `evalNode`: if `isTrappedStub(o)` and `!(nm == 2 && o.lengthM >= 15f)`, `continue;` — never point a guidance wall into a short stub that dead-ends at an incoming one-way street!
3. **Fix `searchAhead()` aborting on `AMBIGUOUS` inside the distance window (`NavMatcher.java:642–655`):**
   - Change lines 642–646:
     ```java
     RoadGraph.Edge next = continuation(node, cur);
     if (next == AMBIGUOUS) {
         if (!ws.viaSlip) {
             if (ws.dist < expect - tol) {
                 routeUncertain = true;
             } else if (ws.dist <= expect + tol) {
                 // Inside the maneuver window, probe forward-ish branches up to 25 m so a real
                 // junction 5-15 m further is never hidden behind an ambiguous split at N1!
                 float probeLimit = Math.min(expect + tol, ws.dist + 25f);
                 for (RoadGraph.Edge fwd : node.out) {
                     if (fwd == cur.reverse || fwd.roundabout || fwd.suspectWrongWay) continue;
                     if (Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, fwd.startBearingDeg)) <= 40f
                             && ws.dist + fwd.lengthM <= probeLimit && visitedMain.add(fwd)) {
                         List<RoadGraph.Edge> nc = new ArrayList<>(ws.chain.size() + 1);
                         nc.addAll(ws.chain);
                         nc.add(fwd);
                         pq.add(new WalkState(fwd, ws.dist + fwd.lengthM, nc, false, ws.steps + 1));
                     }
                 }
             }
         }
         continue;
     }
     ```
   - This guarantees that if `N1` has an ambiguous split, `N2` 5–15 m ahead is **still discovered** and competes cleanly in `cands`!
4. **Dual-carriageway near-vs-far carriageway disambiguation (`resolveDualCarriageway(cands, nav)` called right after `resolveSlipLanes` at line 199):**
   - For every pair of non-roundabout candidates `(near, far)` in `cands` with `near.node != far.node` and `3.5f <= (far.dist - near.dist) <= 15.0f` and `Math.abs(RoadGraph.angleDiff(near.exit.startBearingDeg, far.exit.startBearingDeg)) <= 25f`:
     - **Case 1 (one is explicit `oneway`, one is `two-way` or `CLS_SERVICE`):**
       - If `!near.exit.oneway && far.exit.oneway && far.exit.roadClass >= near.exit.roadClass`: remove `near` (don't turn 5 m early onto a two-way/service/untagged carriageway when the explicit one-way carriageway in the exact turn direction is 5–14 m further!).
       - Symmetrically, if `near.exit.oneway && !far.exit.oneway && near.exit.roadClass >= far.exit.roadClass`: remove `far`.
     - **Case 2 (both are two-way parallel carriageways of the same street/class — `!near.exit.oneway && !far.exit.oneway`):**
       - If same non-empty name (or same roadClass >= `CLS_MINOR`), apply traffic handedness (`RoadGraph.rightHandTraffic`):
         - In RHT, a **LEFT** turn (`nav.turnSide == SIDE_LEFT`) must cross to the **far** carriageway → remove `near`!
         - In RHT, a **RIGHT** turn (`nav.turnSide == SIDE_RIGHT`) takes the **near** carriageway → remove `far`!
         - (Mirror when `!RoadGraph.rightHandTraffic`.)
5. **Tighten `searchAhead` slip-lane rule & `resolveSlipLanes` (`NavMatcher.java:658–703`):**
   - Line 663: require `alt.oneway || alt.ramp` (`boolean looksLikeSlip = alt.ramp || (alt.oneway && (!cur.name.isEmpty() && cur.name.equals(alt.name) || alt.roadClass >= MvtDecoder.CLS_TERTIARY));`). Never treat an arbitrary two-way side street as a slip lane.
   - Line 690–699 (`resolveSlipLanes`): remove `main` in favor of `slip` ONLY when they physically merge (`main.exit.to == slip.node || slip.exit.to == main.node || main.exit == slip.exit`) — NOT merely because two separate parallel streets share a name within 30 m!
6. **Prevent `buildPath` Chaikin corner-cutting across near carriageways & fix offset sign (`NavMatcher.java:1404–1432`):**
   - Before calling `chaikin(..., 2)`, call a helper `anchorCorners(rawPts, 3.8f)`: whenever consecutive segments bend by `> 22°` and either adjacent segment is longer than `4.5 m`, insert an anchor vertex `3.8 m` before and/or `3.8 m` after the corner vertex.
   - Result: `chaikin(..., 2)` produces a crisp `~1.6 m` corner fillet directly at the real junction node `N2`, instead of cutting `4.5–6.0 m` early diagonally across a near wrong-way carriageway!
   - Fix wall offset sign (line 1428–1430): derive turn direction from `float turnDeg = c.ring.isEmpty() ? RoadGraph.angleDiff(c.approach.endBearingDeg, c.exit.startBearingDeg) : net;` and use `float offset = turnDeg > 5f ? -WALL_OFFSET_M : (turnDeg < -5f ? WALL_OFFSET_M : (net >= 0f ? -WALL_OFFSET_M : WALL_OFFSET_M));` so right turns (even slight right forks) always place the wall on the **outside (left)**, and left turns on the **outside (right)**.

### 1.4 Required Unit Tests (Issue 1)
Add to `NavMatcherTest.java`:
1. `accessNoWayIsIgnoredByMvtDecoder`: build/decode a road with `access="no"` alongside a valid road; assert ignored.
2. `leftTurnOntoDividedRoadSkipsUntaggedNearCarriagewayForFarOneway`: approaching North, `y = 95` has untagged two-way `Boulevard` (`oneway=0`), `y = 101` (6 m further) has `oneway=1` westbound `Boulevard`; `"Turn left onto Boulevard in 100 m"` MUST place the wall at `y = 101`, never `y = 95`!
3. `ambiguousSplitAtNearNodeStillDiscoversRealTurnFiveMetersFurther`: ambiguous fork at `y = 95` with a competing turn at `y = 100`; verify `y = 95` does NOT win unopposed.
4. `shortStubIntoIncomingOnewayStreetIsRejected`: short `8 m` stub at `y = 95` terminating at a one-way street flowing *into* `o.to` (zero onward exits); verify wall is placed at the real street at `y = 100` (or refused if none).
5. `wallCornerDoesNotCutFiveMetersEarlyAcrossNearCarriageway`: straight approach `(0, 0) -> (0, 106)` turning left to `(-40, 106)`; assert every point of the resulting `GuidanceWall` stays `>= 101.5 m` (or strictly on the approach axis `|x| <= 4 m` before `y = 102 m`), never cutting early at `y = 100 m`.
6. **Mandatory regression gate:** `MVT_DIR=dump/maptiles tools/route_bench.sh` MUST report **`0` wrong walls** and **`0` guard-route overlaps** across all 5 seeds.

---

## Issue 2: Arrows Popping Up in the Distance, Disappearing, and Popping Up Again

> **Live-drive report:** *"im also seeing the arrows still pop up in the distance and disappear before popping up again."*

### 2.1 Complete End-to-End Root-Cause Trace (7 Compounding Bugs Still Active)

Although v1 (`docs/ux-3d-polish-plan.md` §6a) fixed world-space `samePhysicalWall` in `MapStageLayer`, decoupled `updateWall`/`updateBlockers`, and separated `lagOk` in `WallGate`, **seven live bugs remain** across `NavFeed` → `NavMatcher` → `MapTileStore` → `CarTrack` → `CarStageView` → `WallGate`:

1. **`NavMatcher.MAX_NAV_AGE_MS = 6_000L` kills distant arrows between Android Auto's 50 m / 100 m distance steps! (`NavMatcher.java:27, 165, 1031`, `MapTileStore.java:1853, 1925`, `NavFeed.java:424`, `CarStageView.java:1737`):**
   - Above `150–200 m`, Android Auto quantizes distance to **50 m or 100 m steps** (`300 m → 250 m → 200 m → 150 m`).
   - Driving `50 m` at `25–30 km/h` (`6.9–8.3 m/s`) takes **`6.0–7.2 s`**, and driving `100 m` at `50 km/h` (`13.9 m/s`) takes **`7.2 s`** — **longer than `MAX_NAV_AGE_MS = 6,000 ms`!**
   - Worse, `NavFeed.emitIfChanged()` (`NavFeed.java:424`) suppresses duplicate `NavInfo` packets via `next.equals(lastEmitted)`, so even if Z-Link sends keepalive distance packets, `CarStageView.navElapsedMs` does not refresh.
   - **Exact flicker loop:** At `250 m`, arrows appear → after `6.0 s` without a step change, `navAge > 6000 ms` forces `NavMatcher.match()` to refuse (`"navigation message old"`), `MapTileStore` disables `WallHold` (line 1853), `NavMatcher.blockers()` returns empty (line 1031), and `holdGuards()` wipes all guards (line 1925) → **all distant arrows vanish!** → 0.5–1.5 s later AA sends `"200 m"` → **arrows pop right back up!** → repeats at `200 m → 150 m`!

2. **`CarStageView` NEVER calls `CarTrack.setNavHint()` / `setNavRoute()` — dead code causes `wallOffPath` and `blockerOffPath` to spike `> 18 m` at distance (`CarStageView.java:340–371, 2186–2248`, `CarTrack.java:200–223, 307–345`):**
   - `CarTrack.setPredictedExit`, `setNavRoute`, and `setNavHint` are **never called in production code** (only in `CarTrackTest`).
   - Therefore `CarTrack.distanceToPathAhead(wx, wy, 450f)` walks blindly using `NavMatcher.continuation()` (picking the straightest edge at any `AMBIGUOUS` split) + a rough `±22 m` `intentSide` guess.
   - Whenever a fork, slip lane, roundabout, or curved continuation sits between the car and a distant arrow (`80–300 m` away), `CarTrack.distanceToPathAhead` walks a different branch → `wallOffPath` jumps `> CLEAR_OFF_PATH_M (18 m)` → **`wallGate` slams shut with zero grace!** A few seconds later, after passing the fork or receiving a new `intentDist`, `wallOffPath` drops back `<= 7 m` → **arrow pops back in!**
   - Even worse for **blockers** (`CarStageView.java:2230–2245`): `blockerOffPath` takes **`nearWorst = Math.max(nearWorst, off)`** across all anchors within `90 m`. One distant guard at `85 m` on an alternate continuation branch blows up `nearWorst > 18 m` and **blinks out EVERY guard on screen simultaneously**!

3. **`MapTileStore` approach-hold is only `700 ms` (< 1 Hz GPS period `1000 ms`!) and `WallHold.holdsApproach()` fails on curved roads (`> 55°`) (`MapTileStore.java:1859–1866`, `WallHold.java:43–63`):**
   - Live GPS fixes arrive at **1 Hz (`1000 ms`)**. A single noisy fix lasts `1000 ms`, which **always outlives the `700 ms` hold** (`1860: in.nowMs - shownWallFreshMs <= 700L`)! So any single noisy GPS fix drops the distant wall at `t = 750 ms`, fades it out (`220 + 240 ms`), and pops it back in on the next fix at `t = 1000 ms`!
   - `WallHold.holdsApproach()` (`WallHold.java:61–62`) requires `angleDiff(headingDeg, wallBearing) <= 55°` and `angleDiff(headingDeg, bearingToWallStart) <= 55°`. On any curved approach road `80–250 m` before a turn, the distant wall's tangent differs from current car heading by `> 55°`, completely disabling approach-hold!

4. **`NavMatcher.match()` has zero posterior/accuracy hysteresis & resets `HypTrack.seenCount` on a single missed tick (`NavMatcher.java:24–31, 160, 175, 241–252, 321`):**
   - At `120–300 m` distance, `best.posterior` fluctuates around `0.68` and `accuracyM` fluctuates around `15 m`.
   - When a single tick refuses after `matchTick++` (e.g., `snap.ambiguous` or `cands.isEmpty`), `tr.lastTick == matchTick - 1` fails on the next tick → **`tr.seenCount` resets to `1` and `tr.cumDistLL` wipes out**, losing the `+0.45` track bonus and dropping `posterior` below `0.68` for extra ticks.
   - If AA momentarily tweaks `nav.road` (e.g. `""` → `"Mannerheimintie"` or adds/drops a ref) on the same turn, `key` (`ev:side:num:road`) changes → lines 168–174 wipe `lastLockedWall` and `hypTracks` immediately!

5. **Distant guards (`30–180 m`) are NEVER held by `MapTileStore.holdGuards()`, wiped on every `100 m` snapshot rebuild, and sawtooth on `NavMatcher.blockers()`'s `limit` (`MapTileStore.java:1920–1970`, `NavMatcher.java:1037`):**
   - `NavMatcher.blockers()` sets `limit = Math.min(BLOCK_MAX_AHEAD_M, expect - tol - 5f)`. Because `expect` sawtooths down `~10–15 m` between 1 Hz AA distance updates and jumps back up on each step (and `tol` shifts with speed `0.35 * v`), guards near `limit` (`60–160 m` ahead) repeatedly cross `junction <= limit` — popping in, vanishing, and popping in again!
   - `MapTileStore.holdGuards()` line 1949 enforces `if (dist > 30f ...) continue;` — **zero hold for any guard > 30 m away!**
   - Line 1938 enforces `if (lastGuardsSnap == snap ...)` — **every `100 m` snapshot rebuild wipes all held guards**, even though the guards represent the exact same world-space junctions!

6. **`CarTrack.setGraph()` (`CarTrack.java:266–304`) triggers `goFree()` → `sinceCorrectionS = 0f` and `corrReal = true` on every `100 m` snapshot rebuild:**
   - Every ~100 m (or whenever a tile finishes loading), `MapTileStore.build()` delivers a new `Snapshot` to `CarTrack.setGraph()`.
   - `setGraph()` unconditionally calls `goFree()` (setting `edge = null`, `sinceCorrectionS = 0f`), then `enter()` with `was == null` (setting `corrReal = true`, `corrT = 0f`!).
   - If `find(..., 12f, ...)` misses on that frame, `edge == null` (bit 1) slams both `wallGate` and `blockerGate` shut with zero grace; even when `find` succeeds, bits `8 | 16` turn on for `1.2 s` and immediately kill gates if `wallOffPath > 7 m`.

7. **`WallGate` slams shut with zero grace on a single unconfirmed `candidate != null` fix (bit 2) (`WallGate.java:27, 44, 80–95`, `CarTrack.java:166, 1004–1018`):**
   - When 1 noisy GPS fix lands near a crossing or parallel road, `CarTrack` sets `candidate = hit.edge, candidateCount = 1` (requiring `needed = 2` fixes before actually moving the car off its current road).
   - For the entire `1.0 s` until the next GPS fix clears `candidate`, `uncertainBits()` has bit 2 set (`(bits & 7) != 0`), so `WallGate` closes immediately (`open = false, sinceOpenS = 1e9f`) → `MapStageLayer` fades the arrow out after `220 ms` → next GPS fix clears `candidate` → `WallGate` waits `0.40 s` cold hold → arrow pops right back in!

### 2.2 Concrete Implementation Spec (Issue 2)

#### A. Separate AA Distance-Step Timestamp from Feed Liveness & Speed-Adaptive Nav Staleness (`NavFeed.java`, `CarStageView.java`, `NavMatcher.java`, `MapTileStore.java`)
1. **`NavFeed.java`:**
   - Track `private long lastPacketElapsedMs;` updated on **every** `TYPE_AA_DISTANCE`, `TYPE_AA_TURN`, or `TYPE_AA_NAVI_STATUS` (`status == 1`) packet (even if `distanceMeters` didn't change).
   - Expose `long lastNavPacketMs()` (volatile) or pass a `navAliveMs` timestamp alongside `navMs` (where `navMs` remains the timestamp of the last `distanceMeters` change so dead-reckoning `expect` stays accurate!).
2. **`NavMatcher.java` (`Input` & staleness check at lines 27, 165, 1031, 1114):**
   - Add helper `static boolean navStale(long navAgeMs, int distanceMeters, float speedMps)`:
     ```java
     static boolean navStale(long navAgeMs, int distanceMeters, float speedMps) {
         if (speedMps <= 1.5f) return false;
         if (navAgeMs <= MAX_NAV_AGE_MS) return false; // <= 6 s always fresh
         // Above 140 m, AA quantizes distance to 50 m (150-249 m) or 100 m (>= 250 m) steps.
         // Allow up to one quantization step of dead-reckoning (capped at 14 s) before refusing.
         if (distanceMeters < 140 || navAgeMs > 14_000L) return true;
         float stepM = distanceMeters >= 240 ? 100f : 50f;
         float driftedM = speedMps * (navAgeMs / 1000f);
         return driftedM > stepM + 20f;
     }
     ```
   - Use `navStale(navAge, nav.distanceMeters, v)` in `NavMatcher.match()`, `NavMatcher.blockers()`, `NavMatcher.guards()`, and `MapTileStore.tick()` / `holdGuards()`.
   - Verify against existing `NavMatcherTest`:
     - `refusesPoorOrOldInput`: `distanceMeters = 100 < 140`, `navAge = 9000 ms` → returns `true` (**still refused**).
     - `barriersNeedActiveFreshNavigationAndCanBeSwitchedOff`: `distanceMeters = 320`, `navAge = 20000 ms > 14000 ms` → returns `true` (**still refused**).
     - Live drive at `250 m`, `25 km/h` (`7 m/s`), `navAge = 8000 ms` → `driftedM = 56 m <= 120 m` → **stays alive with zero flicker!**

#### B. Wire `NavMatcher`'s Matched Route & Exit Into `CarTrack` (`NavMatcher.java`, `MapTileStore.java`, `CarStageView.java`)
1. **Extend `NavMatcher.GuidanceWall` with immutable route/junction metadata** (all populated in `NavMatcher.match()` on the background thread, zero GL-thread work):
   - `final List<RoadGraph.Edge> routeEdges;` (unmodifiable copy of `c.chain + c.ring + c.exit`, valid on `candidateGraph`)
   - `final RoadGraph.Edge exitEdge;` (`c.exit`)
   - `final RoadGraph.Node turnNode;` (`c.node`)
   - `final float turnAngleDeg;` (`c.ring.isEmpty() ? RoadGraph.angleDiff(c.approach.endBearingDeg, c.exit.startBearingDeg) : ...`)
   - `final float exitBearingDeg;` (`c.exit.startBearingDeg`, or bearing over first 12 m of exit)
   - `final boolean complexJunction;` (for Issue 3 — see §3.2)
   - `final RoadGraph graph;` (reference to the exact `RoadGraph` those edges belong to)
   - Keep existing 6-arg constructor delegating with safe defaults so all tests compile unchanged.
2. **Wire into `CarTrack` inside `CarStageView.onWall()` (`CarStageView.java:340–371`):**
   - When `updateWall` fires on the GL thread:
     - If `info != null && info.graph != null && info.graph == track.graph()` (add package-private `RoadGraph graph()` getter on `CarTrack`), call `track.setNavHint(info.exitEdge, info.routeEdges)`.
     - If `info == null`, clear `track.setNavHint(null, null)` **only** when `!navInfo.active` or `wallGate` is closed (do not yank `navRoute` mid-turn while `WallHold` is holding the turn!).
   - Also in `CarStageView.onGraph()`: `CarTrack.setGraph()` ALREADY remaps `predictedExitEdge` and `navRoute` into the new graph (`CarTrack.java:283–297`)!
   - **Immediate payoff:** `CarTrack.distanceToPathAhead(wallStartXm, wallStartYm, 450f)` and `CarTrack.ahead()` now trace the **exact same route chain** as `NavMatcher` — eliminating false `wallOffPath` / `blockerOffPath` spikes at distant forks, slip lanes, and roundabouts!

#### C. Hysteresis & Persistence in `NavMatcher.java`
1. **Schmitt-trigger posterior & accuracy hysteresis (ONLY for an already-locked hypothesis!):**
   - Keep cold-lock thresholds strictly unchanged (`MIN_POSTERIOR = 0.68f`, `MAX_ACCURACY_M = 15f`) so **no new uncertain wall can ever appear** (preserving `0` wrong walls!).
   - Once a hypothesis is **already locked** (`best.track.wasLocked && lastLockedWall != null`):
     - Allow maintaining the existing lock down to **`KEEP_POSTERIOR = 0.56f`** (only when `best` is still the #1 candidate, `best.posterior - secondPosterior >= 0.14f` if `cands.size() > 1`, and `best.err <= tol * 1.15f`).
     - Allow maintaining an existing lock through brief GPS accuracy spikes up to **`KEEP_ACCURACY_M = 20f`** (cold lock still requires `<= 15f`).
2. **Don't wipe `HypTrack.seenCount` on a 1–2 tick gap (`NavMatcher.java:242`):**
   - Change `if (tr.lastTick == matchTick - 1)` to `if (matchTick - tr.lastTick <= 3)` so a single 250 ms hiccup doesn't erase accumulated Bayesian track evidence.
3. **Preserve lock across harmless AA `road`-label refinements (`NavMatcher.java:167–174`):**
   - When `key` changes ONLY because `nav.road` transitioned from `""` → non-empty (or vice versa) with the **same** `turnEvent`, `turnSide`, `turnNumber`, and `distanceMeters` within `±25 m` of the locked junction: update `lockKey = key` **without** clearing `lastLockedWall` and `hypTracks`!
4. **Distant wall appearance range alignment (`NavMatcher.java:28` vs `nfs_wall.mat:33`):**
   - Currently `nfs_wall.mat` fades walls completely invisible past `170 m` (`1.0 - smoothstep(105.0, 170.0, d)`), yet `NavMatcher.MAX_GUIDANCE_DIST_M = 350f` matches and flickers walls at `170–350 m` where they are invisible or barely 5% alpha!
   - Keep `NavMatcher.MAX_GUIDANCE_DIST_M = 350f` (for `NavMatcherTest` / `RouteCorpusTest` compatibility), OR align visibility cleanly by ensuring **lock stability across `0–220 m`**: once locked at `< 180 m`, hysteresis + approach-hold keeps the wall rock-solid all the way through the turn!
5. **Stabilize `NavMatcher.blockers()` cutoff `limit` against 1 Hz AA quantization sawtooth (`NavMatcher.java:1037`):**
   - Add `private float lastBlockerLimitM = Float.NaN;` (cleared on `reset()` or maneuver key change):
     - If `rawLimit` drops by `< 15 m` solely due to `navAge` sawtooth while `expect > 45 m`, apply small hysteresis (`±12 m` keep-band for already-guarded edges in `lastGuardedEdges` so a guard that already appeared at `junction <= limit` stays emitted until `junction > limit + 12f` or `junction >= expect - 18f`).
     - Never emit a guard closer than `expect - tol - BLOCK_MANEUVER_MARGIN_M` on cold entry (preserving all `NavMatcherTest` and `RouteCorpusTest` 0-violation guarantees!).

#### D. Upgrade `MapTileStore` Wall Approach-Hold & World-Space Guard Hold (`MapTileStore.java`, `WallHold.java`)
1. **Wall approach-hold duration & curved-road tolerance (`MapTileStore.java:1859–1866`, `WallHold.java:43–63`):**
   - Increase `shownWallFreshMs` approach-hold window from **`700 ms` → `2,200 ms`** (bridges **two** consecutive 1 Hz noisy GPS fixes instead of expiring mid-fix at 750 ms!) — ONLY when:
     - Same `navKey` (or road-name-only refinement), `nav.active`, fresh GPS (`fixAge <= MAX_FIX_AGE_MS`), and `accuracyM <= 20f`.
     - Matcher refusal is a soft/transient reason (`WallHold.reasonAllowsApproachHold(matcher.reason)` — NEVER hold on `"no navigation"`, `"no map"`, `"maneuver already passed"`, or `"gps fix old"`!).
     - **`WallHold.holdsApproach()` curved-road fix:** When `dist > 40f` (the wall is still far ahead on a possibly curving road), do **NOT** reject solely because `angleDiff(headingDeg, wallBearing) > 55°`! Instead:
       - For `dist <= 40f`: keep the strict `55°` heading and `8 m` lateral check.
       - For `dist > 40f`: require `dist <= maxAheadM`, `dist >= 20f`, and `angleDiff(headingDeg, bearingToWallStart) <= 85°` (wall is genuinely still ahead of the car, not behind it!).
   - Also allow holding across a `100 m` snapshot rebuild when `matcher.match(in)` drops for 1–2 ticks on the fresh graph!
2. **World-space guard hold in `MapTileStore.holdGuards()` (`MapTileStore.java:1903–1970`):**
   - Store held guards in **world Mercator coordinates** (not snapshot-local!) so `lastGuardsSnap == snap` is **no longer required** — guards survive `100 m` snapshot rebuilds seamlessly!
   - Keep per-guard `freshMs` timestamp (rather than one global `lastGuardsMs`) and differentiate near vs distant hold rules:
     - **Near guards (`2 m <= dist <= 35 m`):** keep existing `3.0 s` hold (heading cone dot `>= 0.7`, clear of `wall`).
     - **Distant guards (`35 m < dist <= 180 m`):** hold for **`2.0 s`** across transient 1–2 fix matcher/sawtooth drops, provided:
       - `inputsValid` is true, same `navKey` (or `nav.distanceMeters > 60`),
       - guard's junction is still strictly **before** the upcoming maneuver (`dist < Math.max(25f, expect - 22f)`),
       - guard is clear of `wall` (`nearWall == false`), and
       - guard is not behind the car (`dot >= 0.25f`).
   - Re-project held world-space guards into the current `snap`'s local `(originXm, originYm, cosLat)` when building `MapMesh.buildGuards(...)`.

#### E. Eliminate Spurious Gate Slams on Snapshot Rebuilds, Distant Blockers, & 1-Fix Wobble (`CarTrack.java`, `CarStageView.java`, `WallGate.java`, `MapStageLayer.java`)
1. **Fix `CarTrack.setGraph()` (`CarTrack.java:266–304`) so `100 m` snapshot rebuilds NEVER look like an off-road correction:**
   - Before calling `goFree()`, snapshot `RoadGraph.Edge oldEdge = this.edge; float oldS = this.s;`.
   - After switching `this.graph = g`, attempt `RoadGraph.Edge mapped = remapEdge(g, oldOx, oldOy, oldCos, oldEdge);` (the `remapEdge` helper ALREADY exists at `CarTrack.java:1407`!).
   - If `mapped != null`:
     - Project `(freeXm, freeYm)` onto `mapped` (clamped `[0, mapped.lengthM]`). If perpendicular distance `<= 3.5 m`: silently re-seat `edge = mapped; s = projAlong; offE = oldE - sx; offN = oldN - sy;` **WITHOUT** setting `sinceCorrectionS = 0f` or `corrReal = true`!
     - Only fall back to `goFree()` + `find()` (with correction flags) if `mapped == null` or distance `> 3.5 m`!
   - Also remap `prevEdge` and `lockEdge` cleanly via `remapEdge` so corner smoothing and post-turn lock survive snapshot rebuilds with zero hiccup!
2. **Fix `CarStageView` `blockerOffPath` check (`CarStageView.java:2224–2248`):**
   - Stop taking `nearWorst = max(off)` across all anchors within `90 m`! Instead:
     - Check each anchor's `off = track.distanceToPathAhead(ax, ay, 300f)`.
     - Use the **nearest** anchor's `off` (or median / minimum of anchors within `90 m` if at least one near anchor is `<= MAX_OFF_PATH_M` AND no anchor is clearly on an opposing/parallel road `< 35 m` away with `off > CLEAR_OFF_PATH_M`).
     - Even better: filter out any single off-path anchor when rebuilding or rely on `CarTrack.setNavHint()` (from §2.2B), which makes all matched guards sit `<= 3 m` from `distanceToPathAhead`!
3. **Graceful handling of single-fix unconfirmed `candidate` (`WallGate.java` & `CarTrack.java`):**
   - Distinguish **confirmed uncertainty** (`edge == null || misses >= 2 || (candidate != null && candidateCount >= 2)`) from **1-fix transient wobble** (`misses == 1 || (candidate != null && candidateCount == 1)` while still on `edge`):
     - Add `boolean hardUncertain()` (or bit mask split) in `CarTrack`:
       - Bits `1` (`edge == null`), `4` (`misses >= 2`), `64` (`candidateCount >= 2`) → **hard close immediately** (`hardCertain = false`, zero grace — preserves `0` wrong walls!).
       - Bit `32` (`renderLagM > 2.0`), `misses == 1`, or `candidateCount == 1` → **soft transient (`softOk = false`)**: blocks cold-start opening (`!open`), and if already `open` debounces for `GRACE_S = 0.5 s` (or `1.1 s` for single-fix `candidateCount == 1` when `wallOffPath <= MAX_OFF_PATH_M`!) — if the next 1 Hz GPS fix confirms the divergence, `candidateCount` hits `2` and closes **immediately**!
   - Verify `CarTrackTest.aWrongRoadIsCorrectedWithoutATeleportAndTheWallsGoMeanwhile` and `wallGateOnlyShowsWhenEverythingAgreesForAMoment` remain 100% green (`step(dt, trackCertain, off)` overload stays unchanged!).
4. **Prevent `MapStageLayer` brief fade dips on guards (`MapStageLayer.java:426–456, 537–595`):**
   - Raise `HIDE_GRACE_S` slightly from `0.22f` → `0.30f` (still imperceptibly fast when a wall genuinely ends, while absorbing any remaining 1-frame staging overlap).

### 2.3 Required Unit Tests (Issue 2)
1. `NavMatcherTest`:
   - `distantManeuverDoesNotDropBetweenFiftyMeterAaQuantizationSteps`: `distanceMeters = 250`, `v = 7 m/s`, `navAge = 8000 ms` → wall AND blockers stay alive; verify `distanceMeters = 100, v = 14 m/s, navAge = 9000 ms` still refuses.
   - `lockedWallHysteresisSurvivesTransientPosteriorAndAccuracyDip`: lock at `acc = 4 m`, then step 1 fix with `acc = 18 m` or slight posterior dip to `0.60` → wall stays locked; cold start at `acc = 18 m` still refuses.
2. `CarTrackTest`:
   - `snapshotRebuildOnSameRoadDoesNotTriggerUncertainCorrection`: call `setGraph()` with a shifted origin (`+100 m`) containing the same physical road → assert `!track.uncertain()` and `secondsSinceCorrection() > 5f`.
3. `WallGateTest` / `CarTrackTest`:
   - `singleNoisyCandidateFixDoesNotBlinkOpenWallGate`: open gate → inject 1 noisy fix (`candidateCount == 1`, `wallOffPath = 2 m`) for `0.9 s` → gate stays open; inject 2nd confirming divergent fix (`candidateCount == 2`) → gate closes **immediately** on that frame!
4. `MapStageLayerTest` / `WallHoldTest`:
   - `approachHoldBridgesOneSecondGpsGlitchOnCurvedRoad`: verify `WallHold.holdsApproach` returns `true` for a wall `120 m` ahead around a `70°` curve, and `false` once behind the car.
5. **Mandatory regression gate:** `MVT_DIR=dump/maptiles tools/route_bench.sh` MUST show **`0` wrong walls**, **`0` guard-route overlaps**, AND **lower toggle count** across all 5 seeds!

---

## Issue 3: Useless Overview Cameras Where the Camera Goes BACK

> **Live-drive report:** *"im also seeing useless overview cameras still where the camera goes BACK and makes it harder to see where to go"*

### 3.1 Verified Root Causes (Why Overviews Trigger Uselessly AND Pull Backwards)

#### A. Why Useless Overviews Trigger (`CarStageView.java:1756–1830, 2253–2255`)
1. **`overviewKind()` activates on EVERY routine `TURN_TURN`:**
   - `CarStageView.java:1757–1761` returns `true` for every `TURN_TURN`, `TURN_SHARP_TURN`, `TURN_U_TURN`, and roundabout.
   - Android Auto sends `TURN_TURN` for ordinary gentle bends, simple 3-way T-junctions, and standard 90° crossroads where the chase camera + 3D chevron wall ALREADY gives a larger, clearer view of the road and lanes.
2. **Zero geometric turn-angle or complexity check in `planOverview()`:**
   - `planOverview()` computes `turn` (`CarStageView.java:1791`) and **never checks its magnitude**!
   - Because `setNav()` sets `side = 0` for `TURN_U_TURN` and roundabouts (`CarStageView.java:1746–1749`) and `CarTrack` has no `navRoute`, `CarTrack.ahead()` often runs **straight ahead** (`turn ≈ 0°`). `planOverview()` still returns `true`, triggering a useless zoom-out over a straight road!
3. **Activates even when no guidance wall is confirmed (`!wallAllowedNow || wallInfo == null`):**
   - `CarStageView.java:2253` never checks whether a wall is active (except for `TURN_U_TURN` which doesn't draw a wall), so overview zooms out over unmarked junctions where the driver cannot see which arm to take.
4. **Triggers too far away (`28–56 m` for turns, `34–64 m` for roundabouts) and `noteTurnProgress()` is dead code:**
   - Entering at `45–64 m` forces the solver to cram `60–80 m` of road into the viewport, shrinking the car and junction to tiny specks.
   - `DriveCam.noteTurnProgress(headingDeg, exitBearingDeg)` (`DriveCam.java:757`) was never wired up in `CarStageView.java`, so overview misses the heading-aligned early exit.

#### B. Mathematical Proof: Why the Camera Literally Goes **BACK** Behind the Car
Chase camera at cruising speed (`50 km/h`) sits at **`cz ≈ -9.5 .. -11.0 m`**, `cy ≈ 5.3 m`, `fov ≈ 36°`, looking at `tz ≈ +8.0 m`.

There are **TWO independent bugs** making overview pull **BACKWARDS** behind chase cam:

1. **Bug #1 — `DriveCam.solveCore()` / `tryFitRange()` geometry (`DriveCam.java:25–27, 379–381, 450–478`):**
   - `camFwd = out[1] = fz - ca * range * cos(elev)`
   - At `ELEVATION_DEG = 50°` (`cos(50°) = 0.643`), entering at `d = 40..50 m` requires `range = 47.5..58.0 m` → **`camFwd = -11.2 m` to `-12.9 m`** (behind chase cam!).
   - On **roundabouts** (`DriveCam.java:453–454`), `fa0` is explicitly clamped backward (`<= minA + 0.40 * (maxA - minA)`) and `ROUNDABOUT_ELEVATION_DEG = 56°`, `range = 56..77 m` → **`camFwd = -16.3 m` to `-21.6 m`** (more than **2× further back** than chase cam!!).
   - Combined with `OVERVIEW_FOV = 46°` (vs chase `36°`) and `range = 55–74 m` (vs chase `18 m`), the scene shrinks by **~4×**, making lanes and arrows much harder to read!

2. **Bug #2 — `CarStageView.java:2404–2415` linear spherical blend swings the camera BACKWARDS mid-transition!**
   ```java
   double dx = ax / la + (bx / lb - ax / la) * ov, ...
   double len = la + (lb - la) * ov;
   cx = ctx + dx / dl * len; cy = cty + dy / dl * len; cz = ctz + dz / dl * len;
   ```
   - Even when the overview destination `oz = -3.2 m` is **7 m AHEAD** of chase cam (`cz = -10.1 m`), chase cam's view vector `a/la` is almost horizontal (`az/la = -0.967`).
   - Expanding `len` linearly with `ov` while `dz/dl` is still mostly horizontal (`-0.78`) **literally yanks `cz` backwards from `-10.10 m → -11.14 m → -11.89 m → -12.27 m` during `ov = 0.0 → 0.4`!**

### 3.2 Concrete Implementation Spec (Issue 3)

#### A. Strict, High-Signal Overview Activation Criteria (`NavMatcher.java`, `CarStageView.java`)
Overview should **ONLY** activate when a top-down crane view genuinely helps more than chase cam:

1. **Compute `boolean complexJunction` on `NavMatcher.GuidanceWall` (computed on map thread when wall locks):**
   - For a non-roundabout junction `c.node` (approached via `c.approach`, exiting via `c.exit`):
     - Count distinct non-service outgoing arms `outArms` (`o != c.approach.reverse && !o.roundabout && o.roadClass != CLS_SERVICE && !o.suspectWrongWay`).
     - Count same-side competing exits `sameSideArms` (arms with `angleDiff(approach.endBearingDeg, o.startBearingDeg)` having the same sign as the turn and within `55°` of `c.exit.startBearingDeg`).
     - Compute `turnAngleDeg = RoadGraph.angleDiff(c.approach.endBearingDeg, c.exit.startBearingDeg)`.
     - Check whether `c.exit` is short (`<= 35 m`) and immediately bends again (`> 45°` at `c.exit.to`, i.e., quick S-jog / staggered junction).
     - Set `complexJunction = true` **if and only if**:
       - `Math.abs(turnAngleDeg) >= 105f` (sharp/hairpin turn), **OR**
       - `outArms >= 4` (5-way+ intersection), **OR**
       - `sameSideArms >= 2` (ambiguous multi-arm Y-split / forked side exits on the turn side), **OR**
       - `c.exit.lengthM <= 35f` with a forced `> 45°` follow-on bend (staggered / immediate double-turn).
2. **Gate overview eligibility in `CarStageView` (`overviewEligible()` replacing plain `overviewKind(ev)`):**
   - **Never activate** for `TURN_SLIGHT_TURN`, `TURN_FORK`, `TURN_OFF_RAMP`, `TURN_ON_RAMP`, `TURN_MERGE`, `TURN_STRAIGHT`, `TURN_NAME_CHANGE`, `TURN_DESTINATION`.
   - **Always eligible (subject to geometry check in `planOverview`):**
     - **Roundabouts** (`TURN_ROUNDABOUT_ENTER`, `TURN_ROUNDABOUT_EXIT`, `TURN_ROUNDABOUT_ENTER_AND_EXIT`): ONLY when `(wallAllowedNow && wallInfo != null) || DriveCam.isRoundabout(ovPts, m)` — never zoom out on a straight unmarked road!
     - **U-turns** (`TURN_U_TURN`): ONLY when `Math.abs(turn) >= 105f` or `wallAllowedNow && wallInfo != null`.
     - **Sharp turns** (`TURN_SHARP_TURN`): ONLY when `Math.abs(turn) >= 95f` AND `(wallAllowedNow && wallInfo != null)`.
   - **Conditionally eligible for `TURN_TURN`:**
     - **ONLY** when `wallAllowedNow && wallInfo != null` **AND** (`wallInfo.complexJunction || Math.abs(wallInfo.turnAngleDeg) >= 105f || Math.abs(turn) >= 105f`).
     - **Routine 3-way T-junctions and orthogonal 4-way 90° turns (`|turn| < 105°`, non-complex) stay in chase cam!** (Where the car, road, glowing chevron wall, and side-road guards are 3× larger and easier to read.)
   - **Once already `driveCam.overviewActive()`:** keep allowing `planOverview()` for the remainder of the active maneuver (do not abort mid-turn solely because `Math.abs(turn)` shrinks as the car rotates into the exit!).

#### B. Crane UP & FORWARD — Never Pull Backwards Behind Chase Cam (`DriveCam.java`, `CarStageView.java`)
Verified by exact 3D projection simulation (see table below):

1. **Tighter, closer entry distances (`DriveCam.java:17–18, 731–742`):**
   - `MIN_START_M = 20f`, `MAX_START_M = 34f`, `OVERVIEW_START_M = 34f`, `OVERVIEW_MIN_M = 18f` (keeps `coldEntryFromChaseViewStillRespectsOverviewMinDistance` green!).
   - `dynamicStartM(speedMps, turnEvent)`:
     - Sharp / complex turns: `clamp(speedMps * 2.1f, 20f, 34f)` (`+2 m` for `TURN_SHARP_TURN` → max `36 m`).
     - Roundabouts & U-turns: `clamp(speedMps * 2.5f, 26f, 40f)`.
   - Tighten `CarStageView.planOverview()` `targetReach` (`CarStageView.java:1780`):
     - Non-roundabout: `Math.max(16f, Math.min(Math.max(0f, junctionM) + 14f, 52f))` (and `>= junctionM + 12f`).
     - Roundabout: `Math.max(24f, Math.min(Math.max(0f, junctionM) + 38f, 72f))`.
2. **Higher elevation & forward-biased focus (`DriveCam.java:24–27, 449–521`):**
   - Turns: `ELEVATION_DEG = 64f`, `MAX_ELEVATION_DEG = 72f`, `MIN_RANGE_M = 20f`, `MAX_RANGE_M = 58f`.
   - Roundabouts: `ROUNDABOUT_ELEVATION_DEG = 66f`, `ROUNDABOUT_MAX_ELEVATION_DEG = 74f`, `ROUNDABOUT_MIN_RANGE_M = 34f`, `ROUNDABOUT_MAX_RANGE_M = 80f`.
   - **Remove the backward roundabout focus clamp (`DriveCam.java:450–478`):**
     - Replace `baseFa = minA + 0.34f * (maxA - minA); fa0 = min(0.40, ...)` with forward-biased `fa0 = minA + 0.54f * (maxA - minA)` (roundabout) / `minA + 0.58f * (maxA - minA)` (turns), keeping `fs0 = midS + 0.35f * (exitS - midS)` for roundabouts so exit direction stays clearly framed!
     - Use the unified `fa`/`fs` iterative solver for roundabouts too (instead of the old loop that froze `fa` and bailed on vertical margin), so roundabouts find the tightest, most forward camera position!
   - **Hard anti-pullback preference in `tryFitElevations`:**
     - Try elevations `(elev0, elev0 + 4°, maxElev)` — if a solution at `elev0` puts `camFwd < -8.0f` (near chase cam pullback), prefer `elev0 + 4°` or `maxElev` if it fits within `rMax` with `camFwd > -7.5f`!
     - **Simulated geometry comparison (chase cam is at `cz = -10.1 m`):**

       | Scenario | OLD `camFwd` (`50°/56°`) | NEW `camFwd` (`64°/66°`) | Delta vs Chase Cam (`-10.1 m`) |
       |---|---|---|---|
       | Turn `90°` @ `26 m` | `-9.4 m` (at `40 m`: `-11.2 m`) | **`-5.2 m`** | **`+4.9 m` FORWARD** |
       | Sharp `120°` @ `26 m` | `-7.8 m` | **`-3.6 m`** | **`+6.5 m` FORWARD** |
       | Hairpin `150°` @ `32 m` | `-8.5 m` | **`-3.2 m`** | **`+6.9 m` FORWARD** |
       | Roundabout exit 1 @ `24 m` | `-16.3 m` (6 m BEHIND chase!) | **`-9.6 m`** | **`+0.5 m` FORWARD** |
       | Roundabout exit 3 @ `24 m` | `-14.6 m` (4.5 m BEHIND chase!) | **`-7.3 m`** | **`+2.8 m` FORWARD** |

3. **Fix the backward mid-transition swing in `CarStageView.java:2400–2420` (Lift-First Blend):**
   - Replace linear `ov` on both direction and length with asymmetric crane-up curves:
     ```java
     double dirT = 1.0 - Math.pow(1.0 - ov, 1.6); // pitches UP steeply first
     double lenT = Math.pow(ov, 1.25);            // expands range AFTER lifting
     double dx = ax / la + (bx / lb - ax / la) * dirT;
     double dy = ay / la + (by / lb - ay / la) * dirT;
     double dz = az / la + (bz / lb - az / la) * dirT;
     double dl = Math.sqrt(dx * dx + dy * dy + dz * dz);
     double len = la + (lb - la) * lenT;
     ```
   - **Simulated `cz` transition from chase (`-10.10 m`) → overview (`-3.20 m`):**
     - OLD linear blend: `-10.10 → -11.14 → -11.89 → -12.27 → -12.24 → -11.75 → ... → -3.20` (**pulled 2.2 m BACKWARDS!**)
     - NEW lift-first blend: `-10.10 → -9.98 → -9.78 → -9.26 → -8.42 → -7.34 → -6.16 → -4.99 → -3.99 → -3.30 → -3.20` (**100% monotonic UP & FORWARD, zero backward dip!**)
4. **Wire `driveCam.noteTurnProgress(smoothHeadingDeg, exitBearingDeg)` in `CarStageView.java:2250–2260`:**
   - When `wallInfo != null` (or from `ovPts` exit tangent when `wallInfo == null`), feed `driveCam.noteTurnProgress(smoothHeadingDeg, wallInfo.exitBearingDeg)` before `driveCam.stepOverview(...)` so overview exits promptly within `<= 3–4 m` once the car aligns with the exit road.

### 3.3 Required Unit Tests (Issue 3)
1. **Update `DriveCamTest.java`:**
   - Update `framesCarJunctionAndExitForManyTurns` elevation bounds from `48..61°` → `62..74°`, and ADD assertion **`out[1] >= -8.0f`** (and `out[1] < 4f`) proving overview never pulls backwards behind chase cam!
   - Update `roundaboutZoomsOutFartherAndHigherThanRegularTurn` & `roundaboutFocusesTowardExitRatherThanInnerCurve` for `ROUNDABOUT_ELEVATION_DEG = 66°..74°`, `ROUNDABOUT_MIN_RANGE_M = 34f`, `ROUNDABOUT_MAX_RANGE_M = 80f`, and assert `outRb[1] >= -10.0f` (never `-16..-22 m` behind the car!).
   - Keep `carAndTurnExitStayOnScreenThroughEntireTurn` and `exitsPromptlyAfterTurnAligned` 100% green across 90°, -90°, 120°, and roundabouts.
   - Add `liftFirstBlendNeverPullsCameraBackwards`: extract a small package-private static helper `DriveCam.blendCamera(...)` (used by `CarStageView.java:2400–2420`) and assert `cz` is monotonically non-decreasing (`>= chaseCz - 0.05`) for all `ov ∈ [0, 1]`!
2. **Add `NavMatcherTest` / `CarStageView` unit test for overview complexity criteria:**
   - Verify a simple 4-way 90° crossing sets `wall.complexJunction == false` (no useless overview), while a 120° hairpin, a 5-way junction, a dual-exit same-side Y-split, and a short staggered double-turn set `wall.complexJunction == true`.

---

## Implementation Order & Verification Gates

Execute sequentially (never run concurrent Gradle/ADB jobs):

1. **Batch 1 — Issue 1 (`MvtDecoder`, `CompactTile`, `RoadGraph`, `NavMatcher`, `NavMatcherTest`):**
   - Implement §1.3 A–C and §1.4 tests.
   - Gate: `cd launcher && ./gradlew :app:testDebugUnitTest -q` AND `MVT_DIR=dump/maptiles tools/route_bench.sh` → **`0` wrong walls, `0` guard-route overlaps across all 5 seeds**.
2. **Batch 2 — Issue 2 (`NavFeed`, `NavMatcher`, `MapTileStore`, `WallHold`, `CarTrack`, `WallGate`, `CarStageView`, `MapStageLayer`):**
   - Implement §2.2 A–E and §2.3 tests.
   - Gate: `cd launcher && ./gradlew :app:testDebugUnitTest -q` AND `MVT_DIR=dump/maptiles tools/route_bench.sh` → **`0` wrong walls, `0` guard-route overlaps**, verify reduced toggle count and improved screen coverage.
3. **Batch 3 — Issue 3 (`DriveCam`, `CarStageView`, `DriveCamTest`):**
   - Implement §3.2 A–B and §3.3 tests.
   - Gate: `cd launcher && ./gradlew :app:testDebugUnitTest -q` (100% green).
4. **Final On-Device Verification (`192.168.1.143:5555`):**
   - `adb connect 192.168.1.143:5555 && ./tools/launcher.sh install`
   - Run route test sims (including divided carriageways, roundabouts, sharp turns, and routine 90° turns); verify 60 fps, zero wrong-way/early walls, zero distant arrow flicker, no useless overviews on routine turns, and strictly upward/forward crane motion on sharp turns & roundabouts.
   - Reset debug overrides (`--es sim off --es nav off --es gps off --es map 0`) and leave `dev.hizpo.launcher/.HomeActivity` in foreground.
