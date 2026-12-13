# Radio UI Redesign Specification (`RadioPanelView.java`)

**Target Canvas:** `936 × 600 px` (`1024 × 600` at 160 dpi minus the `88 px` left launcher rail; `1 dp = 1 px`)  
**Target Hardware:** Allwinner Android 10 head unit — locked **60 fps**, zero allocations in `onDraw`, full `Theme.DAY` / `Theme.NIGHT` parity  
**Design North Star:** Apple CarPlay · Polestar Android Automotive · Porsche PCM — calm visual hierarchy, 1-tap glanceable driving controls, zero permanent chrome clutter.

---

## 1. Honest Critique: Why the Current Radio UI Feels Cluttered & Hard to Use

Auditing `RadioPanelView.java` (`936 × 600`, split into `LX=16, LW=452` and `RX=482, RW=438`) reveals six concrete HMI failures:

1. **Four crammed chrome pills in the Left Card top bar (`y = 28..80`):**  
   `FM | AM` (`176 px`, bright accent fill), `SignalView` (`112 px`, read-only yet styled in the exact same `52 px` `theme.fill` pill as interactive buttons), `Star` (`52 px`), and `More` (`52 px`) collide with `8 px` gaps. `FM / AM` is rarely switched while driving, yet commands top-left prominence and bright accent color.
2. **Competing hero headlines & cramped vertical stacking (`y = 80..336`):**  
   A `32 px` station name sits only `14 px` below the top header and fights a massive `92 px` frequency readout (`104.5 MHz`) right beneath it — treating a legacy clock-radio number as more important than the RDS station name (`YLE X`, `NRJ`, `RADIO NOVA`). Two lines of `17 px` RadioText end at `y = 275`, leaving only a `9 px` gap to `SpotifyPill` (`y = 284..324`) and only `12 px` from the pill to the dial (`y = 336`).
3. **Permanent `108 px` ruler dial in the primary driving view (`y = 336..444`):**  
   41 tick marks, dozens of station dots, a vertical needle, and `87.5 / 108.0` captions eat ~20% of the Left Card permanently. At `~1.8 px` per `0.1 MHz` FM step, dragging a ruler needle while driving on a moving road is nearly unusable — manual tuning belongs in a dedicated tuner drawer.
4. **Five crowded transport buttons + tiny `13 px` captions (`y = 464..574`):**  
   `Step −` (`64`), `Seek −` (`84`), `Play/Pause` (`88`), `Seek +` (`84`), and `Step +` (`64`) sit with `9 px` gaps. Fine `0.1 MHz` stepping is a setup/edge-case action, yet sits beside `Seek` with identical chevron visual language, forcing the driver to read `13 px` `"Step"` / `"Seek"` labels at `y = 574` to avoid fat-finger mis-taps.
5. **Right Card double-header crowding (`y = 28..144`):**  
   A solid-blue `"Scan"` CTA (`y = 28..80`, duplicating `"Auto Scan (AMS)"` and `"Learn RDS names"` already inside `...`) sits above a permanent `44 px` two-zone `"‹ | ♪ Find music ›"` bar (`y = 90..134`) — even when music is already playing or on AM. This pushes the station list down to `y = 144` (`428 px` tall) and forces cramped `62 px` boxed rows (`surface2` cards stacked like a striped spreadsheet) where the active row layers **5 simultaneous indicators** (tint + border + left bar + equalizer + star).
6. **Excessive accent color dilution:**  
   Seven separate regions use `theme.accent` simultaneously (`FM | AM`, `All | Favorites`, `Scan`, `Seek ±`, `Play/Pause`, dial needle, active row border/EQ), destroying focal hierarchy.

---

## 2. Proposed Clean, Breathable Redesign

### Core UX Principles
- **One primary focal action:** `Play / Pause` (`96 × 96`) is the sole high-emphasis `theme.accent` button on the main driving view. Segmented controls use calm neutral elevated thumbs (CarPlay/iOS style).
- **Dynamic identity typography:** When a station has an RDS name, the **station name** (`44 px BOLD`) is the hero and frequency (`24 px MEDIUM`) is clean secondary metadata. When unnamed (or AM), the **frequency** (`64 px MEDIUM`) becomes the hero with a subtle `"FM Station"` / `"AM Station"` subtitle.
- **5 primary driving controls on the Left Card** (down from 9 + ruler dial):
  - Quiet borderless top-left signal indicator (`|||| FM · Strong` — no button chrome)
  - Top-right `Star` (`56 × 56`) + `Tuner & Options` (`56 × 56`)
  - One **Contextual Smart Pill** (`h = 50`, shown *only* when relevant: `"● Spotify · Artist – Title"` when a song is spotted, OR `"♪ Skip to music ›"` only when no music is playing on FM, OR `"♪ Finding music… · Stop"` while searching; completely hidden otherwise)
  - Three unmistakable transport buttons with **`28 px` gaps** and **no micro-captions**: `Seek −` (`92 × 76`), `Play / Pause` (`96 × 96`), `Seek +` (`92 × 76`)
- **Spacious `76 px` Station Rows on the Right Card (`480 px` viewport):**  
  Removing the permanent `Scan` button and permanent `FindMusicBar` frees `+52 px` of vertical list space and simplifies the header to a single full-width `All N | Favorites` segmented control. Inactive rows drop their heavy boxed fill in favor of crisp hairlines; the active row uses a clean soft accent fill + accent title + 3-bar equalizer.
- **One cohesive `TunerSheet` overlay for all secondary/setup controls:**  
  Tapping the top-right `···` button (or tapping the frequency readout in the Hero) smoothly reveals a full-card `TunerSheet` over the Left Card containing `FM | AM`, fine `−0.1 / +0.1` (`−9 / +9` AM) step buttons, the interactive `Dial`, `Scan & learn` + `RDS names`, and clean pill toggle switches for `LOC`, `Stereo`, and `RDS`.

### Visual Wireframe — Main Driving View (`936 × 600`)

```text
+--------------------------------------------+  +------------------------------------------+
|  (x=16..468, y=12..588, w=452, h=576)      |  |  (x=482..920, y=12..588, w=438, h=576)   |
|                                            |  |                                          |
|  |||| FM · Strong             (☆)   (···)  |  |  [      All 14       |    Favorites   ]  |
|                                            |  |                                          |
|                                            |  |  ┌────────────────────────────────────┐  |
|                   YLE X                    |  |  │ YLE X                         ||| ★│  |
|                 91.9 MHz                   |  |  │ 91.9 MHz                           │  |
|                                            |  |  └────────────────────────────────────┘  |
|        The Weeknd – Blinding Lights        |  |    NRJ                                ★  |
|                                            |  |    96.8 MHz                              |
|     ( ● Spotify · The Weeknd – Blin… )     |  |  ──────────────────────────────────────  |
|     [or when talk/ads: ( ♪ Skip to music ›)|  |    RADIO NOVA                         ☆  |
|                                            |  |    106.2 MHz                             |
|                                            |  |  ──────────────────────────────────────  |
|         ┌────┐   ╭──────╮   ┌────┐         |  |    SUOMIPOP                           ☆  |
|         │ |◄ │   │  ▶   │   │ ►| │         |  |    98.1 MHz                              |
|         └────┘   ╰──────╯   └────┘         |  |  ──────────────────────────────────────  |
|                                            |  |    YLE SUOMI                          ☆  |
|                                            |  |    94.0 MHz                              |
+--------------------------------------------+  +------------------------------------------+
```

### Visual Wireframe — `TunerSheet` Overlay (Left Card, `x=16..468, y=12..588`)

```text
+--------------------------------------------+
|  Tuner           [  FM  |  AM  ]   (Done)  |
|                                            |
|  ( −0.1 )        91.9 MHz         ( +0.1 ) |
|                    YLE X                   |
|                                            |
|        ·  ·  •   |   ·   •    ·            |
|  | | | | | | | | | | | | | | | | | | | |   |
|  87.5                               108.0  |
|  ────────────────────────────────────────  |
|  [      Scan & learn      ]  [ RDS names ] |
|                                            |
|  ┌──────────────────────────────────────┐  |
|  │ Local stations only (LOC)       (○ ) │  |
|  │ ──────────────────────────────────── │  |
|  │ Stereo reception                ( ●) │  |
|  │ ──────────────────────────────────── │  |
|  │ RDS info & names                ( ●) │  |
|  └──────────────────────────────────────┘  |
+--------------------------------------------+
```

---

## 3. Exact `936 × 600` Layout & Coordinate Blueprint

All coordinates are integer pixels in `RadioPanelView` (`936 × 600`).  
- **Root background:** `theme.bg` (`setClipChildren(false)` on root so `CardDrawable` soft shadows draw cleanly).  
- **Card geometry:**
  - Left Card (`hero`): `LX = 16, LY = 12, LW = 452, LH = 576` (`x: 16..468`, `y: 12..588`, horizontal axis `cx = 242`, `CardDrawable(22)`).
  - Center gutter: `14 px` (`468..482`).
  - Right Card (`CardView`): `RX = 482, LY = 12, RW = 438, LH = 576` (`x: 482..920`, `y: 12..588`, horizontal axis `cx = 701`, `CardDrawable(22)`).

### 3.1 Left Card — Primary Driving View

| View / Canvas Element | Type | Panel `(x, y, w, h)` | Hero-Local `(x, y, w, h)` | Vertical Span (`y`) | Notes & Verified Clearances |
|---|---|---:|---:|---:|---|
| `hero` | `Hero` (`View`) | `16, 12, 452, 576` | `0, 0, 452, 576` | `12..588` | Draws `CardDrawable(22)`, station headline, frequency, RadioText |
| `signalStatus` | `SignalStatusView` | `40, 28, 256, 56` | `24, 16, 256, 56` | `28..84` | Borderless read-only 4-bar meter + `"FM · Strong"`. `24 px` gap to `star` (`296..320`) |
| `star` | `StarButton` | `320, 28, 56, 56` | `304, 16, 56, 56` | `28..84` | Circle `r = 28`, star `outerR = 14.5f`. `12 px` gap to `more` (`376..388`) |
| `more` | `Btn` (`ic_more`, `26`) | `388, 28, 56, 56` | `372, 16, 56, 56` | `28..84` | Circle `r = 28`, `24 px` right inset (`444..468`). Uses `setBadge(true)` during scan |
| Hero Named Primary | `Hero.onDraw` | `cx=242`, base `188` | `cx=226`, base `176` | cap `156..196` | `44 px BOLD` (auto `36 px` if wider than `404 px`). **`72 px`** below top bar |
| Hero Named Secondary | `Hero.onDraw` | `cx=242`, base `228` | `cx=226`, base `216` | cap `210..233` | `24 px MEDIUM` (`"91.9 MHz"` / `"999 kHz"`). `14 px` below name descenders |
| Hero Unnamed Primary | `Hero.onDraw` | `cx=242`, base `196` | `cx=226`, base `184` | cap `148..200` | `64 px MEDIUM` freq + `8 px` gap + `22 px MEDIUM` unit. **`64 px`** below top bar |
| Hero Unnamed Subtitle | `Hero.onDraw` | `cx=242`, base `230` | `cx=226`, base `218` | cap `216..234` | `18 px MEDIUM` (`"FM Station"` / `"AM Station"` / `"FM Radio"`). `16 px` below freq |
| Freq tap zone (optional shortcut) | `Hero.onTouchEvent` | `122, 198, 240, 44` | `106, 186, 240, 44` | `198..242` | Tapping frequency opens `TunerSheet`; `Hero` stays non-intrusive elsewhere |
| RadioText (1-line) | `Hero.onDraw` | `cx=242`, base `274` | `cx=226`, base `262` | cap `261..279` | `17 px REGULAR`, max width `396 px`. `27–28 px` below freq/subtitle |
| RadioText (2-line) | `Hero.onDraw` | `cx=242`, base `268` / `292` | `cx=226`, base `256` / `280` | cap `255..297` | `24 px` line height. **`27 px`** clear above `smartPill` |
| `smartPill` | `SmartPill` | `cx=242`, `y=324`, `w=204..404`, `h=50` | `cx=226`, `y=312`, `h=50` | `324..374` | Full capsule `r = 25`. `GONE` when irrelevant. **`58 px`** clear above `playPause` |
| `seekDown` | `Btn` (`ic_seek_down`, `32`) | `74, 442, 92, 76` | `58, 430, 92, 76` | `442..518` | Pill `r = 38`. `58 px` left inset, **`28 px`** gap to `playPause` |
| `playPause` | `Btn` (`ic_play`/`ic_pause`, `38`) | `194, 432, 96, 96` | `178, 420, 96, 96` | `432..528` | Circle `r = 48`, centered `cx = 242`. **`60 px`** bottom margin (`528..588`) |
| `seekUp` | `Btn` (`ic_seek_up`, `32`) | `318, 442, 92, 76` | `302, 430, 92, 76` | `442..518` | Pill `r = 38`. **`28 px`** gap from `playPause`, `58 px` right inset |

Horizontal symmetry check (transport row inside `LW = 452`):  
`58 (inset) + 92 (seekDown) + 28 (gap) + 96 (playPause) + 28 (gap) + 92 (seekUp) + 58 (inset) = 452 px`.

### 3.2 Left Card Overlay — `TunerSheet`

Placed above main views in z-order:
1. `catcher` (`View`): `0, 0, 936, 600` (`GONE` when closed; intercepts outside taps to call `closeMenu()`).
2. `tunerSheet` (`TunerSheet extends FrameLayout`, `setWillNotDraw(false)`): `16, 12, 452, 576` (`GONE` when closed, draws `CardDrawable(22)` + header title + live frequency readout + divider).

All child coordinates below are **sheet-local** (`0..452`, `0..576`):

| Child / Canvas Element | Type | Sheet-Local `(x, y, w, h)` | Panel-Equiv `(x, y, w, h)` | Vertical Span (Local `y`) | Notes |
|---|---|---:|---:|---:|---|
| Title `"Tuner"` | `TunerSheet.onDraw` | `x=24`, base `52` | `x=40`, base `64` | cap `36..56` | `22 px BOLD`, `theme.ink` |
| `bandSeg` | `Seg("FM", "AM")` | `164, 20, 160, 48` | `180, 32, 160, 48` | `20..68` | `r = 24`. `16 px` gap to `doneBtn` |
| `doneBtn` | `Btn` `"Done"` | `340, 20, 88, 48` | `356, 32, 88, 48` | `20..68` | `r = 24`, `16 px BOLD`, `theme.fill` / `theme.ink`. `24 px` right inset |
| `stepDown` | `Btn` `"−0.1"` / `"−9"` | `24, 94, 88, 60` | `40, 106, 88, 60` | `94..154` | `r = 30`, `17 px BOLD`, `theme.fill` / `theme.ink`. `26 px` below header |
| Live Frequency | `TunerSheet.onDraw` | `cx=226`, base `128` | `cx=242`, base `140` | cap `103..131` | `34 px MEDIUM`, `theme.ink` (`"91.9 MHz"` / `"999 kHz"`) |
| Live Station Name | `TunerSheet.onDraw` | `cx=226`, base `150` | `cx=242`, base `162` | cap `139..153` | `14 px MEDIUM`, `theme.ink2`, fitted to `216 px` |
| `stepUp` | `Btn` `"+0.1"` / `"+9"` | `340, 94, 88, 60` | `356, 106, 88, 60` | `94..154` | `r = 30`, symmetric with `stepDown` |
| `dial` | `Dial` | `24, 168, 404, 104` | `40, 180, 404, 104` | `168..272` | `X0 = 16, X1 = 388` (inside `w = 404`). `14 px` below step row |
| Divider | `TunerSheet.onDraw` | `24, 288, 404, 1` | `40, 300, 404, 1` | `288..289` | `1 px` `theme.hairline` (`16 px` below dial, `15 px` above buttons) |
| `scanBtn` | `Btn` | `24, 304, 248, 60` | `40, 316, 248, 60` | `304..364` | `r = 18`, `17 px BOLD`. `"Scan & learn"` (FM) / `"Scan AM"` (AM) / `"Stop scan"` (active) |
| `namesBtn` | `Btn` | `284, 304, 144, 60` | `300, 316, 144, 60` | `304..364` | `r = 18`, `16 px BOLD`. `"RDS names"` / `"Stop"`. Dimmed (`alpha 0.45f`) when `viewAm` |
| `toggles` | `ToggleGroup` | `24, 380, 404, 168` | `40, 392, 404, 168` | `380..548` | `3 × 56 px` rows inside `surface2` card (`r = 18`). `28 px` bottom margin (`548..576`) |

**`ToggleGroup` internal geometry (`404 × 168`):**
- Row 0 (`y = 0..56`): `"Local stations only (LOC)"` → `actions.setLoc(!state.loc)`
- Row 1 (`y = 56..112`): `"Stereo reception"` → `actions.setStereo(!state.stereo)`
- Row 2 (`y = 112..168`): `"RDS info & names"` → `actions.setRds(!state.rds)`
- Row text: `17 px MEDIUM`, `theme.ink`, `x = 18`, vertically centered (`rowCenterY + dy`).
- Dividers: `1 px` `theme.hairline` at `y = 56` and `y = 112`, `x = 18..386`.
- Pill switch: right-aligned at `x = 336..386` (`w = 50, h = 28`, `r = 14`), centered vertically in each `56 px` row (`top = rowCenterY - 14`).
  - Track: `theme.accent` when ON, `theme.fillActive` when OFF.
  - Knob: white circle `r = 11` (`22 px` diameter), `cx = 372` (ON) or `cx = 350` (OFF).
- Tapping a toggle keeps `TunerSheet` open; tapping `scanBtn` or `namesBtn` calls `closeMenu()` so the user immediately watches progress in the Right Card banner.

### 3.3 Right Card — Stations Directory (`x = 482..920, y = 12..588`, axis `cx = 701`)

| View / Element | Type | Panel `(x, y, w, h)` | Vertical Span (`y`) | Notes & Verified Clearances |
|---|---|---:|---:|---|
| `filterSeg` | `Seg("All", "Favorites")` | `500, 28, 402, 52` | `28..80` | `r = 26`. `18 px` left/right insets inside Right Card |
| `banner` | `Banner` | `500, 92, 402, 56` | `92..148` | `r = 16`. `GONE` when `phase == PH_IDLE` |
| `cancelBtn` | `Btn` `"Cancel"` | `804, 98, 92, 44` | `98..142` | `r = 22`, `15 px BOLD`, `6 px` inset inside `banner` |
| `listClip` (idle) | `FrameLayout` (`clipChildren=true`) | `496, 94, 410, 480` | `94..574` | Wraps `BounceScrollView` → `listBox`. Fits **`6` full `76 px` rows** + `24 px` pad |
| `listClip` (banner) | `FrameLayout` | `496, 158, 410, 416` | `158..574` | `Ui.move` when banner toggles; `10 px` below `banner` |
| `Row` | `Row` inside `listBox` | `w = 410, h = 76` | `76 px` each | Active pill `4, 3, 406, 73` (`402 × 70, r = 16`) |
| `empty` | `EmptyView` | `496, 94, 410, 480` | `94..574` | Icon `y=112..168` (`56×56`), title `base=212`, sub `base=244/268` |
| `emptyCta` | `Btn` `"Scan stations"` | `581, 406, 240, 60` | `406..466` | `r = 30`, `18 px BOLD`, `theme.accent` fill, white text. Shown only when `!filterFav && empty` |

**`Row` internal geometry (`410 × 76`):**
- **Inactive background:** transparent (`0`); on press draws `theme.fill` rounded rect `(4, 3, 406, 73, r = 16)`. Bottom divider: `1 px` `theme.hairline` at `y = 75`, `x = 22..388` (suppressed when `active` or when the next row is `active`, or simply suppressed on `active` row).
- **Active background:** `Theme.over(theme.accentSoft, theme.surface)` rounded rect `(4, 3, 406, 73, r = 16)` — **no border stroke, no left bar**.
- **Text column (`x = 22..294`, max width `272 px`):**
  - Named: `title` (`21 px BOLD`, `-0.015f`, `theme.accent` if active else `theme.ink`) at `x = 22`, baseline `y = 33`; `sub` (`15 px MEDIUM`, `theme.ink2`) at `x = 22`, baseline `y = 55`.
  - Unnamed: `title` (frequency, `21 px BOLD`) at `x = 22`, baseline `y = 45`.
- **Equalizer (active only):** 3 bars (`EQ_BARS = {10, 18, 13}`, `w = 3.5f`, `gap = 3.5f`, `r = 1.75f`), `theme.accent`, `x = 310, 317, 324`, vertically centered around `y = 38`.
- **Favorite star zone (`x = 340..410`, `70 × 76` touch target):**  
  `onRowClick` treats `row.downX >= row.getWidth() - 70` as star toggle. Star drawn at `cx = 376, cy = 38, outerR = 12f`: filled `theme.amber` when favorited, `2.0 px` stroke `Theme.alpha(theme.ink3, 0.55f)` when unfavorited.
- **Long-press confirm (`confirm == true`):**  
  Fills `(4, 3, 406, 73, r = 16)` with `theme.surface2`; `"Remove station?"` (`20 px BOLD`, `theme.ink`, `x = 22, y = 33`), `"Tap elsewhere to keep"` (`14.5 px REGULAR`, `theme.ink2`, `x = 22, y = 55`); red pill `(290, 16, 394, 60, r = 22, theme.red)` with white `"Remove"` (`15 px BOLD`, `cx = 342, y = 43.5f`). Confirm tap zone: `row.downX >= row.getWidth() - 126`.

---

## 4. Contextual `SmartPill` State Machine (`panel y = 324..374`, `h = 50`)

Replaces both `SpotifyPill` and the permanent `FindMusicBar` with a single calm capsule centered at `cx = 242` (`minW = 204`, `maxW = 404`, `h = 50`, `r = 25`):

| Priority | Condition | Visual Style | Content | Tap / Long-Press |
|---:|---|---|---|---|
| 1 | `songFeedback != null` | Green capsule (`over(greenSoft, surface)`, `1.25 px greenBorder`, `4.5 px` `green` dot) | `"Opening Spotify…"` / `"Ask Android Auto…"` / `"Saved for Spotify"` (`16 px BOLD`, `ink`) | No-op (busy) |
| 2 | `previewFreq == 0 && spottedSong != null` | Green capsule (same as Priority 1) | `"Spotify · Artist – Title"` (`16 px BOLD`, `ink`, fitted to `maxW - overhead`) | Tap → `onSpotifyPillTap()` |
| 3 | `phase == PH_MUSIC` | Soft accent capsule (`over(accentSoft, surface)`, `1.25 px accent` stroke) | `ic_music` (`18 px`, `accent`) + `"Finding music… · Stop"` (`16 px BOLD`, `accent`) | Tap → `cancelSweep(true)` |
| 4 | `!viewAm && state.freq > 0 && !isAm(state.band, state.freq) && previewFreq == 0 && phase == PH_IDLE && spottedSong == null && fmDedupCount > 1 && MusicFinder.classify(rtInput, state.ps, stationLabel) != MUSIC` | Soft accent capsule (`over(accentSoft, surface)`, `1 px alpha(accent, 0.22f)` border) | `ic_music` (`18 px`, `accent`) + `"Skip to music"` (`16 px BOLD`, `accent`) + `ic_chevron_right` (`18 px`, `accent`) | Tap → `startFindMusic(true)` · Long-press → `startFindMusic(false)` |
| 5 | Otherwise (AM, untuned, scanning, `< 2` FM channels, or FM music playing with no parsed song yet) | `GONE` | *(Clean whitespace)* | — |

> **Zero-allocation detail:** Cache `private int fmDedupCount` inside `refreshList(...)` whenever FM stations are deduplicated (or compute once on store version change) so `refreshHero()` evaluates Priority 4 in `O(1)` without calling `MusicFinder.buildSearchOrder` or allocating lists.

---

## 5. Typography, Radii & `Theme` Color Token Matrix

### Typography Scale (`Ui.text(...)`)

| Role | Font & Size | Letter Spacing | Color Token |
|---|---|---:|---|
| Hero Station Name (Primary) | `Ui.BOLD`, `44 px` (`36 px` fallback if `> 404 px`) | `-0.025f` | `theme.ink` |
| Hero Unnamed Frequency (Primary) | `Ui.MEDIUM`, `64 px` | `-0.03f` | `theme.ink` |
| Hero Named Frequency / Unit | `Ui.MEDIUM`, `24 px` (or `22 px` unit) | `-0.01f` | `theme.ink2` |
| Hero RadioText | `Ui.REGULAR`, `17 px` | `0f` | `theme.ink2` |
| Signal Status (`FM · Strong`) | `Ui.BOLD`, `15 px` (`FM`/`AM`) + `Ui.MEDIUM`, `15 px` | `0f` | `ink2` + quality color (`green` / `amber` / `red` / `ink3`) |
| SmartPill Label | `Ui.BOLD`, `16 px` | `0f` | `theme.ink` (Spotify) / `theme.accent` (Music) |
| Segmented Control (`Seg`) | `Ui.BOLD`, `16.5 px` | `0f` | `theme.ink` (selected) / `theme.ink2` (unselected) |
| Station Row Name | `Ui.BOLD`, `21 px` | `-0.015f` | `theme.accent` (active) / `theme.ink` (inactive) |
| Station Row Frequency | `Ui.MEDIUM`, `15 px` | `0f` | `theme.ink2` |
| Tuner Sheet Title | `Ui.BOLD`, `22 px` | `-0.015f` | `theme.ink` |
| Tuner Sheet Live Freq | `Ui.MEDIUM`, `34 px` | `-0.02f` | `theme.ink` |
| Tuner Sheet Toggle Row | `Ui.MEDIUM`, `17 px` | `0f` | `theme.ink` |

### `Theme.DAY` / `Theme.NIGHT` Color Mapping

| Component | Token Expression | Day Resolved | Night Resolved |
|---|---|---|---|
| Canvas background | `theme.bg` | `#F2F2F7` | `#0A0B0E` |
| Cards & `TunerSheet` | `CardDrawable(22)` (`surface` + `hairline` + `specular`) | `#FFFFFF` | `#181A1F` |
| `Play / Pause` fill / pressed | `theme.accent` / `Ui.lerpColor(accent, 0xFF000000, .15f)` | `#007AFF` / `#0068D9` | `#0A84FF` / `#0970D9` |
| `Seek −/+`, `More`, `Done`, `Step ±` | `theme.fill` / `theme.fillActive`, glyph `theme.ink` | `#E8E8ED` / `#DCDCE2` | `#2C2E33` / `#3C3E43` |
| `StarButton` (favorited) | `Theme.over(Theme.alpha(theme.amber, .16f), theme.surface)` + `theme.amber` star | `#FFF4E0` + `#FF9500` | `#3D301C` + `#FF9F0A` |
| `Seg` track / active thumb | Track `theme.fill`; Thumb: Day `theme.surface` (`+ hairline`), Night `Theme.over(0x26FFFFFF, theme.surface)` | `#E8E8ED` / `#FFFFFF` | `#2C2E33` / `#3B3D42` |
| Active Station Row | `Theme.over(theme.accentSoft, theme.surface)` | `#E0EFFF` | `#162D48` |
| `SmartPill` (Spotify) | `Theme.over(theme.greenSoft, theme.surface)` + `theme.greenBorder` | `#E6F8EB` | `#1C3728` |
| `SmartPill` (Skip to music) | `Theme.over(theme.accentSoft, theme.surface)` + `Theme.alpha(theme.accent, .22f)` | `#E0EFFF` | `#162D48` |
| `Scan & learn` idle / active | Idle: `over(accentSoft, surface)` + `accent` text; Active: `theme.red` + `#FFFFFF` | `#E0EFFF` / `#FF3B30` | `#162D48` / `#FF453A` |
| `ToggleGroup` container | `theme.surface2` (`r = 18`) | `#F2F2F7` | `#111317` |
| Signal bars (4–3 / 2 / 1 / off) | `green` / `amber` / `red` / `alpha(ink3, 0.25f)` | `#34C759` / `#FF9500` / `#FF3B30` | `#30D158` / `#FF9F0A` / `#FF453A` |

---

## 6. Performance (60 fps) & Implementation Checklist for Hydrogen

1. **Zero allocations in `onDraw`:**
   - Pre-allocate all `Paint`, `TextPaint`, `RectF`, `Path`, and mutated `Drawable` instances in constructors.
   - Pre-compute `Ui.fit(...)` and `measureText(...)` inside `set(...)` / `onSizeChanged(...)` — including fixing `Banner.onDraw`, which currently calls `Ui.fit(text, tp, right - 16)` on every animated frame! Cache `fittedText` in `Banner.set(...)` and `Banner.onSizeChanged(...)`.
   - In `Hero.set(...)`, choose `nameLarge` (`44 px`) vs `nameCompact` (`36 px`) using two pre-allocated `TextPaint`s and cache the fitted string so `Hero.onDraw` only issues `drawText` calls.
   - In `SignalStatusView`, cache the two strings (`bandLabel` = `"FM"`/`"AM"`, `qualityLabel` = `" · Strong"` etc.) in `set(...)` so `onDraw` never concatenates strings.
2. **Smooth transitions without overdraw:**
   - `TunerSheet` open: `alpha 0→1`, `translationY 12→0`, `180 ms`, `Ui.OUT`, `.withLayer()`. Close (`closeMenu()`): cancel anim, `setVisibility(GONE)`, hide `catcher`.
   - Keep `listClip` + `BounceScrollView` + `listBox` with `setClipChildren(true)` and `setClipToPadding(true)` to guarantee zero overflow during overscroll bounce.
3. **Preserve 100% of existing public/package-private API & behaviors:**
   - Keep constructor `RadioPanelView(Context, Actions)`, `Actions`, `setPlaying(boolean)`, `closeMenu()`, `update(RadioController.State)`, `applyTheme(Theme)`, `isAm`, `formatFreq`, `dialPercent`, and `MusicFinder` intact so no callers or unit tests break.
   - Keep deduplication (`RadioStationStore.deduplicateByQuality`, `isSameChannel`, `toggleChannelFavorite`, `removeChannel`), `SignalMeter` hysteresis + settled quality recording (`maybeScheduleQualityRecord` / `commitSignalQuality`), auto-unpause on row tap (`if (!playing) actions.togglePlay()`), `SongSpotter` 5-minute memory + tap feedback, and `PH_AMS → PH_NAMES` unified scan.
   - Update auto-scroll calculation in `refreshList` for `ROW_H = 76` (`Math.max(0, activeIndex * ROW_H - 2 * ROW_H)`).
   - Remove unused dead fields (`bank` view, `FindMusicBar` class, old `Menu` class, `Hero` micro-captions).
4. **Verification on Head Unit (`192.168.1.143:5555`):**
   - Test both `Theme.DAY` and `Theme.NIGHT`.
   - Verify 6 states: (a) named FM station with spotted Spotify song, (b) named FM station on talk/ads showing `"♪ Skip to music ›"`, (c) unnamed FM frequency (`64 px` hero), (d) `TunerSheet` open (drag dial + `−0.1/+0.1` + `FM|AM` + toggles), (e) active scan banner + `listClip` bounce scroll, (f) empty Favorites & empty All CTA.
   - Confirm smooth 60 fps scroll and sheet fade, then reset debug overrides and leave `HomeActivity` in foreground.
