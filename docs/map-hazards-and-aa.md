# Live Map Hazards, Road Features & Android Auto Integration (Zero-Maintenance Architecture)

**Date:** 2026-12-10  
**Scope:** Architecture and data-source research for adding speed cameras, user-reported/official warnings, toll booths, lane merges, speed limits, and road closures to the 3D Driving View — **without maintaining any custom databases ourselves**, taking whatever Android Auto can provide and relying on automated, zero-maintenance public ecosystems for the rest.

> **Evidence tags used below:**  
> **[local]** verified directly in repo source (`MvtDecoder.java`, `NavFeed.java`, `MapStageLayer.java`, `fx_unlit.mat`, `nfs_wall.mat`) or `dump/zlink/libzjL10001.so.orig`;  
> **[web]** verified against current protocol/API documentation;  
> **[unverified]** inferred or requires a live head-unit/phone capture.

---

## 1. What Android Auto / Z-Link CAN vs CANNOT Give Us (Honest Protocol Reality)

There is a critical distinction between **what the modern Android Auto Protocol (AAP) defines on the wire** and **what Z-Link 5.5.8 (`libzjL10001.so`) actually implements and forwards on port 1555**.

### 1.1 AAP Navigation Channel (Channel 11) vs Z-Link `Metadata_loop` (Port 1555)

Modern Android Auto defines two generations of Instrument Cluster navigation messages on Channel 11 **[web]**:

| AAP Message ID | Protobuf Message | What It Contains | Supported by Z-Link 5.5.8? |
|---|---|---|---|
| `0x8002` | `InstrumentClusterInput` | Head unit → phone cluster key input | Yes (internal) **[local]** |
| `0x8003` | `NaviStatus` | `UNAVAILABLE` / `ACTIVE` / `INACTIVE` | **Yes** → Port 1555 **type 32** **[local]** |
| `0x8004` | `NavigationNextTurnEvent` (legacy v1) | `road`, `turn_side`, `event` (incl. `TURN_MERGE=10`, `FERRY_*`), `image`, `turn_number`, `turn_angle` | **Yes** → Port 1555 **type 2** **[local]** |
| `0x8005` | `NavigationNextTurnDistanceEvent` (legacy v1) | `distance_meters`, `time_to_turn_seconds`, `display_distance_e3`, `display_distance_unit` | **Yes** → Port 1555 **type 3** **[local]** |
| `0x8006` | `NavigationNotification` / `NavigationState` (modern v2) | Multi-step lookahead (`NavigationStep[]`), **lane guidance** (`NavigationLane[]` → `NavigationLaneDirection[]` + `LaneShape` + `is_recommended`), `NavigationCue` (signpost/exit/instruction text), `NavigationDestination[]` (destination name, ETA, remaining distance) | **NO** — not compiled into `libzjL10001.so` **[local]** |
| `0x8007` | `NavigationCurrentPosition` / rich distance (modern v2) | Step distances + destination distances + current road | **NO** — not compiled into `libzjL10001.so` **[local]** |

**Local verification (`dump/zlink/libzjL10001.so.orig`):**
- The complete list of navigation `.pb-c.c` units in `libzjL10001.so` is `NaviStatus.pb-c.c`, `NavigationNextTurnEvent.pb-c.c`, `NavigationNextTurnDistanceEvent.pb-c.c`, and `InstrumentClusterInput.pb-c.c`. There is no `NavigationState`, `NavigationStep`, `NavigationLane`, or `NavigationCue` anywhere in the binary.
- `AA_navi_status_cmd_handle` only dispatches those four legacy messages; any other message ID hits `AA_navi_status_cmd_handle: unknow message_type = 0x%x`.
- Across all 11 packet types forwarded on port 1555 (`Metadata_loop` — see `docs/nav-integration-research.md` §1.1), types 1–5 and 32 are AA (phone status, legacy turn, legacy distance, media status/metadata, nav status) and types 6–10 are CarPlay iAP2 only.

**The hardest protocol truth (even if Z-Link were upgraded to AAP v2 `0x8006`):**  
> **Android Auto's Instrument Cluster protocol NEVER transmits speed cameras, police traps, user-reported hazards, stalled vehicles, road closures, or speed limits — not in v1 (`0x8004`) and not in v2 (`0x8006`).**  
> Those features exist **only** inside the phone's projected H.264 video stream and spoken TTS audio (`AA_navi_audio_cmd_handle`).

### 1.2 Feature-by-Feature Reality Check: AA Wire vs Phone Bridge vs External Feeds

| Feature | AA via Z-Link 1555 (Today) | AA v2 (`0x8006`, if Z-Link upgraded) | Phone `NotificationListener` / `AccessibilityService` | Zero-Maintenance External Feed (OSM / Gov API) |
|---|---|---|---|---|
| **Lane guidance (per-lane arrows)** | **No** (no lane array in v1) | **Yes** (`NavigationStep.lanes` → `NavigationLaneDirection`) | **No** — Google Maps nav notification uses custom `RemoteViews` without lane arrows; AA renders on a virtual display inaccessible to phone `AccessibilityService` **[web]** | **Partial** — OSM `lanes` + `turn:lanes` gives static road lane layout (no active route highlight unless fused with `NavMatcher`) |
| **Lane merges** | **Partial** — `NavigationNextTurnEvent` already sends `TURN_MERGE (10)` + `turnSide` (L/R) for explicit merge steps **[local: `NavFeed.java:47`]** | **Yes** (step + lane taper) | Fragile text scraping only | **Yes** — OSM `lanes` count drops (e.g. `lanes=3` → `2`) + `change:lanes` + `highway=motorway_junction` |
| **Speed cameras** | **No** | **No** | **No** — Maps/Waze camera alerts are in-app overlays + TTS voice, not system notifications **[web]** | **Yes (100% auto)** — OSM `highway=speed_camera` / `enforcement=*` + Sweden Trafikverket `TrafficSafetyCamera` |
| **Police / stalled cars / crowd hazards** | **No** (TTS audio plays via AA nav channel) | **No** | **No** — not posted as notifications **[web]** | **Partial** — Official accidents/obstacles/weather via Trafikverket / Digitraffic / DATEX II; ephemeral police traps stay on Waze/Maps audio |
| **Road closures & roadworks** | **No** | **No** | **No** | **Yes (100% auto)** — Static `*_construction` already in our cached MVT tiles + live closures/roadworks via Digitraffic v2 / Trafikverket / DATEX II |
| **Toll booth warnings** | **Weak hint only** — `road` string occasionally contains `"Toll"` / `"Tull"` (unreliable) | **Hint** — `NavigationCue` text may mention toll | Unreliable | **Yes (100% auto)** — OSM `barrier=toll_booth` + `toll=yes` |
| **Speed limits** | **No** | **No** | **No** | **Yes (auto, with winter-safety guard)** — OSM `maxspeed` (plain numeric only) |

**Takeaway on phone-side `NotificationListenerService` / `AccessibilityService`:**  
Do **not** invest in scraping Google Maps or Waze notifications/UI for hazards, cameras, or lanes. Google Maps notifications are version-fragile custom `RemoteViews` (`android.title/text=null`), Waze does not expose alerts via notifications, and `AccessibilityService` cannot inspect Android Auto's projected virtual display. A phone companion is **far more valuable** as a tiny, clean **network relay** over the unit's wireless AA hotspot (fetching official JSON/DATEX II & OSM tile packs over mobile data and pushing compact binary/JSON bundles to the launcher).

---

## 2. Zero-Maintenance Data Sources (Zero Hand-Maintained Databases)

**Core principle:** We never hand-edit or curate a single camera, toll booth, speed limit, or closure. Every item is pulled automatically from live, externally maintained ecosystems.

### 2.1 OpenStreetMap — Static & Semi-Static Road Features (Worldwide, Free, Community-Maintained)

**Audit of what our existing OpenFreeMap z14 MVT tiles (`dump/maptiles`, `MvtDecoder.java`) have vs lack [local]:**
- **Already present in cached tiles (zero extra fetch):** `transportation.class` includes `primary_construction`, `secondary_construction`, `tertiary_construction`, `minor_construction`, `service_construction` (~200 features in the 40-tile Helsinki corpus). `MvtDecoder.mapRoadClass()` currently drops them as `CLS_OTHER` (`MvtDecoder.java:494–508`). Flagging `*_construction` in `RoadWay` gives a free static construction layer immediately.
- **Stripped by the OpenMapTiles schema (not in OpenFreeMap tiles):** `maxspeed`, `highway=speed_camera`, `barrier=toll_booth`, `lanes`, `turn:lanes`, `hazard=*`. Swapping OpenMapTiles providers will not add these.

**Zero-maintenance fetch strategy (two automated paths, same compact tile-bucketed binary format):**
1. **Automated Regional Pack (offline-first, primary):** A script (`tools/hazard_pack.py`) pulls directly from **Geofabrik's daily OSM `.osm.pbf` extracts** (or Overpass for a small bbox) and filters automatically via `osmium tags-filter` into z14-bucketed binary files pushed next to `files/maptiles/`:
   - **Speed cameras:** `n/highway=speed_camera`, `n/enforcement=maxspeed`, `n/enforcement=average_speed`, `n/enforcement=traffic_signals` — keeping `lat`, `lon`, `maxspeed`, and `direction`/`camera:direction` (critical to suppress opposite-direction false alerts).
   - **Toll booths:** `n/barrier=toll_booth`, `w/toll=yes` — point geometry + road name/ref.
   - **Lane count & merges:** `w/highway` with `lanes`, `lanes:forward`, `lanes:backward`, `turn:lanes`, `change:lanes`. **Automatic merge detection:** at build time, flag any connected node along a same-name/ref `motorway`/`trunk`/`primary` way where directional `lanes` drops (e.g., `3 → 2`) — zero manual tagging, works anywhere OSM has lane counts!
   - **Signed hazards:** `n/hazard=*`, `w/hazard=*` (`wildlife`, `icy_road`, `falling_rocks`, `steep_grade`, `pedestrians`, etc.).
   - **Speed limits:** `w/highway` with plain integer `maxspeed`. Ways with `maxspeed:conditional`, `signals`, `variable`, or `none` are explicitly tagged **uncertain** so the HUD hides the limit rather than showing a wrong winter/variable limit.
2. **On-Demand Overpass Fetch (when online on home Wi-Fi or via phone companion):** When the unit enters a z14 tile that has no cached hazard sidecar (or is > 30 days old), fetch a single lightweight Overpass query for a 3×3 tile bbox (~4×4 km) in the background on the `MapTiles` thread and cache to disk. Rate-limited with exponential backoff (identical to `MapTileStore`).

### 2.2 Official National Traffic APIs (Nordics & Europe — Free, Real-Time, Zero Maintenance)

Under the **EU ITS Directive**, European transport authorities publish real-time road disruptions, roadworks, weather hazards, and (in Sweden) official speed cameras through free **National Access Points (NAPs)** **[web]**:

| Region / Authority | Endpoint & Protocol | Auth / Cost | Live & Official Data Available |
|---|---|---|---|
| **Sweden — Trafikverket Open API** | `https://api.trafikinfo.trafikverket.se/v2/data.json` (HTTP POST with tiny XML query, returns JSON) | Free personal API key at `data.trafikverket.se`; **CC0 Public Domain** | **`TrafficSafetyCamera`** (all official ATK speed cameras with WGS84 coords + bearing!), **`Situation`** (accidents, roadworks, obstacles, closures, ferry/bridge disruptions), **`RoadCondition` / `WeatherStation`** (ice, snow, wind) |
| **Finland — Fintraffic Digitraffic v2** | `https://tie.digitraffic.fi/api/traffic-message/v2/...` (REST JSON, DATEX II v3.7 XML, or MQTT) | **No API key required**; free open data | `roadworks`, `traffic-announcements` (accidents, closures, slipperiness/weather warnings), `weight-restrictions` |
| **Norway — Statens vegvesen (NPRA)** | `dataut.vegvesen.no` (DATEX II 3.1 pull) | Free account registration | Traffic messages, roadworks, closures, mountain-pass/weather warnings |
| **Denmark — Vejdirektoratet** | `nap.vd.dk` (DATEX II `SituationPublication`) | Free service account | Incidents, roadworks, bridge/wind warnings, slippery roads |
| **EU-wide — DATEX II** | National Access Points (Germany Mobilithek, etc.) | Free per-country NAP | Standardized `SituationPublication` XML — **one single parser covers all EU countries** |

**Offline-first delivery to the SIM-less head unit:**
- **Zero-infrastructure baseline (works today):** Refresh static OSM packs + Trafikverket `TrafficSafetyCamera` + multi-day scheduled roadworks automatically whenever the head unit is on home Wi-Fi (or via `tools/hazard_pack.py`). Every live item stores `fetchedAtMs` + `expiresAtMs` (e.g., accidents TTL 2 h, roadworks TTL 24 h, static cameras/tolls TTL 180 d) and auto-expires cleanly when stale.
- **Live-in-car upgrade (phone companion over wireless AA hotspot):** Because wireless AA runs on the head unit's own `startSoftAp` hotspot (`docs/zlink.md`), the phone has mobile data *and* local LAN reachability to the head unit. A tiny headless phone companion can poll Digitraffic v2 / Trafikverket every 2–5 minutes along the car's corridor and push a compact `< 20 KB` JSON delta to a local `ServerSocket` in the launcher (gated by a 30-minute hotspot inbound-firewall test first).

### 2.3 Waze Live Map / Crowd-Sourced Alerts — Honest Assessment

| Aspect | Reality |
|---|---|
| **Unofficial Live Map endpoints** (`/live-map/api/georss`, `row-rtserver`) | **Do NOT build on this.** Violates Google/Waze Terms of Service; aggressively blocked with `HTTP 403 Forbidden` via IP/TLS fingerprinting and rate limits **[web]**. Brittle and breaks silently. |
| **Official Waze for Cities** | Restricted to municipalities, DOTs, and transit partners; unavailable to individual developers **[web]**. |
| **What we actually lose by skipping Waze scraping** | **Almost nothing for the map:** OSM + Trafikverket/Digitraffic/DATEX II already covers ~90–95% of fixed cameras, roadworks, closures, major accidents, toll booths, weather/ice, and lane merges cleanly and legally. The only gap is ephemeral **mobile police traps** and **just-happened stalled cars** — and when Android Auto is running Waze/Maps in the background, **AA already speaks those alerts over the car speakers** (`AA_navi_audio_cmd_handle`). |

---

## 3. 3D Map Rendering Architecture (Locked 60 fps, Zero Heavy Shaders)

The head unit (Allwinner Android 10) sits at **59.3 fps / 58% GPU** with roads + buildings + guidance wall active (`docs/navigation-map.md`). The hazard/feature layer must add **zero new heavy shaders**, **zero ACES tone mapping**, and **zero per-frame GL or main-thread allocations**.

### 3.1 Data & Threading Pipeline (Extends Existing `MapTileStore` Pattern)

```text
files/hazards/z14_x_y.bin (OSM + static cameras/tolls/lanes) ─┐
Live cache (Trafikverket / Digitraffic / Phone Companion)  ───┼─> HazardStore (MapTiles HandlerThread)
Existing MVT *_construction ways (MvtDecoder.java) ───────────┘        │ spatial query by active tiles
                                                                       v
MapMatch HandlerThread (250 ms tick — already has matched RoadGraph edge, heading, speed, CarTrack):
  1. HazardMatcher   : filter to items <= 600 m ahead on matched edge chain (reject parallel roads > 12 m off)
                       check direction/bearing tag within 45 deg when present; drop expired TTLs
  2. SpeedLimitMatch : single candidate way within 12 m & bearing <= 25 deg; hide on conditional/junction
  3. MapMesh builder : build static-per-snapshot pin quads (< 200 verts) & closure/gate ribbons (< 1.5k verts)
                       │
                       ├─> GL thread: MapStageLayer (setGeometryAt + 4-frame retire; 0 per-frame allocs)
                       └─> UI thread: Compact HUD Warning Pill + SpeedLimitPill (plain Android Views, 0 GL)
```

### 3.2 Filament Layers in `MapStageLayer` (Reusing Existing `fx_unlit.mat` & `nfs_wall.mat`)

Inspection of `MapStageLayer.java`, `fx_unlit.mat`, and `nfs_wall.mat` confirms we can render every 3D road feature using **existing compiled materials** with **zero shader changes**:

1. **3D Hazard / Camera / Toll Pins — `Layer hazards` (priority `5`, above buildings `2`, below guards `6` and main wall `7`):**
   - **Material:** Reuse **`fx_unlit.mat`** (`shadingModel: unlit`, `blending: transparent`, `depthWrite: false`, `quality: low`, `hasTex = 1`, `dotBounds = (0,0,0,0)`).
   - **Texture Atlas:** One **256×256 RGBA8** procedural icon atlas generated **once at startup** on an Android `Canvas` (same pattern as `chevronBitmap()` in `MapStageLayer.java:435`): a 4×2 grid of high-contrast vector badges (speed camera, toll gate, roadwork, accident, ice/weather, lane merge, construction, generic hazard).
   - **Geometry (Zero Per-Frame Rebuild):** Batched into a single `MapMesh` off-thread whenever the visible hazard set changes (capped at **<= 12 pins** within 450 m). Each pin is a **crossed double-quad** (two intersecting back-to-back vertical quads hovering 2.2–4.5 m above the road edge + a thin vertical stem), so it stays readable from both chase and overview camera angles without per-frame billboarding math:
     - 16 vertices / 8 triangles per pin × 12 pins max = **192 vertices, 96 triangles total**.
   - **Per-frame GL work:** One `place(hazards, carXm, carYm, headingDeg)` transform update and one `baseColorFactor` alpha fade — identical to `roads` and `wall`.

2. **Closure / Roadwork Ribbons & Toll Booth Gates — `Layer closures` (priority `4`, below pins and guards):**
   - **Material:** Reuse **`nfs_wall.mat`** (`shadingModel: unlit`, `blending: transparent`, `doubleSided: true`, `culling: none`, `depthWrite: false`, `quality: low`) with a **second `MaterialInstance`** bound to a procedural **amber/red diagonal hazard-stripe texture** (256×160 RGBA8, drawn once on `Canvas`).
   - **Roadwork / Closure Ribbons:** Snapped to `RoadGraph` edges within 15 m (same strip builder as `MapMesh` guards), height `1.2 m` (lower than the `2.6 m` cyan guidance wall so guidance always dominates visually), slow scroll or static (`scroll = 0`), capped at **<= 4 active ribbons** (< 1,500 vertices total).
   - **Toll Booth Gates:** Rendered as a compact transverse amber/white portal bar (`2.4 m` wide, `1.8 m` high) perpendicular to the road edge at `barrier=toll_booth` nodes, paired with a toll icon pin above it.
   - **Static Construction Roads (`*_construction`):** Drawn directly in the existing `roads` layer by adding one palette entry (`PALETTE_DAY` / `PALETTE_NIGHT` slot 10, muted construction orange-red — `paletteTex` is already 16 pixels wide and only uses slots 0–9! **[local: `MapStageLayer.java:46,219`**). **Zero extra draw calls.**

3. **Lane-Merge Indicators (3D + HUD Split):**
   - On a 7-inch car screen in 3D chase perspective, per-lane arrows painted on the road surface are too small and foreshortened to read safely.
   - **3D world:** Draw a single subtle amber taper pin / chevron marker at the merge point (using the `hazards` atlas).
   - **HUD (primary):** Show a crisp, high-contrast **lane-merge pill** (e.g. `Merge Left · 250 m` or simplified lane-drop diagram) in plain Android Views.

### 3.3 Compact HUD Warning Pills (300–500 m Lookahead, Zero GL Cost)

All driver-actionable warnings surface as **plain Android Views** (hardware-composited overlay, zero Filament cost) with strict anti-clutter and fail-safe rules:

- **Approach Window:** Trigger at **300–500 m ahead** (speed-scaled: `clamp(speedMs * 18s, 300 m, 500 m)` — ~18 s warning at 100 km/h = 500 m; 300 m in city driving), dismiss cleanly 15 m after passing.
- **Single Prioritized Warning Pill** (never stack 3 banners at once):
  1. `Accident / Closure` (red pill — live feed only, fresh TTL)
  2. `Speed Camera` (amber/red pill: `Camera 420 m · 80`, pulses if CAN speed > camera limit + 3 km/h)
  3. `Toll Booth` (blue/amber pill: `Toll 350 m`)
  4. `Lane Merge` (amber pill: `Merge Left 250 m` — from AA `TURN_MERGE` or OSM lane-drop)
  5. `Roadwork / Weather / Hazard` (amber pill: `Roadwork 450 m` / `Icy Road`)
- **Persistent `SpeedLimitPill`:** EU round sign next to the speedometer; turns red when CAN speed exceeds limit + tolerance; **hides completely** when ambiguous, inside a junction, or tagged `maxspeed:conditional` (critical for Nordic winter limits).

### 3.4 Safety & Fail-Safe Rules (Non-Negotiable, Matching `NavMatcher`)

1. **Zero interference with `NavMatcher`:** Hazard/closure layers are strictly read-only overlays; they **never** alter guidance walls, guards, or `CarTrack`. Rerouting remains the phone's job.
2. **Never alert for parallel roads:** A camera, toll booth, or merge only triggers if it snaps within **12 m** of the car's **matched forward edge chain** on `RoadGraph` (never an adjacent service road or overpass).
3. **Direction-aware cameras:** If `direction` / `camera:direction` (OSM) or `Bearing` (Trafikverket) is present, require heading agreement within **±45°** before alerting. Untagged cameras show a softer informational chip only when on the matched edge.
4. **Freshness TTLs:** Live incidents auto-hide after 2 h; roadworks after 24 h; static packs warn/hide if > 180 days old. Missing data = empty layer, never stale or guessed warnings.
5. **Performance budget:** Total added geometry < 1,800 vertices, 2 extra draw calls (`hazards` + `closures`), 0 per-frame allocations, 0 new `.mat` shaders → **locked 60 fps** preserved.

---

## 4. Recommended Zero-Maintenance Priority Order

Ordered strictly by **zero manual data upkeep → works offline immediately → highest daily driving value → lowest risk**:

| Priority | Feature & Data Source | Maintenance Required | Offline in Car? | Risk to 60 fps / Safety | Effort |
|---|---|---|---|---|---|
| **P1** | **Static Construction Roads** (`MvtDecoder`: keep `*_construction` classes + palette slot 10 in `MapStageLayer`) | **Zero** (already inside cached OpenFreeMap tiles!) | **Yes** | None (0 extra draw calls) | ~0.5 day |
| **P2** | **AA `TURN_MERGE` HUD Pill** (`NavFeed` already decodes `TURN_MERGE=10` + `turnSide`; surface as a clean merge pill when <= 400 m, without drawing a guidance wall) + `time_to_turn_seconds` | **Zero** (comes directly from AA port 1555) | **Yes** (with AA) | None (plain View) | ~1 day |
| **P3** | **Automated OSM Sidecar Pack** (`tools/hazard_pack.py` from Geofabrik + `HazardStore`) → **Speed Cameras, Toll Booths, Speed Limits, Signed Hazards, & OSM Lane-Drop Merges** | **Zero** (automated Geofabrik/Overpass pull) | **Yes** (z14 tile-bucketed disk cache) | Low: `SpeedLimitPill` + `fx_unlit.mat` pin atlas (< 200 verts); strict parallel-road & winter-limit hide rules | ~4–5 days |
| **P4** | **Official Nordic / EU Traffic Feeds (Home Wi-Fi Sync first)** — **Trafikverket** (`TrafficSafetyCamera` + `Situation` + `RoadCondition`) & **Digitraffic v2** (`roadworks` + `traffic-announcements`) into the same `HazardStore` + `nfs_wall.mat` closure ribbons | **Zero** (official gov APIs, CC0 / open) | **Semi-live** (refreshes on home Wi-Fi; TTL-gated) | Low: <= 4 ribbons (< 1.5k verts), reuses `nfs_wall.mat` | ~3–4 days |
| **P5** | **Headless Phone Companion (Live-in-Car Relay)** over wireless AA hotspot (`startSoftAp`) pushing live Digitraffic v2 / Trafikverket / DATEX II deltas + on-demand Overpass tiles to `HazardStore` | **Zero** (relays official APIs over phone mobile data) | **Live** whenever phone is connected | Medium infra: gate on a 30-min hotspot inbound TCP test first | ~1–2 weeks |
| **Skip** | **Waze Live Map scraping** (`georss`) & **Phone Maps/Waze Notification scraping for hazards** | High (constant breakage / 403 blocks) | No | High fragility & ToS violation | Skip |
| **Watch** | **AAP v2 `0x8006` (`NavigationState` / `NavigationLane`)** | Zero if Z-Link adds it | Yes (with AA) | Not present in Z-Link 5.5.8; revisit only if a newer Z-Link APK or open-source AA receiver is adopted | Defer |

### Immediate Verification Gates Before Implementation
1. **OSM pack density & accuracy check (off-device):** Run `tools/hazard_pack.py` on Finland/Sweden Geofabrik extracts and verify on the 25-route benchmark corpus (`MVT_DIR=dump/maptiles tools/route_bench.sh`) that parallel-road false speed limits = `0` and opposite-direction false camera alerts = `0`.
2. **Head-unit GPU check:** Verify `render fps` stays >= 59 fps and GPU load stays < 62% with 12 pins (`fx_unlit.mat`) + 4 closure ribbons (`nfs_wall.mat`) active simultaneously.
3. **Hotspot relay feasibility (for P5 only):** Single 30-minute test checking whether a phone connected to Z-Link's `startSoftAp` can open a TCP socket to the head unit's AP gateway IP.
