# Navigation data integration research (Z-Link / native nav apps / hazard overlay)

Written 2026-12-10. Research only: no file in `launcher/` was touched, no adb, no gradle, no git. Evidence tags used below:
**[local]** read in this repo / dump, **[disasm]** from `dump/zlink/libzjL10001.so.orig` (strings + ARM disassembly of the callers of
`zlink_MetaData_send`), **[web]** checked on the web today, **[unverified]** from memory or inference, needs a test on the unit/phone.

## 0. Key takeaways

1. **Port 1555 can carry 11 packet types; `NavFeed` decodes 5 of them.** The complete list is in section 1. Nothing on it is lane guidance,
   speed limit, camera, hazard, closure or trip ETA for Android Auto. AA stays maneuver-only (confirms `docs/navigation-map.md`).
2. **`NavFeed` does drop two things Z-Link already sends:** `time_to_turn_seconds` (distance event, field 2) and the whole PhoneStatus
   packet (type 1: call state, caller name/number/thumbnail, signal strength). Everything else it ignores is either always empty
   (maneuver image, Z-Link asks for ENUM) or CarPlay-only (types 6-10).
3. **The premise "Maps/Waze post rich `Notification.extras`" is mostly wrong [web].** Google Maps' navigation notification is a custom
   `RemoteViews` (`android.title/text/subText` come back null, `android.contains.customView=true`); the text and arrow live inside the
   remote layout. A parser exists (`3v1n0/GMapsParser`, Kotlin) and does it via `NotificationListenerService`, but it is layout-version
   fragile. I found **no evidence** that Waze exposes anything useful via notifications, and **no evidence that hazard/camera alerts
   are notifications** for either app; treat that as unsupported until a capture on the unit shows otherwise.
4. **The cached tiles cannot give speed limits or cameras [local].** I decoded all 40 tiles in `dump/maptiles`: `transportation` has no
   `maxspeed`; `poi` has no `speed_camera` and no `traffic_signals`. What they do have: `*_construction` road classes (about 200 features),
   `access=no` (510), and `gate`/`lift_gate`/`bollard` POIs. So a speed-limit/camera layer needs a **second offline data pack** (section 4).
5. **The unit has Google Maps 11.118.0102, GMS 25.43.34 and the Play Store installed, and Google Maps is the configured navigation app**
   (`navigation_packagename=com.google.android.apps.maps`) [local: `dump/device/dumpsys_package.txt`, `settings.txt`]. Native Maps
   navigation on the unit is therefore real, but only offline (downloaded areas + the unit's GPS) because the unit has no internet in the car.
6. **Best value / lowest risk first:** speed-limit pill + speed-camera alert from an offline OSM pack (no GL work for the pill, one small
   transparent mesh for pins), then closures from the data we already cache, then native Maps/OsmAnd as a fallback source. Details in section 6.

## 1. What Z-Link / Android Auto exposes

### 1.1 Port 1555 (`Metadata_loop`) packet types [disasm]

Every call of `zlink_MetaData_send` (0xa00b0), with the type in `r0`, found by disassembling the library:

| Type | Sent from (handler) | Content | Source link | `NavFeed` |
|---|---|---|---|---|
| 1 | `PhoneStatus_handle` | AA `PhoneStatus`: `calls[]` {phone_state, call_duration_seconds, caller_number, caller_id, caller_number_type, caller_thumbnail}, `signal_strength` | AA | **ignored** |
| 2 | `NavigationNextTurnEvent_handle` | road name, turn_side, event, image, turn_number, turn_angle | AA | decoded |
| 3 | `NavigationNextTurnDistanceEvent_handle` | distance_meters, **time_to_turn_seconds**, display_distance_e3, display_distance_unit | AA | meters/e3/unit decoded, **seconds ignored** |
| 4 | `MediaPlaybackStatus_handle` | state, media_source, playback_seconds, **shuffle, repeat, repeat_one** | AA | state/source/position; **flags ignored** |
| 5 | `MediaPlaybackMetadata_handle` | song, artist, **album**, album_art, **playlist**, duration_seconds, **rating** | AA | song, artist, art, duration; **album/playlist/rating ignored** |
| 6 | `parse_CallStateUpdates_packet` | iAP2 call state | CarPlay | ignored |
| 7 | `parse_CommunicationsUpdates_packet` | iAP2 signal, carrier, mute, voicemail count, call-control availability | CarPlay | ignored |
| 8 | `parse_RouteGuidanceUpdate_packet` | iAP2: state, maneuver state, CurrentRoadName, **DestinationName, EstimatedTimeOfArrival, TimeRemainingToDestination, DistanceRemaining (+display string/units), DistanceToNextManeuver (+display)**, maneuver count | CarPlay | ignored |
| 9 | `parse_RouteGuidanceManeuverUpdate_packet` | iAP2: ManeuverDescription, ManeuverType, **AfterManeuverRoadName**, DistanceBetweenManeuver, DrivingSide, JunctionType (JunctionElementAngle/ExitAngle are `TODO` in Z-Link's log) | CarPlay | ignored |
| 10 | `parse_NowPlayingUpdate_packet` | iAP2 media item title/album/rating/duration | CarPlay | ignored |
| 32 | `navi_status_handle` | NaviStatus active/inactive/unavailable | AA | decoded |

Field names above are from the protobuf descriptors' strings; the field numbers `NavFeed` uses (1-6 for turn, 1/3/4 for distance, media 1-4/6)
agree with the declaration order. For the unused fields I infer numbers from that order only [unverified until a hexdump of a live packet].

Conclusions:
* **There is no lane, speed-limit, camera, hazard, closure or search message anywhere in the library** (no `.pb-c.c` for any of them).
  Re-confirmed here, same as `navigation-map.md`.
* **Total trip ETA / remaining distance / destination name do not exist for Android Auto**, only the next maneuver and its distance/time. They
  exist only on the CarPlay path (types 8/9). `rw.zlink.disable.features=hice` on this unit [local: `getprop.txt`] and the phone is Android
  (`BC8-Android`), so this is unreachable today. If an iPhone is ever used, types 8/9 are the richest feed available (ETA, remaining
  distance, destination, junction type) and cost one more decoder in `NavFeed`.
* `NavigationNextTurnEvent.image` is decoded but `iconPng` is always null: Z-Link asks for `InstrumentClusterType.ENUM` (the other value
  is `IMAGE`). `NavigationStatusService` also carries `minimum_interval_ms` and `image_options` (width/height/colour depth)
  [disasm strings]. **Lead [unverified]:** patching the service-discovery config to request IMAGE would make Google Maps send the
  maneuver bitmap (lane arrows in some cases). Not worth it: we already render our own maneuver icon from the enum.

### 1.2 What never reaches port 1555 but Z-Link knows

| Signal | Where it surfaces | Notes |
|---|---|---|
| `VoiceSessionNotification` (VOICE_SESSION_START/END) | `AA_control_cmd_handle: AA_VOICE_SESSION_NOTIFICATION`, no `MetaData_send` | Java side re-emits it as the `com.zjinnova.zlink` broadcast `status=SIRI_ON/OFF` (documented in `zlink.md`). Use that for a "assistant listening" indicator. |
| `AA_NAVI_FOCUS_REQUEST_NOTIFICATION` | log only | The phone asking for navigation focus: could mean "route guidance about to speak". No gain. |
| AA sensor request | `Send_Sensor_Driver_status`, `Send_Sensor_night_mode` [disasm strings] | Z-Link sends the phone only driving status and night mode. No location/speed goes to the phone (the phone uses its own GPS). |
| Nav-guidance audio | `AA_navi_audio_cmd_handle` (AUDIO_TYPE_SPEECH, `AA_SINK_START NAVI start/VOICE start`) | Audio only. Already a free "a prompt is being spoken" signal for ducking music, via the audio stream/channel, not data. |
| `com.zjinnova.zlink` broadcast `status` values | `CONNECTED, DISCONNECT, PHONE_CALL_ON/OFF, SIRI_ON/OFF, MAIN_AUDIO_START/STOP, ENTER, MAIN_PAGE_SHOW/HIDDEN` | Already in `ZLink.java` header / `zlink.md`. |
| `Settings.System carplay_call_status` | call in progress | Already used by `BTManager`/`CallOverlay` logic. |
| Dashboard feed, port 7722 (`dashboard_loop`) | `libzlink_dashboard_video_data_send`, `dashboard_width/height`, CarPlay `maps:/car/instrumentcluster/map` | A **video** stream of CarPlay's instrument-cluster map. CarPlay only; no data fields. |

### 1.3 `REQ_SPEC_FUNC_CMD` keycodes (launcher -> Z-Link) [local: `dump/src/kernel`, `dump/src/btphone`]

Broadcast `com.zjinnova.zlink`, package-restricted, extras `command=REQ_SPEC_FUNC_CMD`, `specFuncCode=<int>`:

| Code | Meaning (from where the vendor apps send it) |
|---|---|
| 5 | answer call (stalk/steering-wheel accept while a Z-Link call is on) |
| 6 | hang up / reject |
| 85, 87, 88, 126, 127 | Android media keys: play/pause, next, previous, play, pause (`MCUKeyReceiver`, only while Z-Link owns the music stream) |
| **1500** | **voice-assistant trigger**: sent by `SourceMgr` for the unit's key 89 when the link is `auto*`, `carplay*` or `hicar*` (not `carlife`) |

`ZLink.sendMediaKey` already covers the media keys. **`1500` is not used by the launcher** [local grep]: a launcher "Voice" button
(or a stalk mapping through `--es open`-style test hooks, never `ACTION_KEY_VALUE`) can start Google Assistant on the phone via
`ZLink.sendMediaKey(ctx, 1500)`. Plus 5/6 for answering/rejecting from the launcher's own call screen (the BT HFP path is used for plain
Bluetooth calls; 5/6 are needed for AA/CarPlay calls). Low risk, needs one live test with a phone.

### 1.4 Concrete gaps in `NavFeed` (proposals only; `launcher/` untouched)

| Gap | Cost | Value |
|---|---|---|
| Parse distance event field 2 (`time_to_turn_seconds`) into `NavInfo.secondsToTurn`; use it as a cross-check on `DistanceCountdown` (speed-based) and for an "in 12 s" caption | ~6 lines + equals/hash | small; also a second independent estimate for NavMatcher's countdown posterior |
| Decode type 1 PhoneStatus -> caller name/number/thumbnail for the call screen when the call is on Z-Link (BT path only shows what the BT app broadcasts) | ~40 lines | medium for AA calls: the call overlay would show the AA caller name and photo |
| Media fields: album, shuffle/repeat flags, rating | ~15 lines | cosmetic |
| Add a `default` branch counter/log for unknown types (6-10 arrive silently today) | 3 lines | diagnostic; also auto-detects CarPlay data |
| Types 8/9 decoder (iAP2 route guidance) | ~120 lines | only if an iPhone is ever used |

Throwaway diagnostic worth adding with the first live-phone session: dump the raw hex of every type-2/3 packet to logcat once, to settle the
unverified field numbers and whether `image`/`turn_angle` ever arrive.

## 2. Native head-unit nav apps via `NotificationListenerService` / intents

### 2.1 What is installed and configured [local]

* `com.google.android.apps.maps` 11.118.0102 (targetSdk 34), `com.google.android.gms` 25.43.34, `com.android.vending`: present on the unit.
* Settings `navigation_packagename=com.google.android.apps.maps`, `navigation_classname=com.google.android.maps.MapsActivity`: the stock
  launcher's NAVI key launches Maps. The vendor's "small window" list also names Waze, Yandex, HERE, Sygic, Navitel, iGO, AutoNavi, but that is
  a static allow-list, not what is installed. No Waze/OsmAnd package is in `dumpsys_package.txt`.
* `MediaListener` is already an enabled `NotificationListenerService` (`tools/launcher.sh install` runs `cmd notification allow_listener`),
  but it overrides nothing except `onListenerConnected`, so it sees no notifications today.

### 2.2 Reality check on what the notifications contain

* **Google Maps** [web]: navigation notification uses a custom view. Reported extras: `android.title=null`, `android.text=null`,
  `android.subText=null`, `android.contains.customView=true`. Google's own Navigation SDK docs say they provide no simple way to
  retrieve turn-by-turn from a notification. `3v1n0/GMapsParser` (Kotlin, JitPack, ~27 stars) reads Maps' notification via a
  `NotificationListenerService` anyway, by walking the RemoteViews. It handles text; the **maneuver arrow is an icon, not text**.
* **Waze:** nothing found. No documented or reverse-engineered notification fields. Waze's data program for partners (Waze for Cities) is not
  available to an individual. Waze also needs internet for its map and reports, so it cannot navigate on this unit in the car anyway.
  The user's own claim that Waze/Maps notifications carry **hazard/camera alerts** has no support; alerts are in-app UI and voice.
* **OsmAnd:** the only candidate that is both fully offline and integrable. It has an official Android AIDL API ([OsmAnd API SDK docs](https://www.osmand.net/docs/technical/osmand-api-sdk/),
  sample app `osmandapp/osmand-api-demo`). From memory the interface has a navigation-update subscription
  (`registerForNavigationUpdates` -> callback with an `ADirectionInfo`: distance to next turn, turn type, left/right) and routing control [unverified:
  method names, read the demo's `.aidl` first]. This is a real data channel, not screen scraping.

### 2.3 `NavNotificationParser` design (fallback source, never the primary)

```
MediaListener.onNotificationPosted/Removed (package filter: com.google.android.apps.maps, net.osmand*, com.waze)
   -> NavNotificationParser (own HandlerThread, throttled to <= 1 Hz per package, drops unchanged)
        1. read Notification.extras  (title/text/subText/largeIcon)   // OsmAnd, maybe Waze
        2. if extras empty and bigContentView/contentView != null:
              RemoteViews.apply(foreignPackageContext, offscreen FrameLayout) -> walk TextViews (+ ImageView bitmaps)
        3. classify -> NotifNav { source, instruction, distanceMeters, road, etaText, remainText, iconBitmap, confidence }
   -> NavFeed.Listener.onNavChanged(NavInfo.fromNotification(...))   // same listener the AA path uses
```

Rules that keep it safe and cheap:
* **Fail safe on layout change.** Pin to the `versionName` the parser was captured against (11.118.0102 now). Unknown version or a layout with
  fewer text views than expected -> parser reports nothing. Maps on the unit is sideloaded and does not update unattended.
* **Never feed NavMatcher walls from notification text.** The notification has no maneuver enum, no side, no exit number; inferring them from
  English text or an icon is exactly the "uncertain" case the AGENTS.md rule forbids. First use: nav card only (distance, instruction, street,
  ETA, remaining), with `NavInfo.turnEvent = UNKNOWN` so `NavMatcher` already refuses. Later option: classify the arrow bitmap against a table of
  perceptual hashes captured on the unit (Maps has a finite set of maneuver icons) and mark `wallEligible` only for exact matches. Roundabouts excluded
  (no exit number).
* **Distance parsing is locale-bound** ("400 m", "1,2 km", "0.5 mi"). Reuse `NavFeed.toMeters`; unparseable -> no distance.
* **Threading:** inflating RemoteViews is main-thread-friendly by habit, but do it on a dedicated looper thread with an unattached view, never
  on the render/main thread (AGENTS.md: no main-thread parsing). Measure inflate time on the unit before shipping; if > 5 ms, throttle to 0.5 Hz.
* **Parity with AA:** when Z-Link reports an AA link, ignore notification nav entirely (single source of truth, AA data is structured).

**First step before writing any parser: a capture session** (a human with adb, outside this task's rules). While Maps navigates offline on the unit:
`adb shell dumpsys notification --noredact | sed -n '/com.google.android.apps.maps/,/^  NotificationRecord/p'` and a debug-only logger in
`onNotificationPosted` that prints extras keys, the RemoteViews layout id/package, the inflated TextView texts and writes each ImageView bitmap to
`files/navnotif/`. Check specifically for any extra key mentioning camera, speed or alert. That one capture decides whether 2.3 is worth building.

### 2.4 Handing a destination to a native app (needed for the "universal search bar")

Documented URL schemes (stable, widely used) [unverified in this build, test each on the unit]:
* Google Maps: `google.navigation:q=<lat>,<lon>&mode=d` (or `q=<address>`), `geo:<lat>,<lon>?q=<query>`.
* Waze: `waze://?ll=<lat>,<lon>&navigate=yes`, `https://waze.com/ul?q=...`.
* OsmAnd: `geo:` intents; richer control through the AIDL API (navigate to point, subscribe to updates).
* Z-Link/AA: **not possible** (phone side only).
The launcher side is just a search box + results list over a local POI index and Nominatim/Photon when online, then `startActivity`. Out of scope of this doc beyond
noting that no extra permissions are needed.

### 2.5 Phone-companion idea (higher payoff than parsing notifications on the unit) [unverified]

With wireless AA the phone is a **client of the unit's hotspot** (`startSoftAp`, `docs/zlink.md`), so the phone can open a TCP connection to the unit's
gateway address while keeping mobile data for the internet. A small companion app on the phone could (a) read the phone's Maps/Waze notifications
(the same parsing, but on a phone with internet and current app versions), (b) fetch live traffic/closures/camera data over mobile data, cache it,
and push a compact JSON "hazard pack" to a `ServerSocket` the launcher binds on the hotspot interface only, authenticated with a pre-shared key.
This is the only path that brings **live** data into a unit with no SIM. Open questions: whether the unit's firewall accepts inbound on the AP
interface, the unit's AP gateway IP, battery/background limits on the phone. It is a separate project; the launcher side is a 150-line server plus the
same `HazardStore` described next. Recommend a 30-minute connectivity test (phone `nc` to the unit's AP IP) when a phone is next in the car.

## 3. Summary of what each source can deliver

| Source | Offline in the car | Maneuver for wall | Distance | Street | ETA/remaining | Speed limit | Cameras/hazards | Closures |
|---|---|---|---|---|---|---|---|---|
| AA via Z-Link 1555 (now) | yes | **yes (enum)** | yes | yes | next turn only | no | no | no |
| CarPlay via 1555 (n/a today) | yes | enum-ish | yes | yes | **yes** | no | no | no |
| Maps notification on unit | yes if offline maps | no (icon only) | text | text | text | no | unverified | no |
| OsmAnd AIDL on unit | **yes** | likely turn type | yes | maybe | maybe | maybe | no | no |
| Offline OSM pack (new) | **yes** | n/a | n/a | n/a | n/a | **yes (plain maxspeed)** | **cameras (OSM-mapped)** | construction only |
| Phone companion / online feed | when phone connected | n/a | n/a | n/a | n/a | n/a | yes (live) | yes (live) |

## 4. Hazards, speed cameras, speed limits, closures overlay

### 4.1 Data audit of what we already cache (`dump/maptiles`, 40 OpenFreeMap z14 tiles, Helsinki) [local]

| Layer / key | Present | Use |
|---|---|---|
| `transportation.class` incl. `primary_construction`, `secondary_construction`, `tertiary_construction`, `minor_construction`, `service_construction`, `path_construction`, `trunk`...| yes (about 200 construction features: 68 primary, 23 minor, 15 service, 10 secondary, 6 tertiary, 98 path) | "road under construction" (OSM `highway=construction`). `MvtDecoder.mapRoadClass` currently maps them to `CLS_OTHER`. A static closed/blocked layer for free |
| `transportation.access=no` | 510 | private/restricted, **not** a closure; never draw as closed |
| `transportation.maxspeed` | **absent** | |
| `poi.subclass=speed_camera` / `traffic_signals` | **absent** | |
| `poi` `gate` (5718), `lift_gate` (303), `bollard` (2495) | yes | physical barriers; could mark restricted entries; low value |
| `transportation_name.ref/network` | yes | road refs; no limits |

Therefore speed limits and cameras need data that OpenMapTiles does not ship. Do not swap tile providers hoping for `maxspeed`:
OpenMapTiles-schema tiles (OpenFreeMap, MapTiler) do not carry it.

### 4.2 Offline "hazard pack" built on the computer (same pattern as `tools/map_prefetch.py`)

`tools/hazard_pack.py` (new): input a region (the circle/route corridor `map_prefetch.py` already computes, or Finland), output one compact file
pushed to `files/hazards/` next to the tile cache. Source options, in order of preference:
1. **Geofabrik Finland extract + `osmium tags-filter`** (no server load, reproducible; extract is large, one-time): keep
   `highway=speed_camera` nodes (+ `maxspeed`, `direction`), nodes with `enforcement=*` (`maxspeed`, `traffic_signals`, `average_speed`),
   `way[maxspeed][highway]` geometry, `highway=construction`/`access=no`+`highway`, `barrier` on roads. This yields the exact data a Waze-like
   screen needs at zero runtime cost.
2. Overpass API for a small bbox when a quick refresh is wanted (rate-limited public service; the user's requested bbox leaves the machine but not
   anything identifying them).
Format: little-endian binary, spatially bucketed by z14 tile id so lookups load only the tiles near the car; speed-limit ways stored as
polylines with `kph` (plain integer `maxspeed` only; `maxspeed:conditional`, variable/`signals`, `walk`, `none` stored as flag "uncertain").
Size estimate [unverified, measure]: greater Helsinki, a few MB; cameras, hundreds of points per country.

**Winter caveat (today is 2026-12-10):** Finland lowers limits seasonally on many roads, and OSM carries that as `maxspeed:conditional` or not at all. The
pill must show nothing, or a dimmed "?" variant, for any way with a conditional/variable tag; never a confident wrong number.

### 4.3 Live sources (only when online; never required)

| Source | What | Access | Verdict |
|---|---|---|---|
| Digitraffic (Finland) traffic messages, **v2** | road works, accidents, closures with geometry (DATEX II 3.7 XML, plus a simple GeoJSON-like JSON). v1 is deprecated [web] | public, no key | **Best live source for this user**, but not useful in the car without internet; needs the companion/hotspot path or home Wi-Fi refresh |
| TomTom Traffic Incidents / HERE Traffic | incidents + closures, global | API key, quotas | optional, same architecture |
| Waze | live reports | no public API for individuals; the unofficial live-map endpoint is ToS-grey and brittle | **do not build on it** |
| Google Maps | nothing exposed on the unit | n/a | n/a |

All live items carry `fetchedAtMs` and `expiresAtMs`; drawn only while fresh (e.g. incidents < 2 h, roadworks < 24 h).

### 4.4 Launcher-side architecture (fits the existing layer model; zero new shaders)

```
hazards.bin ──> HazardStore (MapTiles thread, loads tile-bucketed items next to the cached MVT tiles)
live feed ────┘        │ items: {type, lat/lon or polyline, headingDeg?, kph?, source, expiresMs, confidence}
                       v
MapMatch thread 250 ms tick (already has car edge, heading, speed):
   SpeedLimitMatcher : nearest pack way within 12 m AND bearing within 25 deg of heading AND single candidate -> kph, else none
   HazardAhead       : camera/hazard within 600 m ahead, on the car's matched edge chain (not parallel roads), direction tag compatible
   ClosureRibbons    : polyline snapped to RoadGraph edges (<= 15 m), else downgraded to a pin
                       v
Listener.onHazards(MapMesh pins, MapMesh closures, HazardState{limitKph, nextCamera{distM,kph}, count})
   -> GL thread: MapStageLayer.Layer hazards/closures (setGeometryAt, retire after 4 frames, same as wall/roads)
   -> UI thread: SpeedLimitPill / CameraChip in HUD (plain Views, no GL)
```

Rendering budget (AGENTS.md: locked 60 fps):
* **Pins:** <= 12 visible, ~40 vertices each (diamond/cone on a thin post, height 4-6 m, fade in/out by distance exactly like the wall) = ~500 vertices.
  Reuse `nfs_wall.mat` (unlit, transparent, `scroll`/`alpha` params, no sampler cost beyond the chevron texture) with an extra palette/colour
  instance; a second `MaterialInstance` per layer is what `blockers` already does. **No new `.mat`, no tone mapping, no per-frame allocation.**
* **Closure ribbons:** like `MapMesh.buildGuards`, ribbons over graph edges, red/white hatch via the chevron texture's UV period; <= 4 closures
  within the 650 m graph radius; < 2k vertices.
* Per frame only `setParameter(alpha, scroll)` and a transform, same as the wall.
* Rebuild only when the item set or snapshot changes (not per tick).

HUD pieces (no GL): `SpeedLimitPill` (EU round sign, limit number, turns red when CAN speed > limit + tolerance, hidden when no unique match),
`CameraChip` ("Camera 420 m · 50", fades when passed). CAN speed is already available in `CarStageView`.

Safety rules (mirror NavMatcher's "draw nothing when ambiguous"):
1. Speed limit: show only with a single candidate way, heading within 25 deg, GPS accuracy <= 15 m, fix <= 3 s old; hide within 15 m of a junction
   where the candidate changes; hide on conditional/variable limits; hold the last value 2 s at most.
2. Camera: no camera unless it is on the matched edge chain ahead and, if tagged `direction`/`camera:direction`, within 45 deg of the car's heading.
   Untagged-direction cameras show with a softer chip. Never a camera on a parallel road within 30 m.
3. Closure ribbons only for data that is fresh and snaps within 15 m; otherwise a pin; construction roads from MVT drawn muted-red, labelled
   "construction", never "closed".
4. Nothing in this layer ever touches `NavMatcher`, the walls or the guards. A closure does not change guidance; reroute stays the phone's job.
5. Offline-first: if the pack/tiles are missing or stale (> 180 days for static data, > TTL for live), the layer is simply empty.
6. Privacy: pack building and live queries send bbox/tile ids only, never position history or an identifier.

Tests to add when implemented: unit tests on `SpeedLimitMatcher` with synthetic parallel roads (motorway + service road, the classic wrong-limit
case); run the 25-route corpus through it with OSM ground truth from the same source to measure "wrong limit shown" (target 0, hide otherwise);
a replay-based false-camera check; plus the existing `render fps` log with the new layers on.

## 5. Risks to call out

* Speed limit is the only item with a real "wrong but confident" failure mode (parallel roads, winter limits, new limits not in OSM). Hence the strict hide-if-unsure rules.
* Notification parsing depends on app internals and breaks silently on update; ship it behind a version pin and a user-visible "source: Google Maps notification" tag.
* Any claim about the Waze/Maps notification contents above is from the web, not from the unit; the capture session in 2.3 is the gate.
* Hotspot companion link needs a live test; the unit's inbound firewall behaviour is unknown.

## 6. Prioritized roadmap

| # | Item | Value in the car | Risk to 60 fps / offline | Effort | Gate |
|---|---|---|---|---|---|
| 1 | `tools/hazard_pack.py` + `HazardStore` + **speed-limit pill** (plain Views, matcher on MapMatch thread) | high: used every drive, works with or without a phone | none to GL; pack optional; fails to nothing | 3-4 days | unit tests incl. parallel-road cases; 5-seed corpus wrong-limit = 0 |
| 2 | **Speed-camera chip + 3D pins** from the same pack | high (fines are income-scaled in Finland) | one small transparent mesh, reuses wall material | 2-3 days | on-device fps check, false-alert replay |
| 3 | `NavFeed`: parse `time_to_turn_seconds`, PhoneStatus (caller name/photo), media flags, unknown-type logger; add 1500 voice key + 5/6 call keys to the launcher | medium; cheap, removes known gaps | none | 1-2 days | one live-phone session |
| 4 | Construction-road ribbons from existing tiles (`*_construction` -> flag in `RoadWay`) | low-medium, free data | small mesh | 1 day | visual check only |
| 5 | Capture session for native Maps notification, then `NavNotificationParser` (nav card only, no walls) | medium when AA is not connected (e.g. offline Maps on the unit) | bg thread, throttled | 2 days after capture | the capture result |
| 6 | OsmAnd AIDL adapter (offline native nav, structured data) | medium, only if the user adopts OsmAnd | none | 3 days | read OsmAnd's `.aidl`, install OsmAnd on the unit |
| 7 | Phone-companion link + Digitraffic v2 / other live feed into the same `HazardStore` | high for closures/accidents, needs phone in the loop | LAN socket only | 1-2 weeks | 30-minute hotspot connectivity test first |
| 8 | Universal search bar -> intents (`google.navigation:`, `waze://`, `geo:`) | medium (long-term goal) | none | 2-3 days | test each scheme on the unit |
| 9 | CarPlay iAP2 route guidance decode (types 8/9) | only with an iPhone | none | 1 day | not today |
| - | Request IMAGE cluster type / newer AA navigation messages | low | patch risk on Z-Link | - | skip |

Reasoning: 1-3 deliver the biggest real-world gain with the least risk because they are pure data + two tiny views/meshes, are offline by construction,
and need nothing from the phone. 4 is free polish. 5-6 only matter when the native apps are used. 7 is where Waze-style live closures would come from, and it
is the only item that needs new infrastructure, so it goes after the offline basics prove the layer.

## Sources
- [GMapsParser (Google Maps turn-by-turn notification parser)](https://github.com/3v1n0/GMapsParser)
- [B4X forum: Google Navigation notification is a custom view, standard extras null](https://www.b4x.com/android/forum/threads/how-to-access-google-navigation-with-notification-listner.99433)
- [Google Navigation SDK: consolidating notifications (no simple TBT retrieval from notifications)](https://developers.google.com/maps/documentation/navigation-sdk-android/shared_notifications)
- [OsmAnd API / AIDL SDK docs](https://www.osmand.net/docs/technical/osmand-api-sdk/)
- [Digitraffic road traffic (v1 deprecated, v2 current)](https://digitraffic.fi/en/road-traffic)
