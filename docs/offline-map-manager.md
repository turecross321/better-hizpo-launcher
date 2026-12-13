# Offline Map Coverage & Downloader — Design & Architecture

> **Status:** Architecture Plan (ready for phased implementation)
> **Target:** 206 Home Launcher (`dev.hizpo.launcher`), 1024 × 600 @ 160 dpi (1 dp = 1 px), Allwinner Android 10
> **Hard Constraints:** Locked 60 fps, zero Google Maps / MapLibre SDK dependencies, 100% usable offline, zero main-thread I/O, zero impact on the 3D Filament driving stage.

---

## 1. Problem & Goal

Today, `SettingsSheetView.MapTilesCard` shows only a tile count (`"218 tiles · 14.2 MB"`) and a blind **"Download area"** button that fetches a fixed `13 × 13` z14 square (~16 km) around the last GPS fix (or Helsinki). The driver cannot see *where* cached tiles actually live, cannot prefetch a destination city or road trip corridor, and has no visual feedback while downloading.

This design introduces a full-screen, automotive-grade **Offline Map Manager** (`OfflineMapView`) opened from Settings:
- **See the whole world & exact coverage** at a glance — from glowing country-level beacons at world zoom down to individual z14 tile squares at city zoom.
- **Pan, zoom, and frame any region** with finger-friendly controls (`+`, `−`, `My Location`, `Fit Cached`) and clear size presets (`Small ~15 km`, `Medium ~35 km`, `Large ~70 km`).
- **Watch tiles paint green in real time** as `MapTileStore.RegionDownload` saves each `.pbf` to disk, with live speed, ETA, and Wi-Fi status.
- **Manage storage safely** — delete just the selected area or clear the entire cache with a clear confirmation dialog.

---

## 2. Screen Layout (`1024 × 600` Full-Screen Modal)

`OfflineMapView` is a full-screen `1024 × 600` overlay inside `HomeActivity.hud` (same z-layer as `CinemaView`, right below `toast`). While open, `HomeActivity.carWanted()` returns `false`, pausing `CarStageView` (Filament) so the map gets 100% of GPU/CPU budget and costs **0 FPS** when closed.

```
 0       124                 480                      760            952  1024
┌─────────┬────────────────────────────────────────────┬──────────────┬───────┐ 0
│ [← Back]│  Offline Maps · 14.2 / 400 MB · 218 tiles  │ [● Wi-Fi] [R]│       │ 14..62
│         │  [====──────────────────────────────]      │              │       │
├─────────┴────────────────────────────────────────────┴──────────────┤       │
│                                                                     │ ┌───┐ │ 120
│                    . . . . . . . . . . . . .                        │ │ + │ │
│               +-------------------------------+                     │ ├───┤ │ 176
│               | ░░░ ░░░ ▓▓▓ ▓▓▓ ░░░ ░░░ ░░░   |  <-- Selection      │ │ − │ │
│               | ░░░ ▓▓▓ ▓▓▓ ▓▓▓ ▓▓▓ ░░░ ░░░   |      Frame          │ ├───┤ │ 240
│               | ░░░ ▓▓▓ ▓▓▓ (●) ▓▓▓ ▓▓▓ ░░░   |      (snapped to    │ │ ◎ │ │ (My GPS)
│               | ░░░ ░░░ ▓▓▓ ▓▓▓ ▓▓▓ ░░░ ░░░   |       z14 grid)     │ ├───┤ │ 296
│               | ░░░ ░░░ ░░░ ░░░ ░░░ ░░░ ░░░   |                     │ │ ⊡ │ │ (Fit All)
│               +-------------------------------+                     │ └───┘ │ 348
│                     Helsinki                                        │       │
│               ▓▓▓ = Cached z14 (green)   ░░░ = Missing (blue tint)  │       │
│               (●) = Current/Last GPS     --- = Bundled test routes  │       │
├─────────────────────────────────────────────────────────────────────┴───────┤ 490
│ ┌─────────────────────────────────────────────────────────────────────────┐ │
│ │  IDLE STATE (996 × 96 px CardDrawable)                                  │ │
│ │  [ Small ~15km | Medium ~35km | Large ~70km ]  140 missing · ~7.8 MB    │ │
│ │                                                29 cached · Near Helsinki│ │
│ │                                                [Clear…]  [ Download ]   │ │
│ └─────────────────────────────────────────────────────────────────────────┘ │ 586
└─────────────────────────────────────────────────────────────────────────────┘ 600
```

**Active Download State** (replaces the bottom dock contents in place, same `996 × 96 px` card):

```
┌─────────────────────────────────────────────────────────────────────────┐
│  Downloading 47 / 140 tiles  ·  3.2 tiles/s  ·  ~29 s left    2.6 MB    │
│  [█████████████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░]               [ Cancel ]  │
└─────────────────────────────────────────────────────────────────────────┘
```

### Touch Target & Visual Ergonomics
- All buttons ≥ `48 × 48 px` (`52 × 52 px` for right-side map controls) with `Ui.press()` scale feedback.
- Top pills and bottom dock use `CardDrawable(22)` and `Theme.DAY` / `Theme.NIGHT` palettes automatically via `Theme.Themed`.
- `[● Wi-Fi]` pill: green dot + SSID when connected; amber `"Offline · Wi-Fi"` when disconnected (tapping opens `DeviceControl.openWifiSettings(context)`).
- `[R]` toggle chip (`48 × 48 px`): toggles bundled test-drive routes overlay (`assets/routes/*.json`).
- **Reverse gear safety**: when `state.reverse` becomes `true`, `HomeActivity.applyLayout()` immediately hides `OfflineMapView` via `Ui.hideNow()` so the reverse camera always takes over with zero delay.

---

## 3. Map Rendering Architecture (Locked 60 fps, Zero Map SDKs)

All rendering is done in a single hardware-accelerated custom `View` (`OfflineMapCanvas` inside `OfflineMapView`) using Web Mercator normalized world coordinates `u ∈ [0, 1]`, `v ∈ [0, 1]` and a continuous float zoom `zoom ∈ [2.0, 14.5]`.

```
Screen transform (O(1), zero allocations):
  worldPx = 256.0 * Math.pow(2.0, zoom)
  screenX = (u - camU) * worldPx + viewW * 0.5
  screenY = (v - camV) * worldPx + viewH * 0.5
```

### Painter's Order (Back to Front)

| Layer | Content | Source | Render Cost |
|---|---|---|---|
| **0. Background** | Ocean fill (`Theme.NIGHT` `#0C1118`, `Theme.DAY` `#D9E7F4`) | Solid `canvas.drawColor` | ~0.1 ms |
| **1. Offline Vector Basemap** | Simplified world coastlines (110m + 50m Europe/Nordics), country borders, ~120 city labels | Bundled `assets/world_basemap.bin` (~45 KB) | < 1.5 ms |
| **2. Online Overview Raster Tiles** | Crisp 256×256 street/city/terrain context (`z2..z12`) when on Wi-Fi (or previously viewed) | `BaseTileCache` (RAM LRU + `cacheDir/mapview_cache/`) | < 1.0 ms (15–20 GPU quads) |
| **3. Downloaded Coverage Overlay** | Glowing beacons (`z2..z6.5`), density blocks (`z6.5..z10.5`), exact z14 tile squares (`z10.5..z14.5`) + live download pulse | `TileCoverageIndex` (in-memory spatial index of `files/maptiles/14_x_y.pbf`) | < 1.0 ms |
| **4. Bundled Test-Drive Routes** | Optional thin polylines of `assets/routes/*.json` | Cached simplified polylines (loaded once off-thread) | < 0.3 ms |
| **5. Selection Frame** | Center-locked region square snapped to z14 tile boundaries (cached vs missing tint + crisp accent border) | Computed from `(camU, camV, radiusTiles)` | < 0.2 ms |
| **6. GPS Pin** | Current/last GPS fix (blue dot + pulse ring, or grey fallback pin at Helsinki if no fix yet) | `HomeActivity` location listener | < 0.1 ms |

**Total frame time:** `< 4.5 ms` on Allwinner Android 10 HWUI → comfortably locked at **60 fps** (16.6 ms budget).

---

### 3.1 Layer 1 — 100% Offline Built-In Vector Basemap (`OfflineBasemap.java`)

Because the head unit has no SIM and is often offline in the car, the map must look clean and legible with zero internet.

- **Asset:** `launcher/app/src/main/assets/world_basemap.bin` (~40–55 KB, generated once by a small Python script `tools/gen_basemap.py` from public-domain Natural Earth 110m global land + 50m Europe/Nordics detail + country borders + ~120 city names).
- **Binary format (zero JSON/XML parsing overhead):**
  - Header: magic `BMAP`, version `1`, polygon count, border polyline count, city count.
  - Polygons & borders: bounding box `(minU, minV, maxU, maxV)` in `uint16` (`0..65535` normalized Mercator) + `uint16` vertex stream. Bounding boxes allow trivial viewport frustum culling before touching `Path`.
  - Cities: `(u16, v16, minZoomByte, utf8Name)` — also used to show `"Near Helsinki"` / `"Near Tampere"` in the bottom selection summary completely offline!
- **Loading:** Decoded once on a background thread into pre-projected `float[]` arrays (~350 KB heap). `onDraw` reuses a single `Path` instance (zero allocations).

### 3.2 Layer 2 — Online Overview Raster Tiles (`BaseTileCache.java`)

When the user connects to Wi-Fi to download maps, overview raster tiles make finding towns, highways, and suburbs effortless.

- **Tile URL (theme-aware, zero API key):**
  - Day (`!theme.night`): `https://basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}.png`
  - Night (`theme.night`): `https://basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png`
  - `User-Agent: hizpo-launcher/1.0`, `connectTimeout = 3500 ms`, `readTimeout = 6000 ms`.
  - Zoom range: `z = clamp(floor(zoom), 2, 12)` (no need to fetch z13/z14 rasters since z12 upscales cleanly under our z14 coverage grid).
- **Parent-Tile Fallback (Zero Flashing):**
  - When drawing visible tile `(z, x, y)`, if `ramCache.get(key)` is null, walk up to 3 parent levels `(z-1, x>>1, y>>1)` and draw the corresponding sub-`Rect` from the cached parent bitmap. Once the exact tile arrives, fade it in over `160 ms`.
- **Two-Tier Cache (Strict Isolation from `files/maptiles/`):**
  - **RAM:** `LruCache<Long, Bitmap>` capped at **48 bitmaps**, decoded with `Bitmap.Config.RGB_565` (256 × 256 × 2 B = `128 KB` each → **6.0 MB max RAM**). Calling `evictAll()` when `OfflineMapView` closes drops RAM usage to **0 MB**.
  - **Disk:** `new File(context.getCacheDir(), "mapview_cache")` with filenames `{d|n}_{z}_{x}_{y}.png`, capped at **16 MB** (oldest-atime/mtime eviction on background thread). Stored in `cacheDir` so Android can reclaim it if needed and clearing offline navigation tiles (`files/maptiles/`) never breaks the basemap.
- **Offline Backoff:** On 3 consecutive HTTP/socket failures (or when `DeviceControl` reports Wi-Fi disconnected), pause network fetches for `30 s` and fall back silently to disk-cached overview tiles + `OfflineBasemap`.

---

## 4. Live Coverage Index (`TileCoverageIndex.java`)

`files/maptiles/` holds `14_<x>_<y>.pbf` files (up to ~8,000 files under `MapTileStore.CACHE_LIMIT_BYTES = 400 MB`).

### Data Structure
Built off-thread in ~15–40 ms by scanning `MapTileStore.tileDir(context).listFiles()`, with O(1) incremental updates during live downloads and area deletes:

```java
final class TileCoverageIndex {
    // Exact z14 tile presence: packed key = ((long) x << 32) | (y & 0xFFFFFFFFL)
    private final LongHashSet z14 = new LongHashSet(1024); // primitive open-addressed long[]

    // Hierarchical aggregates: packed parent key -> count of cached z14 children
    private final LongIntMap z11 = new LongIntMap(256); // 8×8 z14 block   (max 64)
    private final LongIntMap z8  = new LongIntMap(64);  // 64×64 z14 block (max 4096)
    private final LongIntMap z5  = new LongIntMap(16);  // 512×512 z14     (max 262144)

    // Summary stats & bounds (for "Fit Cached" button and MB estimates)
    volatile int tileCount;
    volatile long totalBytes;
    volatile int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
    volatile int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;

    // Recently downloaded tiles for live emerald pulse animation: key -> startUptimeMs
    private final LongLongMap recentPulse = new LongLongMap(64);
}
```

### Multi-Scale Rendering Rules

| Map Zoom | Source Map | Visual Representation |
|---|---|---|
| `z2.0 – z6.5` (World / Europe) | `z5` / `z8` | Glowing emerald beacons (min `10 px` radius + soft `20 px` halo) so even a single downloaded city in Finland is unmistakable at world scale. |
| `z6.5 – z10.5` (Country / Region) | `z11` | Filled emerald squares (`alpha = 0.28 + 0.44 * (count / 64f)`) with crisp `1 px` `Theme.green` border. |
| `z10.5 – z14.5` (City / Street) | `z14` | Exact individual z14 tile squares: `Theme.green` @ 28% fill + `1 px` border @ 55% alpha. |

- **Viewport-Culled Iteration:** At `z10.5+`, iterate only over the visible `[visMinX..visMaxX] × [visMinY..visMaxY]` z14 range (at `z11` on `1024 × 600`, that is at most `32 × 20 = 640` `z14.contains(key)` checks → `< 0.05 ms`!). At lower zooms, iterate the tiny `z11` or `z8` map directly (typically `< 200` entries).
- **Live Download Pulse:** When a tile `(tx, ty)` finishes downloading, `index.addTile(tx, ty, byteSize, nowMs)` increments `z14`/`z11`/`z8`/`z5` in O(1) and puts `(key → nowMs)` in `recentPulse`. Over the next `450 ms`, `onDraw` renders a bright emerald flash (`alpha` easing `0.85 → 0.28`) on that exact square and calls `postInvalidateOnAnimation()` until all pulses settle.
- **Average Tile Size Estimation:**
  ```java
  long avgTileBytes() {
      if (tileCount < 5) return 55_000L; // 55 KB sensible default for OpenFreeMap z14
      return Math.max(30_000L, Math.min(95_000L, totalBytes / tileCount));
  }
  ```

---

## 5. Interactive Controls, Selection & Download UX

### 5.1 Pan, Zoom & Camera
- **1-finger drag + fling:** smooth panning with `OverScroller` inertia; clamps `v ∈ [0.05, 0.95]` (avoids Mercator poles) and wraps/clamps `u ∈ [0, 1]`.
- **2-finger pinch:** `ScaleGestureDetector` zooming around the pinch focal point (`zoom ∈ [2.0, 14.5]`).
- **Double-tap:** smoothly animates `zoom + 1.5` centered on the tapped point (`220 ms`, `Ui.OUT`).
- **Floating right-side buttons (`52 × 52 px`, 10 px gap):**
  - `+` / `−`: smooth `±1.0` zoom step (`180 ms`).
  - `◎` (**My Location**): animates to `(lastLat, lastLon)` at `z11.0` (or Helsinki if no GPS fix yet, with a subtle toast `"No GPS fix yet — showing Helsinki"`).
  - `⊡` (**Fit Cached**): computes bounding box `(minX..maxX, minY..maxY)` from `TileCoverageIndex` and frames all downloaded tiles with `60 px` padding (disabled if cache is empty).
- **Initial Camera on Open:**
  - If GPS fix exists: center on `(lastLat, lastLon)` at `z10.5` (shows the city + surrounding downloaded coverage immediately).
  - Else if cached tiles exist: center on cached tiles' bounding box.
  - Else: center on Helsinki (`60.1699, 24.9384`) at `z9.5`.

### 5.2 Center-Frame Region Selection
Pinch-resizing a draggable box in a moving or parked car is finicky. Instead, we use a **Center-Locked Selection Frame** (the proven Google Maps Offline Areas pattern):
- The user simply pans/zooms the map to place any city or area inside the glowing center frame.
- The frame snaps cleanly to exact z14 tile boundaries around `(camU, camV)` using the active radius preset:
  - **Small:** `radius = 6` (`13 × 13 = 169` tiles, `~16 km` across at 60°N, `~9 MB` max)
  - **Medium:** `radius = 14` (`29 × 29 = 841` tiles, `~36 km` across at 60°N, `~45 MB` max)
  - **Large:** `radius = 28` (`57 × 57 = 3,249` tiles, `~71 km` across at 60°N, `~175 MB` max)
- **Live Delta Computation (O(r²) in microseconds, main thread safe):**
  - Because `TileCoverageIndex.contains(x, y)` is an O(1) primitive hash lookup, counting `cachedInBox` and `missingInBox` for even `Large` (3,249 lookups) takes `< 0.1 ms`.
  - Bottom dock immediately updates:
    - `"140 missing · ~7.7 MB"` + `"29 cached · 16 × 16 km · Near Helsinki"`
    - If `missingInBox == 0`: `"Area fully cached ✓"` (green text) and Download button switches to disabled `"Cached ✓"`.
    - If `totalBytes + estimatedMissingBytes > CACHE_LIMIT_BYTES` (400 MB): amber warning `"Exceeds 400 MB cache limit — older tiles will be trimmed"`.
- **Auto-zoom assist:** If the user selects `Large` while zoomed in at `z13` (so the box is larger than the screen), smoothly zoom out just enough so the full selection frame fits comfortably inside the viewport (`padding 90 px`).

### 5.3 Live Visual Download & Background Persistence
- **Extending `MapTileStore.RegionDownload`:**
  - Add an overload / callback with per-tile reporting:
    ```java
    interface TileProgressListener {
        /** Always delivered on the main thread. tx/ty are -1 on initial/final summary events. */
        void onTileProgress(int done, int total, int downloaded, int failed,
                            int tx, int ty, int bytes, boolean ok, boolean finished);
    }
    ```
  - Keep the polite sequential-or-2-worker fetch loop (`CONCURRENCY = 2` with HTTP Keep-Alive, `MAX_CONSECUTIVE_FAILS = 5`, atomic `.dl.tmp` → `.pbf` rename).
  - Track moving average throughput (`tiles/sec`) and `bytesSaved` to display `"Downloading 47 / 140 · 3.4 tiles/s · ~27 s left"`.
  - **Background persistence:** Hold the active `RegionDownload` reference in a small static/singleton controller (e.g., `OfflineMapController` or `MapTileStore.ActiveDownload`) so if the user taps `← Back` while a large download is running:
    - The download keeps running safely in the background.
    - `SettingsSheetView.MapTilesCard` reflects `"Downloading 47/140…"` live.
    - Re-opening `OfflineMapView` reattaches to the live progress and paints newly downloaded tiles in real time.

### 5.4 Delete Selected Area & Clear All Cache
Tapping **`Clear…`** in the bottom dock opens a `CardDrawable(24)` confirmation dialog (matching `SettingsSheetView.confirmRestart()`):
1. **`Delete selected area`** (`"29 tiles · ~1.6 MB"`, shown only if `cachedInBox > 0`) → calls `MapTileStore.deleteArea(context, cx, cy, radius, onDone)` off-thread, removes those keys from `TileCoverageIndex`, and immediately clears the green squares on screen.
2. **`Clear all cached maps`** (`"218 tiles · 14.2 MB"`, red destructive styling) → calls `MapTileStore.clearCache(context, onDone)` and resets `TileCoverageIndex`.
3. **`Cancel`** → dismisses dialog.

When tiles are deleted, call `carStage.invalidateMapCache()` (which posts `tiles.evictAll()` on `MapTileStore`'s `bg` handler) so the 3D driving map stays consistent with disk.

---

## 6. Simplified `SettingsSheetView.MapTilesCard`

Replace the cramped 2-button blind downloader in `SettingsSheetView.MapTilesCard` with a crisp summary card:

```
┌────────────────────────────────────────┐
│ OFFLINE MAP TILES                      │
│ Cached             218 tiles · 14.2 MB │
│ ────────────────────────────────────── │
│ [===────────────────────────]  3.6%    │  (or live download progress bar!)
│ Tiles auto-download on Wi-Fi and work  │
│ offline on the road.                   │
│ ┌────────────────────────────────────┐ │
│ │      Manage offline maps…       ›  │ │  (294 × 48 px, Theme.accentSoft)
│ └────────────────────────────────────┘ │
└────────────────────────────────────────┘
```

- Adds `void openOfflineMaps();` to `SettingsSheetView.Actions`.
- `HomeActivity` implements `openOfflineMaps()` → calls `ensureOfflineMap()`, sets `offlineMapOpen = true`, calls `offlineMapView.open(lastLat, lastLon)`, and runs `applyLayout()`.
- `MapTilesCard.refresh()` updates automatically whenever `OfflineMapView` closes or an active background download ticks.

---

## 7. Exact Classes & File Changes

### New Files (`launcher/app/src/main/java/dev/hizpo/launcher/`)
1. **`TileCoverageIndex.java`** (~220 LOC)
   - Primitive `LongHashSet` + `LongIntMap` + `LongLongMap` (zero boxing, zero GC pressure).
   - `scanAsync(Context, Consumer<TileCoverageIndex>)` off-thread directory scan.
   - O(1) `addTile(tx, ty, bytes, nowMs)`, `removeTile(tx, ty, bytes)`, `contains(tx, ty)`, `countInSquare(cx, cy, r)`, `bounds()`.
2. **`OfflineBasemap.java`** (~190 LOC)
   - Async loader for `assets/world_basemap.bin` (land polygons, borders, ~120 city labels).
   - Zero-allocation `draw(Canvas, camU, camV, worldPx, viewW, viewH, zoom, Theme)` + `nearestCity(lat, lon)` for the bottom summary line.
3. **`BaseTileCache.java`** (~230 LOC)
   - 2-thread background fetcher/decoder for CartoDB overview PNGs (`z2..z12`), `RGB_565` `LruCache` (48 tiles = 6 MB), 16 MB disk LRU in `cacheDir/mapview_cache/`.
   - `getTileOrParent(z, x, y, night, outCropRect)` + `evictMemory()` on close + offline backoff.
4. **`OfflineMapView.java`** (~650 LOC)
   - Full-screen `FrameLayout` (`1024 × 600`) implementing `Theme.Themed`.
   - Inner `MapCanvas` view handling touch (pan/fling/pinch/double-tap) and 60 fps multi-layer rendering.
   - Floating top bar (`Back`, storage meter, Wi-Fi pill, `Routes` chip), right-side zoom/GPS/Fit stack, bottom selection/progress dock, and Clear/Delete dialog.

### New Asset & Generator Script
5. **`tools/gen_basemap.py`** (offline dev script) → generates **`launcher/app/src/main/assets/world_basemap.bin`** (~45 KB).

### Minimal Edits to Existing Files
6. **`MapTileStore.java`**:
   - Add `TileProgressListener` + `downloadAround(..., TileProgressListener)` (preserving existing API or updating cleanly).
   - Add `static void deleteArea(Context, int cx, int cy, int radiusTiles, Runnable onDone)`.
   - Add `void invalidateMemoryCache()` (posts `tiles.evictAll()` on `bg` handler).
   - Expose `static final long CACHE_LIMIT_BYTES` (package-private, already `400L * 1024 * 1024`).
7. **`RouteTestUi.java`**:
   - Expose a cached async helper `loadRoutePolylinesAsync(Context, Consumer<List<RoutePolyline>>)` that extracts decimated `[u0, v0, u1, v1, ...]` tracks from `assets/routes/*.json` once off-thread.
8. **`SettingsSheetView.java`**:
   - Add `openOfflineMaps()` to `SettingsSheetView.Actions`.
   - Simplify `MapTilesCard` to show cached summary, storage bar, live background download line (if active), and the `"Manage offline maps…"` CTA.
9. **`HomeActivity.java`**:
   - Lazy `ensureOfflineMap()` (created only when first opened — **0 ms startup cost**).
   - Track `private boolean offlineMapOpen;` and pass latest `(lastLat, lastLon)` updates to `offlineMapView` when open.
   - Update `carWanted()` to return `false` while `offlineMapOpen` is true.
   - Hide `offlineMapView` immediately when `state.reverse` is true; dismiss on `onBackPressed()` / `go(Screen.HOME)` (returning to `Screen.SETTINGS` on Back).
10. **`CarStageView.java`**:
    - Forward `invalidateMapCache()` to `MapTileStore` if active.

---

## 8. Threading & Memory Budget

| Component | Thread | RAM (Open) | RAM (Closed) | Disk |
|---|---|---|---|---|
| `TileCoverageIndex` | `MapCoverageScan` (BG) → Main | ~150 KB | ~150 KB (or 0) | Reads `files/maptiles/` |
| `OfflineBasemap` | `MapBasemapLoad` (BG) → Main | ~350 KB | ~350 KB | `assets/world_basemap.bin` (~45 KB) |
| `BaseTileCache` | 2-thread `MapOverviewIO` pool | **6.0 MB max** (`48 × RGB_565`) | **0 MB** (`evictMemory()`) | `cacheDir/mapview_cache/` (16 MB cap) |
| `RoutePolyline` cache | `RouteCatalog` (BG) → Main | ~40 KB | ~40 KB | Reads `assets/routes/*.json` |
| `RegionDownload` | `MapTilesRegion` (BG, priority BG) | ~128 KB buffer | 0 (unless active) | Writes `files/maptiles/` (400 MB cap) |
| **Total Overhead** | **0 main-thread I/O** | **~6.7 MB** | **< 0.6 MB** | **+16 MB cache cap** |

---

## 9. Phased Implementation Plan

### Phase 1 — Coverage Index & Core Map Engine (Offline-First)
1. Generate `assets/world_basemap.bin` via `tools/gen_basemap.py` (Natural Earth 110m world + 50m Europe/Nordics + ~120 cities).
2. Implement `TileCoverageIndex.java` (primitive hash set + z11/z8/z5 aggregates + async scanner) and `OfflineBasemap.java`.
3. Implement `MapTileStore` additions (`TileProgressListener`, `deleteArea`, `invalidateMemoryCache`).
4. Build `OfflineMapView.java` with smooth pan/fling/pinch/double-tap, `+`/`−`/`My Location`/`Fit Cached` buttons, GPS pin, and multi-scale coverage overlay.
5. Wire into `HomeActivity` (`offlineMapOpen`, `carWanted()` pause, reverse-camera priority) and simplify `SettingsSheetView.MapTilesCard`.

### Phase 2 — Online Overview Tiles & Live Download UX
1. Implement `BaseTileCache.java` (CartoDB Voyager/Dark Matter, parent-tile fallback, 6 MB RAM LRU, 16 MB disk LRU, offline backoff).
2. Add center-locked selection frame (`Small`/`Medium`/`Large` `SegmentBar`), real-time missing tile & MB estimator, and nearest-city label.
3. Wire live download progress bar (speed, ETA, Cancel), real-time emerald tile-flash animation on each downloaded z14 tile, and background persistence across modal close/reopen.
4. Add `Clear…` dialog (`Delete selected area` vs `Clear all cached maps`).

### Phase 3 — Bundled Routes Overlay & Device Verification
1. Add `RouteTestUi.loadRoutePolylinesAsync()` and the toggleable `Routes` overlay chip on `OfflineMapView`.
2. Verify on the head unit (`192.168.1.143:5555`):
   - Day & Night theme switching (`Theme.DAY` / `Theme.NIGHT`).
   - 100% offline boot (Wi-Fi off → vector basemap + coverage overlay renders smoothly at 60 fps, Wi-Fi pill shows `"Offline · Wi-Fi"`).
   - Wi-Fi on → overview tiles stream in with parent-tile fallback, downloading a Small area paints z14 tiles green live, deleting selected area removes them live.
   - Reverse gear preemption & 60 fps `tools/bench.sh` regression check on the 3D driving stage after closing `OfflineMapView`.
