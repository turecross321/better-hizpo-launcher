# "Play this song on Spotify" from Radio (design + feasibility)

Written 2026-12-10. Research only: no file in `launcher/` was touched, no adb, no gradle, no git.
Evidence tags: **[local]** read in this repo / `dump/`, **[web]** known public behaviour, **[unverified]** from memory or
inference, needs a test on the unit or a phone. Related: `docs/zlink.md`, `docs/nav-integration-research.md` (§1.3 key 1500, §2.5
phone companion), `docs/universal-search.md` (§1.4 voice, §1.5 companion).

## 0. Verdict

1. **Detection from RDS RadioText is cheap and good enough; do it first.** `RadioController` already delivers a confirmed
   (2 identical reads) `state.rt`. A small pure-Java `SongSpotter` (rules + per-station memory, precision over recall) turns it into
   `{artist, title, confidence}`. Audio recognition is a later, optional, phone-side fallback.
2. **The only mechanism that makes the song play *inside Android Auto* without internet on the unit is a phone companion** that the launcher
   talks to over the unit's own hotspot (the same link planned in `universal-search.md` §1.5 and `nav-integration-research.md` §2.5; build it once,
   reuse for navigation destinations and hazard packs). The phone runs `playFromSearch` on its own Spotify session; AA shows it and the
   launcher sees it arrive on port 1555 (type 5 metadata) = a free **delivery acknowledgement**.
3. **Zero-setup fallback is two parts:** a *Save song* list (offline queue, works from day one) and the Z-Link voice key `1500` with an on-screen
   "Say: Play X by Y on Spotify" prompt (needs one live test).
4. **Spotify Web API and native Spotify on the unit are not worth building**: both need internet on the unit, which it does not have during AA.
5. **Ship order:** SongSpotter + Save list + pill (phase 1, no phone needed) -> voice-key assist (phase 2) -> phone companion (phase 3) ->
   phone-side audio ID (phase 4).

## 1. Song identification

### 1.1 What the unit hands us today [local]

* The tuner is the vendor `com.nwd.radio.service`; RT reaches the launcher as one finished `String` in callback 13 (`notifyRtMessage`).
  The service builds it from the MCU frame in `RadioProtocalUtil.responseRadioRtMessage`: trims it, and publishes `""` if the frame is all
  `0x00`/`0xFF` (`dump/src/can/.../RadioProtocalUtil.java`). **No RT+ (RadioText Plus) tags are exposed** (grep of the vendor source finds none),
  so the structured `ITEM.TITLE`/`ITEM.ARTIST` fields that German/Dutch stations broadcast are not available. Free text only.
* Decoding is `getString()`: first byte is a charset flag (1 UTF-16LE, 2 UTF-16BE, 3 UTF-8), else a charset by the **unit's locale** (cs/pl/hu
  ISO-8859-2, ru 8859-5, de cp850, zh GBK, ...), else the default ISO-8859-1 **[local]**. Real RDS uses its own G0 table, so non-ASCII letters
  (Finnish ä/ö/å) may arrive as wrong glyphs or C1 control characters **[unverified: needs a capture on a Finnish station]**.
* `RadioController.cleanText()` then does `replaceAll("[^\\x20-\\x7E]", "")`, **deleting every non-ASCII character** from `rt` (and `ps`).
  "Älä jätä" becomes "l jt", "Yö" becomes "Y". `validRt()` also counts only ASCII alnum. For song search that is a real bug: Finnish
  titles/artists (e.g. "Yö", "Älä", "Ääni") would be searched with letters missing.
  **Required change:** keep a second, raw copy (`State.rtRaw`: strip only control chars, keep letters) for the spotter and the Spotify query. Do
  not widen `State.rt` (display behaviour and `equals` stay as they are).
* `NowPlaying.read()` already splits `rt` on the ASCII `" - "` into title/artist for the Home media card, and always treats the right side as the
  title. Hard-coded order, no filtering. The spotter replaces this (one source of truth for card, radio page and pill).
* **First task before any parser: a capture.** Debug-only logger, one line per *confirmed* RT: `ts, band, freq, ps, rt.codePoints()`; leave it on
  for a week of normal driving (tuner is used every drive). That gives `docs/rt-corpus.tsv` for tests and for tuning the rule list below.
  Without it, every pattern below is a hypothesis.

### 1.2 RT formats seen in Europe (generic; Finnish specifics are **[unverified]** until the corpus exists)

RT is max 64 chars, edited by hand or by playout software, so formats are per station, not per country. Typical shapes:

| Shape | Example | Notes |
|---|---|---|
| `Artist - Title` | `Chisu - Kaikki mitä sanoit` | by far the most common; separators `-`, `–`, `—`, ` / `, ` | ` |
| `Title - Artist` | `Kaikki mitä sanoit - Chisu` | some stations flip it; **not detectable from one string** |
| Labelled prefix | `NOW: Artist - Title`, `Nyt soi: ...`, `Soi nyt ...`, `Jetzt: ...`, `Nu: ...` | strong song signal; strip the label |
| Labelled pair | `Artist: X Title: Y`, `Artisti: X Biisi: Y` | highest confidence, order explicit |
| Title first with word | `Title by Artist`, `Title von/av Artist` | rare, and "by" also appears in slogans |
| Decorated | `* Artist - Title *`, `♪ ...`, `Artist - Title (Radio Edit)`, `... feat. X` | strip decoration; suffixes `(Radio Edit)`, `- Remastered 2011` hurt search |
| Not a song | station slogan, web address, SMS/phone short code, competition, ad, news/traffic headline, programme name | must be rejected |

**Key simplification: the order does not matter for playing.** Spotify search is a free-text match; `"Chisu Kaikki mitä sanoit"` and the reverse
both find the track. So the query is built as `"<left> <right>"` as heard; the order only matters for *display* ("Artist · Title"), where a
wrong guess is cosmetic. Learn the order per station from feedback (§1.4) and from Spotify's reply (§2.2 ack).

### 1.3 `SongSpotter` rules (pure Java, no Android types, JVM unit tests, runs on the callback thread, trivial cost)

```
input : rtRaw, ps, freq, band, stationProfile            output: Song{artist,title,order,confidence} or null
0. AM, or rds off, or rt empty                 -> null
1. normalize: NFC, strip control chars, collapse spaces, strip decoration (♪ * « » " ' [ ]), trim
2. HARD REJECT (any hit -> null), checked on the normalized string:
   - URL / domain / e-mail / @handle / #tag          (www., .fi .com .net .org .eu, http)
   - 5+ digits in a row or a phone/short-code shape   (+358 ..., 0600 ..., "16xxx"), keywords: puh, tel, sms, tekstiviesti, whatsapp, soita, viesti
   - ad / slogan / programme words (per language list, editable): kuuntele, mainos, uutiset, liikenne, sää, kilpailu, arvonta, studio,
     news, traffic, weather, win, competition, advert, ...
   - either half equals or contains the station name (ps, normalized) or a learned slogan for this station
   - a half shorter than 2 chars, longer than 60, no letter, or > 50% digits/punctuation
   - 4+ separators (a list of promos), or a 60+ char string with no separator at all
3. PARSE, first match wins:
   a. labelled pair (Artist:/Artisti:/Esittäjä: ... Title:/Biisi:/Kappale:)                      base 0.95, order explicit
   b. optional label prefix (NOW:, Nyt soi:, ...) stripped, then split on the first of " - ", " – ", " — ", " / ", " | "
      (3+ parts: extra tail parts are edit/version markers or part of the title; strip known markers, join the rest into the title)   base 0.70 (+0.15 with label)
   c. "Title by Artist" / "von" / "av" only together with a label prefix                                                             base 0.60
4. adjust: +0.10 if this station's profile says "songs look like this" (>= 3 earlier hits, §1.4); -0.20 if the same RT was already seen 3+ times
   on this station in 30 min while no other song-shaped RT arrived (slogan loop); -0.15 if one half is a single short word and the other is long
5. strip search noise from both halves: "(Radio Edit)", "[...]", "- Remastered ...", "- Single Version", keep "feat." in the artist half
6. confidence >= 0.70 -> Song, else null (no pill, plain RT as today)
```

Rules that mirror `AGENTS.md`'s "draw nothing when ambiguous": **false negatives are fine, a pill on a slogan is not.** The cost of a false positive is
"plays the wrong song", so keep the threshold high and make correction one tap.

**Song memory (TTL).** Stations alternate RT between the current song and slogans. Keep the last accepted song for 5 minutes (or until the
station changes) and show it as "Last: Artist - Title" when the RT has switched to something else, so the pill does not flicker off while
the song is still playing. The tuner's own "2 identical reads" rule already adds ~1 RT cycle of latency; do not add more.

### 1.4 Per-station memory (in `RadioStationStore`, keyed like the stations are)

`StationProfile { order: ARTIST_FIRST | TITLE_FIRST | UNKNOWN, neverSongs: bool, slogans: LRU[8], songHits: int }`.

* `order` is learned (a) from Spotify's reply: after a play the AA metadata (type 5) comes back with the real title/artist; if
  `artist` equals the left half -> ARTIST_FIRST, if the right half -> TITLE_FIRST (also fixes the display for next time), (b) from a user
  tap on a small "swap" control in the long-press menu on the RT line.
* `neverSongs`: long-press the RT line -> "This station doesn't show songs" (mutes the pill for the station).
* Long-press -> "This is a song" forces the current RT through as a song once (and counts as a hit for the profile). That is the whole manual
  feedback loop; no typing.

### 1.5 When there is no RT, or the song is somewhere else (audio recognition)

| Option | Where it runs | Needs internet | Notes | Verdict |
|---|---|---|---|---|
| **AudD** (HTTP, send ~10 s of audio or a fingerprint) | cloud | yes | paid, simple API, music + radio use cases [web] | cheapest to prototype |
| **ACRCloud** (client SDK makes a small fingerprint, upload is a few KB) | cloud | yes | commercial, trial/free tier limited [web] | best for bad audio + small uploads |
| **Shazam** (ShazamKit SDK, or unofficial wrappers) | cloud | yes | no public key for individuals; ShazamKit wants an Apple developer setup [web, unverified for this use] | skip |
| **Assistant "what song is this?"** via key `1500` | phone | phone has data | uses the *phone's* mic, answer is spoken, nothing returns to the launcher | works with zero code, not integrable |
| Local fingerprinting on the unit | unit | no | needs a reference catalog of the whole world | infeasible |

Constraints that decide it:
* **The unit is offline during wireless AA** (its own hotspot has no uplink, `docs/zlink.md`). So the cloud call cannot be made *from the unit*,
  except at home on Wi-Fi.
* **The unit mic is poor and the radio audio is not capturable internally.** `MusicVisualizerAudio`'s own header says FM radio, Bluetooth DSP and
  Z-Link audio bypass AudioFlinger **[local]**, so `Visualizer`/`AudioRecord` on the mixer would see silence for FM. The only capture is the cabin mic
  (`RECORD_AUDIO` is already declared) through the speakers: noisy, with the car's own audio fed back. Usable for fingerprinting services built for
  ambient audio (ACRCloud, Shazam), not for anything else.
* Privacy: audio or fingerprints leave the car to a third party. Opt-in, explicit button press, never continuous listening.

**Recommended shape:** a "Listen" button (phase 4) that records ~10 s on the **phone companion** (the phone has data and a better mic position) and
runs ACRCloud/AudD there; the result `{artist,title}` is played immediately on Spotify. Optional "identify later": the unit stores the 10 s clip
(16 kHz mono 16-bit is about 320 KB) with station and time and uploads it when it gets internet at home, filling in the saved-song entry. Not built
in phase 1-3.

## 2. How to actually start the song on Spotify

Facts that shape everything [local/web]:
* **Spotify is not installed on the unit.** It appears only in the vendor "small window" allow-list (`nwd_smallwindowlist` in
  `dump/device/settings.txt`), not in `dumpsys_package.txt`. The music in AA is **Spotify running on the phone**, shown through AA; the launcher
  only sees its metadata on port 1555 (type 4 state, type 5 song/artist/art, `docs/zlink.md`).
* **No AA message carries a search or play request** (`nav-integration-research.md` §1.1). The launcher cannot tell the phone "play X" through Z-Link.
* Wireless AA runs on the **unit's hotspot**; the unit has no uplink while it is up. The phone is a client of that network.

### 2.1 Comparison

| | Mechanism | Plays in AA? | Internet on unit? | Setup | Effort | Reliability | Verdict |
|---|---|---|---|---|---|---|---|
| a | **Native Spotify on the unit**, `MEDIA_PLAY_FROM_SEARCH` | no (plays on the unit, not the phone) | **yes** | install + login | tiny | needs internet the unit lacks | only when *not* in AA and online; skip |
| b | **Phone companion over the hotspot**: launcher sends `play`, phone runs `playFromSearch` | **yes, seamless** | no (phone uses mobile data) | install one app, grant 2 permissions | ~2-3 days both sides | high once bound to the right Wi-Fi network | **best** |
| c | **Spotify Web API** (`GET /v1/search`, `PUT /v1/me/player/play`) | yes (targets the phone's device) | **yes** (or phone-side) | developer app + OAuth + Premium | 2-3 days + token upkeep | rate/tier rules changed recently [web, re-check] | only phone-side, optional, for exact track URIs |
| d | **Z-Link voice key `1500`** + on-screen "Say: ..." prompt | yes (Assistant on the phone) | no | none | ~0.5 day | speech recognition of Finnish titles is hit-and-miss | **zero-setup fallback** |
| e | **Save list** (no playback) | n/a | no | none | ~1 day | trivial | **ship first** |

### 2.2 (b) Phone companion: protocol and phone side

**Link.** The phone is a client of the unit's AP, so the **phone connects out** to the unit; the unit never has to find the phone.
* Unit side: one `ServerSocket` bound to the AP interface only, started while `zj.phonelink.type` is `auto_*` (`CarSource` already knows this),
  newline-delimited JSON, **shared with nav destinations and hazard packs** (one "Phone Link", not three).
* Phone side: a foreground service (low-importance notification) that, while connected to the unit's Wi-Fi, opens the socket to the **gateway IP**
  (`LinkProperties` default route of that `Network`; the unit's AP address is not known yet **[unverified]**) and keeps it open, reconnecting
  with backoff.
* **Phone gotcha:** wireless AA connects the phone to the unit's Wi-Fi as a *local-only, no-internet* network. Android sends app traffic over mobile
  data by default, so the companion must **bind its socket to that Wi-Fi `Network`** (`ConnectivityManager.requestNetwork`/`registerNetworkCallback`
  with `TRANSPORT_WIFI`, then `network.getSocketFactory()` or `network.bindSocket`) **[unverified, this is the standard pattern; confirm with the
  30-minute `nc` test already proposed in `nav-integration-research.md` §2.5]**. Same pattern is why the phone keeps its data for Spotify.
* Auth: pairing once at home (launcher shows a 6-digit code, phone enters it, both derive a key); every message carries an HMAC. Without it any
  device on the hotspot could make the car play songs. The unit also drops the link when the AA link drops.

**Messages (v1):**
```
phone -> unit  {"t":"hello","v":1,"dev":"Pixel 7","caps":["play","nav"],"spotify":true,"mac":"..."}
unit  -> phone {"t":"play","id":"<uuid>","target":"spotify","query":"Chisu Kaikki mitä sanoit","artist":"Chisu","title":"Kaikki mitä sanoit","mac":"..."}
phone -> unit  {"t":"ack","id":"<uuid>","ok":true|false,"how":"session|intent","err":"no_spotify|no_session|timeout"}
```
`target` can later be `ytmusic` or `any` (same Android intent, different package): one extra string.

**On the phone, in order of preference:**
1. **`MediaController` of the running Spotify session**: `MediaSessionManager.getActiveSessions(<companion's NotificationListenerService>)` -> the
   `com.spotify.music` controller -> `getTransportControls().playFromSearch(query, extras)`. Works in the background, no activity launch, no
   background-start restrictions; needs the companion to be enabled as a notification listener (one-time grant) and Spotify to have a live session
   (true whenever AA has been playing it; may be missing if Spotify was swiped away) **[web/unverified: Spotify's handling of `playFromSearch`]**.
   `extras`: `MediaStore.EXTRA_MEDIA_FOCUS = MediaStore.Audio.Media.ENTRY_CONTENT_TYPE`, `EXTRA_MEDIA_TITLE`, `EXTRA_MEDIA_ARTIST`; the query alone
   uses the unstructured focus `"vnd.android.cursor.item/*"`. When the order is unknown, send the query only (order-agnostic).
2. **Intent** `android.media.action.MEDIA_PLAY_FROM_SEARCH`, package `com.spotify.music`, extras `SearchManager.QUERY` + the focus extras above.
   Android 10+ blocks background activity starts, so the companion needs "Display over other apps" (`SYSTEM_ALERT_WINDOW`) or must be started
   from a notification action **[web]**. Also wakes Spotify when it has no session. Acceptable as step 2 because it is only needed when step 1 finds no session.
3. Report `ok:false` and let the launcher keep the song in the Save list.

**Caveats [unverified until tried on the real phone]:** a Spotify *Free* account cannot choose an on-demand track on mobile (it plays a shuffled
mix around the search); the user's plan decides how good "plays this exact song" is. Spotify's own `spotify:search:<q>` deep link only shows results, it does not play.

**Acknowledgement without a back-channel.** The launcher already receives MediaPlaybackStatus/Metadata from the phone (`NavFeed.ZlinkMedia`).
After sending, it watches for `state == 2 (playing)` and a title/artist that **fuzzy-matches the query** (normalized, case-folded,
contains both words of the title) within 8 s -> pill turns "Playing on Spotify ✓". The companion `ack` is only a faster hint and an error
reason. A non-matching song that starts playing is still "playing", but the pill says "Playing: <what Spotify chose>".

**Audio hand-over.** The unit's radio and AA audio are different sources. When the ack says playing, call `radio.pauseAudio()`
(`ACTION_REQUEST_CHANGE_SOURCE`, source 0 [local, `RadioController`]) so the tuner does not fight AA audio. Do **not** pause before the ack: if the
phone fails, the driver is left in silence. Whether Z-Link switches the unit to the AA audio on its own when the phone starts playing
(`MAIN_AUDIO_START`, `docs/zlink.md`) is **[unverified]**: first live test.

### 2.3 (d) Voice key fallback (no companion)

`ZLink.sendMediaKey(ctx, 1500)` triggers the phone's voice assistant while the link is `auto*` **[local: `nav-integration-research.md` §1.3; never
run live yet]**. It cannot carry text, so the UI helps the driver say it: tap "Play on Spotify" -> panel shows
**"Say: Play Kaikki mitä sanoit by Chisu on Spotify"** and sends `1500`; `SIRI_ON/OFF` broadcasts (`zlink.md`) give "listening" / "done" feedback. Recognition of
Finnish titles by the Assistant is the weak point, and it needs the AA screen and the voice session to be free. Test with the recovery script
from `docs/zlink.md` scheduled first, as in `universal-search.md` §1.4.

### 2.4 (a) and (c), why not first

* **(a)** Only meaningful with the phone link down and internet up (home Wi-Fi). `MEDIA_PLAY_FROM_SEARCH` to `com.spotify.music` would play *on the
  unit's* speakers through a Spotify the user must install and log into. If wanted later it is one `resolveActivity` check and one intent; gate it on
  "no AA link and `NET_CAPABILITY_VALIDATED`", otherwise hide it.
* **(c)** Useful for one thing the intent path cannot do: resolve an **exact track URI** and `add to queue` / `add to playlist`. Run it **on the phone** (it
  has data and the token), never on the unit. Spotify has been tightening developer-mode apps (user caps, Premium requirement, endpoint limits) **[web,
  re-check before relying on it]**. Treat as a phase-4 extra ("add all saved songs to a playlist").

## 3. Car UI

Screen is 936 x 600 dp-ish (1 px = 1 dp, `universal-search.md`), touch only, driving: **one tap, no dialogs, no typing, nothing that moves unexpectedly**.

### 3.1 Radio page (`RadioPanelView` hero card)

Current hero: station name (y 118), frequency (224), RT lines (y 262 and 286), dial starts at y 322. When the spotter returns a `Song`:

```
 ┌──────────────── hero card ────────────────┐
 │ Radio Nova            98.5 MHz            │
 │      ♪  Chisu · Kaikki mitä sanoit        │   <- RT collapses to ONE line at y 262
 │  [ ● Play on Spotify ]  [ ☆ Save ]        │   <- pill row at about y 274-318, 48-52 px high
 └────────────────────────────────────────────┘
```
* Green pill `#1DB954` text "Play on Spotify" (text only, no copied Spotify logo; follow the brand rules if the logo is ever used), 52 px
  high, about 250 px wide; "Save" is a 52 px square with a bookmark icon. Exact y must be measured on the unit (the RT line 2 and the dial
  header are only about 36 px apart), the hero draws everything in one `onDraw`, so the pill row is two real `Btn`s placed over it with `Ui.place`, shown
  only while a song is valid.
* Appears with a 150 ms fade when the spotter yields a Song, fades out when the RT stops being a song **after the 5 min memory** (§1.3).
* AM and stations with `neverSongs` never show it.
* Long-press on the RT line: small menu `Swap artist/title`, `This is not a song`, `This is a song` (§1.4). No typing.

States of the pill (one view, text changes):

| State | Text | Next |
|---|---|---|
| idle | Play on Spotify | tap |
| no phone link | Save for later (turns the pill into "Saved ✓ · 3 in list") | nothing plays, nothing is queued to auto-play |
| sending | Sending to phone… | ack or 8 s timeout |
| ok | Playing on Spotify ✓ | 4 s then back to idle |
| failed | Couldn't start · Saved | the song is in the list |
| voice fallback | Say: "Play <title> by <artist> on Spotify" | 10 s |

### 3.2 Home media card

When the card's source is the radio (`com.nwd.radio`, from `NowPlaying.read()`), show a small round "▶ Spotify" button beside the title/artist if
the same `Song` is valid. Same action, same states, no extra row. `NowPlaying.read()` must use the spotter's result for title/artist instead of its own `" - "` split, so
card, panel and pill never disagree.

### 3.3 Saved songs (the offline queue)

* `SongStore`: `saved_songs.json` in the launcher's files dir (same pattern as `RadioStationStore`), entries
  `{id, artist, title, raw, stationPs, freq, tsMs, status: saved|sent|played, uri?}`, de-duplicated, capped at 200 / 90 days, never uploaded.
* **Save never plays anything by itself.** An old request that fires minutes later in a different context is worse than no feature. When the phone link
  comes up and the list is non-empty, show a quiet chip **"3 saved songs"** (radio page and media card); tapping opens the list.
* List screen (reuse the station-directory row style): each row `Artist - Title · Station · time ago`, **tap = play on Spotify**,
  swipe/long-press = delete. "Play all" is not offered (driver distraction, wrong music at the wrong time).
* Later (phase 4, phone-side Web API): "Add all saved to a Spotify playlist" when the phone has data, and clear the list.
* Offline-first holds: Save, list, and detection need nothing but the tuner. Only *playing* needs the phone.

## 4. Implementation sketch (for the planning agent; nothing here has been built)

| Piece | Where | Notes |
|---|---|---|
| `SongSpotter` + `Song` | new class, no Android deps | rules in §1.3, JVM tests on `docs/rt-corpus.tsv` (target: 0 false pills on non-song lines, report recall) |
| `RadioController` | keep `rtRaw`, expose it in `State` (not in `equals`) | `cleanText` stays for `ps`/`rt` display; spotter reads `rtRaw` |
| `StationProfile` | `RadioStationStore` | order, neverSongs, slogans, hits |
| `SongStore` | new | JSON file, see §3.3 |
| `SpotifyAction` | new | state machine from §3.1; picks phone link (b) -> voice (d) -> save (e) |
| `PhoneLink` server | new, shared with universal-search §1.5 | AP-bound `ServerSocket`, HMAC, only while link is `auto_*` |
| `NowPlaying` | use spotter result | removes the local `" - "` split |
| `RadioPanelView` hero + home card | two `Btn`s | measure layout on the device |
| Phone companion app | separate project | foreground service, bound Wi-Fi socket, notification-listener `MediaController`, intent fallback |

Threading/fps (AGENTS.md): the spotter parses a <= 64 char string on the tuner callback thread (one pass, no allocation worth mentioning); the UI only toggles
two `Btn` views and fades alpha. No GL work, no new shader. The server socket lives on its own thread.

## 5. Risks and open questions

* **RT charset on this unit** (§1.1): until a capture exists, Finnish letters may be wrong *before* our `cleanText` ever sees them.
* **Spotify's behaviour** for `playFromSearch` (session vs intent), Free vs Premium, and when the phone screen is locked under AA: all **[unverified]**, one afternoon with the real phone.
* **Audio switching on the unit** when the phone starts playing while the radio is the active source (§2.2).
* **AP gateway IP and inbound reachability** (the same open question as `nav-integration-research.md` §2.5); the 30-minute connectivity test covers both features.
* **Wrong song risk** is accepted and visible: the pill says what will be searched, the ack says what actually plays, one-tap Save/long-press fixes learning.
* **Privacy:** no audio leaves the car unless the user taps Listen (phase 4); the saved list is local; Spotify queries contain only the song text.

## 6. Plan

| Phase | What | Needs | Value |
|---|---|---|---|
| 0 | RT capture logger -> `rt-corpus.tsv`; log raw code points | one week of driving | decides every rule |
| 1 | `SongSpotter` + `StationProfile` + Save list + pill (Save only when there is no link) + home-card button | nothing | useful immediately, offline |
| 2 | `1500` voice assist with "Say: ..." prompt | phone + recovery script, one live test | no companion app |
| 3 | Phone Link server + companion (`play`/`ack`, notification-listener session, intent fallback); acknowledgement by watching port 1555 | phone, 30-min network test first | the real feature: one tap, plays in AA |
| 4 | Listen button (phone-side ACRCloud/AudD), "add saved to playlist" (phone-side Web API), identify-later clips | companion | covers stations without RT |

**Best path forward:** phases 0 and 1 first (they are pure launcher work, need no phone and make the Save list useful on day one), then build the **phone
companion (phase 3) as the shared "Phone Link"** for songs, navigation destinations (`universal-search.md` §1.5) and hazard packs
(`nav-integration-research.md` §2.5); try the voice key (phase 2) opportunistically in the same phone session. Do not build Spotify-on-the-unit or a Web API client on the unit.
