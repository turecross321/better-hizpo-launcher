# Radio Station Thumbnails & Logos — Research & Design Spec

**Scope:** Architecture, hardware capability audit, 2-tier offline-first logo pipeline, and exact pixel/API integration for `BentoView.MediaCard` and `RadioPanelView` (`Hero` + `Row`).  
**Constraints:** **100% offline-first in the car** (`filesDir/radio_logos/` persistent cache; instant Tier 1 vector badges with zero network), **locked 60 fps** on Allwinner Android 10 (zero disk/network I/O on main/GL thread, zero allocations in `onDraw`), full `Theme.DAY` / `Theme.NIGHT` parity.

---

## 1. Head Unit Tuner & RDS Audit (What Hardware Actually Exposes)

Verified directly from `dump/device/settings.txt`, `dump/device/logcat.txt`, `dump/device/system-app/8925_Carkit_RadioService_VP2.2.3/`, `dump/src/can/sources/com/nwd/radio/`, and `launcher/app/src/main/java/dev/hizpo/launcher/RadioController.java`.

### 1.1 Active Tuner Stack on This Unit
- `settings.txt` confirms `nwd_arm_radio_module=12`, `factory_radio_rds_switch=1`, `nwd_radio_state=1`.
- `logcat.txt` confirms `com.nwd.radio.service` runs **`AWRadioManager` + `AWFMFeature` + `NewRdsManager`** (Allwinner ARM-controlled FM/AM tuner via `com.nwd.app.NwdFmManager` in `framework.jar`).

### 1.2 Capability Matrix

| Feature | Hardware / `NewRdsManager` | Exposed over Binder (`RadioFeature` / `RadioCallback`)? | Usable for Station Logos? |
|---|---|---|---|
| **RDS PS** (8-char station name) | Decoded from Groups `0A`/`0B` (`mRdsInfo.mPs`) | **Yes** — `getCurrentFrequency().mPSName` & `notifyCurrentFrequency` (tx 2 / cb 2); remembered per freq in `RadioStationStore` | **Primary key** (`RadioStationStore.channelKey(ps)`) |
| **RDS RT** (64-char RadioText) | Decoded from Groups `2A`/`2B` (`mRdsInfo.mRt`) | **Yes** — `getRtMessage` / `notifyRtMessage` (tx 28 / cb 13) | Secondary (song spotting; not reliable as logo key) |
| **RDS PI code** (e.g. `0xE201` SR P1) | **Decoded internally** in `NewRdsManager.updatePI()` from raw 8-byte RDS Block A (`mPi`, `mAfPi`), used solely for AF verification | **No** — `RDS_INFO` has no `mPi` field; `RadioFeature`, `RadioCallback`, `Frequency`, and `Settings` never expose PI | **No** (see warning below) |
| **RDS PTY** (5-bit genre `0..31`) | Decoded (`mRdsInfo.mPty`) | **Yes** — `getPTYType` (tx 18) / `notifyCurrentPTYType` (cb 7) *(unused by `RadioController` today)* | Optional future genre tint; not a station ID |
| **DAB / DAB+** | Not present (no DAB hardware or APK in `system-app/` or `dumpsys_package.txt`) | **No** (`DabTableEntry` in `services.jar` is unused AOSP boilerplate) | **No** |
| **RDS Slideshow / MOT / RadioVIS / RT+** | **Dropped** — `NewRdsManager.analysisRdsProtocol()` only handles Groups `0A`, `0B`, `2A`, `2B`, `15B`; all ODA/Group 3A/11A/12A blocks are ignored | **No** | **No** |

> **Do NOT bypass `RadioService` to read PI:** `NewRdsManager` polls `NwdFmManager.getRadioRDSDataArm()` every 50 ms on its own thread. Calling it from our launcher would either fail permission/SELinux checks or race/drain the FM chip's hardware RDS FIFO, breaking PS/RT/AF decoding in `RadioService`. Do not scrape `logcat` (`updatePI`) either (`READ_LOGS` is dev-only and fragile).

### 1.3 Canonical Station Identity Key
Because Binder exposes only `(band, freq, ps, rt)`, logo identity mirrors `RadioStationStore`'s existing key scheme:
1. **Named FM station (`!am && !channelKey(ps).isEmpty()`):** `"n:" + RadioStationStore.channelKey(ps)` (trimmed, collapsed spaces, uppercase — automatically shared across duplicate transmitters of the same channel, e.g. two frequencies of `P3 SR`).
2. **Unnamed FM station (`!am && freq > 0`):** `"f:" + freq` (e.g. `"f:9850"`).
3. **AM station (`am && freq > 0`):** `"a:" + freq` (e.g. `"a:999"`).
4. **Untuned (`freq <= 0`):** `null` → UI draws its existing neutral `theme.fill` + `ic_radio` fallback.

---

## 2. Two-Tier Radio Station Thumbnail Architecture

Every thumbnail is produced as a **`96 × 96 px` opaque `Bitmap.Config.ARGB_8888` full-bleed square** (matching `NowPlaying.ART_PX = 96`). Corner rounding (`r = 11` in `MediaCard`, `r = 10` in `Row`, `r = 18` in `Hero`) is applied at draw time via `BitmapShader` + `Canvas.drawRoundRect(...)` so one cached bitmap serves all three slots cleanly with zero double-rounding artifacts.

```text
  (am, freq, ps)
        │
        ▼
  RadioLogoStore.resolveNow(am, freq, ps)   [Main thread, O(1), zero I/O]
        ├─ RAM LRU hit (Tier 2 real logo) ──► return Bitmap + key "radio\u0001<id>\u0001t2"
        ├─ RAM LRU hit (Tier 1 badge)     ──► return Bitmap + key "radio\u0001<id>\u0001t1"
        │                                     + enqueue async disk/net check once per session
        └─ RAM LRU miss                   ──► render Tier 1 96×96 badge (<0.2 ms), put in RAM LRU
                                              + enqueue async RadioLogoIO job:
                                                  1. Check filesDir/radio_logos/<hash>.png (offline!)
                                                  2. If missing & Wi-Fi VALIDATED (no AA hotspot):
                                                     SR API (for SR channels) else Radio Browser API
                                                  3. Decode, validate, luminance-composite to 96×96
                                                  4. Atomic write (.tmp -> .png) + update index.json
                                                  5. Put in RAM LRU -> notify listeners on main thread
```

---

## 3. Tier 1 — 100% Offline Brand Catalog & Vector Badge Renderer

Pure-Java station matcher (`RadioLogoCatalog`) + lightweight Android `Canvas` renderer (`RadioBadgeRenderer`) generating crisp `96 × 96` brand plates instantly with zero network and zero APK drawable bloat.

### 3.1 `RadioLogoCatalog` — Station Matching Rules
Input: `String ck = RadioStationStore.channelKey(ps)` (uppercase, collapsed whitespace). Match order:
1. **Exact match** on `ck` (e.g. `"P3 SR"`, `"YLE X"`, `"RIX FM"`, `"NRJ"`).
2. **Prefix / regex match** for regional variants (e.g. `^P4(?:\\s+.*)?$` → SR P4 unless Norway disambiguation applies; `^DR\\s+P4.*$` → DR P4; `^NRK\\s+P1.*$` → NRK P1; `^YLE\\s+SUOM.*$` → Yle Radio Suomi).
3. **Whitespace-stripped fallback** (`ck.replace(" ", "")`) to catch 8-char RDS truncation/packing (`"MIXMEGAP"`, `"ROCKKLAS"`, `"SUOMIPOP"`, `"BANDITRK"`, `"RADIONOV"`).
4. **Regional disambiguation (optional GPS lat/lon hint from `HomeActivity`):**
   - Bare `"P4"` or `"P4 NORGE"`: if `ck` contains `"NORGE"` or GPS is in Norway (`lon < 11.2 && lat > 58.0`) → Norway P4 (`#D6001C`); else SR P4 (`#C31CA5`).
   - `"RADIO NO"` (8-char truncation of both FI *Radio Nova* and NO *Radio Norge*): if GPS is in Finland (`lon > 19.5`) → FI Radio Nova; if in Norway (`lon < 11.5`) → NO Radio Norge; else FI Radio Nova (higher FM usage, Norway shut down national FM).

### 3.2 Built-In Nordic Brand Catalog

Each `BrandSpec` defines: `id`, `primaryLabel`, `subLabel`, `bgTop`, `bgBottom`, `accentStripe` (`0` = none), `fgColor`, `country` (`SE`/`FI`/`NO`/`DK`), `provider` (`SR_API` or `RADIO_BROWSER`), and `apiQuery`.

| Country | Station | RDS PS Matches (normalized) | Badge Text | Palette (`bgTop` → `bgBottom`, accent) | Tier 2 Lookup |
|---|---|---|---|---|---|
| **SE** | SR P1 | `P1 SR`, `SR P1`, `P1`, `P1_SR` | `P1` / `SR` | `#31A1BD` → `#247E96` | SR API: `"P1"` (id `132`) |
| **SE** | SR P2 | `P2 SR`, `SR P2`, `P2`, `P2_SR` | `P2` / `SR` | `#FF5A00` → `#D64600` | SR API: `"P2"` (id `163`) |
| **SE** | SR P3 | `P3 SR`, `SR P3`, `P3`, `P3_SR` | `P3` / `SR` | `#19A972` → `#118357` | SR API: `"P3"` (id `164`) |
| **SE** | SR P4 *(+25 regional)* | `P4 SR`, `SR P4`, `P4`, `P4 STHLM`, `P4 GBG`, `P4 MALMO`, `P4 *` | `P4` / `SR` | `#C31CA5` → `#96137E` | SR API: `"P4 <region>"` fallback `"P4"` |
| **SE** | Mix Megapol | `MIX MEGA`, `MIXMEGAP`, `MIX_MEGA`, `MEGAPOL` | `MIX` / `MEGAPOL` | `#1E1754` → `#120D38`, `#E6007E` | RB: `Mix Megapol` (`SE`) |
| **SE** | RIX FM | `RIX FM`, `RIX_FM`, `RIXFM` | `RIX` / `FM` | `#E30613` → `#B3040E` | RB: `RIX FM` (`SE`) |
| **SE/FI/NO** | NRJ | `NRJ`, `NRJ SE`, `NRJ FI`, `NRJ NO`, `NRJ SVER`, `NRJ HITS` | `NRJ` | `#1C1C20` → `#0E0E10`, `#E2001A` | RB: `NRJ` (`SE`/`FI`/`NO`) |
| **SE** | Rockklassiker | `ROCKKLAS`, `ROCKKL`, `ROCKKL.` | `ROCK` / `KLASS` | `#232327` → `#121215`, `#FF4500` | RB: `Rockklassiker` (`SE`) |
| **SE** | Bandit Rock | `BANDIT`, `BANDIT R`, `BANDITRK` | `BANDIT` / `ROCK` | `#1A1A1D` → `#0C0C0E`, `#C8102E` | RB: `Bandit Rock` (`SE`) |
| **SE** | Star FM | `STAR FM`, `STAR_FM`, `STARFM` | `STAR` / `FM` | `#0052B4` → `#003880`, `#F5B800` | RB: `Star FM` (`SE`) |
| **SE** | Lugna Favoriter | `LUGNA`, `LUGNA FA`, `LUGNAFAV` | `LUGNA` / `FAV` | `#1F759E` → `#14506E` | RB: `Lugna Favoriter` (`SE`) |
| **SE** | Vinyl FM | `VINYL FM`, `VINYL`, `VINYLFM`, `VINYL107` | `VINYL` / `FM` | `#D16E1D` → `#A15010` | RB: `Vinyl FM` (`SE`) |
| **FI** | YleX | `YLE X`, `YLEX`, `YLE_X` | `YleX` | `#14181E` → `#0A0C10`, `#00C4DC` | RB: `YleX` (`FI`) |
| **FI** | Yle Radio Suomi | `YLE SUOM`, `YLESUOMI`, `YLE SUO`, `RADIO SU` | `YLE` / `SUOMI` | `#0072C6` → `#005191` | RB: `Yle Radio Suomi` (`FI`) |
| **FI** | Yle Radio 1 | `YLE R1`, `YLE 1`, `YLER1` | `YLE` / `R1` | `#23418F` → `#162B63` | RB: `Yle Radio 1` (`FI`) |
| **FI** | Yle Puhe | `YLE PUHE`, `PUHE`, `YLEPUHE` | `YLE` / `PUHE` | `#00838F` → `#005D66` | RB: `Yle Puhe` (`FI`) |
| **FI** | Yle Vega / X3M | `YLE VEGA`, `YLE X3M` | `YLE` / `VEGA` (`X3M`) | `#006B8F` / `#C2185B` | RB: `Yle Vega` / `Yle X3M` (`FI`) |
| **FI** | Radio Nova | `NOVA`, `RADIONOV`, `RADIO NO`, `R NOVA` | `NOVA` | `#521899` → `#340D66`, `#E91E63` | RB: `Radio Nova` (`FI`) |
| **FI** | Radio Suomipop | `SUOMIPOP`, `SUOMIPO` | `SUOMI` / `POP` | `#007AD9` → `#0058A3` | RB: `Radio Suomipop` (`FI`) |
| **FI** | Radio Rock | `ROCK`, `RADIOROC`, `RADIO RO`, `R ROCK` | `RADIO` / `ROCK` | `#1E1E22` → `#0F0F12`, `#D50000` | RB: `Radio Rock` (`FI`) |
| **FI** | Kiss | `KISS`, `KISS FM`, `KISS_FM` | `KISS` | `#E91E63` → `#B5124B` | RB: `Kiss` (`FI`) |
| **FI** | HitMix | `HITMIX`, `HIT MIX`, `HITMIXFI` | `HIT` / `MIX` | `#6A1B9A` → `#47106B`, `#00BCD4` | RB: `HitMix` (`FI`) |
| **NO** | NRK P1 *(+P1+)* | `NRK P1`, `NRK_P1`, `NRK P1+` | `NRK` / `P1` | `#007A3D` → `#00572B` | RB: `NRK P1` (`NO`) |
| **NO** | NRK P2 | `NRK P2`, `NRK_P2` | `NRK` / `P2` | `#D9531E` → `#A83D12` | RB: `NRK P2` (`NO`) |
| **NO** | NRK P3 *(+mP3)* | `NRK P3`, `NRK_P3`, `NRK MP3` | `NRK` / `P3` | `#008B8B` → `#006161` | RB: `NRK P3` (`NO`) |
| **NO** | P4 (Norway) | `P4 NORGE`, `P4_NORGE`, `P4 RADIO` | `P4` / `NO` | `#D6001C` → `#A30015` | RB: `P4 Radio Hele Norge` (`NO`) |
| **NO** | Radio Norge | `R NORGE`, `RADIONOR`, `NORGE` | `RADIO` / `NORGE` | `#C62828` → `#8E1B1B`, `#1A237E` | RB: `Radio Norge` (`NO`) |
| **DK** | DR P1 | `DR P1`, `DR_P1` | `DR` / `P1` | `#24313B` → `#151D24` | RB: `DR P1` (`DK`) |
| **DK** | DR P2 | `DR P2`, `DR_P2` | `DR` / `P2` | `#B87333` → `#8C5420` | RB: `DR P2` (`DK`) |
| **DK** | DR P3 | `DR P3`, `DR_P3` | `DR` / `P3` | `#00A859` → `#007D42` | RB: `DR P3` (`DK`) |
| **DK** | DR P4 *(regional)* | `DR P4`, `DR P4*` | `DR` / `P4` | `#E65100` → `#B23C00` | RB: `DR P4` (`DK`) |

### 3.3 Unknown Station & Unnamed Frequency Badges (Tier 1B)
- **Unknown named FM station:**
  - Color: FNV-1a hash of `channelKey(ps)` modulo 10 curated, WCAG AA+ (≥ 4.5:1 white text) automotive hues (`#1E5AA8`, `#2A7B76`, `#6A3D9A`, `#B5453A`, `#2E7D4F`, `#B06A1A`, `#3F51B5`, `#8E2464`, `#3D6E85`, `#5E6B24`), rendered as a subtle top-to-bottom linear gradient (`+6%` light top → `-14%` dark bottom).
  - Monogram: strip leading `"RADIO "` / `"FM "` if another token follows; take up to 4 chars if single word (`"JAZZ"`, `"BASS"`) or 2–3 word initials (`"CITY POP"` → `"CP"`); crisp centered `Ui.BOLD` white typography (`34 px` for 1–3 chars, `26 px` for 4 chars, `20 px` for 5–6 chars) + subtle `12 px` `"FM"` sub-tag at 72% alpha.
- **Unnamed FM station (`ps` empty, `freq > 0`):**
  - Calm steel-slate gradient (`#2F3E4E` → `#1F2A36`) so unnamed frequencies visually recede next to named brands.
  - Tabular frequency digits (`"98.5"`, `28 px BOLD`, white) + `"MHz"` (`13 px MEDIUM`, 70% white).
- **AM station (`am == true`):**
  - Warm bronze-charcoal gradient (`#5A4236` → `#3C2B22`) + frequency digits (`"999"`, `28 px BOLD`) + `"kHz"` (`13 px MEDIUM`, 70% white).
- **Accent stripe (optional per brand):** a crisp `6 px` bottom accent bar (`accentStripe != 0`) gives dark-ground brands (`NRJ`, `YleX`, `Mix Megapol`, `Bandit Rock`, `Rockklassiker`, `Radio Rock`) unmistakable visual pop even at `44 × 44 px` in `Row`.

---

## 4. Tier 2 — Optional Wi-Fi Enrichment & Permanent Disk Cache

Runs **strictly off-thread** (`RadioLogoIO` single-thread background executor) and **only when real internet Wi-Fi is connected** — never during wireless Android Auto!

### 4.1 Online Gating & Failure Isolation
1. **Connectivity check (`isOnlineWifi(Context)`):** Query `ConnectivityManager` for an active `Network` having **all three**:
   - `NetworkCapabilities.TRANSPORT_WIFI`
   - `NetworkCapabilities.NET_CAPABILITY_INTERNET`
   - `NetworkCapabilities.NET_CAPABILITY_VALIDATED`  
   *(Wireless AA uses the unit's own hotspot with no uplink, so `NET_CAPABILITY_VALIDATED` is false — zero wasted sockets in the car.)*
2. **HTTP client:** Standard `HttpURLConnection` (matching `BaseTileCache` & `MapTileStore`; zero new Gradle dependencies), `User-Agent: "206HomeLauncher/0.1 (Peugeot206)"`, `connectTimeout = 4000 ms`, `readTimeout = 6000 ms`, `instanceFollowRedirects = true` (max 2 hops).
3. **HTTPS-only:** `targetSdk = 28` disables cleartext HTTP by default (`AndroidManifest.xml` must stay cleartext-free). Automatically upgrade any `http://` image URL returned by SR or Radio Browser to `https://`; if the HTTPS fetch fails, drop that candidate cleanly.
4. **Circuit breaker:** After `3` consecutive network exceptions, pause Tier 2 fetches for `30 s` (`BaseTileCache` pattern).

### 4.2 Lookup Providers (Zero API Keys)

#### Provider A — Sveriges Radio Open Channel API (for `BrandSpec.provider == SR_API`)
- **Endpoint:** `https://api.sr.se/api/v2/channels?format=json&pagination=false`
- **Why:** Single ~35 KB JSON fetch returns **all** SR national & regional P4 channels with official square channel artwork (`image` / `imagetemplate`, e.g. `https://static-cdn.sr.se/sida/images/164/..._512_512.jpg?preset=api-default-square`).
- **Caching:** Persist raw channel list to `filesDir/radio_logos/sr_channels.json` (TTL `30 days`) so all SR stations (`P1`, `P2`, `P3`, `P4 Stockholm`, `P4 Göteborg`, etc.) share **one** API request.
- **Matching:** Exact match on `channel.name` (`"P1"`, `"P2"`, `"P3"`), or prefix match for regional P4 (`"P4 STHLM"` → `"P4 Stockholm"` via normalized stem; fallback to `"P4"` channel icon).

#### Provider B — Radio Browser API (all other Nordic & unknown named FM stations)
- **Mirrors (round-robin on failure):**
  1. `https://de1.api.radio-browser.info`
  2. `https://fi1.api.radio-browser.info`
  3. `https://nl1.api.radio-browser.info`
- **Endpoint:**  
  `GET /json/stations/search?name=<urlEncodedQuery>&countrycode=<CC>&hidebroken=true&order=votes&reverse=true&limit=8`  
  *(Omit `countrycode` only for unknown stations with no GPS country hint.)*
- **Candidate selection & safety filters:**
  - Iterate up to `8` returned stations; skip entries with empty `favicon` or URLs ending in `.svg` / `.ico`.
  - For **unknown stations** (not in `RadioLogoCatalog`), require a strict normalized-name match (`stationName` equals `ps` or starts with `ps + " "` / contains all tokens of `ps`, with `votes >= 5`) — prevents a short 4-letter PS from pulling an unrelated foreign station logo!
  - Download first valid candidate (`Content-Type` starts with `image/png`, `image/jpeg`, or `image/webp`; hard response cap **`512 KB`**).
  - Decode bounds first (`inJustDecodeBounds = true`):
    - **Reject** if `min(w, h) < 32` (tiny blurry browser favicons look worse than Tier 1 vector badges!).
    - **Reject** if aspect ratio `max(w, h) / (float) min(w, h) > 2.5f` (wide web banners distort badly in square slots).
    - Compute `inSampleSize` so decoded side is `>= 96` and `<= 384`.

### 4.3 Luminance-Aware Compositing to `96 × 96` (Day & Night Legibility)
Downloaded station PNGs frequently contain **dark wordmarks on transparent backgrounds** (invisible on `Theme.NIGHT` `#181A1F`). At decode time on `RadioLogoIO` (never on UI thread):
1. Sample a `12 × 12` grid across the decoded bitmap to measure `transparentFrac` (`alpha < 200`) and average luma `avgLuma` of opaque pixels (`0.299R + 0.587G + 0.114B`, normalized `0..1`).
2. Render onto a new `96 × 96` `ARGB_8888` opaque canvas:
   - **Opaque & roughly square (`transparentFrac < 0.05 && ratio <= 1.25`):** `centerCrop` scale with `FILTER_BITMAP_FLAG | ANTI_ALIAS_FLAG` (full-bleed, e.g. SR square tiles).
   - **Opaque rectangular (`1.25 < ratio <= 2.5`):** fill canvas with median border pixel color, then `fitCenter` with `6 px` margin.
   - **Transparent (`transparentFrac >= 0.05`):**
     - If `avgLuma < 0.45f` (dark logo): fill canvas with clean soft-white plate `#F6F6F9`.
     - Else (light logo): fill canvas with deep charcoal `#1B1D22` (or `BrandSpec.bgTop` if cataloged).
     - Draw logo `fitCenter` with `10 px` padding (`76 × 76` inner box).
3. Compress once as lossless PNG (`Bitmap.CompressFormat.PNG`, ~`4–12 KB`) and write atomically (`<hash>.png.tmp` → `renameTo(<hash>.png)`).

### 4.4 Cache Bounds, Persistence & Eviction

| Layer | Location / Structure | Limit | Policy |
|---|---|---|---|
| **RAM LRU** | `LruCache<String, Bitmap>` inside `RadioLogoStore` | **`2 MB`** (`~55` bitmaps @ `36 KB` each) | Keyed by `"n:<ck>"`, `"f:<freq>"`, `"a:<freq>"`. **Never `recycle()` on eviction** (views hold `BitmapShader` refs until next update; ART GC reclaims safely). |
| **Disk cache** | `context.getFilesDir()/radio_logos/` (`<sha256_16>.png`) | **`4 MB` max**, trim to **`3 MB`** | Permanent across reboots & Android cache cleanups (survives offline driving). Refresh positive hits only after `90 days` when online (keep old PNG on failure). |
| **Metadata index** | `filesDir/radio_logos/index.json` (Gson, atomic `.tmp` swap) | `~10–30 KB` | Tracks `{ file, tier, source, fetchedAtMs, status: "ok"|"miss" }`. Misses cached for **`7 days`** before retrying. |
| **SR catalog cache** | `filesDir/radio_logos/sr_channels.json` | `~35 KB` | Refreshed every `30 days` when online. |

### 4.5 Pre-Warming & Opportunistic Enrichment
- When `RadioLogoStore.shared(context)` initializes: load `index.json` on `RadioLogoIO` and pre-load disk PNGs for all named stations currently in `RadioStationStore` into RAM LRU (~15–25 stations = `< 1 MB` RAM, `< 20 ms` off-thread) so `RadioPanelView` opens with real logos on **frame 1**!
- Whenever `HomeState.WIFI` transitions `0 → >0` (or on `RadioStationStore` learning a new named station while online), enqueue a low-priority background sweep of uncached named stations (at most `1` HTTP fetch per `400 ms`, polite to Radio Browser).

---

## 5. Exact UI Integration Points

### 5.1 `NowPlaying` + `BentoView.MediaCard` (`52 × 52` Art Slot)
`BentoView.MediaCard` (`BentoView.java` L541–711) **already** draws `96 × 96` bitmaps into `ART_X=19, ART_Y=34, ART=52, r=11` via a pre-allocated `BitmapShader` with zero allocations in `onDraw`!

1. **`NowPlaying.java` (L420–439, radio branch):**
   - Replace `return json(...)` with a `JSONObject` that also sets `"art"`:
     ```java
     RadioLogoStore.LogoResult logo = RadioLogoStore.shared(context).resolveNow(am, mhz, ps);
     o.put("art", logo != null ? logo.artKey : "");
     ```
   - `logo.artKey` format: `"radio\u0001" + cacheKey + "\u0001" + (logo.tier == 2 ? "t2" : "t1")`.
   - Because `HomeState.Media.equals()` compares `art`, an async upgrade from Tier 1 (`t1`) to a newly loaded/downloaded Tier 2 (`t2`) logo automatically triggers a clean `MediaCard` update when `RadioLogoStore` fires its listener → `NowPlaying`'s `onChanged.run()` → `CarSource.publishMedia()`.
2. **`NowPlaying.art(String key)` (L119–121):**
   - Fast-path radio keys without duplicating bitmaps into `artBitmap`:
     ```java
     if (key != null && key.startsWith("radio\u0001")) {
         return RadioLogoStore.getCachedForArtKey(key);
     }
     ```
3. **`BentoView.MediaCard.onDraw` (L698–701):**
   - Keep existing `c.drawRoundRect(thumb, 11, 11, thumbPaint)` unchanged; add a subtle `1 px` `t.hairline` inset stroke (`STROKE`, `thumbBorder` inset by `0.5f`, `r = 10.5f`) when `hasArt` is true so white-backed Tier 2 logos stay crisp on `Theme.DAY` (`#FFFFFF`) cards.
   - Untuned (`freq <= 0`) returns `art = ""` → falls back to existing `thumbFill` + `ic_radio`.

### 5.2 `RadioPanelView.Row` (`410 × 76 px` Directory Rows)
Update `Row` (`RadioPanelView.java` L2098–2239) to place a **`44 × 44 px`** rounded station thumbnail on the left:

| Element | Geometry (`Row`-local `410 × 76`) | Notes |
|---|---|---|
| Station Thumbnail | `x = 16..60, y = 16..60` (`44 × 44`, `r = 10f`) | Centered vertically (`16 px` top/bottom, `12 px` inside active pill `x = 4`). Drawn via pre-allocated `BitmapShader` + `1 px` `theme.hairline` stroke. Hidden when `confirm == true`. |
| Text column | `x = 74..300` (max width **`226 px`**) | `14 px` gap from thumb (`60..74`); `10 px` clear before active EQ bars (`x = 310`). Fits 16–18 bold chars (all 8-char RDS PS names & `"108.0 MHz"` fit without ellipsis). Baselines unchanged: named `y = 33 / 55`, unnamed `y = 45`. |
| Inactive hairline divider | `x = 74..388, y = 75..76` | Inset under text column (CarPlay/iOS style; never crosses under thumbnail). |
| Active EQ & Star | Unchanged (`EQ x = 310..328`, `Star cx = 376`) | Star touch zone stays `downX >= w - 70`. |

**Zero-allocation `Row` shader management:**
- Pre-allocate `thumbPaint`, `borderPaint`, `thumbRect(16, 16, 60, 60)`, `borderRect(16.5f, 16.5f, 59.5f, 59.5f)`, `thumbMatrix` in `Row(Context)`.
- Hold `private Bitmap boundBmp;`. Inside `set(Station s, boolean on, boolean divider)` (and `refreshLogos()` when `RadioLogoStore` notifies on main thread), resolve `Bitmap next = logos.resolveNow(s.am(), s.freq, s.name).bitmap;` and rebuild `BitmapShader` **only if `next != boundBmp`**.

### 5.3 `RadioPanelView.Hero` (`452 × 576 px` Left Now Playing Card)
Place a **`72 × 72 px`** centered station emblem (`r = 18 px`) in the unused vertical space between the top bar (`y = 72`) and the station headline, keeping all gaps ≥ 12–48 px even with 2-line RadioText + `SmartPill`:

| Hero Element | Hero-Local Coordinates (`452 × 576`) | Panel Equivalent (`LX=16, LY=12`) | Verified Clearances |
|---|---|---|---|
| Top bar (`signalStatus`, `star`, `more`) | `y = 16..72` | `y = 28..84` | Unchanged |
| **Station Logo Emblem** | **`x = 190..262, y = 84..156`** (`72 × 72`, `r = 18f`) | `x = 206..278, y = 96..168` | **`12 px`** below top bar. Subtle `1 px` `theme.hairline` inset border. When untuned (`freq <= 0`), draws `theme.fill` plate + `ic_radio` (`32 × 32`) so layout never jumps. |
| Named Primary (`38 px BOLD`, `32 px` compact if `> 404 px`) | `cx = 226`, baseline **`204`** (cap `~176..211`) | base `216` | **`20 px`** below logo (`156..176`) |
| Named Secondary Freq (`20 px MEDIUM`) | `cx = 226`, baseline **`234`** (cap `219..238`) | base `246` | `15 px` below name |
| Unnamed Primary (`54 px MEDIUM` + `20 px` unit) | `cx = 226`, baseline **`210`** (cap `~170..214`) | base `222` | `14 px` below logo (`156..170`) |
| Unnamed Subtitle (`17 px MEDIUM`) | `cx = 226`, baseline **`236`** | base `248` | `14 px` below freq |
| Freq tap zone (`inFreqTapZone`) | `x = 106..346, y = 196..244` (`240 × 48`) | `y = 208..256` | Clean tap target for `TunerSheet` |
| RadioText (`17 px REGULAR`, max `396 px`) | 1-line base **`274`**; 2-line base **`268` / `292`** | base `286` / `280, 304` | `26 px` below freq; bottom `~297` |
| `SmartPill` (`h = 50`) | `y = 322..372` (`PILL_Y = 334`, `+10 px`) | `y = 334..384` | **`25 px`** below 2-line RT; **`48 px`** above `playPause` |
| Transport row (`seekDown`, `playPause`, `seekUp`) | `y = 420..516` (`playPause 96×96`) | `y = 432..528` | Unchanged (`60 px` bottom margin) |

---

## 6. Class Breakdown & Implementation Checklist (for Hydrogen)

| File (new / modified) | Responsibility | Testability |
|---|---|---|
| `RadioLogoCatalog.java` *(new, pure Java)* | Nordic SE/FI/NO/DK `BrandSpec` table, PS normalization/prefix/disambiguation matching, unknown monogram + FNV-1a palette picker, Radio Browser candidate match scorer | Pure JVM JUnit tests (zero Android deps) |
| `RadioBadgeRenderer.java` *(new)* | Renders `96 × 96` opaque `ARGB_8888` Tier 1 badges (brand plates + accent stripe + unknown monogram + unnamed FM/AM frequency plates) and performs Tier 2 luminance-aware compositing | Instrumented / Robolectric or bitmap sanity checks |
| `RadioLogoStore.java` *(new)* | Singleton `shared(Context)`: `2 MB` RAM LRU, `filesDir/radio_logos/` `4 MB` atomic disk cache + `index.json` + `sr_channels.json`, `RadioLogoIO` single-thread executor, `NET_CAPABILITY_VALIDATED` Wi-Fi gate, SR API + Radio Browser HTTP client, listener notifications on main thread | Unit-test JSON index, cache key, URL upgrade, disk trim with temp dir |
| `NowPlaying.java` *(edit)* | Attach `"art": logo.artKey` in radio branch of `read()`, delegate `"radio\u0001..."` in `art(key)` to `RadioLogoStore`, subscribe `RadioLogoStore` listener to `onChanged` | Existing `NowPlaying` tests + new radio art key test |
| `BentoView.java` *(edit)* | Add `1 px` `theme.hairline` border stroke around `MediaCard` `thumb` when `hasArt` is true | Visual check in Day & Night |
| `RadioPanelView.java` *(edit)* | Subscribe/unsubscribe `RadioLogoStore` listener in `onAttachedToWindow`/`onDetachedFromWindow`; wire `44×44` thumb into `Row` (`TEXT_X=74`, width `226`) and `72×72` emblem into `Hero` (`y=84..156`, `PILL_Y=334`) | Verify zero `onDraw` allocations & 60 fps scroll on head unit (`192.168.1.143:5555`) |

### Failure & Fallback Summary
- **Offline / Airplane / Wireless AA hotspot active:** Tier 2 never opens a socket. Cached Tier 2 PNGs load from `filesDir/radio_logos/`; uncached stations immediately show crisp Tier 1 Nordic brand badges or color-hashed monogram/frequency badges.
- **Corrupt disk PNG or partial write after sudden ignition-off:** Atomic `.tmp → renameTo` prevents partial files; if `BitmapFactory.decodeFile` returns `null`, delete the bad file, mark entry unset, and fall back seamlessly to Tier 1.
- **Station not in Radio Browser / broken favicon / SVG / tiny `<32 px` icon:** Negative-cached (`status: "miss"`, `7 days`), Tier 1 brand or monogram badge stays shown with zero flicker or blank box.
- **Dynamic/scrolling RDS PS:** Handled by `RadioController.PsLearner` (`550 ms` settle / 2 identical reads) before reaching `RadioStationStore`; unknown transient text still renders a clean monogram badge without touching the network until settled.
