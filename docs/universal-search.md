# Universal navigation search — research and design

Research and proposal, 2026-12-10. **Nothing here is implemented.** No code in `launcher/` was touched, and no ADB or
Gradle was run for this document; everything about the head unit comes from `dump/device`, `dump/zlink` and the launcher
sources. Items marked **[verify]** need a test on the unit (or with a phone in the car) before anyone relies on them.

## 0. Findings that shape the design

1. **The unit is offline almost all the time.** No SIM, and wireless Android Auto runs on the *unit's* hotspot
   (`docs/zlink.md`: `startSoftAp`, verified live; `AGENTS.md` says "phone's hotspot", the zlink doc is the verified one).
   During an AA session the unit has no internet. So the **offline path is the main path**; online autocomplete is a bonus
   that only appears when `NetworkCapabilities.NET_CAPABILITY_VALIDATED` is true.
2. **Only Google Maps is installed** on the unit (`com.google.android.apps.maps` 11.118.0102, targetSdk 34; `dump/device/dumpsys_package.txt`).
   `Settings.System navigation_packagename/classname` = Google Maps (`com.google.android.maps.MapsActivity`), which is
   what the stock "Navi" key starts. Google Maps without data is nearly useless, so a **real offline nav app has to be
   sideloaded** (Organic Maps or OsmAnd are the realistic ones: free, offline, `adb install`). Detection must therefore be
   dynamic, never hard-coded.
3. **With Android Auto up, the navigator is the phone** and the unit can only see maneuvers (`NavFeed`, port 1555). Search
   results cannot be pushed to the phone through any Z-Link/AA message (`docs/navigation-map.md`: no search, POI or
   destination message in `libzjL10001.so`). The only routes to the phone are voice (§1.4) or a small companion app (§1.5).
4. **The cached OpenFreeMap tiles contain far more than the roads we draw** (§2.3). `MvtDecoder` throws the `poi`,
   `housenumber` and `place` layers away today; a separate indexer can search street names, POIs and places fully offline
   *inside the area that is already cached*.
5. `targetSdk 28` (`launcher/app/build.gradle`) means no Android 11 package-visibility filtering: `queryIntentActivities`
   sees everything. If targetSdk is ever raised to 30+, add `<queries>` for the `geo`, `google.navigation`, `waze` and `https` intents.
6. A keyboard exists (`com.google.android.inputmethod.latin`), but the launcher uses `adjustNothing` and a 1024x600 canvas
   (density 160, 1 px = 1 dp), where Gboard would cover half the screen and its voice typing needs internet. Ship an
   **own compact keyboard** (it can also be locked while driving).

## 1. Intents and deep links for navigation apps

### 1.1 Matrix

"Vendor-documented" means documented by the app's maker; everything else is from memory/community sources and must be
checked on the unit. **Whatever the table says, the runtime probe in §1.2 decides what is offered.**

| App | Package (activity if known) | Free-text search | Navigate to coordinates / address | Status |
|---|---|---|---|---|
| **Google Maps** | `com.google.android.apps.maps` (`com.google.android.maps.MapsActivity`) | `geo:0,0?q=<q>`; biased: `geo:<lat>,<lon>?q=<q>` | `google.navigation:q=<lat,lon or address>&mode=d` (starts turn-by-turn; `&avoid=tf` tolls/ferries). Web form: `https://www.google.com/maps/dir/?api=1&destination=<..>&travelmode=driving&dir_action=navigate`. Pin with label: `geo:0,0?q=<lat>,<lon>(<label>)` | vendor-documented ("Google Maps Intents for Android") |
| **Waze** | `com.waze` (`com.waze.FreeMapAppActivity`) | `https://waze.com/ul?q=<q>&navigate=yes`, `waze://?q=<q>` | `waze://?ll=<lat>,<lon>&navigate=yes`, `https://waze.com/ul?ll=<lat>,<lon>&navigate=yes`; favourites `waze://?favorite=Home` **[verify]** | vendor-documented; needs internet (no offline maps) |
| **OsmAnd** | `net.osmand` (free), `net.osmand.plus` (paid / F-Droid), `net.osmand.dev` | `geo:0,0?q=<q>` | `geo:<lat>,<lon>?q=<lat>,<lon>(<label>)` shows the point; direct start of routing via `google.navigation:q=<lat>,<lon>` **[verify]**, or the AIDL API (`net.osmand.aidl`, `navigate(...)`: bind the service, robust but ~100 lines) | `geo:` known; rest **[verify]** |
| **Organic Maps** (and forks) | `app.organicmaps` (forks differ; resolve by `geo:`) | `geo:0,0?q=<q>` (OSM wiki lists Android `geo:` support as uncertain: **[verify]**) | `om://map?ll=<lat>,<lon>&n=<name>` (documented API v1). Newer `om://v2/nav`/`om://v2/dir` seen in the api-android repo: **[verify]**. Else it opens the point and the driver taps Route | `om://map` documented; rest **[verify]** |
| **Magic Earth** | `com.generalmagic.magicearth` | `magicearth://?q=<q>` **[verify]** | `magicearth://?drive_to&lat=<lat>&lon=<lon>&name=<n>`, `magicearth://?daddr=<address>` (Android support added ~7.1.24), `magicearth://?get_directions&daddr=<..>` | vendor page documents `magicearth://?…`; Android syntax **[verify]** |
| **HERE WeGo** | `com.here.app.maps` (`com.here.app.wego.MainActivity`) | `geo:` | `https://share.here.com/r/<lat>,<lon>,<name>?m=d` (share type `r` = route, `l` = location; Deeplinking API) | documented; may be discontinued/stale, **[verify]** |
| **TomTom GO / AmiGO** | `com.tomtom.gplay.navapp` | `geo:` | none documented; `geo:<lat>,<lon>` reported to work | **[verify]** |
| **Sygic** | `com.sygic.aura` (`NaviNativeActivity`) | `geo:` | historical `com.sygic.aura://coordinate|<lon>|<lat>|drive` (**lon first**); not documented today | **[verify]**, fall back to `geo:` |
| **Yandex Navi / Navitel / iGO** | `ru.yandex.yandexnavi`, `com.navitel`, `com.nng.igo.*` | – | `yandexnavi://build_route_on_map?lat_to=<lat>&lon_to=<lon>` | optional; the unit's `nwd_smallwindowlist` shows the OEM treats these (and Waze, Sygic, HERE, Maps) as navigation apps |
| **Generic fallback** | any app that registers `geo:` | `geo:0,0?q=<q>` | `geo:<lat>,<lon>?q=<lat>,<lon>(<label>)` | RFC 5870 / Android standard |

Rules for the builders:

* Always **url-encode** `q`, always `setPackage(pkg)` when the user picked an app, add `FLAG_ACTIVITY_NEW_TASK`.
* **Coordinates beat text.** Once we resolved a place (saved, recent, offline index, Photon) we send `lat,lon` + label.
  That works in every app, needs no geocoder in the nav app (important when *it* is offline), and is stable.
* Free text goes to the nav app only as the last resort ("Search 'xyz' in Organic Maps").
* Intent construction is split: pure-Java `String uri(Place|query)` per target (unit-testable on the JVM without Robolectric),
  and a thin Android layer that does `Uri.parse` + `Intent`.

### 1.2 Detecting what is installed

```java
// AppCatalog-style background thread, results cached; re-run on ACTION_PACKAGE_ADDED/REMOVED
Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=test"));
List<ResolveInfo> geo = pm.queryIntentActivities(probe, 0);       // every app that can show a place
// plus per-scheme probes for apps whose own scheme is better than geo:
//   "google.navigation:q=0,0", "waze://?q=test", "om://map?ll=0,0", "magicearth://?q=test"
// plus an allow-list by package for icon/label/order (table above)
```

* Keep a result only if its package is in the **known nav list** *or* it resolves `google.navigation:`; drop browsers,
  photo apps, `com.android.chrome`, our own package, and anything with no `geo:`+launcher activity pair.
  (`geo:` is also claimed by mail/contacts/ride apps, which is why a package allow-list is needed.)
* Icon + label come from `ResolveInfo.loadIcon/loadLabel`, drawn once as the 76 px rounded bitmap `AppCatalog` already makes.
  The simplest route is to extend `AppCatalog` with `List<NavTarget> navTargets()`, built in the same background thread.
* Default target on first run: `Settings.System navigation_packagename` (what the unit's own Navi key uses), else the
  first of OsmAnd / Organic Maps / Magic Earth / Google Maps that is installed (offline-capable first).
* On the unit, **mark offline-capable apps** (OsmAnd, Organic Maps, Magic Earth, HERE, Sygic, TomTom GO) with an "offline"
  badge, and when `NET_CAPABILITY_VALIDATED` is false show Waze / Google Maps greyed ("needs internet"), still tappable.

### 1.3 The "Phone (Android Auto)" target

When `HomeState.link` is an `auto_*` mode, add a virtual target **"Phone"** next to the installed apps. It is the target
for Google Maps/Waze *on the phone*, which the unit cannot see or open. What we can do with it:

### 1.4 Voice on the phone through Z-Link

What the binary tells us (`strings libzjL10001.so.orig`, read-only, no live test):

* Z-Link has `AA_input_cmd_handle: AA_KEYBINDING_REQUEST`, `AA_key_event`, `KeyBindingRequest/Response`, `InputReport`:
  keys *are* forwarded to the phone's input channel, but **only keycodes that the unit declared in its service discovery**
  (`keycodes_supported`); the phone ignores the rest.
* It also has `MicrophoneRequest/Response` (the unit's mic is already routed to the phone for the Assistant),
  `VoiceSessionNotification` (`AA_VOICE_SESSION_NOTIFICATION`, `VOICE_SESSION_END`, `AA_navi_Siri_is_voice_start`): Z-Link is
  told when the phone's voice session starts/ends, so the voice path exists end to end. Which keycode starts it is unknown.
* The vendor's `MCUKeyReceiver.sendCarplayFuncCode` sends exactly the broadcast `ZLink.sendMediaKey` already uses
  (`action com.zjinnova.zlink`, `command=REQ_SPEC_FUNC_CMD`, `specFuncCode=<Android keycode>`), but in the vendor code
  **only for media keys** (85 play/pause, 87 next, 88 prev, 126 play, 127 pause). The MCU's `STUDY_KEY_SIRI`/`START_SIRI`
  key exists on the unit too, so *some* path for a voice key exists.

So: "can Z-Link trigger the Assistant?" is **plausible but untested**. Test plan (needs a phone, and the recovery script from
`docs/zlink.md` scheduled first):

```
adb shell am broadcast -a com.zjinnova.zlink -p com.zjinnova.zlink --es command REQ_SPEC_FUNC_CMD --ei specFuncCode <N>
```

with N in this order: `84` KEYCODE_SEARCH (what AA head units commonly send for the voice button), `231` KEYCODE_VOICE_ASSIST,
`79` KEYCODE_HEADSETHOOK (long press), `5` KEYCODE_CALL. Watch logcat tag `zj` for `AA_key_event` and
`AA_navi_Siri_is_voice_start is_voice_start=1`, and the phone for the Assistant chime. Never use `ACTION_KEY_VALUE`
(blanks the unit's screen). If none works, the fix is a one-line patch to the keycode list Z-Link announces, the same
way `tools/zlink-hud.sh patch` already patches `is_hud_enable()`. If that works, the pill's mic button on the phone
target is: send key, show "Listening on phone…", return to the AA screen (`ZLink.open`); the driver says "Navigate to X"
and Google Maps (or Waze, if it is the phone's default) takes over and starts feeding `NavFeed`.

### 1.5 A destination handed to the phone (optional companion)

Voice alone cannot take a *saved* destination ("Home") or a coordinate. Option: a ~150-line phone app (or a Tasker/HTTP
Shortcuts recipe) that connects to the unit over the AA Wi-Fi (the unit is the hotspot gateway, an ordinary socket on
the unit, `INTERNET` permission already declared) and fires `google.navigation:q=…` / `waze://?ll=…&navigate=yes` locally on
the phone. With AA connected, a route started on the phone appears on the car screen and in our `NavFeed`. Needs a
user-installed phone app, so it is **Phase 4, optional**. The unit-side server is trivial (one `ServerSocket`, newline JSON
`{"lat":..,"lon":..,"label":..,"app":"maps|waze"}`, bound only while a `zj.phonelink.type=auto_*` link is up, with a
pairing token).

### 1.6 What not to expect

No AA message carries a destination, search or route (`docs/navigation-map.md`). Google Maps' "Send to car" and
Assistant-for-the-unit both need internet and a Google account on the unit, so they are not a plan.

## 2. Offline-first search and place resolution

### 2.1 Sources, merged and ranked

```
SearchController (one single-thread executor, generation counter drops stale results; nothing on the main/GL thread)
 ├─ SavedPlaces   Home, Work, favourites                 instant, SharedPreferences/JSON
 ├─ Recents       last 30 destinations + queries         instant, local only, never uploaded
 ├─ PlaceIndex    street / POI / place names from the    offline, ~ms, only the cached area      (Phase 2)
 │                cached tiles (SQLite, §2.3)
 ├─ Online        Photon (typeahead) / Nominatim /       only when NET_CAPABILITY_VALIDATED,      (Phase 2)
 │                optional Google Places                 debounced 350 ms, 2.5 s timeout
 └─ Passthrough   "Search 'q' in <app>"                  always the last row; works with nothing
```

Ranking: exact saved > prefix match saved/recents > local index by (prefix, distance to car, POI rank) > online results
(deduped against local by name + 100 m). Each row carries `lat, lon, label, sublabel, source`; a row without coordinates
can only be passed through as text.

### 2.2 Saved places and recents

* Home and Work (`Place{id,label,lat,lon,address}`) are set by long-pressing a result ("Set as Home") or "use current position".
  Favourites are a list of up to 8. Stored through `HomeState` (the same `home` prefs); backup is a JSON blob so
  `tools/` can seed them over ADB (handy in tests: `--es place home=60.17,24.94`).
* Recents store the **resolved place** (coordinates), plus the nav app used, so repeating a trip never needs a geocoder.

### 2.3 What the cached tiles can answer (measured on `dump/maptiles`, 40 tiles, 4.6 MB, Helsinki area)

Decoded the MVT layers of all 40 z14 tiles with a throwaway script (not committed):

| Layer | Features | Useful for search | Notes |
|---|---|---|---|
| `transportation_name` | 2,334 (2,322 named) | **street names** | `name`, `name:latin`, `name:fi`, `name:sv`, `name_int`, `ref`. `MvtDecoder` already reads this, to name roads. Many pieces per street: dedupe by name per tile |
| `poi` | 42,131 (19,178 named) | **POIs** | `class` + `subclass` + `rank` + `name` + `name:*`. The unnamed 55% is `gate`, `bollard`, `bicycle_parking`, `waste_basket`, `bus` stops etc. Named: `restaurant`, `shop`, `office`, `hairdresser`, `parking`, `art_gallery`, `information`… plus fuel/charging/pharmacy/hospital classes where present |
| `housenumber` | 2,507 | house numbers | **Only `housenumber`, no street, no city.** An address needs a spatial join: street polyline within ~35 m of the point whose `transportation_name` matches ⇒ `Street 12` (heuristic; label "approx." on corner plots, never claim exactness) |
| `place` | 972 (9 city, 262 suburb, 225 quarter, 173 neighbourhood) | districts/cities | for "Kallio", disambiguation sublabels and ranking |
| `park`, `water_name`, `mountain_peak`, `landuse` (school/university/…) | hundreds | minor | `landuse` school/university/hospital polygons give named campuses only through `poi`; skip in v1 |
| `building` | 1,854 | – | no names/addresses in this schema |

Consequences:

* **Offline street + POI + district search works** and is the Phase 2 feature. It is limited to **the area that has tiles**
  (the 7 km ring + wherever the unit was online, 400 MB cap, `tools/map_prefetch.py`). It is "search near me/home", never
  "search Rome". The UI must say so ("Offline: searching cached area"), and that is exactly when the passthrough row matters.
* **Full-address search ("Aleksanterinkatu 12, Helsinki") offline is approximate** (join above) and does not know
  postcodes. Online geocoders or the nav app do it properly. For an offline hit we send coordinates of the house number point.
* `MvtDecoder` is on the hot path of map loading (map thread), so **do not add POI parsing to it**. Write a separate
  `PlaceIndexer` that scans only layers `poi`, `housenumber`, `place`, `transportation_name` with the same zero-dependency
  `Reader`, run on a low-priority thread when a tile is *written to disk* (hook in `MapTileStore`'s tile loader, or one
  catch-up pass at idle while parked), and never on the GL or main thread (`AGENTS.md`).
* **Index size/budget.** Keep named features of a class whitelist only (fuel, charging, parking, restaurant/cafe/fast_food,
  supermarket/shop, pharmacy, hospital, bank/atm, hotel, school/university, tourism, plus all streets/places). Estimate
  ~150-500 rows per tile; at ~100 B/row a cache of 1,000 tiles is ≤ 50 MB. Cap the DB at 64 MB, evict by tile along with
  the tile cache. Measure rows/tile and build ms/tile with `MVT_DIR=dump/maptiles` in a JVM test before settling this.
* Storage: SQLite (`files/places.db`), table `place(name_norm, name, kind, class, lat, lon, rank, tile)` with an index on
  `name_norm`; query `name_norm LIKE 'q%' OR name_norm LIKE '% q%'` (+ bounding box around the car, ordered by distance).
  FTS5 is not guaranteed on Android 10's SQLite, so avoid it. `name_norm` = lowercase, de-accented, Finnish `ä/ö/å` folded
  both ways, using `name:latin`/`name` and the device language variant (`name:fi`, `name:sv`) as extra rows. Expect < 30 ms
  per keystroke for ≤ 1M rows.
* Tile → lat/lon: points are in tile-extent units (4096), so `lat/lon` come from tile x/y/z + extent, the same maths
  `MvtDecoder` already does for metres.

### 2.4 Online sources (only with validated internet)

| Service | Use | Constraints |
|---|---|---|
| **Photon** (`https://photon.komoot.io/api/?q=<q>&lat=<lat>&lon=<lon>&limit=6&lang=<l>`) | typeahead | free public demo, fair use (no heavy automated load); self-hostable; OSM data; no key |
| **Nominatim** (`https://nominatim.openstreetmap.org/search?q=…&format=jsonv2&limit=5`) | final geocode of a submitted address only | usage policy: ≤ 1 req/s, **no autocomplete use**, real `User-Agent`; `tools/route_fetch.py` already uses it on the dev machine |
| **Google Places Autocomplete (New)** + Place Details | best quality when `GOOGLE_MAPS_API_KEY` is configured in settings | billed per session (use session tokens), key restrictions to the app's package/SHA-1; **off unless the user pastes a key** |

Rules: debounce 350 ms, minimum 3 characters, one request in flight, 2.5 s timeout, results cached 24 h in memory only,
silent failure (never an error toast: offline rows are already on screen). **Privacy:** the typed text and a bias point
go to a third party, so round the bias to 0.01° (~1 km), do not send speed/heading/ids, and put an "Online suggestions"
switch in Settings (default on, since the endpoints are keyless). Saved places and recents never leave the unit.
Connectivity check: `ConnectivityManager.getNetworkCapabilities(active).hasCapability(NET_CAPABILITY_VALIDATED)`, re-read on a
`NetworkCallback` (there is already a Wi-Fi symbol by the clock, so the permissions are in the manifest).

### 2.5 Resolution flow

1. Row tapped with coordinates → `NavTarget.navigate(place)` (§1.1) → startActivity.
2. Row is passthrough text → `NavTarget.search(query)`.
3. Voice result on the unit (Phase 2+: see 3.4) is just a query string entering the same box.
4. Always store the chosen `Place` and target in Recents *before* starting the other app (the launcher goes to the back).
5. On `ActivityNotFoundException`/`SecurityException`: toast "Couldn't open <app>" (same as `HomeActivity.launch`) and offer
   the generic `geo:` chooser.

## 3. UI/UX for the 1024x600 car screen

Existing canvas (`HomeActivity`): rail 88 px (x 0-88; buttons at y 92-382 and 456/524), stage x 88-664 (compass strip y 0-40,
`ReversePill` bottom-left at y 540, `StageGhostView` y 138-498), right column `BentoView` x 664-1024 (Z-Link card, media/call
card, trip/nav pager). Density 160 so 1 px = 1 dp. Primary targets ≥ 64 px (Android for Cars recommends 76), gaps ≥ 12.

### 3.1 Search pill on Home

`SearchPill` placed in the stage at **x 104-652, y 52-116** (below the compass strip, above the ghost/car, clear of the
bottom-left reverse pill). Three zones, all ≥ 64 px tall:

```
[ 🔍  Where to?                         ][ 🎤 ][ Maps ▾ ]
   tap = open sheet                        voice  nav-app chip (sticky, last used)
```

* Tapping the text zone or the rail's top slot opens the **search sheet**; the mic opens the sheet in voice mode; the
  chip opens the target switcher directly.
* While **driving** (speed > ~8 km/h from the existing speed feed) the pill compacts to `[ 🎤 ][ Maps ▾ ]` plus the Home/Work
  tiles, and the keyboard is disabled. Parked ≥ 3 s (`standMs`, same as the map fade) the full pill returns.
* The pill fades with the car stage when a call or the reverse camera is active (reuse `HomeActivity` overlay rules).
* Debug hook consistent with `AGENTS.md`: `--es open search` (opens the sheet), `--es open search:<query>` (prefilled),
  so UI can be tested with ADB without stalk keys.

### 3.2 Search sheet (`SearchSheetView`, a panel like `AppsGridView`/`SettingsSheetView`, `Screen.SEARCH`)

Occupies the stage (x 88-664) and keeps the right column visible so the nav/trip card never disappears. Heights:

```
y  16- 88  input row: [←][ text field ........... ✕ ][ 🎤 ][ <app chip> ▾ ]      72 px
y  96-176  shortcut tiles: [Home][Work][★ fav1][★ fav2][＋]   five 104x80 tiles      (hidden while typing)
y 184-352  results / recents: rows of 72 px (3-4 visible), icon + label + sublabel + distance/bearing, swipe-scroll
y 360-584  own keyboard, 4 rows x 52 px: QWERTY, ÅÄÖ row, 123/ABC, space, "Go"   (hidden when voice/shortcuts)
```

* The first row of the list is always "Search '<text>' in <app>" so there is never an empty state, even with no index.
* Recents with the nav app's icon at the right; a tap re-navigates at once; a long press offers "Set as Home/Work/Favourite" and "Remove".
* The nav-app chip opens a 4-column picker (reusing `AppsGridView` cell look: 76 px icon + label), showing installed
  targets + "Phone" when AA is up + "Our map (preview)" in Phase 3. The choice is saved (`HomeState`) and is what the pill's
  chip shows next time. It also remembers the *last used target per source type* if wanted later.
* Day/night: `Theme.Themed`, same palette as the rest. The sheet is a plain view tree (no GL), so it costs nothing at 60 fps,
  and the 3D stage may pause its heavy layers while the sheet is open (as the other panels do).

### 3.3 Safety / failure behaviour

* No typing at speed; voice and saved/recent taps remain. A tap that starts another app never blocks the UI thread.
* If detection finds no nav app: the pill still works for saved places, and shows "Install a navigation app" with the
  offline recommendation (Organic Maps/OsmAnd) rather than failing silently.
* Offline badge text in the sheet's footer when `!VALIDATED` ("Offline: cached area only"), so missing results are explained.
* Navigation arrows/walls are **not touched**: this feature only launches other apps and (Phase 3) draws a *preview*; see Phase 3 for the guard.

### 3.4 Voice

* On the unit, system `RecognizerIntent` needs a recognizer service and internet, and none is installed
  (no `googlequicksearchbox` in the package dump). So the unit-side mic is either:
  1. the **phone voice** path (§1.4) when AA is connected, or
  2. an **offline recognizer** in Phase 4: Vosk small models (~40-50 MB per language, runs on Allwinner, `RECORD_AUDIO`
     already requested), with a strict 10 s limit and the result dropped into the text field, never auto-executed.
* In Phase 1 the mic button exists only when the Phone target works (§1.4 test passed); otherwise it is hidden, not dead.

## 4. Phased plan

### Phase 1: MVP, fully offline, no new data (≈ 2-3 days)

* `NavTarget` (+ `NavTargets.detect`, the matrix of §1.1 as string builders, JVM-tested for encoding of `ä ö & # + ,`),
  `AppCatalog.navTargets()`.
* `PlaceStore` (Home/Work/favourites/recents, JSON in `home` prefs), `SearchController` with Saved + Recents + Passthrough only.
* `SearchPill`, `SearchSheetView` with own keyboard, nav-app chip + picker, `Screen.SEARCH`, `--es open search`.
* "Phone" target stub that is only shown after the §1.4 test succeeded (flag), otherwise absent.
* Acceptance: pill and sheet keep 59+ fps on the unit (`render fps` log), launch Google Maps and an offline app from the
  picker with `geo:`/`google.navigation:`, work with Wi-Fi off, no work on the main thread beyond view layout, `testDebugUnitTest` green.
* Parallel: sideload an offline nav app on the unit (Organic Maps F-Droid APK + a region file) and confirm the matrix rows
  marked **[verify]** for it with `adb shell am start -a android.intent.action.VIEW -d '<uri>'`.

### Phase 2: search that knows the map (≈ 1 week)

* `PlaceIndexer` + `PlaceIndex` (§2.3) over cached tiles, with a JVM test on `MVT_DIR=dump/maptiles` (rows/tile, build ms/tile, query ms, memory).
* Photon typeahead (+ Nominatim submit, + optional Places key), connectivity-gated, privacy switch (§2.4).
* Ranking/dedupe, "set as Home/Work" from any row, address join (`Street 12`, approx).
* Offline-recognizer spike (Vosk) and/or the Z-Link voice-key result from §1.4.
* Phone companion (§1.5) if the voice-key test failed or saved destinations should reach the phone.
* Acceptance: street/POI hits in < 30 ms at 1M rows, index ≤ 64 MB, zero effect on map fps while indexing (indexer at
  `THREAD_PRIORITY_BACKGROUND`, pauses while driving), nothing of the above hits the network without validated connectivity.

### Phase 3: route preview on our 3D map (≈ 1-2 weeks; own milestone)

* A selected place gets a **destination pin** + distance/bearing chip on the map (`Layer` in `MapStageLayer`, geometry built
  in `MapMesh`, posted from `MapTileStore` like the wall; offline, trivial, pin fades if stale).
* Optional route ribbon: from OSRM/Valhalla/GraphHopper (online) or Google Directions with `GOOGLE_MAPS_API_KEY` (`tools/route_fetch.py` already has both
  clients), cached to disk with the corpus JSON format; offline routing is only possible over a larger `RoadGraph` than the
  320 m snapshot the matcher uses (own router, own milestone), so otherwise the preview is online/cached only.
* **Guard rails:** a preview ribbon is a different visual class from the cyan/blue guidance walls (thin, dim, labelled
  "Preview"), shown only while parked or at low speed, and **never feeds `NavMatcher`**: walls and guards still come only
  from the active navigator's maneuver (AA) and keep the 0-wrong-wall / 0-overlap rule. Stale or off-tile data draws nothing.
* "Our map (preview)" becomes a target in the picker; "Start" then hands the destination to the real navigator (§1.1) so
  turn-by-turn still comes from a real app.

### Open questions for the owner

1. Which offline navigator should be sideloaded (Organic Maps vs OsmAnd vs Magic Earth)? The offline ones decide how useful Phase 1 is in the car.
2. Is a phone companion app acceptable, or is "voice via Z-Link key" (if it works) enough?
3. Is a Google Places key available, or Photon + local index only?
4. Pill placement: top of the stage (as proposed) or the rail's top slot as the only entry?

## 5. Sources

Local: `docs/handoff.md`, `docs/navigation-map.md`, `docs/zlink.md`, `AppCatalog`, `HomeActivity` (canvas 1024x600, rail 88,
bento 664-1024), `BentoView`, `RailView`, `MvtDecoder`, `ZLink.sendMediaKey`, `dump/device/{dumpsys_package,settings,getprop}.txt`,
`dump/src/kernel/.../MCUKeyReceiver.java`, `dump/zlink/libzjL10001.so.orig` (strings), `dump/maptiles` (layer counts above).

Web (checked 2026-12-10, results partial where noted):
[Google Maps Intents for Android](https://developer.android.com/guide/components/google-maps-intents),
[Gemini/Assistant nav intents](https://developer.android.com/develop/devices/assistant/intents-assistant-nav-app),
[Geo URI scheme (OSM wiki)](https://wiki.openstreetmap.org/wiki/Geo_URI_scheme),
[Organic Maps API note](https://news.organicmaps.pages.dev/news) (`omaps.app/api`),
[Magic Earth](https://wiki.openstreetmap.org/wiki/Magic_Earth) / [magicearth.com](https://magicearth.com/?p=51990),
[HERE Deeplinking API](https://docs.here.com/wego/docs/readme-here-deeplinking-api-developer-guide),
[launch-navigator app support](https://github.com/dpa99c/phonegap-launch-navigator/wiki/App-location-type-support).
Waze (`waze.com/ul`, `waze://`) and the OsmAnd AIDL details are from memory of the vendors' docs, hence **[verify]**.
