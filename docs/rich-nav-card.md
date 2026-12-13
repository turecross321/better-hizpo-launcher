# Rich Navigation Card — Research & Design Blueprint

Written 2026-12-10. Design blueprint only: no file in `launcher/` was modified, no Gradle/ADB/git commands were run. All codebase citations and MVT tile counts were verified locally against this repository and `dump/maptiles`.

## 1. Data Reality Check: Today vs. Future Sources

The user wants the navigation card to answer five driving questions at a glance:
1. **Where am I driving right now?** (current street/road)
2. **What is the next turn and how soon?** (distance + seconds to turn)
3. **Where am I going, what is my ETA, and how far is left?** (destination, total ETA, remaining km)
4. **Will my gas reach?** (live Peugeot 206 CAN range vs. remaining trip)
5. **Where are gas stations on the way?** (offline POI lookup ahead + one-tap detour)

### 1.1 Source Capability Matrix

| Field | Available TODAY (offline) | Source | Notes / Gaps |
|---|---|---|---|
| **Current street / road** | **Yes** (even without active nav) | `CarTrack` → `RoadGraph.Edge` (`name`, `ref`) | Already decoded in `MvtDecoder` (`transportation_name` → `attachNames`) and attached to every `RoadGraph.Edge`. Just not exposed out of `CarTrack` yet. |
| **Next turn + distance** | **Yes** | `NavFeed` (port 1555, types 2 & 3) + `DistanceCountdown` | Already rendered in `NavCardView`. |
| **Seconds to next turn** | **Yes (dropped today)** | `NavFeed` type 3 (`NavigationNextTurnDistanceEvent`), field 2 (`time_to_turn_seconds`) | Z-Link already sends it (`docs/nav-integration-research.md` §1.1); `NavFeed.decodeDistanceEvent` currently skips field 2. Also computable from `distanceMeters / speed` as fallback. |
| **Destination, total ETA, remaining trip km** | **Test drives only** (`RouteReplay`); **not on AA port 1555** | `RouteReplay` (today); CarPlay types 8–9 / native Maps `NotificationListenerService` / OsmAnd AIDL / phone companion (later) | Android Auto's instrument-cluster protobuf has **no** total trip ETA, remaining distance, or destination name. `RouteReplay` has `data.name`, `sim.lengthM`, and `speedAt(d)` so we can build and test the full UI offline immediately. |
| **Live fuel range ("Will gas reach?")** | **Yes** | Peugeot 206 CAN bus → `HomeState.Trip.range` (km) & `avgFuel` (L/100 km) | Already parsed from CAN status frame `0x2E 0x01` (`HomeState.java:293`) and persisted across ignitions. |
| **Gas stations on the way** | **Yes (100% offline)** | Cached OpenFreeMap z14 MVT tiles (`poi` layer, `subclass=fuel`) | Verified on all 40 tiles in `dump/maptiles`: real named stations exist with exact coordinates. |

---

### 1.2 Detailed Breakdown of Each Data Stream

#### A. Current Street / Road (`CarTrack` → UI)
- **What exists:** `CarTrack` tracks `private RoadGraph.Edge edge` on the render thread (`CarTrack.java:34`). Every `RoadGraph.Edge` already carries `final String name, ref` (`RoadGraph.java:65`).
- **How to expose safely (no GL-thread contention, no UI flicker):**
  - Add a lightweight getter on `CarTrack`: `String currentRoad()` returning `formatRoad(edge.name, edge.ref)` (e.g., `"Mannerheimintie"`, or `"Kehä I · 101"` if both exist and fit, or `""` when `edge == null` or `uncertain()`).
  - Read it on the existing 1 Hz / 250 ms state-sync tick (or post via `CarStageView` listener only when the string changes).
  - **Stability rule:** require the new road name to hold for `>= 1.5 s` (or `>= 25 m` driven on the new edge) before updating the label, and ignore unnamed service/ramp connector edges (`name.isEmpty() && ref.isEmpty()`) for up to `4 s` so roundabouts and short slip-roads do not flash blank.
- **Bonus:** works **during free driving** (no active navigation), so `TripCard` or the top HUD can show `"ON MANNERHEIMINTIE"` even when no route is set.

#### B. Next Turn + Seconds-to-Turn (`NavFeed`)
- `NavFeed.decodeDistanceEvent` (`NavFeed.java:445`) parses field 1 (`meters`), field 3 (`e3`), and field 4 (`unit`), while skipping field 2 (`time_to_turn_seconds`, wire type 0 varint).
- Add `final int secondsToTurn` (`-1` when unknown) to `NavFeed.NavInfo`.
- Display compactly next to the maneuver caption when `secondsToTurn > 0 && secondsToTurn < 3600` (e.g., `"Turn right · 18 s"` or `"~2 min"`). If AA sends `0` or omits field 2, hide the time rather than guessing when stopped.

#### C. Destination Name, Total Trip ETA & Remaining Distance
Because AA port 1555 never carries trip totals, model trip-level metadata as an **optional, source-agnostic `TripProgress`** attached to `NavInfo` (or passed alongside it to `NavCardView`):

```java
static final class TripProgress {
    final String destination;      // "" if unknown
    final int remainingMeters;     // -1 if unknown
    final int remainingSeconds;    // -1 if unknown
    final long etaEpochMs;         // -1 if unknown (or computed: now + remainingSeconds*1000)
    final String source;           // "replay", "carplay", "gmaps_notif", "osmand", "companion"
}
```

How each source populates `TripProgress`:
1. **Bundled `RouteReplay` test drives (Phase 1 — immediate, 100% offline):**
   - `HomeActivity.stepCorpusFrame` (`HomeActivity.java:1307`) already has `d`, `routeReplay.sim.lengthM`, `routeReplay.data.name`, and `routeReplay.sim.speedAt(d)`.
   - `remainingMeters = Math.max(0, Math.round(routeReplay.sim.lengthM - d))`.
   - `remainingSeconds = Math.round(remainingMeters / Math.max(5f, avgPlannedSpeed))` (or exact integral over `RouteSim`'s planned speed profile).
   - Enables full end-to-end UI + Fuel Reach + FuelFinder verification on the unit without a phone.
2. **Native Google Maps on the unit (`NotificationListenerService`, Phase 3):**
   - `MediaListener` is already an allowed `NotificationListenerService`. As documented in `docs/nav-integration-research.md` §2.3, Google Maps' navigation notification is a custom `RemoteViews` containing total remaining time/distance and ETA in its `TextView`s.
   - Parse on a dedicated `HandlerThread` (≤ 1 Hz, version-pinned to `11.118.0102`), feeding **only** `TripProgress` + card text (never `NavMatcher` walls).
3. **OsmAnd AIDL (Phase 3, offline native nav):**
   - Official `net.osmand.aidl` callback provides structured remaining distance/time and destination without screen scraping.
4. **Phone Companion over AA Wi-Fi hotspot (Phase 3, live AA trips):**
   - The phone reads its own Google Maps/Waze notification (where live traffic ETA lives) and pushes a compact JSON `{dest, remainM, remainS, etaMs}` to the launcher's hotspot `ServerSocket` (`docs/nav-integration-research.md` §2.5).
5. **CarPlay iAP2 packets 8–9 on port 1555 (opportunistic):**
   - Already carries `DestinationName`, `EstimatedTimeOfArrival`, `TimeRemainingToDestination`, and `DistanceRemaining` if an iPhone is ever connected.

**Fail-safe rule:** When `TripProgress` is absent (e.g., AA today without companion), `NavCardView` cleanly omits ETA/remaining and shows **Current Street** + **CAN Fuel Range** instead of `"--"` placeholders.

#### D. "Will Gas Reach?" — Real Peugeot 206 CAN Fuel Range Check
- **Source:** `HomeState.Trip.range` (km, `HomeState.NONE` when unknown) and `HomeState.Trip.avgFuel` (L/100 km, `Float.NaN` when unknown).
- **Inputs:** `rangeKm = trip.range` and `remainKm = tripProgress.remainingMeters / 1000f`.
- **Margin calculation:** `marginKm = rangeKm - remainKm`.
- **Three clear states (plus fail-safe):**

| Condition | State | Color (`Theme`) | Badge Text | Action |
|---|---|---|---|---|
| `trip == null` or `range == NONE` or `remainKm < 0` | `UNKNOWN` | — | Hidden (show plain CAN range e.g. `⛽ 240 km` if `range != NONE`) | Tap opens FuelFinder if `range != NONE && range <= 100` |
| `marginKm >= 50` (and `rangeKm >= 70`) | `OK` | `t.green` | `Fuel OK · +180 km` (or `⛽ OK` in compact) | Tappable to browse gas on route |
| `0 <= marginKm < 50` (or `rangeKm < 70`) | `TIGHT` | `t.amber` | `Tight · +25 km` | Tappable → `"Gas on route"` |
| `marginKm < 0` | `SHORT` | `t.red` | `Refuel · -40 km` | Prominent one-tap `"Gas on route"` pill |

- **Peugeot 206 BSI quirk (critical fail-safe):** On PSA VAN/CAN displays, when fuel drops below ~30 km remaining (reserve lamp on), the BSI stops reporting a number and transmits `0xFFFF`, which `HomeState.word()` decodes to `HomeState.NONE`. If `trip.range == HomeState.NONE` while `trip.distance != HomeState.NONE` (meaning the CAN bus *is* alive, just blanking range), **never** report `Fuel OK` — show an amber `"Low / Range --"` state (or hide reach verdict) and keep `"Gas on route"` one tap away.
- **No-trip-distance fallback:** Even on AA without `remainingMeters`, if `trip.range != HomeState.NONE && trip.range <= 80`, show a subtle amber/red `⛽ 65 km · Find gas` chip on the card so the driver still gets low-fuel assistance.

#### E. "Gas Stations on the Way" — 100% Offline POI Audit & `FuelFinder`

##### Local Audit of `dump/maptiles` (40 OpenFreeMap z14 Helsinki tiles, 4.6 MB)
Decoded every feature in the `poi` layer across all 40 cached tiles:
- **`class="fuel", subclass="fuel"`:** **16 unique in-tile petrol stations** (plus 19 tile-buffer duplicates outside `[0, extent)`).
- **`class="fuel", subclass="charging_station"`:** **111 unique in-tile EV chargers** (plus 140 buffer duplicates).
- **Two critical findings from real tile data:**
  1. **Filter strictly on `subclass == "fuel"`, NOT `class == "fuel"`!** In OpenMapTiles, EV chargers also have `class="fuel"`. Filtering only on `class` would flood a Peugeot 206 driver with 87% EV chargers.
  2. **Tile-buffer deduplication + road-proximity check are mandatory:**
     - Keep only points with `0 <= px < extent && 0 <= py < extent` (eliminates the 19 cross-tile duplicates, matching `MvtDecoder.emitBuildingRing`).
     - One of the 16 in-tile `subclass=fuel` POIs is `Seapoint Liuskaluoto` — a **marine boat fuel dock** on an island in Helsinki harbor! Filtering out stations whose nearest drivable `RoadWay` in the same tile is `> 120 m` away cleanly excludes marine/boat docks with zero false positives on the 15 real road stations (`St1`, `Neste`, `Neste Express`, `Neste K`, `ABC`).
  - **Tags present on every station:** `name` / `name:latin` (e.g., `"St1 Helsinki Tullinpuomi"`, `"Neste Express Ruoholahti"`, `"ABC Automaatti 24 h"`), `rank` (int), `class="fuel"`, `subclass="fuel"`, point geometry (`geomType == 1`).

##### Lightweight `FuelFinder` Architecture (Zero GL / Main-Thread Cost)
Do **not** bloat `MvtDecoder`'s hot road-decoding loop with all 42,000 POIs. Instead, extract **only** `subclass == "fuel"` points (~0–3 points per tile, < 0.2 ms per tile, ~40 bytes each) into `DecodedTile.fuelStations` (or a tiny side-cache `FuelCache` keyed by tile id on `MapTiles` I/O thread):

```java
static final class FuelStation {
    final String name;          // "Neste Express Ruoholahti" (fallback "Fuel station")
    final double xm, ym;        // Web Mercator metres (or lat/lon)
    final double lat, lon;      // precomputed for nav-app intent handoff
    final float roadDistM;      // distance to nearest drivable RoadWay in tile (<= 120 m)
}
```

How `FuelFinder.findAhead(...)` ranks stations on the `MapMatch` background thread (runs at ≤ 0.5 Hz or on-demand when the user taps `"Gas on route"`):
1. **Candidate pool:** scan cached z14 tiles within a **5 km** radius (or along the active `RouteReplay` polyline if present, up to 15 km ahead within cached tiles). Reading 25–49 tile entries from an in-memory `LruCache<Long, List<FuelStation>>` (or disk on `MapTiles` thread) takes `< 2 ms`.
2. **Forward-corridor filter ("on the way", not behind you):**
   - **If route polyline is known** (`RouteReplay` or Phase 3 preview): project each station onto the remaining polyline ahead of `d`. Keep stations with `alongM > 150 m` and `offRouteM <= 800 m`. Rank by `alongM + 2.5f * offRouteM` (small detour beats slightly closer station far off-route).
   - **If no route polyline (AA / free driving):** use a forward cone from `(carXm, carYm)` along `headingDeg` (or `CarTrack.ahead()` tangent): keep stations with forward projection `fwdM > 150 m`, `distM <= 5000 m`, and bearing offset `|Δθ| <= 55°` (or `<= 180°` if fewer than 2 stations exist ahead and fuel is `SHORT`). Rank by `distM * (1f + 0.5f * |Δθ| / 55f)`.
3. **Output:** top **3** `FuelHit` items: `{ station, distAheadM, offRouteM, side ("left"/"right"/"ahead"), reachable (distAheadM / 1000f < rangeKm) }`.
4. **Action on tap:** hands `geo:<lat>,<lon>?q=<lat>,<lon>(<name>)` or `google.navigation:q=<lat>,<lon>&mode=d` to the user's selected nav app (reusing `NavTarget` from `docs/universal-search.md` §1.1), or copies/pushes to the phone companion when AA is active.
5. **Never touches `NavMatcher`:** `FuelFinder` never alters guidance walls or blockers. (Optional later polish: a subtle amber fuel-pin `Layer` in `MapStageLayer` when the user opens the fuel list, strictly distinct from cyan guidance walls.)

---

## 2. Bento Nav Card UI Redesign (`NavCardView.java`, `332 px` wide)

### 2.1 Exact Pixel Budget in `BentoView`
`BentoView` places `Pager` (which flips between `TripCard` and `NavCardView`) at `x = 12, w = 332`, bottom at `y = 584` (screen is `1024 × 600`, density 160 → `1 px = 1 dp`). `Dots` reserves the bottom `16 px`.

| Middle Card State | `Pager` Top (`y`) | `NavCardView` Height (`h`) | Usable Height Above Dots | Layout Tier |
|---|---|---|---|---|
| **Media + Controls + Seek bar** (most common!) | `330` | **`254 px`** | **`238 px`** | **Compact** |
| Media + Controls (no seek) | `298` | `286 px` | `270 px` | **Compact** |
| Call active / Media short | `232 / 228` | `352 / 356 px` | `336 / 340 px` | **Expanded** |
| No Media, no Call | `116` | **`468 px`** | **`452 px`** | **Expanded** |

**Key design constraint:** The card MUST look crisp, uncluttered, and legible at **`332 × 254 px`**, while gracefully using the extra vertical space when `h >= 310 px`.

### 2.2 Layout Tier 1: Compact (`h < 310 px`, e.g. `332 × 254 px`)

```
+------------------------------------------+  y = 0
| ON MANNERHEIMINTIE          → Kamppi     |  y = 22  (12.5px bold eyebrow; left=current road, right=dest)
| +--------+   350 m                       |  y = 34  (88x88 maneuver tile; 46px tnum dist + 20px unit)
| |  ╭──▶  |   Turn right · 18 s           |  y = 108 (15px medium caption + secondsToTurn)
| +--------+                               |  y = 122
| Fredrikinkatu                            |  y = 148 (20px medium next-turn road, ellipsized)
| ████████████████░░░░░░░░░░░░░░░░░░░░░░░░ |  y = 159 (5px progress bar)
| +--------------------------------------+ |  y = 172 (56px rounded-14 tray in t.surface2, tap target!)
| | 14:22  ·  18 km  |  [⛽ OK +180 km]  | |  y = 172..228 (left: ETA+rem; right: Fuel Reach pill)
| +--------------------------------------+ |
|                   • —                    |  y = 240..254 (BentoView.Pager Dots)
+------------------------------------------+  y = 254
```

**Fallback when AA has no `TripProgress` (today's default):**
The bottom tray (`y = 172..228`) cleanly adapts instead of showing dashes:
```
| +--------------------------------------+ |
| | ⛽ 240 km range  |  [⛽ St1 · 1.2 km] | |  (left: live 206 CAN range; right: nearest gas ahead!)
| +--------------------------------------+ |
```
And when `FuelStatus == SHORT` (red) or `TIGHT` (amber), the right pill becomes a high-contrast button (`Refuel · -40 km` / `Gas on route ›`) in `t.red` / `t.amber` with white text.

### 2.3 Layout Tier 2: Expanded (`h >= 310 px`, e.g. `332 × 352..468 px`)

```
+------------------------------------------+  y = 0
| ON MANNERHEIMINTIE          → Kamppi     |  y = 24
| +----------+  350 m                      |  y = 38  (104x104 maneuver tile; 54px tnum dist)
| |   ╭──▶   |  Turn right · 18 s          |  y = 122
| +----------+                             |  y = 142
| Fredrikinkatu                            |  y = 172 (21px medium next-turn road)
| ████████████████░░░░░░░░░░░░░░░░░░░░░░░░ |  y = 186 (6px progress bar)
| +--------------------------------------+ |  y = 202..274 (72px 3-col tray in t.surface2, like TripCard)
| |  14:22   |   18 km    |   +180 km    | |  (value 21px bold tnum; green/amber/red for fuel col)
| |   ETA    | Remaining  |   Fuel OK    | |  (label 12px regular)
| +--------------------------------------+ |
| +--------------------------------------+ |  y = 284..340 (56px tappable "Gas on route" row)
| | ⛽  Neste Express Ruoholahti      ›  | |  (15px medium name + chevron)
| |     1.2 km ahead · +150 m off route  | |  (12.5px ink2 sublabel)
| +--------------------------------------+ |
|                   • —                    |  y = h - 14
+------------------------------------------+
```

### 2.4 Free-Driving Mode (No Active Navigation)
When `NavInfo.INACTIVE`, `BentoView.Pager` shows `TripCard` (`BentoView.java:1051`). Two tiny, non-intrusive additions make the user's request work even without active navigation:
1. **Current road eyebrow on `TripCard`:** when `currentRoad` is known, show `"ON MANNERHEIMINTIE"` (right-aligned or replacing `"ESTIMATED RANGE"` while moving) so the driver always sees where they are driving.
2. **Low-fuel quick chip:** when `trip.range != NONE && trip.range <= 80` and `FuelFinder` has a hit ahead, tapping the range hero (or a subtle `"⛽ Nearest: St1 Alppila · 0.9 km ›"` pill) opens the **Gas on Route** list.

### 2.5 "Gas on Route" Tap Interaction (No Clutter on the 332 px Card)
Tapping the fuel pill (Compact) or gas row (Expanded) opens a lightweight **`FuelSheetView`** (or inline 3-row overlay on the stage, reusing `SettingsSheetView` / `SearchSheetView` patterns, `≥ 64 px` per row):
- Header: `"GAS ON ROUTE"` + live CAN range (`"240 km range"`) + `"Offline map"` badge.
- Up to 3 rows (`72 px` tall each):
  - Station name (`"Neste Express Ruoholahti"`)
  - Distance ahead + detour (`"1.2 km ahead · right side · +150 m off route"`)
  - Right action pill (`"Go"` → launches `NavTarget` with coordinates, or `"Close"`).
- **Touch handling with `BentoView.Pager`:** `NavCardView` currently does not consume touch events (horizontal swipes go to `Pager`). Adding a tap-only hit rect for the fuel pill / gas row (checking `ACTION_UP` without drag, letting `Pager.onInterceptTouchEvent` steal horizontal swipes) preserves smooth page swiping with zero conflict.

### 2.6 Rendering & Performance Rules (Locked 60 fps)
- **Zero per-frame allocations in `onDraw`:** pre-allocate all `TextPaint`, `Paint`, `RectF`, and fitted `String` fields in `NavCardView` (matching existing `NavCardView.java` discipline).
- **Pre-fit strings on data change only** (`refitText()`), never inside `onDraw`.
- **Tabular numerals (`"tnum"`)** on ETA, remaining distance, seconds-to-turn, and fuel margin so digits never jitter.
- **Colors strictly from `Theme`:** `t.green`, `t.amber`, `t.red`, `t.surface2`, `t.ink`, `t.ink2`, `t.ink3`, `t.hairline` — works automatically in Day & Night modes.
- **No GL changes required** for Phases 1–3.

---

## 3. Phased Implementation Plan

### Phase 1: Rich Nav Card Core + Real CAN Fuel Check (100% Offline, Today's Data) — ~2 days
1. **`NavFeed.java`:** parse type 3 field 2 (`time_to_turn_seconds`) into `NavInfo.secondsToTurn` (`-1` if absent); add optional `TripProgress` field (default `null`).
2. **`CarTrack.java` + `CarStageView.java`:** expose `currentRoad()` with 1.5 s / 25 m stability hysteresis; propagate to `HomeActivity` → `BentoView` on change only.
3. **`HomeActivity.java` (`RouteReplay`):** populate `TripProgress` (`destination`, `remainingMeters`, `remainingSeconds`, `etaEpochMs`) during corpus route test drives so the full card can be exercised offline on the head unit.
4. **`FuelRangeCheck.java` (pure Java, JVM unit-tested):** computes `FuelStatus { OK, TIGHT, SHORT, LOW_UNKNOWN, UNKNOWN }` + `marginKm` from `HomeState.Trip` and `TripProgress`, including the PSA `range == NONE` fail-safe.
5. **`NavCardView.java` + `BentoView.java`:** implement the responsive Compact (`h < 310`) / Expanded (`h >= 310`) layout, pass `HomeState.Trip` and `currentRoad` into `NavCardView`, add current road to `TripCard`.
6. **Tests:** JVM unit tests for `FuelRangeCheck` (margins, `NONE` sentinel, PSA `< 30 km` blanking), `NavFeed` field-2 decoding, `CarTrack.currentRoad()` stability; on-device check via `RouteReplay` + `render fps` log (must stay 59–60 fps).

### Phase 2: 100% Offline `FuelFinder` + "Gas on Route" Picker — ~2–3 days
1. **`MvtDecoder.java` (or dedicated `FuelPoiDecoder.java`):** extract `poi` layer features where `subclass == "fuel"` and `0 <= px < extent && 0 <= py < extent`, filtering out non-road marine docks (`roadDistM > 120 m`). Keep off the main/GL thread (`MapTiles` I/O thread).
2. **`FuelFinder.java` (pure Java, JVM unit-tested against `MVT_DIR=dump/maptiles`):** corridor/cone search ahead along route polyline or `CarTrack` heading; returns top 3 `FuelHit`s.
3. **UI wiring:** display nearest station in `NavCardView` (Expanded row + Compact fallback pill) and low-fuel `TripCard` chip; tap opens 3-row `FuelSheetView` with `"Go"` action dispatching `geo:` / `google.navigation:` intent (reusing `universal-search.md` `NavTarget`).
4. **Tests:** JVM test on `dump/maptiles` verifying 15 road stations found, 0 EV chargers included, `Seapoint Liuskaluoto` excluded, `< 5 ms` query time; on-device test with Wi-Fi off.

### Phase 3: Live Trip ETA & Destination Sources (Optional / Incremental)
1. **Native Google Maps notification parser** (`NavNotificationParser` inside `MediaListener`, version-pinned, background `HandlerThread`) → populates `TripProgress` only (never `NavMatcher` walls).
2. **OsmAnd AIDL adapter** → structured `TripProgress` for offline native nav.
3. **Phone companion socket** (over AA hotspot) → live Google Maps/Waze ETA & destination during wireless AA sessions.
4. **CarPlay iAP2 types 8–9 decoder** in `NavFeed` (if an iPhone is ever paired).

---

## 4. Verification & Safety Checklist
- [ ] **Locked 60 fps:** zero allocations in `NavCardView.onDraw`, zero MVT/POI parsing on main or GL threads, `FuelFinder` runs on background thread at ≤ 0.5 Hz.
- [ ] **Zero misleading navigation arrows:** `FuelFinder`, `FuelRangeCheck`, and `TripProgress` never touch `NavMatcher`, guidance walls, or guards.
- [ ] **Offline-first:** Phases 1 & 2 work with Wi-Fi disabled using only CAN frames + cached z14 MVT tiles.
- [ ] **Fail-safe UX:** missing ETA hides ETA cleanly; PSA `range == NONE` never falsely shows `"Fuel OK"`; EV chargers (`subclass=charging_station`) and marine fuel docks are never suggested as road gas stations.
