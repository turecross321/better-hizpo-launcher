# 3D Road-Surface Navigation Route Highlight — Design & Implementation Spec

_Status: Implementation-ready specification · Target: Allwinner Android 10 head unit (PowerVR GE8300, locked 60 fps, 1024×600)_

## 1. Goal & Visual Intent

Paint the matched navigation route directly onto the 3D road surface so the driver can see **at a glance** which exact lane/road corridor to follow—both on straight approaches well before a turn and smoothly through turns and roundabouts—complementing the existing 3D glowing cyan chevron walls and side-road guards.

Key properties:
- **Road-hugging & width-matched**: follows the exact OSM centerline at `0.86 × halfWidth` of each traversed road edge (leaving a crisp shoulder + road casing visible on both sides so it never spills off the asphalt and preserves road-class readability).
- **Zero seams, zero Z-fighting**: single continuous non-overlapping ribbon mesh with circular-arc corner joins, elevated cleanly above all road fills and strictly below the car tyres, ground shadow, headlight pools, and 3D guidance walls.
- **Smooth spatial & temporal fades**: dissolves cleanly behind the rear wheels along arc-length (hairpin & roundabout safe), fades softly at the far end of the matched route and at the 68–152 m horizon, and fades smoothly in/out (320 ms / 240 ms) without blinking across 100 m snapshot rebuilds.
- **Strict fail-safe invariant**: highlights **only** road edges confidently matched to the active Android Auto maneuver or proven straight-ahead continuation prior to the maneuver window; fails safe (draws nothing) whenever inputs are stale, ambiguous, or `CarTrack` disagrees.
- **Locked 60 fps, zero per-frame allocations**: pure-ALU unlit Filament material (0 texture fetches, no ACES, no derivatives), off-thread mesh construction (~150–400 verts), double-buffered `MapStageLayer.Layer` upload, and zero idle cost when stopped.

---

## 2. Scene Layering, Y-Heights & Depth Precision (PowerVR GE8300)

### 2.1 Why a Dedicated Transparent `MapStageLayer.Layer`

Baking the highlight into `MapMesh.buildRoads()` is rejected: `buildRoads()` runs only on 100 m snapshot rebuilds (~15–50 ms for up to 60k verts) and uses an opaque shader that blends to off-road `bg` rather than road asphalt. A dedicated `Layer` (`route`) in `MapStageLayer` with a lightweight unlit transparent material (`route_surface.mat`, `depthWrite : false`) gives:
- Sub-millisecond off-thread rebuilds (~150–400 vertices vs 20k–60k for roads).
- Immediate safety gating and smooth 320 ms / 240 ms visibility fades independent of the road map.
- Smooth alpha fade behind the car and at the far end back into the underlying asphalt (including yellow major roads and frosty icy roads).

### 2.2 Updated Y-Layer Stack (`MapMesh.java`)

`CarStageView.updateCameraProjection()` sets `near = 0.75 m`, `far = 260 m` (`CarStageView.java:2892`). On OpenGL ES 3.0 mobile (PowerVR GE8300 `DEPTH24_STENCIL8`), vertical separation $\Delta y$ between two horizontal planes viewed from camera height $H$ at ground distance $D$ yields ray-depth separation $\Delta t = \Delta y \cdot D / H$ and depth-buffer separation:

$$\Delta\text{ULP}_{24} \approx 2^{24} \cdot \frac{n f}{(f - n)\,D\,H}\,\Delta y \approx 1.262 \times 10^7 \cdot \frac{\Delta y}{D \cdot H}$$

To give `Y_ROUTE` a generous **31 mm** margin above `Y_MAJOR` (preserving every existing `>= 0.035 m` road-layer spacing assertion in `MapMeshTest.widerYLayerSpacingAndGuardConstantsAreConsistent`) while staying cleanly below car tyres (`0.000 m`), shift `Y_WATER..Y_MAJOR` down by `0.020 m` (2 cm—visually indistinguishable under tyres; `Y_MID` was already `-0.065 m`):

| Layer / Entity | Constant / Source | Old Y (m) | New Y (m) | $\Delta$ to `Y_ROUTE` | Blending / `depthWrite` | Filament Priority |
|---|---|---:|---:|---:|---|---:|
| Water | `MapMesh.Y_WATER` | `-0.260` | `-0.280` | `-266 mm` | opaque / `true` | 1 (`roads`) |
| Minor/mid casing | `MapMesh.Y_CASING` | `-0.190` | `-0.210` | `-196 mm` | opaque / `true` | 1 (`roads`) |
| Major casing | `MapMesh.Y_CASING_MAJOR` | `-0.150` | `-0.170` | `-156 mm` | opaque / `true` | 1 (`roads`) |
| Minor fill | `MapMesh.Y_MINOR` | `-0.110` | `-0.130` | `-116 mm` | opaque / `true` | 1 (`roads`) |
| Mid fill | `MapMesh.Y_MID` | `-0.065` | `-0.085` | `-71 mm` | opaque / `true` | 1 (`roads`) |
| Major fill | `MapMesh.Y_MAJOR` | `-0.025` | `-0.045` | `-31 mm` | opaque / `true` | 1 (`roads`) |
| Construction dashes | `MapMesh.Y_CONSTRUCTION` | `-0.014` | `-0.030` | `-16 mm` | opaque / `true` | 1 (`roads`) |
| **Route surface highlight** | **`MapMesh.Y_ROUTE`** | — | **`-0.014`** | `0 mm` | **transparent / `false`** | **1 (`route`)** |
| Country borders | `MapMesh.Y_BORDER` | `-0.006` | `-0.004` | `+10 mm` | opaque / `true` | 1 (`roads`) |
| Car tyres & chassis | `CarStageView` GLB | `0.000` | `0.000` | `+14 mm` | opaque / `true` | default (4) |
| Car ground shadow | `CarStageView.shadowEntity` | `+0.002` | `+0.002` | `+16 mm` | transparent / `false` | 5 |
| Skid marks | `CarStageView.skidEntity` | `+0.003` | `+0.003` | `+17 mm` | transparent / `false` | 4 |
| Headlight pools | `CarStageView.beamLeft/Right` | `+0.008` | `+0.008` | `+22 mm` | transparent / `false` | 5 |
| Side-road guards | `MapMesh.buildGuards` | `+0.030..2.70` | `+0.030..2.70` | `+44 mm` | transparent / `false` | 6 (`blockers`) |
| Guidance chevron wall | `MapMesh.buildWall` | `+0.030..2.60` | `+0.030..2.60` | `+44 mm` | transparent / `false` | 7 (`wall`) |
| Low buildings | `MapMesh.buildBuildings` | `0.000..5.0` | `0.000..5.0` | — | transparent / `false` | 2 (`buildings`) |

**Depth precision verification (`Y_ROUTE = -0.014 m`):**
- Against `Y_MAJOR` (`-0.045 m`, $\Delta y = 0.031\text{ m}$):
  - Chase horizon ($D = 152\text{ m}$, $H = 5\text{ m}$): **~515 ULPs** (24-bit); **> 2.0 ULPs** even in a 16-bit fallback.
  - Overview horizon ($D = 152\text{ m}$, $H = 45\text{ m}$): **~57 ULPs** (24-bit).
- Against `Y_CONSTRUCTION` (`-0.030 m`, $\Delta y = 0.016\text{ m}$): **~266 ULPs** chase / **~29 ULPs** overview (and `RoadGraph.build()` excludes `CLS_CONSTRUCTION`, so routes never run along construction ways).
- Against car tyres (`0.000 m`, $\Delta y = 0.014\text{ m}$) under the car ($D = 10\text{ m}$, $H = 4.7\text{ m}$): **~3,759 ULPs**.

### 2.3 Filament Render Order Verification

1. **Opaque pass** draws `roads` (`Y = -0.280 .. -0.004`) and the `car` (`Y >= 0.000`), populating the depth buffer.
2. **Transparent pass** (sorted by `priority` `0..7`, depth-tested `LESS_EQUAL`, `depthWrite : false`):
   - `priority 1` (`route`): passes depth test over all road fills (`Y <= -0.045`), fails depth test behind the car tyres/chassis (`Y >= 0.000`) and behind country borders (`Y = -0.004`).
   - `priority 2` (`buildings`): paints translucent buildings *over* any curving route highlight behind them so the route never glows through buildings.
   - `priority 4..5` (`skids`, `shadow`, `beams`): car ground shadow and warm night headlight pools naturally fall *on top* of the highlighted road surface.
   - `priority 6..7` (`blockers`, `wall`): glowing 3D chevron guards and maneuver walls always render crisply *over* the route surface.

---

## 3. Color Palette & Cross-Track Visual Design

### 3.1 Avoiding Yellow-Asphalt Muddiness & Icy-Road Blending

Low-opacity blue (`a ≈ 0.35`) over Day major roads (`#FFE08F` yellow) composites to muddy grey-green. Using a crisp high-opacity fill (`a = 0.86` Day / `0.84` Night) framed by a saturated inner rail (`a = 0.94` Day / `0.92` Night) inside the road fill keeps the color pure across **every** road class (white minor, yellow major, dark night slate/ochre, and frosty glacier-blue icy roads) while leaving `0.30–0.77 m` of native road shoulder + `0.90 m` casing visible outside the ribbon.

Day and Night intentionally invert rail luminance for optimal legibility:
- **Day**: luminous royal-sky fill + **darker cobalt rail** (anchors the corridor crisply on bright white/yellow/icy roads and makes the bright electric-cyan `#00D2FF` / `#E6FCFF` chevron walls pop even more strongly than against white asphalt).
- **Night**: calm deep-sapphire fill + **brighter azure rail** (zero cabin glare, unmistakable against dark `#343C49` / `#675230` asphalt, harmonizes with `Theme.NIGHT.accent = #0A84FF` and lets the cyan chevron walls and warm headlight pools stay dominant).

### 3.2 Exact Display-Space sRGB Palette Constants (`MapStageLayer.java`)

All colors are display-space sRGB (matching `map_roads.mat` and `nfs_wall.mat`, since `view.setPostProcessingEnabled(false)`). Interpolated smoothly with `nightClamped` (`0..1`) and `icyClamped` (`0..1`), uploaded only when `|Δnight| > 0.005 || |Δicy| > 0.005`.

| Mode | `fillColor` (Hex + Peak Alpha) | `edgeColor` (Hex + Peak Alpha) | Composited Fill over Minor / Major |
|---|---|---|---|
| **Day** (`night=0, icy=0`) | `#2E8BFF` (`0.180, 0.545, 1.000, 0.86`) | `#0B63D6` (`0.043, 0.388, 0.839, 0.94`) | `#4B9BFF` (white) / `#4B97EF` (yellow) |
| **Night** (`night=1, icy=0`) | `#1B56A8` (`0.106, 0.337, 0.659, 0.84`) | `#3892FF` (`0.220, 0.573, 1.000, 0.92`) | `#1F5299` (slate) / `#275595` (ochre) |
| **Icy Day** (`night=0, icy=1`) | `#1A75F0` (`0.102, 0.459, 0.941, 0.88`) | `#084FB8` (`0.031, 0.310, 0.722, 0.95`) | `#3285F1` (over `#C3E1F7` glacier blue) |
| **Icy Night** (`night=1, icy=1`) | `#1547A0` (`0.082, 0.278, 0.627, 0.86`) | `#4CA3FF` (`0.298, 0.639, 1.000, 0.94`) | `#2051A1` (over `#5A86A8` steel blue) |

### 3.3 Cross-Track Profile (`across = |uv.y * 2 - 1|` in `[0, 1]`)

- `0.00 .. 0.36`: subtle `+0.06` center lane crown sheen (`clamped <= 1.0`), giving a sleek dimensional road-surface read without noisy markings.
- `0.36 .. 0.70`: clean solid `fillColor`.
- `0.70 .. 0.85`: smooth transition (`smoothstep(0.70, 0.85, across)`) into the framing `edgeColor` rail.
- `0.88 .. 1.00`: soft anti-aliased outer feather (`1.0 - smoothstep(0.88, 1.0, across)`) for crisp, stair-step-free edges under 2× MSAA.

---

## 4. Filament Material Specification (`launcher/materials/route_surface.mat`)

Compiled automatically into `launcher/app/src/main/assets/mat/route_surface.filamat` by `./tools/materials.sh`.

```glsl
// Road-surface navigation route highlight (MapStageLayer). Single continuous non-overlapping ribbon
// at MapMesh.Y_ROUTE (-0.014 m): above all road fills, below car tyres, ground shadow, headlight beams,
// buildings, and 3D guidance walls. Pure ALU (0 texture reads, no ACES, no derivatives).
material {
    name : route_surface,
    shadingModel : unlit,
    blending : transparent,
    depthWrite : false,
    doubleSided : true,
    culling : none,
    quality : low,
    requires : [ uv0 ],
    parameters : [
        { type : float,  name : alpha },
        { type : float,  name : carAlong },
        { type : float,  name : routeLength },
        { type : float,  name : endFade },
        { type : float4, name : fillColor },
        { type : float4, name : edgeColor }
    ]
}
fragment {
    void material(inout MaterialInputs material) {
        prepareMaterial(material);
        highp vec2 uv = getUV0();
        highp float along = uv.x;                 // metres from start of route mesh
        float across = abs(uv.y * 2.0 - 1.0);     // 0 at centerline, 1 at ribbon outer edge

        // 1. Cross-track profile: AA outer feather + crisp framing rail + subtle center crown sheen
        float outerAA = 1.0 - smoothstep(0.88, 1.0, across);
        float rail = smoothstep(0.70, 0.85, across);
        float sheen = (1.0 - smoothstep(0.0, 0.36, across)) * 0.06;
        vec3 innerCol = min(materialParams.fillColor.rgb + sheen, vec3(1.0));
        vec3 col = mix(innerCol, materialParams.edgeColor.rgb, rail);
        float profileAlpha = mix(materialParams.fillColor.a, materialParams.edgeColor.a, rail) * outerAA;

        // 2. Longitudinal fades along polyline arc-length (safe through hairpins & 270 deg roundabouts)
        highp float relS = along - materialParams.carAlong;
        float behindFade = smoothstep(-7.5, -1.2, relS); // full under car to rear wheels (-1.2 m), gone by -7.5 m
        float startFade = smoothstep(0.0, 3.0, along);
        float tipFade = smoothstep(0.0, max(1.0, materialParams.endFade), materialParams.routeLength - along);

        // 3. Horizon fade matching map_roads.mat (68..152 m from car)
        highp vec3 p = getWorldPosition();
        highp float dist = length(p.xz);
        float farFade = 1.0 - smoothstep(68.0, 152.0, dist);

        float a = materialParams.alpha * profileAlpha * behindFade * startFade * tipFade * farFade;
        material.baseColor = vec4(col * a, a);
    }
}
```

**Why arc-length `relS = along - carAlong` instead of `worldPos.z`?**
In hairpins or 3rd-exit roundabouts, future segments of the route curve behind the car (`p.z < 0`). Fading by `p.z` would erase the upcoming exit arm. Fading by `along - carAlong` always fades only the road *already driven past*.

**GPU cost:** ~15 ALU ops, 0 texture reads, covers ~5–12% of viewport pixels → `< 0.1 ms/frame` (< 0.5% GPU on PowerVR GE8300).

---

## 5. Safety-First Route Extraction (`NavMatcher.java`)

### 5.1 Output Data Structure

Add an immutable `NavMatcher.NavRoute` inner class alongside `GuidanceWall`:

```java
static final class NavRoute {
    final double originXm, originYm, cosLat;
    final float[] xy;            // centerline [e0, n0, e1, n1, ...] in snapshot-local metres
    final float[] halfW;         // per-vertex route ribbon half-width in metres (length == xy.length / 2)
    final float carAlongM;       // arc-length from xy[0] to car projection at match time
    final float totalLengthM;    // total centerline arc-length in metres
    final float endFadeM;        // far-end fade distance (8 m maneuver exit, 14 m straight walk)
    final boolean hasManeuver;   // true = Regime 1 (locked maneuver), false = Regime 2 (straight continuation)
    final double anchorXm, anchorYm; // world-space anchor ~15 m ahead of car along route (for WallGate)
}
```

### 5.2 Method Signature & Input Preconditions

Add `NavRoute route(Input in, GuidanceWall wall)` to `NavMatcher`, called in `MapTileStore.tick()` right after `matcher.match(in)` (reusing the idempotent HMM `updateHmm()` state from the same tick).

**Hard fail-safe preconditions (any failure returns `null` immediately):**
1. `in != null && in.graph != null && !in.graph.edges.isEmpty()`
2. `in.nav != null && in.nav.active && in.nav.distanceMeters >= 0`
3. `in.accuracyM > 0f && in.accuracyM <= MAX_ACCURACY_M` (`15 m`)
4. `in.nowMs - in.fixMs <= MAX_FIX_AGE_MS` (`3 s`)
5. `!Float.isNaN(in.headingDeg) && in.nowMs - in.headingMs <= MAX_HEADING_AGE_MS` (`30 s`)
6. `v <= 1.5f || in.nowMs - in.navMs <= MAX_NAV_AGE_MS` (`6 s`)
7. HMM `Snap snap = updateHmm(...)` is non-null, `!snap.ambiguous`, and `snap.posterior >= 0.68f` (when not in `wall == lastLockedWall` hold).

### 5.3 Two Confident Regimes

Constants:
- `ROUTE_TRAIL_M = 14f` (metres included behind the car so `behindFade` `[-7.5, -1.2]` always has geometry)
- `ROUTE_MAX_AHEAD_M = 175f` (exceeds the 152 m horizon fade so straight routes never cut off visibly before the horizon)
- `ROUTE_MIN_AHEAD_M = 22f` (minimum confident forward length for Regime 2; avoids stubby flickering blotches before ambiguous junctions)
- `ROUTE_MANEUVER_MARGIN_M = 8f` (safety buffer before `expect - tol` for Regime 2)
- `ROUTE_FORK_SETBACK_M = 4f` (stops straight highlight 4 m *before* an ambiguous junction mouth so it never visually leans into either branch)
- `ROUTE_EXIT_M = 32f` (max distance highlighted down the locked maneuver's exit road)
- `ROUTE_WIDTH_RATIO = 0.86f`, clamped to `[1.35f, 4.85f]`

#### Regime 1: Matched Upcoming Maneuver (`wall != null && wall == lastLockedWall && lastCandidate != null && candidateGraph == in.graph`)
1. Locate the car on `lastCandidate`:
   - `startIdx = c.chain.indexOf(snap.edge)` or `ringStartIdx = c.ring.indexOf(snap.edge)`.
   - If neither contains `snap.edge`, fall through to Regime 2 (or return `null` if near/inside maneuver).
2. Assemble edge list with widths `routeHalfWidth(e)`:
   - **Trail behind car** (up to `ROUTE_TRAIL_M`): tail of current edge before car (`snap.edge.lengthM - snap.distToEnd`), supplemented backwards along `c.chain` (indices `< startIdx`) and `hmmTrail` (matching `addTrailingRoute()`).
   - **Approach chain**: from car position along `c.chain[startIdx .. end]`.
   - **Roundabout ring** (if `!c.ring.isEmpty()`): `c.ring[ringStart .. end]` (exact matched anticlockwise arc to the chosen exit).
   - **Exit arm**: `headOf(c.exit.xy, ROUTE_EXIT_M)`.
     - **Strict no-guess rule**: **NEVER** cross `c.exit.to` onto a downstream edge if `c.exit.to` has any choice! Only if `c.exit.lengthM < 18f` (short dual-carriageway crossover stub) AND `c.exit.to` has **exactly one** non-service outgoing edge `next != c.exit.reverse` with `!next.roundabout && Math.abs(angleDiff(c.exit.endBearingDeg, next.startBearingDeg)) <= 20f` AND `next == continuation(c.exit.to, c.exit)`, append `headOf(next.xy, ROUTE_EXIT_M - c.exit.lengthM)`. Otherwise **stop strictly at `c.exit.to`**. (Prevents Route 21-style closely-spaced-turn overshoots.)
3. Clip total forward distance ahead of car to `ROUTE_MAX_AHEAD_M` (in case a locked maneuver is 250 m away—still extends cleanly to the 152 m horizon).
4. Set `hasManeuver = true`, `endFadeM = 8f` (or `14f` if clipped before the turn by `ROUTE_MAX_AHEAD_M`).

#### Regime 2: Confident Straight Continuation Before a Distant Maneuver (`wall == null` or not on `lastCandidate`)
1. If `snap.edge.roundabout`: return `null` (never guess inside a roundabout without a locked exit!).
2. Compute safe straight-ahead distance strictly prior to the maneuver uncertainty window:
   - `expect = nav.distanceMeters + v * (fixAge - navAge) / 1000f`
   - `tol = 8f + 0.10f * Math.max(0f, expect) + in.accuracyM + 0.35f * v`
   - `safeLimit = Math.min(ROUTE_MAX_AHEAD_M, expect - tol - ROUTE_MANEUVER_MARGIN_M)`
   - If `safeLimit < ROUTE_MIN_AHEAD_M`: return `null`.
3. Walk forward from `cur = snap.edge` (`dist = snap.distToEnd`) mirroring `blockers()`'s proven zero-overlap safety rules:
   - Stop **immediately** before `cur.to` (applying `ROUTE_FORK_SETBACK_M = 4 m` setback from `cur.to`) if:
     - `next == null || next == AMBIGUOUS || next.roundabout`
     - `(forwardOutCount(cur.to, cur) >= 2 || (!sameRoadId(cur, next) && cur.to.in.size() >= 2)) && Math.abs(angleDiff(cur.endBearingDeg, next.startBearingDeg)) > 35f`
     - `!sameRoadId(cur, next)` and any outgoing edge `o != cur.reverse` at `cur.to` has `o.roadClass > next.roadClass` (prevents crossing a higher-class arterial on a name drop)
     - Any non-service outgoing edge `o != next && o != cur.reverse` has `Math.abs(angleDiff(cur.endBearingDeg, o.startBearingDeg)) < 28f` (shallow ambiguous Y-split)
   - Stop and clip cleanly when `dist >= safeLimit`.
4. If achieved forward length ahead of car `< ROUTE_MIN_AHEAD_M`: return `null`.
5. Prepend up to `ROUTE_TRAIL_M` behind the car along `snap.edge` and `hmmTrail`.
6. Set `hasManeuver = false`, `endFadeM = 14f`.

### 5.4 Polyline & Width Assembly Details
- Deduplicate consecutive points closer than `0.25 m`.
- Compute `routeHalfWidth(e) = Math.max(1.35f, Math.min(4.85f, MapMesh.halfWidth(e.roadClass, e.oneway, e.ramp) * ROUTE_WIDTH_RATIO))`.
- When adjacent edges have `|w1 - w0| > 0.15 m`, ramp `halfW` smoothly over `6.0 m` centered on the junction vertex (subdividing `3.0 m` before/after when segment lengths allow) so width changes never create a hard step notch.
- Compute `anchorXm, anchorYm` at `min(carAlongM + 15f, totalLengthM - 2f)` along `xy[]` and convert back to Web Mercator (`originXm + px / cosLat`, `originYm + py / cosLat`).

---

## 6. Non-Overlapping Ribbon Triangulation (`MapMesh.buildRoute`)

### 6.1 Vertex & Buffer Layout
Reuses the **exact** 20-byte `MapMesh.STRIDE` layout (`POSITION FLOAT3`, `UV0 FLOAT2`) and 16-bit `USHORT` indices so `MapStageLayer.Layer.set(MapMesh)` requires **zero** buffer-format changes:
- `x = -east`, `y = Y_ROUTE (-0.014f)`, `z = north`
- `u = arcLengthM` (cumulative metres along centerline from `xy[0]`)
- `v = 0.0f` (left ribbon edge) or `1.0f` (right ribbon edge)

Store the centerline arrays on `MapMesh` (alongside existing `anchors` / `lengthM`):
- `float[] routeXy` — reference to `route.xy` (copied into `MapStageLayer.Slot` for zero-alloc per-frame `carAlong` projection)
- `float[] routeCumS` — cumulative arc-length per `routeXy` vertex
- `float routeEndFadeM` — passed to `route_surface.mat`'s `endFade` uniform on swap
- `float lengthM` — `route.totalLengthM` (passed to `routeLength` uniform on swap)

### 6.2 Corner Triangulation (Zero Double-Blending Overlap)

Unlike opaque `MapMesh.ribbon()`—whose sharp corners overlap two square segment ends on the inside—a transparent ribbon **must never overlap its own triangles**, or every 90° turn shows a bright/dark seam.

Given deduplicated centerline points $P_0 \dots P_{n-1}$, widths $w_0 \dots w_{n-1}$, unit tangents $\mathbf{t}_i$, left normals $\mathbf{n}_i = (-t_{i,y}, t_{i,x})$, and cumulative arc lengths $s_0 \dots s_{n-1}$:

1. **Gentle bend ($\cos\theta \ge 0.90$, i.e. $|\theta| \le 25.8^\circ$)**:
   - Single shared miter pair at $P_i$: $\mathbf{m} = \text{normalize}(\mathbf{n}_{i-1} + \mathbf{n}_i)$, $k = w_i / \max(0.75, \mathbf{m}\cdot\mathbf{n}_{i-1})$.
   - Left = $P_i + k\mathbf{m}$ (`u = s_i, v = 0`), Right = $P_i - k\mathbf{m}$ (`u = s_i, v = 1`).
2. **Moderate-to-sharp bend ($-0.70 \le \cos\theta < 0.90$, i.e. $25.8^\circ < |\theta| \le 134^\circ$)**:
   - Determine inside side: `inSign = (cross(t_{i-1}, t_i) > 0) ? +1 : -1` (`+1` = left turn, left edge is inside; `-1` = right turn, right edge is inside); `outSign = -inSign`.
   - Ideal pullback distance along each segment where the two inner edges intersect:
     $$d_{\text{ideal}} = w_i \sqrt{\frac{1 - \cos\theta}{1 + \cos\theta}}$$
   - Clamp pullback so adjacent corners never collide or invert a segment quad:
     $$d = \min\big(d_{\text{ideal}},\; 0.45 L_{i-1},\; 0.45 L_i,\; 1.8 w_i\big)$$
   - Inner pivot $M_{\text{in}}$:
     - If $d == d_{\text{ideal}}$: $M_{\text{in}} = P_i - d\mathbf{t}_{i-1} + \text{inSign}\cdot w_i\mathbf{n}_{i-1}$ (equals $P_i + d\mathbf{t}_i + \text{inSign}\cdot w_i\mathbf{n}_i$ identically).
     - Else (short segment clamped): $M_{\text{in}} = P_i + \text{inSign}\cdot \min(w_i / \max(0.5, \mathbf{m}\cdot\mathbf{n}_{i-1}), 1.6 w_i)\cdot \mathbf{m}$.
   - Segment $i-1$ terminates at `(M_in, A_out)` with `u = s_i - d`, where $A_{\text{out}} = P_i - d\mathbf{t}_{i-1} + \text{outSign}\cdot w_i\mathbf{n}_{i-1}$.
   - Segment $i$ begins at `(M_in, B_out)` with `u = s_i + d`, where $B_{\text{out}} = P_i + d\mathbf{t}_i + \text{outSign}\cdot w_i\mathbf{n}_i$.
   - Emit a **disjoint outer arc fan** centered at $M_{\text{in}}$ (`u = s_i, v = inV`) sweeping `steps = max(2, ceil(|theta| / 0.35))` angular increments from $A_{\text{out}}$ to $B_{\text{out}}$ (interpolating radius from $\|A_{\text{out}} - M_{\text{in}}\|$ to $\|B_{\text{out}} - M_{\text{in}}\|$ and `u` from `s_i - d` to `s_i + d`, `v = outV`).
   - Result: every pixel in the turn is covered **exact once**, and `v` interpolates radially from inner rail to curved outer rail!
3. **Extreme hairpin ($\cos\theta < -0.70$, i.e. $|\theta| > 134^\circ$)**:
   - Use $d = 0$, pivot at $P_i$ (`v = 0.5`), emit outer fan from $A_{\text{out}}$ to $B_{\text{out}}$ at radius $w_i$ around $P_i$ so miter distance never explodes.
4. **Vertex cap**: `MAX_ROUTE_VERTS = 4096` (typical mesh is 100–350 verts, ~200–700 indices, `< 8 KB`).

---

## 7. Pipeline Integration (`MapTileStore`, `CarStageView`, `MapStageLayer`, `DriveOptions`)

### 7.1 `MapTileStore.java` (Background `MapMatch` Thread)
1. **Listener**: add `default void onRoute(MapMesh route, NavMatcher.NavRoute info) {}` to `MapTileStore.Listener` (default no-op keeps existing test mocks source-compatible).
2. **State fields**: `private NavMatcher.NavRoute shownRoute;` and `private double shownRouteSnap = Double.NaN;`.
3. **In `tick()`**:
   - When `g != null && s != null && g.nav != null && g.nav.active`:
     - If `held` (holding `shownWall` mid-turn): keep `route = shownRoute` if `shownRoute != null && shownRoute.hasManeuver`, else compute `route = matcher.route(in, wall)`.
     - Otherwise: `route = matcher.route(in, wall)`.
   - When nav is inactive: `route = null`.
4. **Avoid redundant 4 Hz GPU uploads (`shouldRebuildRoute`)**:
   - Do **not** rebuild the mesh if `shownRoute != null && route != null` AND:
     - Same snapshot (`shownRouteSnap == s.originXm`)
     - Same regime (`shownRoute.hasManeuver == route.hasManeuver`)
     - Same endpoint within `2.0 m` (so a straight continuation isn't extending) AND `route`'s tail hasn't moved more than `18 m` past `shownRoute`'s start (or `carAlong` is still `>= 10 m` inside `shownRoute`)
     - Midpoint & start/end polyline deviation `<= 1.2 m`.
   - Whenever `routeChanged`:
     - `shownRoute = route;`
     - `shownRouteSnap = (route != null && s != null) ? s.originXm : Double.NaN;`
     - `MapMesh routeMesh = route != null ? MapMesh.buildRoute(route) : null;`
     - `listener.onRoute(routeMesh, route);`

### 7.2 `DriveOptions.java`
Add `static final int ROUTE = 8;` (`COUNT = 9`), label `"Route road highlight"`, key `"drvRoute"`, default `true`. (Verify `SettingsSheetView` iterates `0 .. DriveOptions.COUNT - 1` cleanly.)

### 7.3 `CarStageView.java` (Render / GL Thread)
1. **Fields**:
   - `private MapMesh pendingRoute;` / `private boolean pendingRouteSet;`
   - `private final WallGate routeGate = new WallGate(0.20f);`
   - `private NavMatcher.NavRoute routeInfo;`
   - `private float routeOffPath = 999f;` / `private long routeCheckMs;`
2. **Material load (`buildEffects()`, ~line 838)**:
   - Pass `fast.loadMaterial(context, "mat/route_surface.filamat")` as 6th argument to `MapStageLayer` constructor (and flush `pendingRouteSet` right after `pendingBlockersSet`).
3. **Listener (`onRoute`)**:
   - `onGl(() -> { routeInfo = info; routeCheckMs = 0L; if (mapLayer != null) mapLayer.setRoute(route); else { pendingRoute = route; pendingRouteSet = true; } wake(); });`
4. **Reset points**:
   - Reset `routeGate.reset(); routeOffPath = 999f;` in `setNav(!next.active)`, `beginRouteStats()`, and `endRouteStats()`.
5. **Per-frame safety gate (`doFrame()`, right after `blockerGate`, ~line 2248)**:
   - Every `200 ms` (or when `routeCheckMs == 0L`):
     - If `routeInfo != null`:
       - Compute `routeOffPath = track.distanceToPathAhead(routeInfo.anchorXm, routeInfo.anchorYm, 260f)`.
       - If `routeInfo.hasManeuver && routeOffPath > WallGate.MAX_OFF_PATH_M && wallInfo != null && WallHold.holds(wallInfo, track.xm(), track.ym(), track.headingDeg(), 5f, 0L)`: set `routeOffPath = 0f` (mid-turn continuity).
     - Else: `routeOffPath = 999f`.
   - `boolean routeHardCertain = WallGate.trackHardCertainForBlockers(track, routeOffPath);` (hard fails on off-road / candidate-road / GPS misses bits `1|2|4`; allows correction easing if `routeOffPath <= 7 m`).
   - `boolean routeAllowed = routeGate.step(elapsedMs / 1000f, routeHardCertain, wallLagOk, routeOffPath) && DriveOptions.get(DriveOptions.ROUTE);`
   - Pass `routeAllowed` into `mapLayer.step(...)`.

### 7.4 `MapStageLayer.java` (Render / GL Thread — Zero Allocations Per Frame)
1. **Layer construction**:
   - Store `private final Material routeMaterial;` and `private final Layer route;`.
   - Create `MaterialInstance routeMi = routeMaterial.createInstance();` with initial `alpha = 0f`, `carAlong = 0f`, `routeLength = 100f`, `endFade = 14f`, and Day `fillColor`/`edgeColor`.
   - `route = new Layer(routeMi, 1, false, false, false, 1);` (`priority = 1`, `staggerFrames = 1`).
   - Extend `Slot` with `float[] routeXy, routeCumS; float routeEndFadeM;` (copied from `MapMesh` inside `Layer.set(MapMesh)`—no allocation on GL thread).
2. **Route state fields**:
   - `private float routeVis, routeHideDelay;`
   - `private boolean routeWantVisible;`
   - `private float lastCarAlong = Float.NaN;`
   - `private float lastRouteNight = -1f, lastRouteIcy = -1f;`
3. **`setRoute(MapMesh mesh)`**: mirrors `setWall(MapMesh)`—fades out smoothly via `route.requestClear()` when `mesh == null && routeVis > 0.02f && route.active.has`.
4. **`onFrameRendered()`**: add `route.tickStaging();`.
5. **`animating()`**: include `(routeWantVisible && routeVis < 0.999f) || (!routeWantVisible && routeVis > 0.001f) || route.stagingPending` so fade-in/out completes even when stopped, while returning `false` at steady-state (`0 fps idle` when stationary!).
6. **`step(...)`**:
   - Commit `boolean routeCommitted = route.commitIfReady();`:
     - On commit: set `routeLength = route.active.lengthM` and `endFade = route.active.routeEndFadeM`; reset `lastCarAlong = Float.NaN`.
     - **Do NOT reset `routeVis = 0f`** if `routeVis > 0.02f` (prevents any blink across 100 m rebuilds or straight→maneuver transitions!).
   - When `!showRoads`: clear `routeVis = 0f; routeHideDelay = 0f; route.show(false); route.finishPendingClear();`.
   - Visibility ramp: identical to `wall` (`SPAWN_DURATION_S = 0.32 s`, `HIDE_GRACE_S = 0.22 s`, `HIDE_DURATION_S = 0.24 s`, cubic ease-out `1 - (1 - v)^3`).
   - When `showRoute`:
     - Update `fillColor` / `edgeColor` uniforms only if `|nightClamped - lastRouteNight| > 0.005f || |icyClamped - lastRouteIcy| > 0.005f` (using helper `lerpColor4` writing into 2 pre-allocated `float[4]` scratch arrays—0 allocations!).
     - Compute `carAlong` via primitive scan `projectAlongRoute(route.active, carXm, carYm, lastCarAlong)`:
       - Converts `(carXm, carYm)` to `(ce, cn)` in route-mesh local metres.
       - Scans `route.active.routeXy` segments; if `!Float.isNaN(lastCarAlong)`, prefers the nearest segment with `s in [lastCarAlong - 6f, lastCarAlong + 25f]` and lateral distance `<= 10f` (prevents snapping to the wrong arm of a hairpin or roundabout!), otherwise falls back to global nearest segment.
       - Updates `lastCarAlong = carAlong`.
     - `route.material.setParameter("carAlong", carAlong);`
     - `route.material.setParameter("alpha", routeEase * alpha);`
     - `place(route, carXm, carYm, headingDeg);` (flat `scaleY = 1f`, `spawnEase = 1f`—never stretches vertically in overview mode!).
     - `route.show(true);`
7. **`destroy()`**: `route.destroy(); engine.destroyMaterialInstance(route.material); engine.destroyMaterial(routeMaterial);`.

---

## 8. File-by-File Implementation Plan

1. **`launcher/materials/route_surface.mat`** (new) — add unlit transparent pure-ALU shader; run `./tools/materials.sh` to generate `launcher/app/src/main/assets/mat/route_surface.filamat`.
2. **`launcher/app/src/main/java/dev/hizpo/launcher/MapMesh.java`** — shift `Y_WATER..Y_MAJOR` by `-0.020 m`, add `Y_ROUTE = -0.014f`, `Y_CONSTRUCTION = -0.030f`, `Y_BORDER = -0.004f`, add `routeXy`/`routeCumS`/`routeEndFadeM` fields and `buildRoute(NavMatcher.NavRoute)` with non-overlapping corner joins.
3. **`launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java`** — add `NavRoute` and `route(Input, GuidanceWall)` implementing Regime 1 (locked maneuver) and Regime 2 (safe straight continuation).
4. **`launcher/app/src/main/java/dev/hizpo/launcher/MapTileStore.java`** — add `Listener.onRoute(...)`, wire `matcher.route(in, wall)` + mid-turn hold + change deduplication in `tick()`.
5. **`launcher/app/src/main/java/dev/hizpo/launcher/DriveOptions.java`** — add `ROUTE = 8` (`"Route road highlight"`, `"drvRoute"`, default `true`).
6. **`launcher/app/src/main/java/dev/hizpo/launcher/MapStageLayer.java`** — add `routeMaterial`, `route` `Layer` (`priority = 1`), Day/Night/Icy uniform interpolation, zero-alloc `projectAlongRoute`, `setRoute`, and cleanup in `destroy()`.
7. **`launcher/app/src/main/java/dev/hizpo/launcher/CarStageView.java`** — load `route_surface.filamat`, wire `onRoute`, add `routeGate` + `routeOffPath` check, pass `routeAllowed` to `mapLayer.step(...)`.

---

## 9. Verification & Acceptance Criteria

### 9.1 Unit Tests (`cd launcher && ./gradlew testDebugUnitTest -q`)
- **`MapMeshTest`**:
  - Verify strict Y ordering: `Y_WATER < Y_CASING < Y_CASING_MAJOR < Y_MINOR < Y_MID < Y_MAJOR < Y_CONSTRUCTION < Y_ROUTE < Y_BORDER < 0f` and `Y_ROUTE - Y_MAJOR >= 0.030f`.
  - Verify `buildRoute` on straight, 90° turn, 120° sharp turn, and width-transition paths: exact `Y_ROUTE` on every vertex, monotonic `u = arcLengthM`, `v ∈ {0, 1}`, and **zero triangle self-overlap** on 90° corners (verify no triangle centroid from segment 0 lies inside any triangle of segment 1 or fan, and vice versa).
  - Verify `buildRoute` stays within `MAX_ROUTE_VERTS` and handles degenerate/short segments cleanly.
- **`NavMatcherTest`**:
  - Locked right/left turn produces `NavRoute` (`hasManeuver = true`) starting behind the car, following the approach, turning onto the exit, and stopping at `c.exit.to` / `ROUTE_EXIT_M` (never overshooting onto a second turn).
  - Locked 3rd-exit roundabout produces `NavRoute` tracing the anticlockwise ring to the 3rd exit only.
  - Distant maneuver (> 350 m) produces Regime 2 straight `NavRoute` stopping cleanly before `expect - tol - ROUTE_MANEUVER_MARGIN_M` and `4 m` before any ambiguous fork.
  - Ambiguous junction, stale GPS/nav, poor accuracy (> 15 m), inactive nav, or car on roundabout with unknown exit all return `null`.
- **`MapStageLayer` projection test**:
  - `projectAlongRoute` advances monotonically around a 180° hairpin and 270° roundabout without jumping to the opposite leg.

### 9.2 5-Seed Offline Route Benchmark (`MVT_DIR=dump/maptiles tools/route_bench.sh`)
- Extend `RouteCorpusTest` to evaluate `NavMatcher.route(in, wall)` at every eligible sample across all 25 routes × 5 seeds:
  - Sample the emitted `NavRoute` every `2 m` from `carAlongM` to `totalLengthM`.
  - **Hard safety gate**: **0 wrong route samples** (every forward point within `<= 6.5 m` of the truth OSRM route) across all 5 seeds, alongside existing **0 wrong walls** and **0 guard-route overlaps**.

### 9.3 On-Device Verification (`192.168.1.143:5555`)
1. Build & install: `cd launcher && ./gradlew assembleDebug -q && cd .. && ./tools/launcher.sh install`.
2. Replay bundled routes in Day, Night (`lightsOn`), and Icy (`temp <= 0 °C`) modes; inspect live frames + `adb logcat`:
   - **Frame rate**: `render fps` stays locked **~59–60 fps** (no frame drops on route swaps or turns).
   - **Visual**: zero Z-fighting on minor, mid, and major roads out to 152 m; zero corner overlap seams; clean dissolve behind rear wheels and at route end; car tyres, ground shadow, headlight pools, and 3D cyan walls render cleanly on top of the route highlight.
   - **Safety**: turning off nav or simulating off-route clears the highlight within ~0.25 s.
3. Reset debug overrides (`--es sim off --es nav off --es gps off --es map 0`) and leave `dev.hizpo.launcher/.HomeActivity` in the foreground.
