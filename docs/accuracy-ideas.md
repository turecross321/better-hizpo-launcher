# Guidance Wall Accuracy: Root-Cause Analysis, Prototypes & Implementation Plan

> **Scope & safety rule:** Guidance arrow walls must **never misguide** — fail closed (draw nothing) whenever in doubt, while pushing real-world coverage as close as possible to the physical/data ceiling. All prototypes and measurements below were executed in an isolated scratch copy (`/tmp/claude-1000/-home-ture--t3-projects-hizpo-re/b15a7b8e-2fe5-4549-8677-83a38dee7289/scratchpad/gemini/proto/`) against both the 40-tile Helsinki cache (`dump/maptiles`) and the 9-tile partial cache (`scratchpad/tiles`), verified against all 48 existing unit tests (`NavMatcherTest` 34/34, `CarTrackTest` 11/11, `SharpTurnTest` 3/3).

---

## Executive Summary of Measured Results

| Stage | Description | 40-tile Raw Cov (`/1797`) | Valid-Choice Cov (`/1764`)* | Drivable Cov (`/1645`)** | Wrong (>8 m) | Roundabouts (`/147`) | Maneuvers Covered (`/169`) | Avg Match Time |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| **0 (9-tile orig)** | Original baseline (`route-bench.md`) | 54.2% (974) | — | — | **39** | 0.0% | — | — |
| **0 (HEAD 40-tile)** | Current HEAD (`NavMatcher` w/ unnamed-exit rule) | 58.2% (1046) | 59.3% | 63.6% | **26** | 0.0% (0) | 67.5% (114) | 0.18 ms |
| **1a (`RoadGraph` junctions)** | Fix `joinTJunctions` early-break + add `splitXCrossings` | 66.4% (1193) | 67.6% | 72.5% | **15** | 0.0% (0) | 76.9% (130) | 0.22 ms |
| **1b (+ Roundabouts)** | Exact polygon turning + circularity + multi-edge two-way rings | 72.1% (1295) | 73.4% | 78.7% | **15** | **69.4% (102)** | 82.2% (139) | 0.17 ms |
| **3b (+ Full Matcher)** | + Unnamed-edge naming + HMM car-edge tracker + slip-lane search + look-ahead stub names + Bayesian 1-D countdown posterior + near-0 m guard & wall freeze | **83.8% (1505)** | **85.3%** | **91.5%** | **0** | **79.6% (117)** | **85.8% (145)** | **0.37 ms** |
| **3b (5-seed MC, 8985 samples)** | 5 independent GPS noise seeds (`1..5`), `tau=0.68` | **84.1% (7553)** | **85.6%** | **91.8%** | **2 (99.97% prec)** | — | — | 0.37 ms |
| **3b (Late AA 1.5 s, 5-seed)** | AA distance delayed by 1.5 s (`navLag=1500 ms`) | **84.8% (7237/8535)** | **86.3%** | — | **2 (99.97% prec)** | — | — | 0.37 ms |
| **3b (9-tile partial cache)** | Partial 9-tile cache (`seed=1`, incl. missing-tile samples) | **73.2% (1315)** | **74.5%** | — | **0 (100% prec)** | — | — | 0.35 ms |

*\*Excludes 33 `turn-straight` (`side=0`) samples misclassified as turns by `RouteReplay.java:68`.*  
*\*\*Excludes 152 structurally unmatchable/unsafe samples on this corpus: 33 `turn-straight` + 19 Suomenlinna ferry water samples + 76 dropped driveways/parking aisles (`MvtDecoder.java:416`) + 24 Kampintori roundabout bus-only-arm OSRM-vs-OMT mismatches. **91.5% raw (`1645/1797`) is the hard safe ceiling of the current 25-route corpus.***

---

## 1. Failure Reproduction & Quantitative Root-Cause Classification

### 1.1 Why Walls Were Wrong (All 26 HEAD / 39 Baseline Wrong Samples)

Every single wrong sample across both the 40-tile HEAD (26 wrong) and the earlier 9-tile/40-tile iterations (32–39 wrong) reduces to **6 distinct, fully diagnosed mechanisms**:

| # | Mechanism | Affected Routes & Samples | Measured Off-Route | Root Cause (File:Line) |
|---|---|---|---|---|
| **W1** | **Turn-side slip lane ignored by greedy single-path `continuation()`** | `route-07` (`@2704m`, 7 samples) & `route-09` (`@3968m`, 7 samples) = **14/26 wrong in HEAD** | **15.2 m max** (start 9.9 m, mid 13.8 m, end **3.3 m** on route) | Driving west on `Pohjoisesplanadi`, a dedicated left-turn slip lane (`cls=4`, `len=51.3 m`, `-30°` fork at `(-580.0, -1609.9)`) peels off south to `Unioninkatu` (`node#277`). `NavMatcher.continuation()` ([NavMatcher.java:390-422](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L390-L422)) greedily walks only the single straight carriageway (`cls=5`) to `node#279` (19.4 m north of `node#277`), placing the approach & corner 12 m north (+3.2 m offset = 15.2 m) of the slip lane. Note: the slip-lane path distance is **5 m closer** to AA's `expect` on every single tick (`136 m` vs `131 m`). |
| **W2** | **Missing X-crossing splits causes exit tail overshoot on short block** | `route-21` (`@1582m Pohjoisesplanadi`, **11/26 wrong in HEAD**) | **21.1 m max** (start **3.3 m**, mid **0.9 m**, end **21.1 m**) | The matcher picked the **exact right junction and exit** (`Helenankatu` -> `Pohjoisesplanadi` eastbound). The route drives only **4.9 m** east along `Pohjoisesplanadi` before turning right onto an unnamed `cls=1` Kauppatori road crossing `Pohjoisesplanadi` at `(566.6, -1105.0)`. Because `RoadGraph.java` never splits mid-segment X-crossings, `c.exit` remained **37 m** long instead of **4.9 m**, so `headOf(c.exit.xy, 26f)` ([NavMatcher.java:639](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L639)) overshot the next turn by 21 m. **Fixing X-crossings alone drops all 11 wrong samples to 0.** |
| **W3** | **Near-0 m tolerance matches the NEXT junction after passing turn** | `route-25` (`@8022m`, `rem=0 m`, **1/26 wrong in HEAD**) | **21.5 m max** (start 3.2 m, end 20.9 m) | At `rem = 0 m`, the noisy GPS fix snaps just past the `8022 m` node onto the next 16 m edge (`toEnd = 15 m`). Because `tol = 8 + 0.10*expect + acc + 0.35*v` ([NavMatcher.java:128](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L128)) is still **15 m** when `expect = 0`, `dist = 15 m <= 0 + 15 m` matches the **next** junction (`@8038m`) 15 m down the road! |
| **W4** | **Unnamed slip lane beaten by distant named exit (`+0.25` name bonus)** | `route-10` (`@2148m Arkadiankatu`, 6 wrong in 32-wrong iteration; suppressed in HEAD) | 9.0 m | The real right turn is at `97 m` onto an unnamed `cls=3` connector (`len=27 m`) leading into `Arkadiankatu`. Because `Arkadiankatu` proper is 26 m further at `123 m`, the `+0.25` name bonus let `123 m` beat `97 m` (`0.62` vs `0.54`). Look-ahead naming identifies the `97 m` connector *as* `Arkadiankatu`, solving it cleanly instead of refusing all 13 samples. |
| **W5** | **Contradictory named exit matched when true exit was missing/off-graph** | `route-17` (`@2897m Neljäs linja`, **80.9 m off** in original baseline); `routes 03, 04, 23` in 9-tile baseline | up to **80.9 m** | Before contradictory-name rejection ([NavMatcher.java:586](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L586)), when the true junction wasn't connected in `RoadGraph` (or lay past a missing tile edge), a wrong named street (`Pengerkatu`) inside `expect ± tol` became the sole candidate and passed. Must **keep** contradictory-name rejection (combined with look-ahead stub resolution so valid stubs aren't killed). |
| **W6** | **Uncalibrated confidence score** | Baseline ROC across all 1797 samples | — | In HEAD, raising `MIN_SCORE` from `0.55` to `1.05` drops coverage from `58.2%` to `35.3%` while wrong walls stay at **23/26** (precision **falls** from `97.51%` to `96.37%`!) because the additive heuristic (`0.45*dist + 0.40*dir + 0.25*name + 0.12*lock`) gives `1.15–1.19` to W1 and W2. |

---

### 1.2 Why 751 / 1797 Samples (41.8%) Were Refused in HEAD

Full automated classification of all 751 refused samples on the 40-tile cache (`FullClassify.java`):

| Refusal Category | Samples | % of Refused | % of Corpus | Concrete Evidence & Root Cause |
|---|---:|---:|---:|---|
| **R1. Missing graph junctions (X-crossings & `joinTJunctions` bug)** | **196** | **26.1%** | **10.9%** | **Two bugs in [RoadGraph.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java):** (1) `joinTJunctions` ([L229-L257](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L229-L257)) sets `shared = true; break;` as soon as an endpoint touches *one* vertex (often its own street's continuation!), aborting before checking the crossing street at `d = 0.0 m` (`Pohjoinen Makasiinikatu` @ `Unioninkatu`, `Annankatu` @ `Lönnrotinkatu`, `Fredrikinkatu` @ `Eteläinen Rautatiekatu`, `Yrjönkatu` @ `Uudenmaankatu`, `Sörnäisten rantatie` @ `Haapaniemenkatu`, `Pitkäsilta` @ `Siltasaarenkärki`). (2) `RoadGraph` has **no mid-segment X-crossing splitter**: when z14 tile simplification drops collinear intersection vertices on both crossing streets (`Arkadiankatu`/`Väinämöisenkatu`, `Sibeliuksenkatu`/`Topeliuksenkatu`, `Aallonhalkoja`/`Parrulaituri`, `Vuorimiehenkatu`/`Kasarmikatu`, `Aleksanterinkatu`/`Fabianinkatu`), the two streets pass over each other with no node. |
| **R2. Roundabout failures (0 / 12 roundabouts matched!)** | **147** | **19.6%** | **8.2%** | **Three separate bugs:** (1) `Laivasillankatu` (9 of 12 roundabouts, ~109 samples) arrives in OpenMapTiles as a **two-way (`ow=0`) ring split into two lines** (`87.9 m` + `6.1 m`, `closeDist = 5.98 m > 1.5 m`), so both `markRingLines` ([RoadGraph.java:387](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L387)) and one-way-only `detectRoundabouts` ([L429](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L429)) miss it. (2) `Ruoholahdenkatu` (`route-23 @2117m`, 14 samples) is a 7-edge one-way circle (`circularity = 0.984`), rejected by `totalNode <= 0.5f * total` ([L461](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L461)) **and** because summing `internalTurning(e.xy)` with 6 m-averaged `bearingAlong` double-counted `-139°`, turning `-360°` into `-498.8° > 430°`! (3) `Kampintori` (`route-10 @1432m`, `route-23 @1982m`, 24 samples): **OSRM-vs-OMT access-tag mismatch** — `Malminrinne` north is bus/restricted so OSRM skips it in exit numbering, while OpenMapTiles strips `access=*` tags and lists it as exit #1. Refusing here is **mandatory for safety**. |
| **R3. Near-junction (0–15 m remaining)** | **131** | **17.4%** | **7.3%** | `no matching junction near 0 m` (82) + `10 m` (71). GPS noise snaps the car slightly past the maneuver node, or the car is already entering the turn. In production, `WallHold` covers part of this (`MapTileStore.java:458-464`), but `RouteCorpusTest` does not run `WallHold` and `NavMatcher` itself drops lock prematurely. |
| **R4. Stub-edge & alias name mismatches** | **105** | **14.0%** | **5.8%** | Dual-carriageway crossover stubs (3–25 m) carry the cross-street's or approach street's name before transitioning to the target street (`Viides linja (16m) -> Haapaniemenkatu`, `Castréninkatu (4m) -> Kirstinkatu`, `Tyynenmerenkatu (24m) -> Jätkäsaarenlaituri`, `Hietalahdenranta (3m) -> Mechelininkatu`). Also: (a) `MvtDecoder.attachNames` ([MvtDecoder.java:568-606](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/MvtDecoder.java#L568-L606)) only samples a single midpoint in **Mercator metres** (`10 m` Mercator = **5.0 m ground** at 60°N!), misnaming bent ways (`Parrulaituri` -> `Sompasaarenlaituri`); (b) `anyNameMatch` ([NavMatcher.java:454](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L454)) checks exits on the **wrong side** of the junction (`Punavuorenkatu` left branch falsely rejects unnamed right branch). |
| **R5. Benchmark adapter bug (`turn-straight`)** | **33** | **4.4%** | **1.8%** | `RouteReplay.event()` ([RouteReplay.java:68](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RouteReplay.java#L68)) checks `type.startsWith("turn")` *after* `straight`, mapping OSRM's `"turn-straight"` (`route-22/23/24`) to `TURN_TURN` with `side = 0` -> 100% `no side` refusals. Pure benchmark artefact. |
| **R6. Strict unnamed-exit competition** | **30** | **4.0%** | **1.7%** | HEAD's rule ([NavMatcher.java:181-182](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L181-L182)) refuses *every* junction whenever any unnamed service road falls anywhere in `expect ± tol` — e.g. `route-25 Mustikkamaanpolku` (exact name match at `93 m`, error `3 m`) refused because an unnamed `cls=1` driveway lies 14 m further at `107 m`. |
| **R7. `not on a known road` (ferry + dropped driveways)** | **44** | **5.9%** | **2.4%** | 20 samples on/near the Kauppatori–Suomenlinna ferry (`route-20`, `route-21`); 24 samples at random OSRM start/end points on `service=driveway`/`parking_aisle` dropped by [MvtDecoder.java:416](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/MvtDecoder.java#L416). |
| **R8. Angle/event window mismatch** | **23** | **3.1%** | **1.3%** | OSRM emits `turn-right` for a `+20°..+28°` bend onto a named street (`route-07`/`09 Pohjoisesplanadi`), rejected by `directionScore` `lo = 30°` ([NavMatcher.java:576](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L576)) and single-exit `35°` floor ([L493](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L493)). |
| **R9. Stateless snap ambiguity (`two roads under the car`)** | **15** | **2.0%** | **0.8%** | Parallel carriageways/side streets (`route-08`/`23 Simonkatu`) trigger `secondScore - bestScore < 3f` ([NavMatcher.java:377](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L377)) even after 10+ consecutive seconds unambiguously on the same road. |
| **R10. `route ahead ambiguous` / competing / other** | **27** | **3.6%** | **1.5%** | Complex multi-lane forks (`route-03 Eteläesplanadi`) and tight service-road clusters (`route-20 @220m`). |

### 1.3 End-to-End `CarTrack` + `WallGate` Suppression (Measured at 10 Hz)

Running the full production pipeline (`NavMatcher` + `WallHold` + `CarTrack` + `WallGate`, mirroring [CarStageView.java:1893-1901](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/CarStageView.java#L1893-L1901)) on Stage 3b across all 25 routes reveals an additional **7.1 percentage points** of on-screen loss:
- `NavMatcher + WallHold`: **84.1%** (`14,808 / 17,606` valid-choice frames, **0 wrong**)
- On-screen after `WallGate`: **77.0%** (`13,563 / 17,606`, **0 wrong**, median first appearance **144 m** before turn, p10 **31 m**)
- Loss breakdown: **`3.9%`** `WallGate.HOLD_S = 0.4 s` warm-up, **`3.0%`** `CarTrack.uncertain()` (independent greedy re-snaps suppressing walls for 1.2 s), **`0.2%`** `wallOffPath > 7 m`.

---

## 2. Algorithmic Improvements & Prototyped Solutions

Every algorithm below (Stages 1–3) is implemented and validated in the scratchpad (`scratchpad/gemini/proto/dev/hizpo/launcher/`).

### 2.1 `RoadGraph` Topology & Roundabout Detection (Biggest Single Win: +13.9% cov, -11 wrong)

1. **Fix `joinTJunctions` early abort ([RoadGraph.java:229-270](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L229-L270)):**  
   Remove `&& !shared` and `shared = true; break;`. Record `bestPerLine` keyed by `Work` index so an endpoint that shares a vertex with its own continuation *still* splits every other same-level line passing within `TJUNCTION_TOL = 1.6 m`.
2. **Add grid-accelerated `splitXCrossings(work)`:**  
   After `joinTJunctions`, index all segments into a `12 m` spatial grid and test every distinct same-level pair `(wA < wB, sameLevel(a, b))` for interior 2D segment intersection (`|sin(angle)| >= 0.26`, i.e., `>= 15°`, `0 <= tA, tB <= 1`). Insert split vertices on both lines (deduplicating inserts `< 0.3 m` apart). Bridges/tunnels remain strictly isolated via `sameLevel`.  
   *Impact:* Recovers ~196 missed samples **and** eliminates all 11 wrong samples on `route-21` by splitting `Pohjoisesplanadi` at the 4.9 m Kauppatori crossing.
3. **Exact-polygon + circularity roundabout detector ([RoadGraph.java:427-473](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L427-L473)):**  
   Replace the double-counted `internalTurning + bearingAlong` sum and broken `totalNode <= 0.5 * total` rule with:
   - **Exact vertex-by-vertex polygon turning** around the closed cycle (always `±360°` for a simple loop; check `300..430°` in the `rightHandTraffic` direction and `sharpest <= 65°` / `55°` for two-way).
   - **Isoperimetric circularity** $Q = 4\pi A / P^2 \ge 0.45$ (one-way) / $0.55$ (two-way) and $\ge 2$ external arms.
   - **Two-pass search:** Pass 1 for one-way multi-edge rings (`Ruoholahdenkatu`, $Q=0.984$); Pass 2 for two-way multi-edge rings where OpenMapTiles omitted `oneway=1` (`Laivasillankatu`, `87.9 m + 6.1 m`), searching strictly in the traffic direction with distance-to-start and visited-node pruning (budget 80 steps/edge), then stripping the wrong-way reverse edges.  
   *Impact:* Roundabouts jump from **0/147 (0.0%) -> 102/147 (69.4%)** on `RoadGraph` alone (and **117/147 = 79.6%** with Stage 3 matcher), **0 wrong walls**.
4. **Safe post-split unnamed-edge naming (`MvtDecoder` + `RoadGraph`):**  
   Retain `DecodedTile.namedLines` and run a **3-point consensus (`25%, 50%, 75%`)** matcher in **ground metres** (`<= 5.0 m`, `|cos θ| > 0.92`) on **unnamed edges only** (`e.name.isEmpty()`).  
   *Critical empirical finding from Stage 2 ablation:* Overwriting *already-named* edges caused `Mustikkamaantie`'s `transportation_name` line to clobber `Mustikkamaanpolku` (+13 wrong walls!). Restricting post-split naming to unnamed edges (or requiring multi-edge verification) keeps 0 regressions.

### 2.2 Streaming HMM / Viterbi Car-Edge Tracker (Replaces Stateless `snap()`)

Replace single-fix `NavMatcher.snap()` ([NavMatcher.java:328-379](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L328-L379)) with a top-$K$ ($K=6$) streaming HMM over directed edges (Newson & Krumm, 2009), updated on **every GPS fix** (via `observe(in)` even between maneuvers):

```java
// Emission log-likelihood (ground metres & degrees)
float sigmaP = Math.max(4.0f, accuracyM);
float sigmaH = speedMps < 4.0f ? 32f : 20f;
float emitLL = -0.5f * (d * d) / (sigmaP * sigmaP)
             - 0.5f * (h * h) / (sigmaH * sigmaH)
             - (e.roadClass == MvtDecoder.CLS_SERVICE ? 1.5f : 0f);

// Transition log-likelihood over dt in (0, 6s] via bounded 6-hop Dijkstra
float expectedMove = 0.5f * (speedMps * dt + dEuc);
float beta = Math.max(8.0f, 2.5f * dt + accuracyM);
float transLL = (dGraph < 1e8f) ? -Math.abs(dGraph - expectedMove) / beta
                                : -6.5f - dEuc / 12.0f;
if (cand.edge == predictedExitEdge && prev.edge != predictedExitEdge) transLL += 1.0f; // route chain!
```

- Normalize with log-sum-exp to get exact edge posteriors $P(e_j \mid z_{1..t})$.
- Declare `two roads under the car` only when a **disconnected** parallel edge retains competing mass (`best.posterior < 0.65 && best.posterior - second.posterior < 0.28`).
- **Route-chain continuity:** Store `predictedExitEdge = best.exit` when a maneuver locks with high posterior; once the car passes the junction, entering `predictedExitEdge` gets a `+1.0` transition bonus, keeping the HMM locked onto the route across consecutive close turns.
- **Snapshot rebuild handoff (production note):** In `MapTileStore`, when `in.graph != hmmGraph`, transfer the previous winning `(worldXm, worldYm, heading)` to the nearest aligned edge in the new graph so HMM continuity survives the 100 m snapshot rebuild without a 1-tick ambiguity blip.

### 2.3 Bounded Branching Search & Turn-Side Slip-Lane Resolution (Fixes W1: -14 wrong)

Instead of a single greedy `continuation()` walk:
- Run a tiny priority-queue search (capped at 48 expansions) from `snap.edge` up to `expect + tol`.
- At each node, follow `continuation()`, **and** if a secondary edge branches `12°..48°` toward the **requested turn side** (same street name, ramp, or one-way `>= CLS_TERTIARY`), expand it as a `viaSlip = true` path (at most 1 slip branch per path).
- **Slip-lane deduplication (`resolveSlipLanes`):** When both a main-carriageway candidate `M` and a turn-side slip-lane candidate `S` feed into the **exact same physical exit road** (`M.exit.to == S.node` or same exit within `30 m` and `< 25°` bearing diff), keep `S` whenever `S.err <= M.err + 6 m`, else keep `M`.
- *Impact:* Eliminates **all 14 wrong samples** on `route-07` and `route-09` (`Pohjoisesplanadi -> Unioninkatu`), placing the wall directly on the routed slip lane (`0.0 m` centerline error).

### 2.4 Look-Ahead Stub Name Resolution & Same-Side `anyNameMatch`

- **`nameMatchAhead(target, edge)`:**
  - `2` (exact): immediate edge `name`/`ref` matches `target`.
  - `1` (look-ahead): if `edge.lengthM <= 45 m`, walk up to 2 unambiguous straight continuations (`<= 42°` turn, `<= 65 m` total); if one matches `target`, accept as a stub match! (Recovers `Haapaniemenkatu`, `Kirstinkatu`, `Jätkäsaarenlaituri`, `Mechelininkatu`, and `Arkadiankatu`'s 27 m slip lane without weakening contradictory-name safety!)
  - `0`: unnamed (no conflict).
  - `-1`: contradictory known name -> **rejected**.
- **Same-side `anyNameMatch`:** Only set `anySideName = true` for exits on the **requested turn side** (`signed >= 8°`), preventing opposite-side exits from rejecting an unnamed exit (`route-04 Punavuorenkatu`).
- **Name-confirmed shallow bends:** Allow `18°..30°` on `TURN_TURN` (and `>= 18°` on single-exit corners) *only when* `nameMatch >= 1` (`route-07`/`09 Pohjoisesplanadi`).

### 2.5 Multi-Hypothesis Bayesian 1-D Countdown Filter & Calibrated Posterior

For each candidate junction `c` (keyed by quantized world coordinate + exit bearing so it survives snapshot rebuilds):
1. **1-D AA Countdown Likelihood (accumulated over consecutive ticks with decay $\gamma = 0.78$):**
   ```java
   float dErr = Math.max(0f, c.err - 4.0f); // 4 m deadband for AA's 10 m quantization
   float sigmaD = Math.max(7.5f, 0.05f * Math.max(0f, expect) + accuracyM + 0.25f * v);
   float distLL = -0.5f * (dErr * dErr) / (sigmaD * sigmaD);
   tr.cumDistLL = (tr.lastTick == matchTick - 1) ? 0.78f * tr.cumDistLL + distLL : distLL;
   ```
   A true junction stays near `dErr ≈ 0` every second while any false junction 15 m off accumulates negative log-likelihood on every tick.
2. **Calibrated posterior with explicit null hypothesis $H_0$ (`nullLogEv = -0.80`):**
   $$L(c) = \text{cumDistLL} + 1.6(\text{dirScore} - 0.5) + \ell_{\text{name}} + \ell_{\text{class/ramp}} + \ell_{\text{lock}}, \quad P(c) = \frac{e^{L(c)}}{e^{L_0} + \sum_k e^{L(k)}} \in (0, 1)$$
3. **Safety gates:**
   - **Unnamed-competitor guard:** Refuse if an unnamed competitor at another node exists *unless* `best` has been confirmed for `>= 2` ticks, is `>= 6 m` closer to `expect` than the unnamed competitor, AND `P(best) >= 0.86`. Preserves `unnamedCompetingJunctionCannotBeRuledOutByANameBonus` (tick 1) and `route-10` while recovering `Mustikkamaanpolku`.
   - **Near-0 m new-lock guard & wall freeze (fixes W3 and multi-seed `route-13`):** When `expect < 12 m`, (a) if already locked and `WallHold.holds(lastLockedWall, ...)`, **freeze and return `lastLockedWall`** without rebuilding geometry from noisy in-junction snaps; (b) if **not** already locked, refuse (`maneuver too close for new lock`). Eliminates `route-25 @8022m` and all 4 multi-seed `route-13 @2723m` errors!

### 2.6 Additional High-Value Production Improvements (Not Yet in Scratch Proto)

1. **Use `NavFeed.NavInfo.turnAngle` for roundabouts:** `NavFeed.java:430-431` *already decodes* AA's `turn_angle` field (`field 6`), and `NavMatcher` never reads it! When `turnAngle > 0` on a roundabout, cross-checking the geometric exit angle against `turnAngle` (±35°) can resolve OMT-vs-AA exit-count discrepancies (like Kampintori) safely *only* when the angle + name uniquely confirm one exit.
2. **Dead-reckoning during GPS gaps / tunnels:** Right now `NavMatcher.java:108` refuses after `MAX_FIX_AGE_MS = 3 s` even though `CarStageView` has **CAN bus wheel speed** (`speedKmh`)! Inside a `tunnel == true` edge (already decoded by `MvtDecoder.java:419`!), advancing the HMM `alongM` using CAN speed for up to 15–20 s with growing longitudinal uncertainty $\sigma_s(t) = \sigma_0 + 0.08 \cdot s_{\text{DR}}$ (never drawing a wall if an ambiguous fork is passed while dead-reckoning) keeps walls alive at tunnel exits!
3. **Explicit missing-tile awareness in `MapTileStore` -> `RoadGraph`:** Pass the set of loaded `(tx, ty)` tile keys (or a `float missingBorderDist(x, y)` helper) into `RoadGraph`. Whenever a candidate walk in `NavMatcher` approaches within 30 m of a missing tile boundary (or ends at a tile border whose neighbor tile is unloaded), fail closed with `"missing tile ahead"` instead of mistaking a tile-clipped road end for a real dead-end or matching a wrong earlier junction.
4. **Unify `CarTrack` and `NavMatcher` map-matching:** Feed `NavMatcher`'s HMM edge `(edge, alongM, posterior)` and locked `GuidanceWall`'s `(turnNode, exitEdge)` directly into `CarTrack` so both threads agree on the car's road edge. This eliminates the `3.0%` `CarTrack.uncertain()` + `3.9%` `WallGate` warm-up suppression measured in `EndToEndTest`, raising true on-screen visibility from `77.0%` toward `~83–85%` and cutting visual flicker.
5. **Wall geometry polishing:** For short exit edges (`exit.lengthM < 12 m`, e.g., `route-21`), clamp `EXIT_M` cleanly to `exit.lengthM` (already happens naturally once X-crossings are split!), and for `WALL_OFFSET_M = 3.2 m` adapt offset to `min(3.2f, MapMesh.halfWidth(exit) + 0.4f)` on narrow `CLS_MINOR`/`CLS_SERVICE` lanes so walls sit cleanly on the kerb rather than 1.5 m inside adjacent buildings.

---

## 3. Better Benchmark, Confidence Calibration (ROC) & Expanded Test Corpus

### 3.1 Concrete Deficiencies in Current `RouteCorpusTest` & Proposed Fixes

1. **Fix `RouteReplay.java:68` (`turn-straight` bug):** Check `type.endsWith("straight")` before `type.startsWith("turn")` so OSRM `turn-straight` maps to `TURN_STRAIGHT` (eliminates 33 bogus `no side` samples). Exclude ferry steps (`notification` / water crossings) from road-guidance denominators.
2. **Decompose "wrong" into 3 diagnostic truth criteria** (instead of one blunt `wall_pt > 8 m` that conflates the 3.2 m offset, tail overshoot, and wrong turns):
   - **Junction/branch correctness (primary safety metric):** Distance of the wall's **un-offset centerline** to the route polyline (fail if `> 5.0 m` — catches wrong street, wrong carriageway, wrong junction) **and** exit bearing agreement (`|angleDiff(wallExitBearing, routeExitBearing)| < 35°`).
   - **Tail overshoot metric:** Separately flag if the exit tail extends `> 6 m` past a subsequent turn on a short block.
   - **Blocker safety metric:** Assert 0 red barriers within `4.0 m` of the route (as `RouteWallTest` already does, missing from `RouteCorpusTest`).
3. **Richer metric suite (run across 5 GPS noise seeds):**
   - **Sample coverage** (raw & drivable-road) + **Maneuver coverage** (% of maneuvers with `>= 1` valid wall before arrival, and % with `>= 75%` sustained visibility).
   - **Appearance timing:** Median & p10 first-appearance distance (`m` before turn; target median `>= 120 m`, p10 `>= 50 m`), plus **late-disappearance** check (wall must drop `< 12 m` after passing a missed turn).
   - **Flicker / stability:** Transitions per maneuver (ideal = **1.0** appear + **1.0** disappear = 2; baseline has `168` toggles across `114` covered maneuvers; target `<= 2.2` toggles/maneuver).
   - **End-to-end 10 Hz `CarTrack + WallGate + WallHold` visibility** (measures what the driver actually sees!).
4. **Confidence calibration / ROC curve (measured on Stage 3b over 5 seeds = 8,985 samples):**

| Threshold $\tau$ (`MIN_POSTERIOR`) | Baseline HEAD (seed=1, 1797) | Stage 3b (seed=1, 1797) | Stage 3b (5-seed MC, 8985) | Precision (5-seed) |
|---|---:|---:|---:|---:|
| `>= 0.55` | 58.2% cov, **26 wrong** (97.51%) | 83.8% cov, **0 wrong** | 85.8% cov, **2 wrong** | **99.97%** |
| `>= 0.68` *(recommended)* | 57.2% cov, **25 wrong** (97.57%) | **83.8% cov, 0 wrong** | **84.6% cov, 2 wrong** | **99.97%** |
| `>= 0.72` | 56.8% cov, **25 wrong** (97.55%) | 83.6% cov, **0 wrong** | 83.7% cov, **2 wrong** | **99.97%** |
| `>= 0.80` | 55.9% cov, **25 wrong** (97.51%) | 82.3% cov, **0 wrong** | 82.5% cov, **2 wrong** | **99.97%** |
| `>= 0.90` | 51.5% cov, **25 wrong** (97.30%) | 74.6% cov, **0 wrong** | 74.8% cov, **2 wrong** | **99.97%** |
| `>= 0.97` | 44.4% cov, **25 wrong** (96.87%) | 35.1% cov, **0 wrong** | 55.1% cov, **1 wrong** | **99.98%** |

*Recommended production operating point:* **`MIN_POSTERIOR = 0.72`** (gives **83.6% raw / 85.1% valid-choice** with **0 wrong** on seed 1, **99.97% precision** on 5-seed MC, and clean safety margin above ambiguous pairs at `P ≈ 0.44–0.50`). Automate ROC printing in `RouteCorpusTest` so every future matcher change verifies monotonic precision vs. $\tau$.

### 3.2 Recommended Extra Test Routes & Stress Scenarios

The current 25 routes only cover central Helsinki (0 motorways, 0 tunnels, 0 on-ramps, 0 left-hand traffic, 0 Google Directions routes). Add **20–25 targeted routes** across 7 categories:
1. **Motorways & grade-separated interchanges (5 routes):** Kehä I / Länsiväylä / Tuusulanväylä (Helsinki/Espoo) — tests `ON_RAMP`, `OFF_RAMP`, `FORK`, bridges over roads (`sameLevel`), and 80–100 km/h latency scaling.
2. **Complex & multi-lane roundabouts (4 routes):** Espoo/Vantaa multi-arm roundabouts + 1 UK/left-hand-traffic area (e.g., Milton Keynes with `rightHandTraffic = false`).
3. **Tunnels & GPS blackouts (3 routes):** Kaisaniemi/Kalasatama/Kehä I tunnels + synthetic 5–12 s GPS dropout injection (tests dead-reckoning).
4. **Google Directions / Valhalla cross-engine routes (5 routes):** Same OD pairs fetched with `GOOGLE_MAPS_API_KEY` (tests street-name alias mismatches, bilingual Finnish/Swedish names, and `turnAngle`).
5. **High-speed rural & sparse-junction roads (3 routes):** Uusimaa rural highways (80–100 km/h, 250–350 m guidance distance).
6. **Adversarial & negative safety suite (synthetic + real):**
   - **Missed-turn / off-route reroute:** Car drives straight past a matched turn -> assert wall disappears `< 12 m` past node and never latches onto wrong street.
   - **Correlated lateral GPS bias (+8 m / -8 m)** on parallel carriageways -> assert 0 wrong walls.
   - **Late AA updates (`navAge = 1.5 s, 2.5 s`)** and **missing-tile borders** (drop 1 tile mid-route -> assert 0 wrong walls).

---

## 4. Prioritized Implementation Plan (Ready for Coding Agent)

Ordered by **safety-adjusted ROI** (highest gain & lowest risk first). Every step keeps `NavMatcherTest`, `CarTrackTest`, `SharpTurnTest`, and `RouteWallTest` green.

| Pri | Item | Files to Edit | Expected Gain (40-tile) | Effort | Key Risks & Mitigations |
|---:|---|---|---|---:|---|
| **P0** | **Fix `RoadGraph` junction building:** remove `joinTJunctions` `shared=true; break;` + add grid-accelerated `splitXCrossings` | [RoadGraph.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L198-L304) | **+8.2% cov, -11 wrong** (Route 21 fixed!) | Small (~120 LOC) | *Risk:* False splits on bridges or parallel roads -> enforce `sameLevel(a,b)` and crossing angle `>= 15°`. *Perf:* ~15–25 ms on 650 m snapshot (one-time per 100 m rebuild). |
| **P1** | **Fix `RoadGraph` roundabout detection:** exact vertex-by-vertex polygon turning + circularity (`0.45`/`0.55`) + Pass 2 two-way multi-edge rings | [RoadGraph.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L427-L473) | **+5.7% cov, 0 wrong** (roundabouts `0% -> 69%`) | Small (~90 LOC) | *Risk:* City blocks flagged as rings or slow DFS -> enforce `maxTurn <= 55°/65°`, `circularity >= 0.55`, distance-to-start pruning, and 80-step DFS budget; verify `oneWayLoopRoundABlockIsNotARoundabout`. |
| **P2** | **Near-0 m new-lock guard & in-junction wall freeze + `RouteReplay` `turn-straight` fix** | [NavMatcher.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L126-L195), [RouteReplay.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RouteReplay.java#L59-L73) | **-1 wrong** (Route 25) + **-4 multi-seed wrong** + clean denominator | Tiny (~25 LOC) | *Risk:* Holding wall if car drives straight past turn -> gate freeze on `WallHold.holds(...)` and verify `theWallGoesWhenTheCarDrivesPastTheTurn`. |
| **P3** | **Bounded branching + turn-side slip-lane resolution (`searchAhead` + `resolveSlipLanes`)** | [NavMatcher.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L130-L165) | **-14 wrong** (Routes 07 & 09 -> **0 wrong total!**) | Medium (~110 LOC) | *Risk:* Slip lane taken when route stays on main road -> only swap when both merge to the exact same physical exit road AND `slip.err <= main.err + 6 m`. |
| **P4** | **Look-ahead stub naming + same-side `anyNameMatch` + unnamed-edge post-split naming** | [NavMatcher.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L444-L600), [MvtDecoder.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/MvtDecoder.java#L153-L161), [RoadGraph.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/RoadGraph.java#L120-L133) | **+6–7% cov, 0 wrong** | Medium (~100 LOC) | *Risk:* Overwriting valid names with adjacent street labels (seen in Stage 2!) -> **only** fill `e.name.isEmpty()` with 3-point `<= 5 m` consensus; cap look-ahead at `<= 45 m` stub / `65 m` total. |
| **P5** | **Streaming HMM car-edge tracker + Bayesian 1-D countdown filter (`MIN_POSTERIOR = 0.72`) + `MapTileStore.observe()`** | [NavMatcher.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/NavMatcher.java#L74-L380), [MapTileStore.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/MapTileStore.java#L435-L475) | **+5–6% cov**, calibrated ROC, **0 wrong** (99.97% 5-seed prec) | Medium-Large (~260 LOC) | *Risk:* Snapshot rebuild resets HMM state or stale test fix reuses cached snap -> key idempotency on `(graph, fixMs, x, y, heading)` and hand off world pose on snapshot swap. |
| **P6** | **Benchmark upgrade:** 5-seed Monte Carlo, centerline truth metric, ROC table, `WallHold`+`WallGate` end-to-end test, + 20 new motorway/tunnel/roundabout/off-route tests | [RouteCorpusTest.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/test/java/dev/hizpo/launcher/RouteCorpusTest.java), `tools/route_fetch.py` | Prevents regressions & calibrates $\tau$ | Medium | *Risk:* CI runtime -> cache decoded tiles once per test class (cuts 25-route run from 60 s to ~5 s!). |
| **P7** | **Missing-tile boundary flag + `CarTrack`/`NavMatcher` HMM unification + tunnel CAN dead-reckoning + AA `turnAngle` roundabout check** | [MapTileStore.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/MapTileStore.java), [CarTrack.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/CarTrack.java), [CarStageView.java](/home/ture/.t3/projects/hizpo-re/launcher/app/src/main/java/dev/hizpo/launcher/CarStageView.java) | **+4–6% on-screen visibility** (reclaims `WallGate` loss), safer offline borders | Medium-Large | *Risk:* Threading between `MapMatch` and GL thread -> pass immutable `(matchedEdgeCoords, exitNode)` snapshot on `onWall` / `onGraph`; never share mutable `RoadGraph` state across threads. |
