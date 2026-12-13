# Speeding Fines Dataset & HUD Design Spec

_Updated: 2026-12-10_

## 1. Goal & Scope

Provide an offline-first, zero-clutter speeding fine estimate next to `SpeedHudView` in the 206 Home Launcher driving stage:

- **100% offline**: bundled JSON asset (`launcher/app/src/main/assets/speeding_fines.json`, ~71.4 KB), no network or online `Geocoder` calls.
- **Zero driver distraction**: hidden at or below the speed limit, hidden when the road limit is unknown/stale, and hidden for `generic` countries with no loaded schedule.
- **Honest confidence & freshness**: indicative ranges, regional flags, confidence levels, and verification dates are surfaced in Settings rather than cluttering the driving HUD.

---

## 2. Dataset Summary (`speeding_fines.json`)

- **Path:** `launcher/app/src/main/assets/speeding_fines.json`
- **Coverage:** **200** ISO-3166-1 alpha-2 entries (all UN member states plus `HK`, `MO`, `PR`, `PS`, `TW`, `VA`, `XK`), sorted alphabetically by `code`:
  - **72 detailed schedules** (`6` `high` confidence, `20` `medium`, `46` `low`)
  - **128 generic fallbacks** (`"generic": true`, `low` confidence)
  - **9 regional schedules** (`"regional": true`: `AR`, `AU`, `BA`, `CA`, `IN`, `MX`, `NG`, `PH`, `US`) where penalties vary by state, province, or entity.
- **Priority regions:**
  - **Nordics & Baltics:** Sweden (`SE`), Finland (`FI`), Norway (`NO` + Svalbard `bboxExtra`), Denmark (`DK`), Estonia (`EE`), Latvia (`LV`), Lithuania (`LT`), Iceland (`IS`).
  - **Rest of Europe:** Germany (`DE`), France (`FR`), United Kingdom (`GB`, `mph`), Switzerland (`CH`), Austria (`AT`), Italy (`IT`), Spain (`ES` + Canary Islands `bboxExtra`), Portugal (`PT` + Madeira/Azores `bboxExtra`), Netherlands (`NL`), Belgium (`BE`), Luxembourg (`LU`), Ireland (`IE`), Poland (`PL`), Czechia (`CZ`), Slovakia (`SK`), Hungary (`HU`), Romania (`RO`), Bulgaria (`BG`, EUR as of 2026), Greece (`GR`), Croatia (`HR`), Slovenia (`SI`), Serbia (`RS`), Ukraine (`UA`), Liechtenstein (`LI`), Malta (`MT`), Cyprus (`CY`).
  - **Global coverage:** North America (`US`, `CA`, `MX`, `CR`, `PA`), South America (`BR`, `CL`, `CO`, `PE`), Oceania (`AU`, `NZ`), Asia (`JP`, `KR`, `CN`, `TW`, `HK`, `SG`, `IN`, `TH`, `VN`, `ID`, `MY`, `PH`, `LK`), Middle East (`AE`, `SA`, `QA`, `KW`, `OM`, `IL`, `TR`, `GE`), Africa (`ZA`, `MA`, `EG`, `KE`, `TZ`, `NG`).

### Key Schedule Nuances Preserved

| Code | Split / Basis | Key Thresholds | Notes |
| --- | --- | --- | --- |
| `FI` | `lowLimitMax: 60` | ≤60: €100 / €170 / €200; >60: €70 / €140 / €170; **+21 km/h: day-fine** | Traffic penalty fee (`liikennevirhemaksu`) up to +20; income-based day-fines (`päiväsakko`) above +20. |
| `SE` | `lowLimitMax: 50` | ≤50: 2 000–4 000 kr; >50: 1 500–4 000 kr; **+31/+36: licence review** | Note: in 30 km/h zones in Sweden, licence review (`körkortsingripande`) already triggers above +20 km/h. |
| `NO` | `lowLimitMax: 60` | Tiered ~NOK 1 000–15 000 + pts; court/licence loss at +26 / +36 | Approximate brackets (`conf: "low"`), includes `bboxExtra` for Svalbard. |
| `DK` | `lowLimitMax: 0` | ~DKK 500–3 000+ + pts / licence loss | Approximate brackets; severe escalation for 100%+ / `vanvidskørsel` in practice. |
| `EE` | `lowLimitMax: 0` | Warning / ~€15–€400, up to €1 200 + suspension at +31 | Approximate brackets (`conf: "low"`). |
| `DE` | `lowLimitMax: 50` | `innerorts` €30–€800 vs `außerorts` €20–€700 + Flensburg pts + 1–3 mo ban | `high` confidence Bußgeldkatalog schedule. |
| `FR` | `lowLimitMax: 50` | ≤50: €135 (+1–4 pts); >50: €68 (+1 pt) then €135; +50: court up to €1 500 | `high` confidence schedule. |
| `CH` | `lowLimitMax: 50` | ≤50: CHF 40/120/250, ≥+16 criminal; >50: CHF 40–240, ≥+21 criminal | Income-based day-fines + licence withdrawal above fixed-fine cap. |
| `GB` | `mph`, `lowLimitMax: 0` | 1–9 mph below typical ACPO/NPCC threshold, 10–30 £100+3 pts, 31+ court | Weekly-income-based court bands at severe excess. |
| `BR`, `CN`, `TR` | `overBasis: "pct"` | Brackets measured in **% over limit** rather than absolute km/h | `CN` starts at `10%`, `RU` at `+20 km/h`, `VN` at `+5 km/h`, `TR` at `10%`. |

---

## 3. JSON Schema Specification

### Top-Level Object

```json
{
  "schemaVersion": 1,
  "updated": "2026-12-10",
  "note": "Indicative speeding fine ranges; local rules, camera tolerances, and income-based day-fines vary.",
  "confidence": {
    "high": "official fixed schedule known",
    "medium": "well-known approximate schedule",
    "low": "rough range, or no standard public schedule (see generic)"
  },
  "countries": [ ... ]
}
```

### Country Object

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `code` | `string` | Yes | ISO-3166-1 alpha-2 code (uppercase, e.g. `"SE"`, `"FI"`, `"US"`). |
| `name` | `string` | Yes | English display name for Settings picker and verification tooltip. |
| `currency` | `string` | Yes | Currency symbol or ISO code (`"€"`, `"kr"`, `"NOK"`, `"$"`, `"£"`). |
| `unit` | `"kmh" \| "mph"` | Yes | Speed unit used by the country's brackets (`GB`, `US`, and several Caribbean/Pacific/LR/MM territories use `"mph"`). |
| `updated` | `string` | Yes | `YYYY-MM-DD` date when this country's schedule was verified. |
| `conf` | `"high" \| "medium" \| "low"` | Yes | Schedule accuracy tier. |
| `bbox` | `number[4]` | Yes | `[minLat, minLon, maxLat, maxLon]` primary bounding box in WGS84 degrees. |
| `bboxExtra` | `number[4][]` | No | Additional bounding boxes for non-contiguous territories (e.g. `US` Alaska/Hawaii, `NO` Svalbard, `ES` Canaries, `PT` Madeira/Azores, `EC` Galápagos). |
| `lowLimitMax` | `number` | Yes | Speed limit threshold separating `lowOnly` (`limit <= lowLimitMax`) vs `highOnly` (`limit > lowLimitMax`) brackets; `0` when the schedule does not split by limit. |
| `regional` | `boolean` | No | `true` when fines vary by state/province/canton/entity (omitted when `false`). |
| `generic` | `boolean` | No | `true` when no standard fine schedule is loaded (omitted when `false`). |
| `overBasis` | `"pct"` | No | When `"pct"`, `overMin`/`overMax` are integer percentage over the limit instead of `kmh`/`mph` delta (`BR`, `CN`, `TR`). |
| `brackets` | `Bracket[]` | Yes | Ordered, contiguous fine brackets. |

### Bracket Object

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `overMin` | `number` | Yes | Inclusive lower bound of excess speed (in `unit`, or `%` if `overBasis == "pct"`). |
| `overMax` | `number` | Yes | Inclusive upper bound (`999` for open-ended top bracket). |
| `label` | `string` | Yes | Compact HUD display string (e.g. `"2 000 kr"`, `"Day-fine (income-based)"`). |
| `severe` | `boolean` | Yes | `true` for major penalties (day-fines, licence review/suspension, court, impound). Drives red vs amber HUD state. |
| `lowOnly` | `boolean` | No | Applies only when `limit <= lowLimitMax`. |
| `highOnly` | `boolean` | No | Applies only when `limit > lowLimitMax`. |

### Bracket Matching Rules

1. If `country == null` or `country.generic` is `true` or `speedLimit <= 0`, return **no result** (HUD stays hidden).
2. Convert current speed and speed limit into `country.unit` (`kmh` ↔ `mph` via `× 0.621371` / `× 1.60934`) if the launcher's active unit differs.
3. Compute excess:
   - Default: `over = Math.round(speedInUnit - limitInUnit)`
   - If `overBasis == "pct"`: `over = (int) Math.floor((speedInUnit - limitInUnit) * 100.0 / limitInUnit)`
4. If `over <= 0`, return **no result**.
5. Filter `brackets` by `lowLimitMax`:
   - If `lowLimitMax > 0`: keep entries matching `limitInUnit <= lowLimitMax ? b.lowOnly : b.highOnly`.
   - Else: keep all entries.
6. Find the first bracket with `overMin <= over && over <= overMax`.
   - Note: Countries with statutory grace thresholds (`RU` `< +20 km/h`, `CN` `< +10%`, `TR` `< +10%`, `VN` `< +5 km/h`) start at `overMin > 1`. If `over < firstBracket.overMin`, return **no result** (below fine threshold).

---

## 4. Verification Date Display & Confidence UX

- **Never show dates or disclaimers on the driving HUD**: while driving, the HUD only shows the bracket `label` (or nothing).
- **Show verification metadata in Settings**:
  - Under the **Speeding fine** country row in `SettingsSheetView`, display a compact secondary line:
    - Example (auto): `Auto (GPS): Sweden · Verified 2026-12-10`
    - Example (regional): `United States · Varies by state · Verified 2026-12-10`
    - Example (generic): `Albania · No schedule loaded · Verified 2026-12-10`
  - Inside the country picker sheet/dialog, show the top-level `"note"` once as a muted footer (`11.5sp`, `Theme.ink3`) along with `"Dataset updated 2026-12-10"`.
  - Use the per-country `"updated"` field if individual countries are refreshed independently in future asset updates.

---

## 5. Offline GPS Country Auto-Detection & Manual Override

### Asset Loading & Threading

- Load and parse `speeding_fines.json` once off the main/GL thread (e.g. via `Executors.newSingleThreadExecutor()` during `HomeActivity` / service startup), producing an immutable in-memory list of 200 `CountryFines` objects and a `Map<String, CountryFines>` by ISO code.
- Keep zero allocations on the `onDraw` / GL render path.

### Offline `bbox` Detection & Overlap Disambiguation

Each country has a primary `bbox` and optional `bboxExtra`. Scanning 200 boxes takes microseconds, **but rectangular bounding boxes overlap across borders**. Testing real coordinates against `speeding_fines.json` shows why naive "smallest bbox area wins" is insufficient:

| Test Point | Matching Boxes `(code, area deg²)` | Naive Smallest-Area Result | Correct Country |
| --- | --- | --- | --- |
| Gothenburg `(57.71, 11.97)` | `DK (23.76)`, `SE (183.54)` | `DK` (wrong!) | `SE` |
| Munich `(48.14, 11.58)` | `AT (21.56)`, `DE (73.47)` | `AT` (wrong!) | `DE` |
| Haparanda `(65.84, 24.13)` | `FI (115.44)`, `SE (183.54)`, `NO (355.11)`, `RU (6544.32)` | `FI` (wrong!) | `SE` |
| Tallinn `(59.44, 24.75)` | `EE (14.30)`, `NO (355.11)`, `RU (6544.32)` | `EE` | `EE` |
| Vaduz `(47.14, 9.52)` | `LI (0.04)`, `CH (9.66)`, `AT (21.56)`, `FR (145.04)` | `LI` | `LI` |
| Vatican `(41.90, 12.45)` | `VA (0.00)`, `IT (126.00)` | `VA` | `VA` |

**Recommended offline resolution pipeline (no network required):**

1. **Manual override first**: if the user selected a specific ISO code in Settings (anything other than `"AUTO"`), use it unconditionally.
2. **Throttle GPS checks**: only re-evaluate when the car has moved `> 1 000 m` from the last country-check fix (or when no country is resolved yet).
3. **Candidate filtering**: collect all countries where `(lat, lon)` falls inside `bbox` or any `bboxExtra`.
4. **Enclave microstate rule**: if any candidate has `bbox` area `< 1.0 deg²` (e.g. `VA`, `SM`, `MC`, `LI`, `AD`, `LU`, `MT`, `SG`), pick the smallest such match.
5. **Sticky hysteresis**: if the currently active country is still among the candidates (and no microstate enclave matched), **keep the current country** rather than flipping across a border bbox overlap (e.g. driving from Stockholm to Gothenburg stays `SE` instead of flickering to `DK`).
6. **Ambiguity tie-breaker on cold start** (multiple non-enclave candidates and no valid current country):
   - Prefer `Locale.getDefault().getCountry()` if it is in the candidate set (handles first boot in e.g. Gothenburg/Munich when device locale is `SE`/`DE`).
   - Otherwise, optionally refine using a compact offline country grid / coarse polygon check (e.g. a ~3 KB bit-packed 0.5° grid for Europe/Nordics if cross-border road trips are common), or pick the candidate whose `bbox` center is closest to `(lat, lon)` and cache that choice.
7. **No-GPS fallback**: before the first GPS fix, reuse the last auto-detected ISO code persisted in `SharedPreferences`; if none has ever been saved, fall back to `Locale.getDefault().getCountry()`.

### Settings Controls (`SettingsSheetView` + `DriveOptions` / Prefs)

Store preferences in `SharedPreferences` (same pattern as `DriveOptions` / `HomeState`):

- `fineHintEnabled` (`boolean`, default `true`): toggles the fine estimate pill on/off.
- `fineCountryOverride` (`String`, default `"AUTO"`): `"AUTO"` or 2-letter ISO code (`"SE"`, `"FI"`, etc.).
- `fineLastDetectedCountry` (`String`, default `""`): persisted last GPS-resolved code for instant startup before GPS lock.

In `SettingsSheetView`, add a compact card or row under the Driving section:
- **Toggle**: `Speeding fine estimate`
- **Country row** (tappable to open a lightweight scrollable list inside the sheet):
  - Shows `"Auto (GPS)"` at the top with the currently detected country + `"Verified YYYY-MM-DD"`, followed by all 200 countries sorted by name (with ISO code, currency/unit, and `"No schedule"` tag for `generic: true` entries).

---

## 6. Minimal Overlay UX Next to `SpeedHudView`

### Stage Geometry (`HomeActivity.java`)

In `HomeActivity` (`1024 × 600` landscape):
- Left rail: `0 .. 88` (`RAIL = 88`)
- Driving stage (`stageView` / `carStage`): `x = 88 .. 664` (`w = 576`), `y = 0 .. 600`
- `CompassView`: `x = 88 .. 664`, `y = 0 .. 40`
- `ReversePill`: centered around `x = 142`, `y = 540`
- `BentoView` (right column): `x = 664 .. 1024` (`w = 360`)

`SpeedHudView` and its paired fine-estimate pill sit inside the driving stage (`x >= RAIL + 16 = 104`, `y >= 48` clear of `CompassView`, and `y <= 524` clear of `ReversePill` — e.g. top-left corner at `(104, 52)` or bottom-left above `ReversePill` depending on `SpeedHudView`'s anchor, keeping the center car & upcoming road/walls completely unobstructed).

### Visual Layout & States

Design the fine pill as a slim companion chip directly beside (or immediately below) `SpeedHudView`:

```text
+--------+  +------------------------+
|  50    |  | ~2 000 kr              |   <-- Caution (severe=false, Theme.amber accent)
|  km/h  |  +------------------------+
+--------+

+--------+  +------------------------+
|  50    |  | 4 000 kr + licence rev |   <-- Severe (severe=true, Theme.red accent)
|  km/h  |  +------------------------+
+--------+
```

- **Styling tokens (`Theme` & `Ui`)**:
  - Background: `Theme.surface` (or `CardDrawable` at `14f` corner radius) with `1px` `hairline` border, subtle `Theme.amber` (caution) or `Theme.red` (severe) left accent dot/bar or tinted pill (`alpha(..., 0.16f)` over `surface`).
  - Typography: `Ui.text(Ui.MEDIUM, 13.5f)` with `setFontFeatureSettings("tnum")` so digit widths don't jitter as speed changes; single-line `TextUtils.TruncateAt.END` capped at `maxWidth = 240` px.
  - Text color: `Theme.ink` for caution (`severe == false`), `Theme.red` (or `Theme.ink` on `redSoft` pill) for severe (`severe == true`).
- **Debounce & animation (no flicker)**:
  - Require sustained speeding (e.g. **+1.5 s** above limit, or immediate transition between brackets once already shown) before fading in (`alpha 0 → 1`, `180 ms`).
  - When dropping back to `<= limit` for **0.5 s**, fade out (`180 ms` → `GONE`).
  - Only call `invalidate()` when the matched `Bracket` object, theme, or visibility state actually changes.
- **Visibility gating**:
  - Follow the exact stage HUD gating in `HomeActivity.applyScreen()` / `updateNav()`: hidden when `reverse`, `cinemaOn`, or `screen != Screen.HOME && screen != Screen.SETTINGS` (or when `routeHud` / `appsPanel` / `mediaPanel` covers the stage).
- **Performance compliance (60 fps target)**:
  - Zero allocations in `onDraw(Canvas)` (pre-allocated `Paint`, `RectF`, `CardDrawable`).
  - No `JSONObject` parsing or `bbox` iteration inside `onDraw` or per-frame GL callbacks.
