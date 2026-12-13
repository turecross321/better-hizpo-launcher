# Fuel & Gas Prices — Data Sources & Launcher Integration

_Researched: 2026-12-10 · Target vehicle: Peugeot 206 CC (50 L tank), Sweden (`P3 SR 99.8 MHz`) & Finland (Helsinki test routes), offline-first head unit (`192.168.1.143:5555`)._

## Executive Summary

- **Hard truth for Sweden & Finland:** Neither country has an official, open, real-time pump-price API. Major chains (Circle K, Preem, OKQ8, Ingo, St1, Neste, ABC) do not publish free public station-price endpoints, and community sites (`bensinpriser.nu`, `bensinpriskollen.se`, `polttoaine.net`, `tankille.fi`) are closed or scrape-only.
- **What actually works reliably:**
  1. **Manual price/L in Settings** (always works offline, zero breakage, unlocks Trip Cost & Refuel Cost immediately in Sweden/Finland).
  2. **Offline station locations from existing OpenFreeMap z14 tiles** (`poi` layer, `class="amenity"`, `subclass="fuel"`) — zero extra network traffic.
  3. **Pluggable live-price providers** where clean APIs exist: **Google Places API (New) `fuelOptions`** (covers Sweden & Finland via optional user-supplied `GOOGLE_MAPS_API_KEY`), plus **official free government open APIs** when driving in broader Europe (Germany Tankerkönig, France Prix-Carburants, Austria E-Control, Spain MITECO, Italy MIMIT, UK Fuel Finder).
- **Never mislead the driver:** Station prices older than **48–72 h** are hidden (never displayed as live). Trip/refuel estimates always label whether they use a cached live average or the user's manual price.

---

## 1. Real-World Fuel Price Data Sources

### Comparison Matrix

| Region | Source | Category | Auth / Cost | Update Cadence | Notes & Limitations |
|---|---|---|---|---|---|
| **Sweden** | Circle K, Preem, Ingo, St1 | Closed / No public API | N/A | Local pole only | Konkurrensverket scrutiny pushed pricing to local station signs; no free consumer REST API. |
| **Sweden** | OKQ8 (`developer.api.okq8.se`) | Partner / B2B API | OAuth2 + contract | Live (B2B) | Not a self-service public consumer pump-price API; requires commercial approval. |
| **Sweden** | `bensinpriser.nu`, `bensinpriskollen.se`, `DrivstoffAppen` | Crowdsourced / Scrape-only | None (fragile) | Community | No official public API; HTML scraping breaks frequently and risks ToS violations. |
| **Finland** | Neste, ABC (S-Group), St1 | Closed / No public API | N/A | Local pole only | No unified or open station price API. |
| **Finland** | `polttoaine.net`, `tankille.fi` | Crowdsourced / Scrape-only | None (fragile) | Community | No documented public API; scraping `polttoaine.net` is brittle and against typical ToS. |
| **Norway** | `DrivstoffAppen`, `FuelFinder`, `BensinPris` | Crowdsourced / Closed | N/A | Community | No statutory open API. |
| **Denmark** | Chains under *Brændstofprisbekendtgørelsen §16a* | Statutory (per-chain feeds) | Varies | Near real-time | Regulatory transparency mandate; fragmented across chain endpoints (aggregators like `fuel-prices.eu` prohibit third-party API use). |
| **SE / FI / EU** | **Google Places API (New)** (`fuelOptions`) | Commercial (BYOK) | API key + billing | Recent / periodic | Covers Sweden, Finland & Europe (`SP95`, `SP98`, `E10`, `DIESEL`, `E85`) with timestamps. **Catch:** triggers `Enterprise + Atmosphere` SKU (~$20/1k Place Details, ~$35/1k Nearby Search; ~1,000 free calls/month). Fits existing optional `GOOGLE_MAPS_API_KEY` pattern. |
| **SE / FI / EU** | **EU Weekly Oil Bulletin** / SCB / StatFin | Official Macro Open Data | Free, no key | Weekly | National averages only (no per-station prices). Useful only as a sanity-check or auto-populated fallback price/L. |
| **Germany** | **Tankerkönig** (MTS-K) | **Official Open API** | Free API key (CC) | Real-time (~5 min) | Gold-standard JSON API (`list.php`, `prices.php`); easy integration. |
| **France** | **Prix-Carburants** (`data.gouv.fr`) | **Official Open Data** | Free, no key (LO v2.0) | ~10 min | Ministry of Economy XML/JSON feeds with coordinates, hours, fuel prices. |
| **Austria** | **E-Control** (`api.e-control.at`) | **Official Open API** | Free, no key | Real-time | Regulator JSON API queryable by lat/lon; stations legally report hikes immediately. |
| **Spain** | **MITECO** (Geoportal Hidrocarburos) | **Official Open API** | Free, no key | Regular (hourly/daily) | Ministry REST/JSON endpoint with all stations and fuel grades. |
| **Italy** | **MIMIT** (formerly MISE, Osservaprezzi) | **Official Open Data** | Free, no key (IODL 2.0) | Daily bulk CSV | Full country CSVs (stations + prices); best ingested via a tiny prefetch script rather than parsed raw on the head unit. |
| **UK** | **CMA / Fuel Finder** (GOV.UK) | **Official Open API** | GOV.UK OAuth2 (OGL v3.0) | Within 30 min | Statutory mandate; often UK-IP restricted and heavier auth flow. |
| **All regions** | **User-Entered Manual Price/L** | Local Fallback | Free, 100% offline | User-updated | Stored in `SharedPreferences`; always available for Sweden, Finland, and anywhere offline. |

### Recommendation for This Launcher

Do **not** ship fragile HTML scrapers (`bensinpriser.nu`, `polttoaine.net`) inside the Android APK — they break silently, waste battery/network retries, and risk showing wrong prices. Instead, build a **provider interface (`FuelPriceProvider`)** with three clean tiers:

1. **Tier 0 (Always On, Zero Network):** User-configured **manual price/L** + **offline OSM `poi` (`subclass=fuel`)** station locations decoded from the launcher's existing OpenFreeMap z14 tiles.
2. **Tier 1 (Sweden & Finland Live Prices, Optional BYOK):** **Google Places API (New)** (`fuelOptions`) when the user provides a `GOOGLE_MAPS_API_KEY`. Aggressively cached (Wi-Fi only, 1–2 refreshes/day around home/destination) so a single car stays well inside the ~1,000 free monthly calls.
3. **Tier 2 (Broader Europe Road Trips, Free & Official):** Auto-selected by GPS country bounding box when online — **Tankerkönig (DE)**, **Prix-Carburants (FR)**, **E-Control (AT)**, **MITECO (ES)** (with Italy MIMIT optional via `tools/` prefetch).

---

## 2. Where Fuel Prices Are Useful in the Launcher

The launcher already reads live Peugeot 206 CC CAN telemetry (`0x01` frames → `HomeState.Trip`: `range` km, `avgFuel` L/100 km, `avgSpeed` km/h, `distance` km) and persists the last trip across restarts.

### A. Live Trip Fuel Cost (`BentoView.TripCard`)
- **Formula:** `tripCost = (trip.distance / 100f) * trip.avgFuel * activePricePerL`
- **Also useful:** Cost per 100 km (`trip.avgFuel * activePricePerL`, e.g., `128 kr/100 km`) or cost per km (`1.28 kr/km`).
- **UI placement:** Compact pill or subtle sub-line under the existing `Trip` column or `ESTIMATED RANGE` header in `BentoView.TripCard` (e.g., `~142 kr` or `~12.50 €`). Only shown when `trip.distance > 0`, `!Float.isNaN(trip.avgFuel)`, and a valid price (live or manual) exists.

### B. Refuel Cost Estimate (Low-Range Context)
- **Tank model:** Peugeot 206 CC has a **50 L** tank (configurable in Settings, default `50 L`).
- **Honest telemetry caveat:** The 206 CAN `0x01` frame exposes `range` (km) and `avgFuel` (L/100 km), **not** an exact fuel-level liter sensor. We can estimate remaining fuel as:
  - `estRemainingL = clamp((trip.range * trip.avgFuel) / 100f, 0f, tankLiters)`
  - `estToFillL = clamp(tankLiters - estRemainingL, 0f, tankLiters)`
  - `estRefuelCost = estToFillL * activePricePerL`
- **UI placement:** When `trip.range <= 120 km` (and `trip.range > 0`), show a compact estimate in `TripCard` such as `Fill ~42 L · ~735 kr` (explicitly prefixed with `~` so the driver knows it is an estimate, not a pump meter).

### C. Nearby / On-Route Gas Stations (Ranked by Price + Detour)
- **Station discovery (100% offline):** Extend `MvtDecoder` to optionally parse the `poi` layer for `class == "amenity" && subclass == "fuel"`, extracting `(lat, lon, name)` into `DecodedTile`. This immediately gives nearby Circle K, Preem, OKQ8, Ingo, St1, Neste, ABC stations from the 400 MB tile cache with zero network calls.
- **Ranking when moving / navigating:**
  - Without a full route polyline (recall Android Auto only sends next-maneuver metadata via `NavFeed`), rank stations within 5–10 km using **forward cone alignment** (dot product with car heading / road direction) + straight-line or `RoadGraph` detour distance + fuel price.
  - When a full route is available (future router / Google Directions / Route Test), rank by **effective cost** = `refuelLiters * pricePerL + detourKm * (avgFuel / 100) * pricePerL` and highlight **"Cheapest on route"**.
- **UI placement:** A compact swipeable page or tappable low-fuel sheet from `TripCard` (never blocking the 3D driving view or `NavCardView`), showing up to 3–5 stations: brand/name, distance/direction (`1.4 km ahead`), price (`17.29 kr/L`), and age (`2h ago`). Tapping a station can launch a `geo:` / `google.navigation:` intent to hand off guidance.

### D. Optional 3D Map Fuel Price Tags (Low-Fuel Mode Only)
- **Trigger:** Off by default or auto-shown only when `trip.range > 0 && trip.range < 100` (and toggled via `DriveOptions`, e.g. `Fuel pins on low range`).
- **60 fps budget discipline:**
  - Never allocate bitmaps or upload textures on the GL thread every frame.
  - Pre-render at most **4–6 nearby station tags** into a single small shared texture atlas on a background thread when the station set or prices change, and draw them as simple unlit billboard quads in `MapStageLayer` (same unlit/no-ACES material discipline as `map_roads.mat` and `nfs_wall.mat`).
  - **Strict freshness gate:** If a station has no live price or its price is stale (`> 48–72 h`), draw either a plain fuel icon (no price text) or nothing — never a stale price tag.

---

## 3. Offline-First & Freshness Architecture

The head unit has no SIM and uses the phone's Wi-Fi hotspot during wireless Android Auto, so fuel pricing must follow the exact same offline-first design as `MapTileStore`:

```text
Wi-Fi online (home / hotspot)
  └─> FuelPriceStore (single background HandlerThread, exponential backoff)
        ├─> Active FuelPriceProvider (Google Places BYOK / DE / FR / AT / ES)
        ├─> Writes atomic JSON cache: files/fuel_prices.json
        └─> Publishes immutable snapshot to UI / MapStageLayer (no GL/main-thread I/O)

Offline in car
  └─> FuelPriceStore loads files/fuel_prices.json on startup
        ├─> Fresh (< 48 h, configurable up to 72 h): show price + relative age ("2h ago", "1d ago")
        ├─> Stale (> 48–72 h): HIDE per-station price (never mislead)
        └─> Trip / Refuel Cost fallback: use user's manual price/L from Settings
```

### Cache Schema (`files/fuel_prices.json`)
- Compact JSON keyed by station ID (or rounded `lat,lon` + brand):
  - `id`, `name`, `brand`, `lat`, `lon`, `currency` (`SEK` / `EUR`), `source` (`places` / `tankerkoenig` / `prix_carburants` / `econtrol` / `miteco`)
  - `prices`: map of normalized fuel type (`E10_95`, `E5_98`, `DIESEL`, `E85`) → `float`
  - `reportedAtMs`: provider's reported timestamp (prefer provider timestamp over fetch time!)
  - `fetchedAtMs`: local wall-clock fetch time (sanity-checked against `System.currentTimeMillis()`)
- **Size & retention:** Keep only stations within ~30 km of home / last GPS fix (typically < 100 KB). Prune entries older than 7 days on load.
- **Wi-Fi prefetch:** Refresh automatically at most once every **4–6 hours** when Wi-Fi is connected and the car is parked (or on manual tap in Settings), plus an optional `tools/fuel_prefetch.py` helper mirroring `tools/map_prefetch.py` for development/testing.

### Settings (`SettingsSheetView` → new `FuelCard`)
- **Fuel type:** `95 (E10)` (default for 206 CC), `98`, `Diesel`, `E85`
- **Currency:** `SEK` (default) / `EUR` (auto-hinted by locale/country, user-overridable)
- **Manual price / L:** numeric stepper or field (e.g., `17.49 kr/L`), persisted in `SharedPreferences`
- **Tank capacity:** default `50 L` (Peugeot 206 CC)
- **Live price source:** `Off (Manual only)` / `Auto (Regional open APIs)` / `Google Places (API key)`
- **Stale hide threshold:** `48 h` default (options: `24 h`, `48 h`, `72 h`)
- **Status & manual refresh:** `"Updated 3h ago · 14 stations"` + `"Refresh now"` button (disabled when offline)

---

## 4. Phased Implementation Plan

### Phase 1 — Offline Fuel Settings, Trip Cost & Refuel Estimate (Immediate Value in Sweden/Finland)
- **Scope:** Zero network dependencies, works 100% offline from Day 1.
- **Changes:**
  - Add `FuelPrefs` (fuel type, currency, manual price/L, tank liters, stale hours) backed by `SharedPreferences`.
  - Add a compact `FuelCard` in `SettingsSheetView`.
  - Update `BentoView.TripCard` to show live **Trip Cost** (`~142 kr`) and, when `range <= 120 km`, **Refuel Estimate** (`Fill ~42 L · ~735 kr`).
- **Verification:** Pure Java unit tests for cost/refuel math, `NONE`/`NaN`/zero-range edge cases, and visual check on head unit (locked 60 fps).

### Phase 2 — Offline Gas Station Discovery from Cached MVT Tiles
- **Scope:** Reuse existing OpenFreeMap z14 tiles (`files/maptiles` and `dump/maptiles`).
- **Changes:**
  - Extend `MvtDecoder` to decode `poi` features where `class="amenity"` and `subclass="fuel"` (negligible parse cost; point features only).
  - Surface nearby stations in `MapTileStore` snapshots (sorted by distance + forward-heading alignment).
  - Add a lightweight nearby-stations list view (accessible from `TripCard` when tapped or when range is low) with `geo:` intent handoff.
- **Verification:** Unit test against `dump/maptiles` (`RealTileTest`) confirming Helsinki fuel POIs decode cleanly with zero regression to road/building budgets.

### Phase 3 — Pluggable Live Price Store, Disk Cache & Freshness Rules
- **Scope:** Background fetching, disk caching, and strict staleness hiding.
- **Changes:**
  - Implement `FuelPriceStore` (single `HandlerThread`, exponential backoff, atomic `files/fuel_prices.json` read/write).
  - Implement `FuelPriceProvider` interface + first two concrete adapters:
    1. **Google Places (New) `fuelOptions`** (enabled only if user provides an API key; strict daily/radius quota cap to stay in free tier; covers Sweden & Finland).
    2. **Official European open APIs** (Tankerkönig DE, Prix-Carburants FR, E-Control AT, MITECO ES) auto-selected by GPS region.
  - Match cached prices to offline MVT fuel stations (by proximity ≤ 60 m + brand fuzzy match), displaying price + relative age (`"2h ago"`) and hiding anything older than the staleness cutoff.
- **Verification:** Unit tests with recorded JSON fixtures for freshness cutoffs (`47h` visible, `49h` hidden), offline startup, and fallback to manual price.

### Phase 4 — On-Route Ranking & Low-Fuel 3D Map Price Tags
- **Scope:** Visual polish and route-aware ranking (depends on Phase 2–3 and any future full-route geometry).
- **Changes:**
  - Add `DriveOptions` toggle (`Fuel pins on low range`, default off until device-verified).
  - Add a single-atlas, unlit billboard layer in `MapStageLayer` (max 6 tags, only when `range < 100 km`, built off-thread on snapshot change — zero per-frame GL allocations).
  - When a route polyline exists, rank stations by total effective cost (fuel + detour) and badge `"Cheapest on route"`.
- **Verification:** Head-unit GPU/FPS profiling (`/sys/kernel/debug/pvr/status` + `render fps` log) confirming locked ~60 fps and zero visual clutter when `range >= 100 km`.
