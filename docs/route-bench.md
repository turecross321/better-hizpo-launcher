# Independent route benchmark

The benchmark replays 25 OSRM routes with one noisy GPS fix per second and compares matcher output with the independent
route geometry. It measures supported maneuver samples 0–150 m before the maneuver. A wall is counted wrong if any
point is over 8 m from the route. It fails on any wrong sample. It now prints counts for every maneuver as well as each
route, and excludes and reports samples when a tile on the path from the fix to the maneuver is missing. This tile
check is only a first approximation: samples are 50 m apart and it does not check adjacent tiles or graph completeness.

| Iteration | Tiles | Eligible | Coverage | Wrong samples | Transitions | Result |
|---|---:|---:|---:|---:|---:|---|
| Original baseline | 9 | 1797 | 54.2% | 39 | 153 | Included samples outside cached tiles |
| Wider tile cache, original matcher | 40 | 1797 | 64.5% | 40 | 181 | More roads covered, wrong walls remain |
| Reject contradictory known exit names | 40 | 1797 | 59.8% | 32 | 169 | Kept; unnamed exits still permitted |
| Same matcher, missing-tile exclusion | 9 | 1575 | 56.4% | 31 | 141 | 222 samples excluded |
| Reject unnamed competing junction | 40 | 1797 | 58.2% | 26 | 168 | Kept; removes six route 10 failures |
| 10 m exit, experimental | 40 | 1797 | 59.8% | 21 | 169 | Reverted: five existing wall tests fail |
| Centre-line wall, experimental | 40 | 1797 | 59.8% | 32 | 169 | Reverted: does not improve the count |

[Per-route and per-maneuver results from the 40-tile run](route-bench-detail.txt) are included for inspection.

The 40-tile run with both retained safety checks still flags routes 07, 09, 21 and 25. Routes 07 and 09 produce the
same 9.9 m deviation at Unioninkatu: the matcher selects an earlier intersection on its inferred continuation and
changes to the nearer route geometry as the vehicle approaches. Route 10 had a 9 m deviation at Arkadiankatu because a named but more distant junction outranked a closer unnamed candidate; refusing that ambiguity removes its six wrong samples. On route
21, the route turns onto Pohjoisesplanadi and turns again 14 m later; the matcher only receives the first maneuver and
extends its wall along the first exit, so the wall deviates after the second turn. In the 40-tile graph the selected exit is a single 36.6 m edge with no junction at that second turn. Route 25 also has closely spaced
turns. These are geometry/matching disagreements, not simply missing tiles. The original route 17 case placed a wall
80.9 m off-route onto Pengerkatu while the instruction named Neljäs linja; refusing a known conflicting name removes
it. Name differences can also be aliases, so this conservative rule can hide a correct wall.

A general guarantee of both 98% coverage and no misleading wall is impossible with the existing input alone. Android
Auto sends the next maneuver and distance, not its complete route: two routes can give identical current input while
one turns again immediately after the maneuver and the other continues. Likewise, the existing
`twoEqualJunctionsInTheWindowAreAmbiguous` test constructs two possible turns within the same distance tolerance; the
safe result is no wall. This does not prove a 98% rate is unattainable on this particular fixed corpus, but it does
preclude a universal guarantee without more route information. The actual corpus results remain well below 98% and have
wrong samples; they must not be presented as safe.

This is a matcher benchmark, not a 60 Hz rendering measurement. It does not yet test WallGate/WallHold, guard correctness,
intersection coverage or appearance timing. Transitions include first appearances, and route/tile snapshots can differ.
Some OSRM routes include ferry segments, so `not on a known road` is not necessarily a missing tile. The 8 m comparison
includes the wall's intentional 3.2 m lateral offset. Each remaining mismatch still needs review. No production change
from the two rejected experiments was retained.

Run `MVT_DIR=/path/to/tiles tools/route_bench.sh`; it prints per-route and per-maneuver counts and exits nonzero on wrong
walls. `BENCH_ROUTE=route-07.json` selects one file and `BENCH_DEBUG=1` prints matcher details. The benchmark is skipped
in ordinary tests when `MVT_DIR` is absent.

## Prototype port iterations

Same 40-tile cache and seed 1; the benchmark exits nonzero while any wrong samples remain. Existing unit tests are run
separately without `MVT_DIR`.

| Item | Coverage before → after | Wrong before → after | Status |
|---|---:|---:|---|
| P0: split T- and X-junctions | 58.2% → 66.4% (1193/1797) | 26 → 15 | Retained; unit suite passed |
| P1: roundabout detection | 66.4% → 72.1% (1295/1797) | 15 → 15 | Retained; unit suite passed |
| P2: near-junction guard and straight-step classification | 72.1% → 75.2% (1329/1768) | 15 → 14 | Retained; denominator changed; unit suite passed |
| P3: bounded slip-lane search | 75.2% → 75.4% (1333/1768) | 14 → 0 | Retained; unit suite passed |
| P4a: look-ahead exit names and same-side matching | 75.4% → 83.8% (1482/1768) | 0 → 0 | Retained; unit suite passed |
| P4b: fill unnamed graph edges from tile labels | 83.8% → 83.8% (1482/1768) | 0 → 0 | Reverted: no observed gain on this corpus |

Stopped before P5 and the WallGate/CarTrack changes because P4b showed no benefit. The retained P4a step does not
include P4's proposed shallow-angle relaxation. These are one-seed matcher results, not a proof of safety or the
on-screen frame rate; the research prototype reported two wrong samples in its separate five-seed experiment.

## Five-seed safety checks

| Iteration | Worst seed coverage | Wrong by seed (1–5) |
|---|---:|---|
| Before slip-lane guard | 83.8% | 0, 0, 1, 0, 2 |
| Refuse competing slip-lane approach | 80.5% | 0, 0, 0, 0, 0 |
| P5 prototype plus competing-slip guard (1 Hz matcher) | 80.5% → 80.4% worst seed | 0 → 0 across five seeds | Unit tests passed; simulated screen benchmark below |

The 10 Hz CarTrack/WallGate model with 4 Hz matcher and 1 Hz GPS measured worst-seed 74.7% on-screen
(13,191/17,651 eligible frames), zero wrong. Shortening `WallGate.HOLD_S` from 0.4 s to 0.1 s improved that to
77.4%, zero wrong, but failed the existing `wallGateOnlyShowsWhenEverythingAgreesForAMoment` safety test; reverted.
Screen measurement uses the full 40-tile cache, not actual GPU frames or WallHold rendering, and its matching is simulated.

## Current five-seed screen and side-road measurements

The default benchmark runs seeds 1–5. It models CarTrack and WallGate at 10 Hz with matching at 4 Hz and GPS/AA updates
at 1 Hz; it is not actual GPU output and does not model WallHold rendering. On 40 cached tiles, P5 plus the
competing-slip guard had worst matcher coverage **80.4%**, worst modeled screen coverage **74.7%**, and zero wrong
walls across the five seeds. The shorter gate delay experiment was reverted as described above.

The side-road candidate benchmark tests segments against the entire truth route at eleven points each. It reports
**0 overlaps** in every seed; its projected-node approximation reports **24.2–24.4% junction coverage** after adding
matched-turn guards (up from 3.7–3.8% before), far short of the requested target. It counts graph nodes within 4 m of the truth route and at least three outgoing edges, rather than a
complete intersection inventory. It tests matcher candidates, not the actual GL-layer guard visibility. The current
implementation emits guards before the next maneuver and at some matched turns, capped at six; it does not cover
all exits, roundabouts or junctions beyond that maneuver. Part B is incomplete, and neither these measurements nor one route's device test establish that
the guards can never mislead.

On-device debug build: a short synthetic Helsinki route showed a blue maneuver wall and a very small, faint blue
side-road guard; the log reported two guards. Log samples with guards were mostly 58.8–59.8 fps after startup, with
several earlier 51.8–57.8 fps samples. This is not a full visual or performance validation, and guard readability needs
work. Simulation, navigation, GPS and map debug were reset.

## Step 3 matched-chain guards

Using the matched route chain for straight junctions as well as the maneuver raised worst-seed candidate junction
coverage from 24.2% to **35.5%** (670/1885); each of five seeds had zero measured guard-route overlaps and zero wrong
walls. The cap is 12 guards, and the renderer still suppresses guards when CarTrack disagrees with their anchors. The
coverage denominator includes junctions beyond the next maneuver; Android Auto does not provide the subsequent route,
so drawing guards there without a new instruction cannot be guaranteed safe. The proposed >=95% target is unmet.
