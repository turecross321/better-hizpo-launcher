# Driving view map and guidance walls

The launcher's 3D driving view draws the real roads around the car, and, while Android Auto is navigating, a glowing
cyan chevron wall that shows which turn or roundabout exit to take. Written 2026-12-10.

## What Android Auto (`aa-receiver`) can and cannot give us

In Android Auto's protocol (originally observed in Z-Link's `libzjL10001.so` and now implemented directly in `aa-receiver/`), the head unit receives these
Android Auto protobuf messages and nothing else on the navigation side:

| Message | Content |
|---|---|
| `NaviStatus` | active / inactive |
| `NavigationNextTurnEvent` | road name, event type, side, turn number (exit), angle (image only if the unit asks for IMAGE type; Z-Link asks for ENUM) |
| `NavigationNextTurnDistanceEvent` | metres, seconds, distance_e3 with unit |
| `InstrumentClusterInput` | cluster key input back to the phone |
| `SensorBatch` / `SensorRequest` | the other direction: the unit gives the phone location, speed, night mode, etc. |
| `MediaPlaybackMetadata/Status`, `PhoneStatus`, audio and video focus | not navigation |

The full list of `AA/AA-proto/*.pb-c.c` files in the library has no route, polyline, lane, map tile, traffic, speed camera,
closure, POI or search message. The handlers are `AA_navi_status_cmd_handle` (the three events above),
`AA_navi_audio_cmd_handle` (spoken guidance audio) and `AA_control_cmd_handle` (navigation focus). So **Android Auto
exposes only cluster-style turn-by-turn: the next maneuver and the distance to it.** No geometry, no warnings, no
closures, no search. Waze's closed roads, Google's traffic and speed camera warnings are drawn inside the phone's
projected video and are not available as data. (Search and destination entry happen on the phone; the only
destination-ish string in the library, `DestinationInformation`, belongs to the CarLife code.)

This is what `NavFeed.java` reads from port 1555 (see `aa-receiver/` and historical notes in `docs/zlink.md`). Whether the feed exists for legacy Z-Link depends on
`tools/zlink-hud.sh patch`; `aa-receiver/` emits it natively.

Consequence: for the maps, the roads, the junction geometry, closures, warnings and search the launcher needs its own
data, and Android Auto is used for the one thing only it knows: *the maneuver the phone's route wants next.* The two are
fused in `NavMatcher`.

## Architecture

    GPS (LocationManager, HomeActivity) ─┐
    CAN speed / heading ─────────────────┼─> CarStageView.pushGuidance ─> MapTileStore (two HandlerThreads)
    NavFeed (AA maneuver) ───────────────┘          │
                                                     ├─ MapTiles thread: disk cache / network / MvtDecoder
                                                     ├─ MapMatch thread: RoadGraph snapshot, NavMatcher every 250 ms,
                                                     │                   MapMesh builds vertex/index buffers
                                                     └─> Listener.onRoads / onWall ─> GL thread ─> MapStageLayer

| File | Role |
|---|---|
| `MvtDecoder.java` | Zero dependency Mapbox Vector Tile decoder. Roads (`transportation`) and water. Clips every tile exactly at its edge (tiles carry a buffer zone), drops driveways and parking aisles, reverses one-way -1 geometry. |
| `RoadGraph.java` | Pure Java. Lines to a graph: shared vertices, T-junction splitting, level (bridge) separation, edges with bearings, roundabout detection, spatial grid. |
| `NavMatcher.java` | Pure Java. The safety logic: AA maneuver + position + heading + road graph -> `GuidanceWall` or `null` with a reason. |
| `MapMesh.java` | Builds road and wall meshes (interleaved x,y,z,u,v + 16 bit indices) on the map thread. |
| `MapTileStore.java` | Tile cache, snapshots, the matching loop and its logging. The only class that touches disk/network. |
| `MapStageLayer.java` | Filament side: buffers, materials, palette and chevron textures, placement every frame, fade in/out. Only runs on the GL thread. |
| `materials/map_roads.mat`, `materials/nfs_wall.mat` | Unlit transparent materials (no tone mapping), compiled to `assets/mat/*.filamat` by `tools/materials.sh`. |

Map data: OpenFreeMap (OpenStreetMap, OpenMapTiles schema) vector tiles at zoom 14, `https://tiles.openfreemap.org/planet/latest/14/x/y.pbf`, no key.
Coordinates sent: only tile numbers.

### The unit has no internet in the car

No SIM, and with wireless Android Auto the unit's Wi-Fi is the phone's hotspot. So the map is offline-first:

* tiles are kept for good in `files/maptiles` (about 60 kB each, trimmed oldest first above 400 MB; a stale tile is used and only refreshed after 45 days when online);
* a 3x3 block loads first, then a ring out to +-3 tiles (about 7 km) is fetched while there is a connection, so the area around home and wherever the unit was online is covered;
* network back-off 20 s doubling to 10 min; nothing is fetched while offline and nothing blocks;
* `tools/map_prefetch.py` loads tiles on the computer (a circle, or everywhere the drive recorder has been plus a margin) and pushes them to the unit.

Without a tile for the current position there is no map and no wall, never a wrong one.

## Driving view: camera, car motion, walls, buildings (added later)

- **Camera** (`DriveCam`): a steady chase view (zoom/height ease with speed and bend, looks ~5-11 m past the car). When a
  turn/fork/ramp/roundabout is 18-40 m away and the track is certain, it glides (1.4 s) out to an **overview** that is
  re-solved every frame in the car's own frame (x right, z forward, `DriveCam.solve`): behind and above the approach,
  rotated 0.4x towards the exit (max 38 deg), at the smallest distance (<= 70 m) at which the car, the junction and the
  exit (and an arrow wall's whole path, so a roundabout ring) fit the screen rect the side cards leave free
  (`DriveCamTest.framesCarJunctionAndExitForManyTurns`). Camera, focus and fov are critically damped springs (no snaps, no flip
  when the turn changes side); a manoeuvre close behind keeps the view out and re-aims; if there is nothing sure to frame for
  0.5 s (uncertain track, graph swap) it eases back to the chase view. Chase and overview are blended as direction+distance
  from a lerped target, so the car stays in view half way. Walls are stretched up to 3.2x while the overview is out so the
  arrows stay readable. **Default off pending head-unit visual verification** (`drvOverview3`).
- **Car** (`CarTrack`): drawn position and heading come from a triangular-kernel smoothing of the road polyline; the window
  (7-14 m by speed) shrinks in tight corners (cut <= ~0.3 m, never below ~0.9 x speed so the heading can follow) and the pace
  along the road is scaled by what the last frame showed so the car never stalls or jumps in a hairpin (`SharpTurnTest`: 90 deg
  corners, U-turn, hairpin; off-road < 1 m, step ratio 0.5-1.7, no jump). Yaw rate is limited by 6.5 m/s2 / speed. A GPS
  correction that only moves the car *along* the road it is on is not "uncertain" any more (it used to hide the walls for
  1.2 s after nearly every turn); only another road or a lateral jump is.
- **Walls**: `WallGate` (hysteresis) plus `WallHold`: when the phone's next manoeuvre flips while the car is still inside
  the junction the matcher refuses, so the last wall is kept while the car is within 6.5 m of it, heading along it, with good
  GPS, until it has passed its end (the arrows used to vanish mid-turn). Ambiguous road or route matches reject the hold,
  which also requires fresh heading and navigation data. Log `wall coverage: hidden n of m frames on the wall`.
- **Side-road guards**: the prior red X texture has been removed. The existing conservative side-road candidates now
  use the same animated blue chevrons as the maneuver wall, oriented along the intended through road and drawn only
  with a current matcher result and a certain `CarTrack` path. There are at most six and they fade independently.
  This is incomplete: the walk covers some earlier junctions and the matched turn, but not every junction; guards were
  faint and difficult to inspect in the short head-unit test. See `route-bench.md` for measured coverage and safety limitations.
- **Roads** (`MapMesh`, `map_roads.mat`): opaque and depth-writing ribbons on their own heights (water < casings < minor < mid
  < major, 2 cm apart), faded to the background colour in the shader instead of by alpha, so nothing is blended twice (the old
  "seams" were double alpha-blending where ribbons overlap and slivers at tile borders). Corners < 25 deg are mitred, sharper
  ones get each segment's own edge plus a fan; ribbon ends reach 1.2 m past the line's end so tile borders and T-junctions
  overlap. Buildings (`map_buildings.mat`) are translucent, drawn after the roads, tested against their depth (a road in front
  covers a building, a building in front covers the road) but write none, so walls are never hidden; far to near.
- **Buildings**: merged extrusions, 6000 triangle cap, 150 m radius, kept 3 m off roads, fade near the car.
- **Nav page** (`NavCardView`, in `BentoView.Pager`): the maneuver is no longer an overlay on the map. It is the second page
  of the bottom right card (trip computer first): big icon tile, distance, caption, street, progress bar, page dots at the
  bottom. Swipe sideways to change; near a manoeuvre (<= 300 m) it turns to the nav page by itself and back afterwards, but not
  within 6 s of the driver's own swipe. The distance counts down smoothly (`DistanceCountdown`: integrated with the car's speed,
  corrected only when AA is a few metres lower, never counts up, 5 m / 10 m steps, "Now" below 12 m, tabular digits, 10 Hz).
- **Settings > Driving view** (`DriveOptions`, `drive_options`; overview defaults off pending device verification).
- Parked fade (`standMs`) is unchanged.

## Safety rules (NavMatcher)

A wall is drawn only if all of these hold, and is removed within one match tick (250 ms) when any stops holding. The wall
fades out in 140 ms.

1. Inputs good enough: GPS accuracy <= 15 m, fix not older than 3 s, heading source not older than 30 s, AA maneuver not older than 6 s while moving, distance to the maneuver <= 350 m.
2. Only maneuvers that mean a physical choice: TURN / SLIGHT / SHARP, ON_RAMP, FORK, OFF_RAMP, ROUNDABOUT_*. Never for STRAIGHT, NAME_CHANGE, MERGE, DEPART, DESTINATION, U_TURN, UNKNOWN. A side is required for turns and branches.
3. Position is tracked over directed road edges from recent fixes, distance, heading and movement. Competing roads or maneuver hypotheses can cause a refusal. A Bayesian countdown score combines distinct navigation updates; repeated match ticks on the same update do not count as separate evidence.
4. AA distance is compared with the distance along the road graph to the candidate junction, after correcting for the age of the message (`expect = nav.distance + v * (fixAge - navAge)`), with tolerance `8 + 0.10*expect + accuracy + 0.35*v`. Several junctions inside the tolerance, or none: no wall.
5. The branch must lie in the direction window of the maneuver (turn 30-130 deg, slight 8-65, sharp 105-178, ramps and forks the outermost branch on the named side). Two equally plausible branches: no wall.
6. For ordinary turns and forks, a named exit that conflicts with a nonempty navigation road name is rejected; unnamed map exits remain eligible. Names from different sources can be aliases, in which case this conservative rule may hide a correct wall.
7. Roundabouts: ring found geometrically (closed line, 14-300 m, 300-430 deg total turn, at least 2 arms, one way in the traffic direction, `RoadGraph.rightHandTraffic`). Exit number must be known and the exit counted along the ring must agree with the AA road name when the map has one. A name that contradicts the map rejects the wall.
8. An error, a missing tile, a stale message or an unfinished build is intended to produce "no wall", and the reason is logged (`MapTileStore: guidance: ...`).

These checks do not prove that the wall agrees with the phone's full route: the independent corpus currently contains wrong walls; see `route-bench.md` before using this as a safety claim.

The unit tests in `NavMatcherTest.java` run the cases above on synthetic graphs (`./gradlew testDebugUnitTest`). `RealTileTest.java`
runs the decoder and graph on real tiles when `MVT_DIR` is set.

## Performance

Measured on the unit (`render fps` log plus `/sys/kernel/debug/pvr/status`): road dots only 59.6 fps / GPU 51-55%; real map 59.7 / 54%;
map plus wall 59.3 / 58%. Map swaps do not drop frames: buffers are built off thread at their exact size, swapped with
`setGeometryAt`, and the old ones are destroyed four frames later. Per frame the GL thread only updates a transform and
two material parameters (`scroll`, `alpha`). The materials do not do ACES (the first version did and sat at 80% GPU).
Road budget 60k vertices per snapshot (radius falls back 320 -> 80 m in a dense city).

## Extending it

* **Layers** (closed roads, speed cameras, hazards, traffic): add a `Layer` in `MapStageLayer`, build it in `MapMesh` from `RoadGraph` edges
  (edges have stable positions in local metres), post it from `MapTileStore` the same way as the wall. The data source can be any
  online feed (Waze-like) cached to disk; show a layer only while its data is fresh.
* **Own route**: a router over `RoadGraph` (or a router app) gives the unit real geometry, and `NavMatcher` could then be skipped for
  guidance, but while Android Auto is the navigator it stays the check that the wall agrees with the phone's route.
* **Search and choosing the navigation app**: nothing here yet. Android Auto cannot be driven for it; destinations would go in as
  `geo:`/`google.navigation:` intents or via the phone. The map and graph are ready to show results and routes.
* **Map-matched car**: the car is drawn at the raw GPS position, snapping it to the matched road is a small addition in `MapStageLayer.step`.

## Debug hooks (debug build)

    adb shell am start -n dev.hizpo.launcher/.HomeActivity --es map 1 \
      --es nav 'turn=right;;road=Keskuskatu;;meters=120' \
      --es sim '60.170283,24.940254,87,20'      # lat,lon,bearing,km/h: 1 Hz fake GPS, counts the nav distance down
    ... --es sim off
    ... --es gps '60.17,24.94'                    # one fake fix

## Independent route corpus (work in progress)

`tools/route_fetch.py` fetches driving geometry and step instructions on a development machine. With
`GOOGLE_MAPS_API_KEY` set it uses Google Directions; otherwise it prints a notice and falls back to the public OSRM demo.
Addresses are resolved by Nominatim for OSRM. Example:

    tools/route_fetch.py '60.170,24.940' '60.185,24.965' -o launcher/app/src/test/resources/routes/example.json
    tools/route_fetch.py --source osrm --batch 25 --tiles /path/to/tiles
    tools/map_prefetch.py --routes launcher/app/src/test/resources/routes/*.json --margin-km 1 --dry-run
    MVT_DIR=/path/to/tiles tools/route_bench.sh

The compact version 1 JSON stores `[latitude, longitude]` points and ordered steps with a polyline index, maneuver type,
street, distance in metres and roundabout exit. Google Directions instructions do not expose a separate street name or
structured exit in this adapter: their instruction text is retained in `street`, and exit defaults to zero. OSRM route
and OpenFreeMap tile snapshots can disagree, and a route can leave the available tiles. Generated routes are stored as
test resources only; there is no on-device route selector yet. The public services receive the requested endpoints.
See `route-bench.md` for the current safety failures and measurement limitations.
