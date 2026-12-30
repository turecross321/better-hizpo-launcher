package dev.hizpo.launcher;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Prototype Stage 3 NavMatcher:
 *  - Streaming HMM / Viterbi road-edge map matcher (replaces stateless single-fix snap)
 *  - Look-ahead street name resolution across short crossover/stub edges (<= 45m)
 *  - Same-side anyNameMatch scope fix
 *  - Bounded branching path search with turn-side slip-lane awareness & merge resolution
 *  - Multi-hypothesis Bayesian maneuver junction filter using AA's 1-D countdown history
 *  - Calibrated posterior probability P(H_best | obs_{1..t}) in [0, 1]
 *  - Near-0m new-lock guard + through-junction lock persistence
 */
final class NavMatcher {
    static final float MAX_ACCURACY_M = 15f;
    static final long MAX_FIX_AGE_MS = 3_000L;
    static final long MAX_HEADING_AGE_MS = 30_000L;
    static final long MAX_NAV_AGE_MS = 6_000L;
    static final float MAX_GUIDANCE_DIST_M = 350f;

    // Posterior & hysteresis thresholds (calibrated via ROC)
    static float MIN_POSTERIOR = 0.68f;
    static final float KEEP_POSTERIOR = 0.56f;
    static final float KEEP_ACCURACY_M = 20f;
    private static final int MAX_WALK_EDGES = 30;
    private static final float APPROACH_M = 18f, EXIT_M = 26f, WALL_OFFSET_M = 3.2f;
    private static final float NEXT_STEP_MAX_SEARCH_M = 120f;

    // Road-surface route highlight extraction constants
    static final float ROUTE_TRAIL_M = 14f;
    static final float ROUTE_MAX_AHEAD_M = 175f;
    static final float ROUTE_MIN_AHEAD_M = 22f;
    static final float ROUTE_MANEUVER_MARGIN_M = 8f;
    static final float ROUTE_FORK_SETBACK_M = 4f;
    static final float ROUTE_EXIT_M = 32f;
    static final float ROUTE_WIDTH_RATIO = 0.86f;

    static final class Input {
        RoadGraph graph;
        double originXm, originYm, cosLat;
        double carXm, carYm;
        float headingDeg;
        float accuracyM;
        float speedMps;
        long nowMs, fixMs, headingMs, navMs, navAliveMs;
        NavFeed.NavInfo nav;
    }

    static final class GuidanceWall {
        final double originXm, originYm, cosLat;
        final float[] xy;
        final float confidence;
        final String what;
        final List<RoadGraph.Edge> routeEdges;
        final RoadGraph.Edge exitEdge;
        final RoadGraph.Node turnNode;
        final float turnAngleDeg;
        final float exitBearingDeg;
        final boolean complexJunction;
        final RoadGraph graph;
        final List<float[]> extraWalls;

        GuidanceWall(double originXm, double originYm, double cosLat, float[] xy, float confidence, String what) {
            this(originXm, originYm, cosLat, xy, confidence, what,
                    Collections.emptyList(), null, null, 0f, Float.NaN, false, null, Collections.emptyList());
        }

        GuidanceWall(double originXm, double originYm, double cosLat, float[] xy, float confidence, String what,
                     List<RoadGraph.Edge> routeEdges, RoadGraph.Edge exitEdge, RoadGraph.Node turnNode,
                     float turnAngleDeg, float exitBearingDeg, boolean complexJunction, RoadGraph graph) {
            this(originXm, originYm, cosLat, xy, confidence, what,
                    routeEdges, exitEdge, turnNode, turnAngleDeg, exitBearingDeg, complexJunction, graph, Collections.emptyList());
        }

        GuidanceWall(double originXm, double originYm, double cosLat, float[] xy, float confidence, String what,
                     List<RoadGraph.Edge> routeEdges, RoadGraph.Edge exitEdge, RoadGraph.Node turnNode,
                     float turnAngleDeg, float exitBearingDeg, boolean complexJunction, RoadGraph graph,
                     List<float[]> extraWalls) {
            this.originXm = originXm;
            this.originYm = originYm;
            this.cosLat = cosLat;
            this.xy = xy;
            this.confidence = confidence;
            this.what = what;
            this.routeEdges = routeEdges != null
                    ? Collections.unmodifiableList(new ArrayList<>(routeEdges))
                    : Collections.emptyList();
            this.exitEdge = exitEdge;
            this.turnNode = turnNode;
            this.turnAngleDeg = turnAngleDeg;
            this.exitBearingDeg = exitBearingDeg;
            this.complexJunction = complexJunction;
            this.graph = graph;
            this.extraWalls = extraWalls != null && !extraWalls.isEmpty()
                    ? Collections.unmodifiableList(new ArrayList<>(extraWalls))
                    : Collections.emptyList();
        }
    }

    static final class NavRoute {
        final double originXm, originYm, cosLat;
        final float[] xy;            // centerline [e0, n0, e1, n1, ...] in snapshot-local metres
        final float[] halfW;         // per-vertex route ribbon half-width in metres (length == xy.length / 2)
        final float carAlongM;       // arc-length from xy[0] to car projection at match time
        final float totalLengthM;    // total centerline arc-length in metres
        final float endFadeM;        // far-end fade distance (8 m maneuver exit, 14 m straight walk)
        final boolean hasManeuver;   // true = Regime 1 (locked maneuver), false = Regime 2 (straight continuation)
        final double anchorXm, anchorYm; // world-space anchor ~15 m ahead of car along route (for WallGate)

        NavRoute(double originXm, double originYm, double cosLat, float[] xy, float[] halfW,
                 float carAlongM, float totalLengthM, float endFadeM, boolean hasManeuver,
                 double anchorXm, double anchorYm) {
            this.originXm = originXm;
            this.originYm = originYm;
            this.cosLat = cosLat;
            this.xy = xy;
            this.halfW = halfW;
            this.carAlongM = carAlongM;
            this.totalLengthM = totalLengthM;
            this.endFadeM = endFadeM;
            this.hasManeuver = hasManeuver;
            this.anchorXm = anchorXm;
            this.anchorYm = anchorYm;
        }
    }

    /** Speed- and AA-quantization-step-adaptive staleness check (keeps 20/50/100 m steps alive up to 14 s). */
    static boolean navStale(long navAgeMs, int distanceMeters, float speedMps) {
        if (speedMps <= 1.5f) return false;
        if (navAgeMs <= MAX_NAV_AGE_MS) return false;
        if (navAgeMs > 14_000L) return true;
        float stepM = distanceMeters >= 240 ? 100f : distanceMeters >= 90 ? 50f : 20f;
        float driftedM = speedMps * (navAgeMs / 1000f);
        return driftedM > stepM + 20f;
    }

    String reason = "";
    static boolean DEBUG;
    String debugInfo = "";

    // ---------------- HMM Car-Edge State ----------------
    private static final class EdgeHyp {
        final RoadGraph.Edge edge;
        final float alongM;
        final float distM;
        final float hdgErr;
        float logProb;
        float posterior;
        EdgeHyp(RoadGraph.Edge e, float along, float d, float h, float lp) {
            this.edge = e; this.alongM = along; this.distM = d; this.hdgErr = h; this.logProb = lp;
        }
    }

    private RoadGraph hmmGraph;
    private double hmmOriginXm = Double.NaN, hmmOriginYm, hmmCosLat = 1.0;
    private List<EdgeHyp> hmmState = new ArrayList<>(6);
    private long lastFixMs = Long.MIN_VALUE;
    private double lastFixXm = Double.NaN, lastFixYm;
    private float lastHeading = Float.NaN;
    private String lastCurrentRoadNorm = "";
    private String lastRawCurrentRoad = "", lastNormCurrentRoad = "";
    private final List<RoadGraph.Edge> nearBuf = new ArrayList<>(32);
    private RoadGraph.Edge predictedExitEdge; // route-chain continuity from previous locked maneuver
    private final List<RoadGraph.Edge> hmmTrail = new ArrayList<>(4);

    // ---------------- Multi-Hypothesis Maneuver State ----------------
    private static final class HypTrack {
        float cumDistLL;
        int seenCount;
        int lastTick;
        long lastNavMs = Long.MIN_VALUE;
        boolean wasLocked;
        float lastErr;
    }

    private String lockKey = "", lockBaseKey = "", lockRoad = "";
    private double lockXm = Double.NaN, lockYm;
    private float lockExitBearing;
    private GuidanceWall lastLockedWall;
    private Candidate lastCandidate;
    private Candidate lastNextCandidate;
    private NavFeed.Step lastNextStepSearched;
    private RoadGraph candidateGraph;
    private final Map<Long, HypTrack> hypTracks = new HashMap<>();
    private int matchTick;
    private float lastBlockerLimitM = Float.NaN;
    private final Set<RoadGraph.Edge> lastGuardedEdges = new HashSet<>(16);

    void reset() {
        lockXm = Double.NaN;
        lockKey = "";
        lockBaseKey = "";
        lockRoad = "";
        lastLockedWall = null;
        lastCandidate = null;
        lastNextCandidate = null;
        lastNextStepSearched = null;
        candidateGraph = null;
        hypTracks.clear();
        hmmState.clear();
        hmmGraph = null;
        hmmOriginXm = Double.NaN;
        lastFixMs = Long.MIN_VALUE;
        lastFixXm = Double.NaN;
        lastHeading = Float.NaN;
        lastCurrentRoadNorm = "";
        lastRawCurrentRoad = "";
        lastNormCurrentRoad = "";
        predictedExitEdge = null;
        hmmTrail.clear();
        lastBlockerLimitM = Float.NaN;
        lastGuardedEdges.clear();
        reason = "";
    }

    private GuidanceWall refuse(String why) {
        reason = why;
        return null;
    }

    private String normalizeCurrentRoad(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.equals(lastRawCurrentRoad)) return lastNormCurrentRoad;
        lastRawCurrentRoad = raw;
        lastNormCurrentRoad = normalize(raw);
        return lastNormCurrentRoad;
    }

    /** Feed GPS observation even when no maneuver wall is active (keeps HMM car-edge belief warm). */
    void observe(Input in) {
        if (in == null || in.graph == null || in.graph.edges.isEmpty()) return;
        if (in.accuracyM <= 0f || in.accuracyM > MAX_ACCURACY_M) return;
        long fixAge = in.nowMs - in.fixMs, headingAge = in.nowMs - in.headingMs;
        if (fixAge > MAX_FIX_AGE_MS || Float.isNaN(in.headingDeg) || headingAge > MAX_HEADING_AGE_MS) return;
        float cx = (float) ((in.carXm - in.originXm) * in.cosLat), cy = (float) ((in.carYm - in.originYm) * in.cosLat);
        String currentRoadNorm = in.nav != null ? normalizeCurrentRoad(in.nav.currentRoad) : "";
        updateHmm(in.graph, cx, cy, in.carXm, in.carYm, in.cosLat, in.headingDeg, in.accuracyM, Math.max(0f, in.speedMps), in.fixMs, currentRoadNorm);
    }

    GuidanceWall match(Input in) {
        NavFeed.NavInfo nav = in.nav;
        if (in.graph == null || in.graph.edges.isEmpty()) return refuse("no map");
        if (nav == null || !nav.active) {
            lockKey = ""; lastLockedWall = null; lastNextCandidate = null; lastNextStepSearched = null; hypTracks.clear();
            return refuse("no navigation");
        }
        int ev = NavFeed.refineTurnEventByAngle(nav.turnEvent, nav.turnAngle);
        boolean roundabout = ev == NavFeed.TURN_ROUNDABOUT_ENTER || ev == NavFeed.TURN_ROUNDABOUT_EXIT
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
        boolean branch = ev == NavFeed.TURN_FORK || ev == NavFeed.TURN_OFF_RAMP;
        boolean turn = ev == NavFeed.TURN_TURN || ev == NavFeed.TURN_SLIGHT_TURN || ev == NavFeed.TURN_SHARP_TURN
                || ev == NavFeed.TURN_ON_RAMP;
        if (!roundabout && !branch && !turn) {
            lastLockedWall = null;
            return refuse("no wall for event " + ev);
        }
        if (turn || branch) {
            if (nav.turnSide != NavFeed.SIDE_LEFT && nav.turnSide != NavFeed.SIDE_RIGHT) return refuse("no side");
        }
        if (nav.distanceMeters < 0 || nav.distanceMeters > MAX_GUIDANCE_DIST_M) return refuse("distance " + nav.distanceMeters);
        if (in.accuracyM <= 0f || in.accuracyM > KEEP_ACCURACY_M) return refuse("gps accuracy " + in.accuracyM);
        long fixAge = in.nowMs - in.fixMs, headingAge = in.nowMs - in.headingMs, navAge = Math.max(0L, in.nowMs - in.navMs);
        long navAliveAge = Math.max(0L, in.nowMs - (in.navAliveMs > 0L ? in.navAliveMs : in.navMs));
        if (fixAge > MAX_FIX_AGE_MS) return refuse("gps fix old");
        if (Float.isNaN(in.headingDeg) || headingAge > MAX_HEADING_AGE_MS) return refuse("no heading");
        float v = Math.max(0f, in.speedMps);
        if (navStale(navAliveAge, nav.distanceMeters, v)) return refuse("navigation message old");

        String baseKey = ev + ":" + nav.turnSide + ":" + nav.turnNumber;
        String key = baseKey + ":" + nav.road;
        if (!key.equals(lockKey)) {
            boolean roadRefinement = lastLockedWall != null && baseKey.equals(lockBaseKey)
                    && (nav.road.isEmpty() || lockRoad.isEmpty() || roadNamesCompatible(nav.road, lockRoad))
                    && !Double.isNaN(lockXm)
                    && Math.abs(Math.hypot(in.carXm - lockXm, in.carYm - lockYm) * in.cosLat - nav.distanceMeters) <= 25f;
            if (roadRefinement) {
                lockKey = key;
                lockRoad = nav.road;
            } else {
                lockKey = key;
                lockBaseKey = baseKey;
                lockRoad = nav.road;
                lockXm = Double.NaN;
                lastLockedWall = null;
                lastCandidate = null;
                lastNextCandidate = null;
                lastNextStepSearched = null;
                candidateGraph = null;
                hypTracks.clear();
                matchTick = 0;
                lastBlockerLimitM = Float.NaN;
                lastGuardedEdges.clear();
            }
        }
        if (lastLockedWall == null && in.accuracyM > MAX_ACCURACY_M) return refuse("gps accuracy " + in.accuracyM);
        matchTick++;

        float cx = (float) ((in.carXm - in.originXm) * in.cosLat), cy = (float) ((in.carYm - in.originYm) * in.cosLat);
        String currentRoadNorm = normalizeCurrentRoad(nav.currentRoad);
        Snap snap = updateHmm(in.graph, cx, cy, in.carXm, in.carYm, in.cosLat, in.headingDeg, in.accuracyM, v, in.fixMs, currentRoadNorm);
        if (snap == null || snap.ambiguous) {
            if (lastLockedWall != null && nav.distanceMeters <= 28
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            return refuse(snap == null ? "not on a known road" : "two roads under the car");
        }

        float expect = nav.distanceMeters + v * (fixAge - navAge) / 1000f;
        float expectHi = nav.distanceMeters >= 140 ? Math.max(expect, nav.distanceMeters) : expect;
        if (expect < -in.accuracyM) {
            if (expect >= -18f && lastLockedWall != null
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            lockXm = Double.NaN;
            return refuse("maneuver already passed");
        }
        float tol = 8f + 0.10f * Math.max(0f, expect) + in.accuracyM + 0.35f * v;

        // Bounded branching path search ahead from snap.edge
        String target = normalize(nav.road);
        List<Candidate> cands = new ArrayList<>(6);
        boolean routeUncertain = searchAhead(snap, expect, expectHi, tol, nav, target, roundabout, branch, cands);

        // Deduplicate & resolve slip-lane vs main-carriageway pairs leading to the exact same physical exit road
        resolveSlipLanes(cands, expect);
        // Disambiguate parallel near-vs-far dual carriageways (RHT/LHT + explicit oneway preference)
        resolveDualCarriageway(cands, nav);

        if (DEBUG) {
            StringBuilder b = new StringBuilder("snap " + snap.edge.name + "(p=" + String.format(Locale.US, "%.2f", snap.posterior) + ") toEnd "
                    + Math.round(snap.distToEnd) + " expect " + Math.round(expect) + " tol " + Math.round(tol) + " cands");
            for (Candidate c : cands) b.append(" {").append(c.what).append(String.format(Locale.US, " err=%.0f nm=%d slip=%s}", c.err, c.nameMatch, c.viaSlip ? "1" : "0"));
            debugInfo = b.toString();
        }

        if (routeUncertain && cands.isEmpty()) {
            if (lastLockedWall != null && expect <= 24f
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            return refuse("route ahead ambiguous");
        }

        // If we already had a high-confidence locked wall and the car is right at/inside the junction
        if (cands.isEmpty()) {
            if (lastLockedWall != null && expect <= 24f
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            return refuse("no matching junction near " + Math.round(expect) + " m");
        }

        // Update multi-hypothesis Bayesian tracks using 1-D AA countdown likelihood
        float sigmaD = Math.max(7.5f, 0.05f * Math.max(0f, expect) + in.accuracyM + 0.25f * v);
        boolean anyUnnamedComp = false;
        for (Candidate c : cands) {
            long hkey = hypKey(in.originXm + c.node.x / in.cosLat, in.originYm + c.node.y / in.cosLat, in.cosLat, c.exit.startBearingDeg);
            HypTrack tr = hypTracks.get(hkey);
            if (tr == null) {
                tr = new HypTrack();
                hypTracks.put(hkey, tr);
            }
            // Deadband of 4m for AA's 10m distance quantization
            float dErr = Math.max(0f, c.err - 4.0f);
            float distLL = -0.5f * (dErr * dErr) / (sigmaD * sigmaD);
            // The same AA countdown is matched at 4 Hz; it is one observation, not four.
            if (tr.lastNavMs != in.navMs) {
                if (matchTick - tr.lastTick <= 3) {
                    tr.cumDistLL = 0.65f * tr.cumDistLL + 0.35f * distLL;
                    tr.seenCount++;
                } else {
                    tr.cumDistLL = distLL;
                    tr.seenCount = 1;
                }
                tr.lastNavMs = in.navMs;
            }
            tr.lastTick = matchTick;
            tr.lastErr = c.err;
            c.track = tr;

            // Compute total log-evidence for candidate c
            float dirLL = 1.6f * (c.dirScore - 0.5f);
            float nameLL = 0f;
            if (c.nameMatch == 2) nameLL = 1.9f;
            else if (c.nameMatch == 1) nameLL = 1.4f;
            float clsLL = 0f;
            if (c.exit.roadClass == MvtDecoder.CLS_SERVICE && c.nameMatch == 0) clsLL -= 0.6f;
            if (c.exit.ramp && (ev == NavFeed.TURN_ON_RAMP || ev == NavFeed.TURN_OFF_RAMP)) clsLL += 0.7f;
            if (c.viaSlip) clsLL += 0.15f; // slight tie-break in favor of dedicated turn-side slip lane
            float lockLL = tr.wasLocked ? 0.65f : 0f;
            float trackLL = tr.seenCount >= 2 && c.err <= 8f ? Math.min(0.45f, 0.15f * (tr.seenCount - 1)) : 0f;

            c.logEvidence = tr.cumDistLL + dirLL + nameLL + clsLL + lockLL + trackLL;
        }

        // Null hypothesis baseline log-evidence (calibrated so clean single unnamed turn -> P~0.80, equal pair -> P~0.44)
        float nullLogEv = -0.80f;
        float maxL = nullLogEv;
        for (Candidate c : cands) if (c.logEvidence > maxL) maxL = c.logEvidence;
        double sumExp = Math.exp(nullLogEv - maxL);
        for (Candidate c : cands) sumExp += Math.exp(c.logEvidence - maxL);
        for (Candidate c : cands) {
            c.posterior = (float) (Math.exp(c.logEvidence - maxL) / sumExp);
        }

        cands.sort((a, b) -> Float.compare(b.posterior, a.posterior));
        Candidate best = cands.get(0);

        // Near-0m guard: if already locked & car is on the wall, freeze wall geometry inside the junction (no last-second approach jump);
        // if NOT locked yet, refuse new locks when expect < 12m (prevents overshooting onto the next junction!).
        if (expect < 12f) {
            if (lastLockedWall != null
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            boolean safeCloseNameLock = expect >= 6f && cands.size() == 1
                    && best.nameMatch >= 1 && best.posterior >= 0.85f && best.err <= 10f;
            if (!best.track.wasLocked && !safeCloseNameLock) return refuse("maneuver too close for new lock");
        }

        // Check routeUncertain: if an ambiguous fork preceded best, require stronger posterior
        if (routeUncertain && best.posterior < 0.88f) {
            if (lastLockedWall != null && expect <= 24f
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            return refuse("route ahead ambiguous");
        }

        // Conservative unnamed-competitor check: on tick 1 OR if an unnamed competitor at another node
        // is actually closer to expect than best, refuse (preserves unnamedCompetingJunctionCannotBeRuledOutByANameBonus)
        for (int i = 1; i < cands.size(); i++) {
            Candidate other = cands.get(i);
            if (best.node != other.node && (unnamed(best.exit) || unnamed(other.exit))) {
                boolean clearlyCloserOverTime = best.track.seenCount >= 2 && best.err + 6f < other.err && best.posterior >= 0.86f;
                if (!clearlyCloserOverTime) {
                    if (lastLockedWall != null && expect <= 24f
                            && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                        reason = "ok hold-in-junction";
                        return lastLockedWall;
                    }
                    return refuse("ambiguous junction with unnamed exit");
                }
            }
        }

        float secondPost = cands.size() > 1 ? cands.get(1).posterior : 0f;
        boolean keepLocked = best.track.wasLocked && lastLockedWall != null
                && best.posterior >= KEEP_POSTERIOR
                && (cands.size() == 1 || (best.posterior - secondPost) >= 0.14f)
                && best.err <= tol * 1.15f;
        if (best.posterior < MIN_POSTERIOR && !keepLocked) {
            if (lastLockedWall != null && expect <= 24f
                    && WallHold.holds(lastLockedWall, in.carXm, in.carYm, in.headingDeg, in.accuracyM, fixAge)) {
                reason = "ok hold-in-junction";
                return lastLockedWall;
            }
            if (cands.size() > 1) return refuse("ambiguous: " + best.what + " vs " + cands.get(1).what);
            return refuse("weak match " + String.format(Locale.US, "%.2f", best.posterior));
        }

        if (!best.viaSlip && best.exit.lengthM <= 30f && !best.approach.name.isEmpty()) {
            for (RoadGraph.Edge incoming : best.exit.to.in) {
                if (incoming != best.exit && incoming != best.exit.reverse && incoming.oneway
                        && incoming.name.equals(best.approach.name)
                        && Math.abs(RoadGraph.angleDiff(best.approach.endBearingDeg, incoming.endBearingDeg)) < 110f
                        && Math.abs(RoadGraph.angleDiff(incoming.endBearingDeg, best.exit.endBearingDeg)) >= 20f)
                    return refuse("competing slip-lane approach");
            }
        }
        float[] path = buildPath(best, best.chain);
        if (path == null) return refuse("no path");

        // Mark winning hypothesis as locked & update route-chain continuity hint
        for (HypTrack tr : hypTracks.values()) tr.wasLocked = false;
        best.track.wasLocked = true;
        lockXm = in.originXm + best.node.x / in.cosLat;
        lockYm = in.originYm + best.node.y / in.cosLat;
        lockExitBearing = best.exit.startBearingDeg;
        predictedExitEdge = best.exit;
        reason = "ok " + best.what;
        List<RoadGraph.Edge> routeEdges = new ArrayList<>(best.chain.size() + best.ring.size() + 1);
        routeEdges.addAll(best.chain);
        for (RoadGraph.Edge re : best.ring) {
            if (re != best.approach) routeEdges.add(re);
        }
        routeEdges.add(best.exit);
        float turnAngleDeg = RoadGraph.angleDiff(best.approach.endBearingDeg, best.exit.startBearingDeg);
        boolean complex = computeComplexJunction(best, turnAngleDeg);
        List<float[]> extraWalls = Collections.emptyList();
        Candidate nextCand = null;
        NavFeed.Step nextStep = !nav.upcomingSteps.isEmpty() ? nav.upcomingSteps.get(0) : null;
        if (nextStep != null) {
            Candidate cand2 = findNextStepCandidate(in.graph, best.exit, nextStep, NEXT_STEP_MAX_SEARCH_M);
            if (cand2 != null && cand2.node != best.node && !best.chain.contains(cand2.exit)) {
                float[] nextWallXy = buildPath(cand2, cand2.chain);
                if (nextWallXy != null) {
                    extraWalls = Collections.singletonList(nextWallXy);
                    nextCand = cand2;
                }
            }
        }
        GuidanceWall wall = new GuidanceWall(in.originXm, in.originYm, in.cosLat, path, best.posterior, best.what,
                routeEdges, best.exit, best.node, turnAngleDeg, best.exit.startBearingDeg, complex, in.graph, extraWalls);
        lastLockedWall = wall;
        lastCandidate = best;
        lastNextCandidate = nextCand;
        lastNextStepSearched = nextStep;
        candidateGraph = in.graph;
        return wall;
    }

    private static boolean computeComplexJunction(Candidate c, float turnAngleDeg) {
        if (!c.ring.isEmpty()) return true;
        int outArms = 0, sameSideArms = 0;
        float turnSign = Math.signum(turnAngleDeg);
        for (RoadGraph.Edge o : c.node.out) {
            if (o == c.approach.reverse || o.roundabout || o.roadClass == MvtDecoder.CLS_SERVICE || o.suspectWrongWay) continue;
            outArms++;
            float d = RoadGraph.angleDiff(c.approach.endBearingDeg, o.startBearingDeg);
            if (turnSign != 0f && d * turnSign > 0f
                    && Math.abs(RoadGraph.angleDiff(c.exit.startBearingDeg, o.startBearingDeg)) <= 55f) {
                sameSideArms++;
            }
        }
        boolean staggered = false;
        if (c.exit.lengthM <= 35f) {
            RoadGraph.Edge cont = continuation(c.exit.to, c.exit);
            if (cont != null && cont != AMBIGUOUS) {
                if (Math.abs(RoadGraph.angleDiff(c.exit.endBearingDeg, cont.startBearingDeg)) > 45f) staggered = true;
            } else {
                boolean hasStraight = false, hasSharp = false;
                for (RoadGraph.Edge o2 : c.exit.to.out) {
                    if (o2 == c.exit.reverse || o2.roundabout || o2.roadClass == MvtDecoder.CLS_SERVICE || o2.suspectWrongWay) continue;
                    float b2 = Math.abs(RoadGraph.angleDiff(c.exit.endBearingDeg, o2.startBearingDeg));
                    if (b2 <= 30f) hasStraight = true;
                    if (b2 > 45f) hasSharp = true;
                }
                if (!hasStraight && hasSharp) staggered = true;
            }
        }
        return Math.abs(turnAngleDeg) >= 105f || outArms >= 4 || sameSideArms >= 2 || staggered;
    }

    private static long hypKey(double xm, double ym, double cosLat, float bearing) {
        long gx = Math.round(xm * cosLat / 4.0);
        long gy = Math.round(ym * cosLat / 4.0);
        long gb = Math.round(((bearing % 360f) + 360f) % 360f / 20f) % 18;
        return (gx * 73856093L) ^ (gy * 19349663L) ^ (gb * 83492791L);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // HMM Car-Edge Map Matching

    private static final class Snap {
        RoadGraph.Edge edge;
        float distToEnd;
        boolean ambiguous;
        float posterior;
    }

    private Snap updateHmm(RoadGraph g, float cx, float cy, double carXm, double carYm, double cosLat,
                           float heading, float accuracy, float speedMps, long fixMs, String currentRoadNorm) {
        String roadNorm = currentRoadNorm != null ? currentRoadNorm : "";
        // Idempotent if called twice for the same fix on the same graph
        if (g == hmmGraph && fixMs == lastFixMs && !Double.isNaN(lastFixXm)
                && Math.abs(carXm - lastFixXm) < 1e-6 && Math.abs(carYm - lastFixYm) < 1e-6
                && heading == lastHeading && roadNorm.equals(lastCurrentRoadNorm) && !hmmState.isEmpty()) {
            return snapFromState();
        }

        float dt = lastFixMs == Long.MIN_VALUE ? -1f : (fixMs - lastFixMs) / 1000f;
        boolean useTransition = g == hmmGraph && !hmmState.isEmpty() && dt > 0f && dt <= 6.0f;
        boolean useSnapHandoff = g != hmmGraph && !hmmState.isEmpty() && !Double.isNaN(hmmOriginXm) && dt > 0f && dt <= 6.0f;
        double originXm = carXm - cx / cosLat, originYm = carYm - cy / cosLat;

        // Standing still: GPS position wanders 2-6 m without real motion. Keep the locked road-edge belief
        // steady so traffic-light or parked GPS drift cannot flip onto a parallel road or trigger ambiguity.
        if (useTransition && speedMps < 0.5f && !Double.isNaN(lastFixXm)) {
            float dStill = (float) (Math.hypot(carXm - lastFixXm, carYm - lastFixYm) * cosLat);
            if (dStill < Math.max(10f, 1.5f * accuracy)
                    && Math.abs(RoadGraph.angleDiff(heading, lastHeading)) <= 35f
                    && roadNorm.equals(lastCurrentRoadNorm)) {
                lastFixMs = fixMs;
                return snapFromState();
            }
        }

        float radius = Math.max(12f, Math.min(28f, 8f + 1.5f * accuracy));
        nearBuf.clear();
        g.nearEdges(cx, cy, radius, nearBuf);

        float sigmaP = Math.max(4.0f, accuracy);
        float sigmaH = speedMps < 4.0f ? 32f : 20f;
        List<EdgeHyp> curr = new ArrayList<>(12);
        RoadGraph.Edge prevBestEdge = (!useTransition || hmmState.isEmpty()) ? null : hmmState.get(0).edge;
        for (int ni = 0, nn = nearBuf.size(); ni < nn; ni++) {
            RoadGraph.Edge e = nearBuf.get(ni);
            boolean turnEdge = useTransition && (e == predictedExitEdge
                    || e == prevBestEdge
                    || (prevBestEdge != null && prevBestEdge.to == e.from && e != prevBestEdge.reverse)
                    || (lastCandidate != null && (e == lastCandidate.exit || (lastCandidate.ring != null && lastCandidate.ring.contains(e)))));
            float maxH = turnEdge ? 68f : 42f;
            float[] xy = e.xy;
            float acc = 0f, bestEmit = Float.NEGATIVE_INFINITY, bestAlong = 0f, bestD = 0f, bestH = 0f;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                float ax = xy[i], ay = xy[i + 1], bx = xy[i + 2], by = xy[i + 3];
                float vx = bx - ax, vy = by - ay;
                float seg = (float) Math.hypot(vx, vy);
                if (seg < 0.05f) continue;
                float t = Math.max(0f, Math.min(1f, ((cx - ax) * vx + (cy - ay) * vy) / (seg * seg)));
                float qx = ax + t * vx, qy = ay + t * vy;
                float d = (float) Math.hypot(cx - qx, cy - qy);
                if (d <= radius) {
                    float h = Math.abs(RoadGraph.angleDiff(heading, RoadGraph.bearing(vx, vy)));
                    if (h <= maxH) {
                        float emit = -0.5f * (d * d) / (sigmaP * sigmaP) - 0.5f * (h * h) / (sigmaH * sigmaH)
                                - (e.roadClass == MvtDecoder.CLS_SERVICE ? 1.5f : 0f)
                                - (e.suspectWrongWay ? 2.5f : 0f);
                        if (emit > bestEmit) {
                            bestEmit = emit;
                            bestAlong = acc + t * seg;
                            bestD = d;
                            bestH = h;
                        }
                    }
                }
                acc += seg;
            }
            if (bestEmit > Float.NEGATIVE_INFINITY) {
                if (!roadNorm.isEmpty()) {
                    bestEmit += computeRoadPrior(roadNorm, e);
                }
                curr.add(new EdgeHyp(e, bestAlong, bestD, bestH, bestEmit));
            }
        }
        if (curr.isEmpty()) {
            hmmState.clear();
            hmmGraph = g;
            hmmOriginXm = originXm;
            hmmOriginYm = originYm;
            hmmCosLat = cosLat;
            lastFixMs = fixMs;
            lastFixXm = carXm;
            lastFixYm = carYm;
            lastHeading = heading;
            lastCurrentRoadNorm = roadNorm;
            return null;
        }

        // Transition step from previous HMM state if temporally contiguous on the same graph
        if (useTransition) {
            float dEuc = (float) (Math.hypot(carXm - lastFixXm, carYm - lastFixYm) * cosLat);
            float expectedMove = Math.max(0f, 0.5f * (speedMps * dt + dEuc));
            float beta = Math.max(8.0f, 2.5f * dt + accuracy);
            float maxSearch = expectedMove + 50f;

            for (EdgeHyp c : curr) {
                float bestPrev = Float.NEGATIVE_INFINITY;
                for (EdgeHyp p : hmmState) {
                    float dGraph = directedGraphDist(p.edge, p.alongM, c.edge, c.alongM, maxSearch);
                    float trans;
                    if (dGraph < 1e8f) {
                        trans = -Math.abs(dGraph - expectedMove) / beta;
                    } else {
                        trans = -6.5f - dEuc / 12.0f;
                    }
                    if (c.edge == predictedExitEdge && p.edge != predictedExitEdge) trans += 1.0f;
                    float candScore = p.logProb + trans;
                    if (candScore > bestPrev) bestPrev = candScore;
                }
                c.logProb += bestPrev;
            }
        } else if (useSnapHandoff) {
            // Preserve road-edge belief across 100 m snapshot rebuilds using world coordinates
            double dxOff = (hmmOriginXm - originXm) * cosLat, dyOff = (hmmOriginYm - originYm) * cosLat;
            float[] prevPt = new float[2];
            for (EdgeHyp c : curr) {
                float bestBonus = 0f;
                float cmx = 0.5f * (c.edge.from.x + c.edge.to.x), cmy = 0.5f * (c.edge.from.y + c.edge.to.y);
                for (EdgeHyp p : hmmState) {
                    if (p.edge.roadClass != c.edge.roadClass || !p.edge.name.equals(c.edge.name)) continue;
                    if (Math.abs(RoadGraph.angleDiff(p.edge.startBearingDeg, c.edge.startBearingDeg)) > 15f) continue;
                    double pmx = 0.5 * (p.edge.from.x + p.edge.to.x) + dxOff;
                    double pmy = 0.5 * (p.edge.from.y + p.edge.to.y) + dyOff;
                    boolean matched = Math.hypot(pmx - cmx, pmy - cmy) <= 6.0;
                    if (!matched) {
                        // Fallback when a tile boundary split/merged the edge across the 100 m rebuild
                        RoadGraph.pointAt(p.edge.xy, p.alongM, prevPt);
                        float px = (float) (prevPt[0] + dxOff), py = (float) (prevPt[1] + dyOff);
                        matched = distSqToPolyline(c.edge.xy, px, py) <= 3.5f * 3.5f;
                    }
                    if (matched) {
                        bestBonus = Math.max(bestBonus, 1.5f * p.posterior);
                    }
                }
                c.logProb += bestBonus;
            }
        }

        // Normalize posteriors & keep top 6 hypotheses
        curr.sort((a, b) -> Float.compare(b.logProb, a.logProb));
        if (curr.size() > 6) curr = new ArrayList<>(curr.subList(0, 6));
        float maxLp = curr.get(0).logProb;
        double sum = 0.0;
        for (EdgeHyp c : curr) sum += Math.exp(c.logProb - maxLp);
        float logZ = maxLp + (float) Math.log(sum);
        for (EdgeHyp c : curr) {
            c.logProb -= logZ;
            c.posterior = (float) Math.exp(c.logProb);
        }

        if (useTransition && !hmmState.isEmpty()) {
            RoadGraph.Edge prevBest = hmmState.get(0).edge;
            RoadGraph.Edge newBest = curr.get(0).edge;
            if (prevBest != newBest) {
                if (predictedExitEdge != null && prevBest == predictedExitEdge && newBest != predictedExitEdge) {
                    predictedExitEdge = null;
                }
                pushTrail(prevBest);
                if (prevBest.to != newBest.from) {
                    // If the car crossed 1-2 short edges in one fix, record them too.
                    RoadGraph.Edge bridge1 = null, bridge2 = null;
                    float bestLen = 40f;
                    for (RoadGraph.Edge e1 : prevBest.to.out) {
                        if (e1 == prevBest.reverse || e1.lengthM > bestLen) continue;
                        if (e1.to == newBest.from && e1 != newBest.reverse) {
                            bestLen = e1.lengthM; bridge1 = e1; bridge2 = null;
                        } else {
                            for (RoadGraph.Edge e2 : e1.to.out) {
                                if (e2 == e1.reverse || e2 == newBest.reverse) continue;
                                if (e2.to == newBest.from && e1.lengthM + e2.lengthM < bestLen) {
                                    bestLen = e1.lengthM + e2.lengthM; bridge1 = e1; bridge2 = e2;
                                }
                            }
                        }
                    }
                    if (bridge1 != null) pushTrail(bridge1);
                    if (bridge2 != null) pushTrail(bridge2);
                }
            }
        } else if (!useSnapHandoff) {
            hmmTrail.clear();
        }
        hmmState = curr;
        hmmGraph = g;
        hmmOriginXm = originXm;
        hmmOriginYm = originYm;
        hmmCosLat = cosLat;
        lastFixMs = fixMs;
        lastFixXm = carXm;
        lastFixYm = carYm;
        lastHeading = heading;
        lastCurrentRoadNorm = roadNorm;
        return snapFromState();
    }

    private static float computeRoadPrior(String roadNorm, RoadGraph.Edge e) {
        String edgeNameNorm = normalize(e.name);
        if (!edgeNameNorm.isEmpty()) {
            if (edgeNameNorm.contains(roadNorm) || roadNorm.contains(edgeNameNorm)) return 0.8f;
            String edgeRefNorm = normalize(e.ref);
            if (!edgeRefNorm.isEmpty() && (edgeRefNorm.contains(roadNorm) || roadNorm.contains(edgeRefNorm))) {
                return 0.8f;
            }
            return -0.4f;
        }
        String edgeRefNorm = normalize(e.ref);
        if (!edgeRefNorm.isEmpty() && (edgeRefNorm.contains(roadNorm) || roadNorm.contains(edgeRefNorm))) {
            return 0.8f;
        }
        return 0f;
    }

    private static boolean connectedToState(List<EdgeHyp> state, RoadGraph.Edge e) {
        for (EdgeHyp p : state) if (connected(p.edge, e)) return true;
        return false;
    }

    private Snap snapFromState() {
        if (hmmState.isEmpty()) return null;
        EdgeHyp best = hmmState.get(0);
        Snap s = new Snap();
        s.edge = best.edge;
        s.distToEnd = Math.max(0f, best.edge.lengthM - best.alongM);
        s.posterior = best.posterior;
        // Ambiguous only if a disconnected parallel edge retains substantial posterior mass
        EdgeHyp secondDisconn = null;
        for (int i = 1; i < hmmState.size(); i++) {
            EdgeHyp o = hmmState.get(i);
            if (!connected(best.edge, o.edge)) { secondDisconn = o; break; }
        }
        s.ambiguous = secondDisconn != null && best.posterior < 0.65f
                && (best.posterior - secondDisconn.posterior) < 0.28f;
        return s;
    }

    private static boolean connected(RoadGraph.Edge a, RoadGraph.Edge b) {
        return a == b || a.from == b.to || a.to == b.from || a.from == b.from || a.to == b.to;
    }

    /** Shortest directed distance along the graph from (e1, s1) to (e2, s2), bounded by maxDist. */
    private static float directedGraphDist(RoadGraph.Edge e1, float s1, RoadGraph.Edge e2, float s2, float maxDist) {
        if (e1 == e2) {
            if (s2 >= s1 - 8f) return Math.max(0f, s2 - s1);
            return 1e9f;
        }
        float toEnd = Math.max(0f, e1.lengthM - s1);
        if (toEnd > maxDist) return 1e9f;
        if (e1.to == e2.from && e1.reverse != e2) return toEnd + s2;

        // Tiny bounded BFS/Dijkstra up to 6 hops
        Map<RoadGraph.Node, Float> dist = new HashMap<>(8);
        PriorityQueue<NodeDist> pq = new PriorityQueue<>(8, (a, b) -> Float.compare(a.d, b.d));
        dist.put(e1.to, toEnd);
        pq.add(new NodeDist(e1.to, toEnd, 0));
        while (!pq.isEmpty()) {
            NodeDist nd = pq.poll();
            if (nd.d > dist.getOrDefault(nd.n, 1e9f)) continue;
            if (nd.n == e2.from) return nd.d + s2;
            if (nd.hops >= 6) continue;
            for (RoadGraph.Edge o : nd.n.out) {
                float ndist = nd.d + o.lengthM;
                if (ndist > maxDist) continue;
                if (ndist < dist.getOrDefault(o.to, 1e9f)) {
                    dist.put(o.to, ndist);
                    pq.add(new NodeDist(o.to, ndist, nd.hops + 1));
                }
            }
        }
        return 1e9f;
    }

    private static final class NodeDist {
        final RoadGraph.Node n;
        final float d;
        final int hops;
        NodeDist(RoadGraph.Node n, float d, int hops) { this.n = n; this.d = d; this.hops = hops; }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Bounded Branching Search Ahead (Main Continuation + Turn-Side Slip-Lane Exploration)

    private static final class WalkState {
        final RoadGraph.Edge edge;
        final float dist;
        final List<RoadGraph.Edge> chain;
        final boolean viaSlip;
        final int steps;
        WalkState(RoadGraph.Edge e, float d, List<RoadGraph.Edge> c, boolean slip, int st) {
            this.edge = e; this.dist = d; this.chain = c; this.viaSlip = slip; this.steps = st;
        }
    }

    private static boolean searchAhead(Snap snap, float expectMin, float expectMax, float tol, NavFeed.NavInfo nav,
                                       String target, boolean roundabout, boolean branch, List<Candidate> cands) {
        PriorityQueue<WalkState> pq = new PriorityQueue<>(16, (a, b) -> Float.compare(a.dist, b.dist));
        List<RoadGraph.Edge> initChain = new ArrayList<>(8);
        initChain.add(snap.edge);
        pq.add(new WalkState(snap.edge, snap.distToEnd, initChain, false, 0));
        Set<RoadGraph.Edge> visitedMain = new HashSet<>(32);
        Set<RoadGraph.Edge> visitedSlip = new HashSet<>(16);
        visitedMain.add(snap.edge);

        boolean routeUncertain = false;
        int expansions = 0;
        int sideSign = nav.turnSide == NavFeed.SIDE_RIGHT ? 1 : nav.turnSide == NavFeed.SIDE_LEFT ? -1 : 0;
        float lo = expectMin - tol, hi = expectMax + tol;

        while (!pq.isEmpty() && expansions < 48) {
            WalkState ws = pq.poll();
            if (ws.dist > hi || ws.steps >= MAX_WALK_EDGES) continue;
            expansions++;
            RoadGraph.Edge cur = ws.edge;
            RoadGraph.Node node = cur.to;

            if (ws.dist >= lo) {
                float err = ws.dist < expectMin ? (expectMin - ws.dist)
                        : (ws.dist > expectMax ? (ws.dist - expectMax) : 0f);
                if (roundabout) evalRoundabout(node, cur, ws.chain, ws.dist, err, tol, nav, target, ws.viaSlip, cands);
                else evalNode(node, cur, ws.chain, ws.dist, err, tol, nav, target, branch, ws.viaSlip, cands);
            }

            RoadGraph.Edge next = continuation(node, cur);
            if (next == AMBIGUOUS) {
                if (!ws.viaSlip) {
                    if (ws.dist < lo) {
                        routeUncertain = true;
                    } else if (ws.dist <= hi) {
                        float probeLimit = Math.min(hi, ws.dist + 25f);
                        for (RoadGraph.Edge fwd : node.out) {
                            if (fwd == cur.reverse || fwd.roundabout || fwd.suspectWrongWay) continue;
                            if (Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, fwd.startBearingDeg)) <= 40f
                                    && ws.dist + fwd.lengthM <= probeLimit && visitedMain.add(fwd)) {
                                List<RoadGraph.Edge> nc = new ArrayList<>(ws.chain.size() + 1);
                                nc.addAll(ws.chain);
                                nc.add(fwd);
                                pq.add(new WalkState(fwd, ws.dist + fwd.lengthM, nc, false, ws.steps + 1));
                            }
                        }
                    }
                }
                continue;
            }
            if (next != null) {
                Set<RoadGraph.Edge> vis = ws.viaSlip ? visitedSlip : visitedMain;
                if (vis.add(next)) {
                    List<RoadGraph.Edge> nc = new ArrayList<>(ws.chain.size() + 1);
                    nc.addAll(ws.chain);
                    nc.add(next);
                    pq.add(new WalkState(next, ws.dist + next.lengthM, nc, ws.viaSlip, ws.steps + 1));
                }
            }

            // Explore a turn-side slip lane (e.g., dedicated left-turn carriageway branching -12..-48 deg)
            if (!ws.viaSlip && !roundabout && sideSign != 0 && !cur.roundabout) {
                for (RoadGraph.Edge alt : node.out) {
                    if (alt == next || alt == cur.reverse || alt.roundabout || alt.suspectWrongWay) continue;
                    float signedDiff = RoadGraph.angleDiff(cur.endBearingDeg, alt.startBearingDeg) * sideSign;
                    if (signedDiff >= 12f && signedDiff <= 48f) {
                        boolean looksLikeSlip = alt.ramp
                                || (alt.oneway && ((!cur.name.isEmpty() && cur.name.equals(alt.name))
                                        || alt.roadClass >= MvtDecoder.CLS_TERTIARY));
                        if (looksLikeSlip && visitedSlip.add(alt)) {
                            List<RoadGraph.Edge> sc = new ArrayList<>(ws.chain.size() + 1);
                            sc.addAll(ws.chain);
                            sc.add(alt);
                            pq.add(new WalkState(alt, ws.dist + alt.lengthM, sc, true, ws.steps + 1));
                        }
                    }
                }
            }
        }
        return routeUncertain;
    }

    /**
     * When both a main-carriageway turn and a dedicated turn-side slip-lane reach the exact same downstream exit road
     * (e.g. Pohjoisesplanadi main -> Unioninkatu(19m) -> node#277 vs slip-lane -> node#277 -> Unioninkatu),
     * deduplicate them and keep the turn-side slip lane if its distance fits as well or better.
     */
    private static void resolveSlipLanes(List<Candidate> cands, float expect) {
        if (cands.size() < 2) return;
        List<Candidate> toRemove = new ArrayList<>(2);
        for (Candidate slip : cands) {
            if (!slip.viaSlip) continue;
            for (Candidate main : cands) {
                if (main.viaSlip) continue;
                boolean samePhysicalExit = main.exit.to == slip.node
                        || slip.exit.to == main.node
                        || main.exit == slip.exit;
                if (samePhysicalExit) {
                    if (slip.err <= main.err + 6f) toRemove.add(main);
                    else toRemove.add(slip);
                }
            }
        }
        cands.removeAll(toRemove);
    }

    /**
     * Disambiguates parallel near-vs-far dual carriageways (3.5-15 m apart in the same turn direction):
     * prefers explicit one-way over two-way/service, and for two-way pairs uses traffic handedness
     * (in RHT: LEFT turn crosses to far carriageway, RIGHT turn takes near carriageway).
     */
    private static void resolveDualCarriageway(List<Candidate> cands, NavFeed.NavInfo nav) {
        if (cands.size() < 2) return;
        List<Candidate> toRemove = new ArrayList<>(2);
        for (int i = 0; i < cands.size(); i++) {
            for (int j = 0; j < cands.size(); j++) {
                if (i == j) continue;
                Candidate near = cands.get(i), far = cands.get(j);
                if (!near.ring.isEmpty() || !far.ring.isEmpty() || near.node == far.node) continue;
                float sep = far.dist - near.dist;
                if (sep < 3.5f || sep > 15.0f) continue;
                if (Math.hypot(far.node.x - near.node.x, far.node.y - near.node.y) > 22f) continue;
                if (Math.abs(RoadGraph.angleDiff(near.exit.startBearingDeg, far.exit.startBearingDeg)) > 25f) continue;
                if (Math.abs(RoadGraph.angleDiff(near.approach.endBearingDeg, far.approach.endBearingDeg)) > 35f) continue;

                boolean nearWeak = !near.exit.oneway || near.exit.roadClass == MvtDecoder.CLS_SERVICE;
                boolean farWeak = !far.exit.oneway || far.exit.roadClass == MvtDecoder.CLS_SERVICE;
                if (nearWeak && far.exit.oneway && far.exit.roadClass > MvtDecoder.CLS_SERVICE
                        && far.exit.roadClass >= near.exit.roadClass) {
                    toRemove.add(near);
                } else if (farWeak && near.exit.oneway && near.exit.roadClass > MvtDecoder.CLS_SERVICE
                        && near.exit.roadClass >= far.exit.roadClass) {
                    toRemove.add(far);
                } else if (!near.exit.oneway && !far.exit.oneway) {
                    boolean sameName = !near.exit.name.isEmpty() && near.exit.name.equals(far.exit.name);
                    boolean conflictName = !near.exit.name.isEmpty() && !far.exit.name.isEmpty()
                            && !near.exit.name.equals(far.exit.name);
                    if (!conflictName && (sameName
                            || (near.exit.roadClass == far.exit.roadClass && near.exit.roadClass >= MvtDecoder.CLS_MINOR))) {
                        if (nav.turnSide == NavFeed.SIDE_LEFT || nav.turnSide == NavFeed.SIDE_RIGHT) {
                            boolean wantFar = RoadGraph.rightHandTraffic
                                    ? (nav.turnSide == NavFeed.SIDE_LEFT)
                                    : (nav.turnSide == NavFeed.SIDE_RIGHT);
                            toRemove.add(wantFar ? near : far);
                        }
                    }
                }
            }
        }
        cands.removeAll(toRemove);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Continuation (kept package-private static for CarTrack compatibility!)

    static final RoadGraph.Edge AMBIGUOUS = new RoadGraph.Edge(
            new RoadGraph.Node(-1, 0, 0), new RoadGraph.Node(-2, 0, 0), new float[]{0, 0, 1, 0}, 1f,
            new RoadGraph.Line(new float[]{0, 0, 1, 0}, 0, false, false, false, false, "", ""));

    static RoadGraph.Edge continuation(RoadGraph.Node node, RoadGraph.Edge in) {
        RoadGraph.Edge best = null, second = null, straight = null;
        float straightDiff = Float.MAX_VALUE;
        float bestScore = Float.MAX_VALUE, secondScore = Float.MAX_VALUE;
        for (RoadGraph.Edge out : node.out) {
            if (out == in.reverse) continue;
            float diff = Math.abs(RoadGraph.angleDiff(in.endBearingDeg, out.startBearingDeg));
            if (in.roundabout) {
                if (!out.roundabout) continue;
            } else if (diff > 50f) {
                continue;
            }
            if (out.roadClass != MvtDecoder.CLS_SERVICE && diff < straightDiff) {
                straightDiff = diff;
                straight = out;
            }
            float score = diff;
            if (sameRoadId(in, out)) score -= 15f;
            if (out.roadClass == in.roadClass) score -= 4f;
            if (out.roadClass == MvtDecoder.CLS_SERVICE) score += 14f;
            if (!in.ramp && out.ramp) score += 8f;
            if (score < bestScore) {
                second = best; secondScore = bestScore;
                best = out; bestScore = score;
            } else if (score < secondScore) {
                second = out; secondScore = score;
            }
        }
        if (best == null) return null;
        if (!in.roundabout && straight != best && straightDiff < 28f) return AMBIGUOUS;
        if (second != null && !in.roundabout
                && (in.roadClass == MvtDecoder.CLS_SERVICE || second.roadClass != MvtDecoder.CLS_SERVICE)
                && secondScore - bestScore < 10f
                && Math.abs(RoadGraph.angleDiff(in.endBearingDeg, second.startBearingDeg)) < 28f) return AMBIGUOUS;
        return best;
    }

    private static boolean sameRoadId(RoadGraph.Edge a, RoadGraph.Edge b) {
        if (!a.name.isEmpty() || !b.name.isEmpty()) {
            return !a.name.isEmpty() && a.name.equals(b.name);
        }
        return !a.ref.isEmpty() && a.ref.equals(b.ref);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Candidates

    private static final class Candidate {
        final RoadGraph.Node node;
        final RoadGraph.Edge approach, exit;
        final List<RoadGraph.Edge> ring;
        final List<RoadGraph.Edge> chain;
        final float dist, err, dirScore;
        final int nameMatch; // 2=exact, 1=lookahead, 0=unnamed
        final boolean viaSlip;
        final String what;
        HypTrack track;
        float logEvidence, posterior;

        Candidate(RoadGraph.Node node, RoadGraph.Edge approach, RoadGraph.Edge exit, List<RoadGraph.Edge> ring,
                  List<RoadGraph.Edge> chain, float dist, float err, float dirScore, int nameMatch, boolean viaSlip, String what) {
            this.node = node; this.approach = approach; this.exit = exit; this.ring = ring; this.chain = chain;
            this.dist = dist; this.err = err; this.dirScore = dirScore; this.nameMatch = nameMatch;
            this.viaSlip = viaSlip; this.what = what;
        }
    }

    private static boolean isTrappedStub(RoadGraph.Edge o) {
        if (o.lengthM > 25f) return false;
        if (Math.hypot(o.to.x, o.to.y) >= 580f) return false;
        for (RoadGraph.Edge out : o.to.out) {
            if (out != o.reverse && !out.suspectWrongWay) return false;
        }
        return true;
    }

    private static void evalNode(RoadGraph.Node node, RoadGraph.Edge in, List<RoadGraph.Edge> chain, float dist, float err,
                                 float tol, NavFeed.NavInfo nav, String target, boolean branch, boolean viaSlip, List<Candidate> out) {
        if (in.roundabout) return;
        List<RoadGraph.Edge> options = new ArrayList<>(4);
        for (RoadGraph.Edge o : node.out) if (o != in.reverse && !o.roundabout && !o.suspectWrongWay) options.add(o);
        if (options.isEmpty()) return;
        boolean right = nav.turnSide == NavFeed.SIDE_RIGHT;

        if (branch) {
            float maxBranchAngle = nav.turnEvent == NavFeed.TURN_OFF_RAMP ? 85f : 70f;
            List<RoadGraph.Edge> fwd = new ArrayList<>(3);
            for (RoadGraph.Edge o : options) {
                if (Math.abs(RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg)) <= maxBranchAngle) fwd.add(o);
            }
            if (fwd.size() < 2) return;
            RoadGraph.Edge pick = null;
            float pickDelta = right ? -999f : 999f;
            for (RoadGraph.Edge o : fwd) {
                float d = RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg);
                if (right ? d > pickDelta : d < pickDelta) { pickDelta = d; pick = o; }
            }
            if (pick == null) return;
            float other = right ? 999f : -999f;
            for (RoadGraph.Edge o : fwd) {
                if (o == pick) continue;
                float d = RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg);
                other = right ? Math.min(other, d) : Math.max(other, d);
            }
            float spread = Math.abs(pickDelta - other);
            if (spread < 8f) return;
            boolean anyName = false;
            if (!target.isEmpty()) for (RoadGraph.Edge o : fwd) if (nameMatchAhead(nav.road, target, o) >= 1) anyName = true;
            int nm = nameMatchAhead(nav.road, target, pick);
            if (!target.isEmpty() && nm < 0) return;
            if (!target.isEmpty() && nm == 0 && anyName) return;
            float dirScore = Math.min(1f, spread / 25f);
            out.add(new Candidate(node, in, pick, Collections.emptyList(), chain, dist, err, dirScore, Math.max(0, nm), viaSlip, describe(nav, dist, pick)));
            return;
        }

        // Only check anyNameMatch among exits on the REQUESTED turn side!
        boolean anySideName = false;
        if (!target.isEmpty()) {
            for (RoadGraph.Edge o : options) {
                if (isTrappedStub(o) && o.lengthM < 15f) continue;
                float delta = RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg);
                float signed = right ? delta : -delta;
                if (signed >= 8f && nameMatchAhead(nav.road, target, o) >= 1) anySideName = true;
            }
        }

        int refinedEv = NavFeed.refineTurnEventByAngle(nav.turnEvent, nav.turnAngle);
        for (RoadGraph.Edge o : options) {
            float delta = RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg);
            int nm = target.isEmpty() ? 0 : nameMatchAhead(nav.road, target, o);
            if (isTrappedStub(o) && !(nm == 2 && o.lengthM >= 15f)) continue;
            if (!target.isEmpty() && nm < 0) continue;
            if (!target.isEmpty() && nm == 0 && anySideName) continue;

            float dirScore = directionScore(refinedEv, right, delta, nm >= 1);
            if (dirScore < 0f) continue;

            if (options.size() < 2) {
                // Single-exit corner: require >= 35 deg unless street name explicitly matches target!
                float minSingle = nm >= 1 ? 18f : 35f;
                if (Math.abs(delta) < minSingle) continue;
            }
            out.add(new Candidate(node, in, o, Collections.emptyList(), chain, dist, err, dirScore, Math.max(0, nm), viaSlip, describe(nav, dist, o)));
        }
    }

    private static void evalRoundabout(RoadGraph.Node entry, RoadGraph.Edge in, List<RoadGraph.Edge> chain, float dist,
                                       float err, float tol, NavFeed.NavInfo nav, String target, boolean viaSlip, List<Candidate> out) {
        boolean inside = nav.turnEvent == NavFeed.TURN_ROUNDABOUT_EXIT;
        if (inside) {
            if (!in.roundabout) return;
            List<RoadGraph.Edge> offs = new ArrayList<>(2);
            for (RoadGraph.Edge o : entry.out) if (!o.roundabout && o != in.reverse && !o.suspectWrongWay) offs.add(o);
            boolean anyName = false;
            if (!target.isEmpty()) for (RoadGraph.Edge o : offs) if (nameMatchAhead(nav.road, target, o) >= 1) anyName = true;
            for (RoadGraph.Edge o : offs) {
                int nm = target.isEmpty() ? 0 : nameMatchAhead(nav.road, target, o);
                if (!target.isEmpty() && (nm < 0 || (nm == 0 && anyName))) continue;
                List<RoadGraph.Edge> arc = Collections.singletonList(in);
                out.add(new Candidate(entry, in, o, arc, chain, dist, err, 0.85f, Math.max(0, nm), viaSlip, describe(nav, dist, o)));
            }
            return;
        }
        if (in.roundabout) return;
        if (nav.turnNumber <= 0 && target.isEmpty()) return;
        RoadGraph.Edge ringStart = null;
        for (RoadGraph.Edge o : entry.out) if (o.roundabout) { ringStart = o; break; }
        if (ringStart == null) return;

        List<RoadGraph.Edge> exitEdges = new ArrayList<>(8);
        List<List<RoadGraph.Edge>> exitArcs = new ArrayList<>(8);
        List<RoadGraph.Edge> arcs = new ArrayList<>(8);
        RoadGraph.Edge cur = ringStart;
        for (int step = 0; step < 20; step++) {
            arcs.add(cur);
            RoadGraph.Node n = cur.to;
            RoadGraph.Edge nextRing = null;
            for (RoadGraph.Edge o : n.out) {
                if (o.roundabout) {
                    if (nextRing == null) nextRing = o;
                } else if (o.suspectWrongWay) {
                    continue;
                } else if (o.roadClass == MvtDecoder.CLS_SERVICE && (target.isEmpty() || nameMatchAhead(nav.road, target, o) < 1)) {
                    continue;
                } else {
                    exitEdges.add(o);
                    exitArcs.add(new ArrayList<>(arcs));
                }
            }
            if (nextRing == null || n == entry) break;
            cur = nextRing;
        }
        if (nav.turnNumber <= 0) {
            // Without an exit number, only match if the target road name uniquely confirms one exit and no other exit is unnamed/matching.
            if (nav.turnEvent != NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT || target.isEmpty()) return;
            int matchIdx = -1;
            int matchNm = 0;
            for (int i = 0; i < exitEdges.size(); i++) {
                int enm = nameMatchAhead(nav.road, target, exitEdges.get(i));
                if (enm >= 1) {
                    if (matchIdx >= 0) return;
                    matchIdx = i;
                    matchNm = enm;
                } else if (enm == 0) {
                    return; // unnamed competing exit -> fail closed
                }
            }
            if (matchIdx < 0) return;
            RoadGraph.Edge picked = exitEdges.get(matchIdx);
            out.add(new Candidate(entry, in, picked, exitArcs.get(matchIdx), chain, dist, err, 0.85f, matchNm, viaSlip, describe(nav, dist, picked)));
            return;
        }
        if (nav.turnNumber > exitEdges.size()) return;
        RoadGraph.Edge picked = exitEdges.get(nav.turnNumber - 1);
        int nm = target.isEmpty() ? 0 : nameMatchAhead(nav.road, target, picked);
        if (!target.isEmpty()) {
            // Check if ANY other exit matches target while picked does NOT
            boolean pickedMatches = nm >= 1;
            boolean otherMatches = false;
            for (int i = 0; i < exitEdges.size(); i++) {
                if (i != nav.turnNumber - 1 && nameMatchAhead(nav.road, target, exitEdges.get(i)) >= 1) otherMatches = true;
            }
            if (!pickedMatches && (otherMatches || nm < 0)) return;
        }
        out.add(new Candidate(entry, in, picked, exitArcs.get(nav.turnNumber - 1), chain, dist, err, 0.85f, Math.max(0, nm), viaSlip, describe(nav, dist, picked)));
    }

    private static boolean isManeuverWithChoice(int ev) {
        return ev == NavFeed.TURN_TURN || ev == NavFeed.TURN_SLIGHT_TURN || ev == NavFeed.TURN_SHARP_TURN
                || ev == NavFeed.TURN_ON_RAMP || ev == NavFeed.TURN_FORK || ev == NavFeed.TURN_OFF_RAMP
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER || ev == NavFeed.TURN_ROUNDABOUT_EXIT
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
    }

    private static float scoreNextStepCandidate(Candidate c, NavFeed.Step step, boolean roundabout, int signedAngle) {
        float dirLL = 1.6f * (c.dirScore - 0.5f);
        if (!roundabout && c.ring.isEmpty() && signedAngle != 0) {
            float turnDeg = RoadGraph.angleDiff(c.approach.endBearingDeg, c.exit.startBearingDeg);
            float angleDiff = Math.abs(RoadGraph.angleDiff(turnDeg, signedAngle));
            if (angleDiff > 55f) dirLL -= 1.5f;
            else dirLL -= 0.015f * angleDiff;
        }
        float nameLL = c.nameMatch == 2 ? 1.9f : (c.nameMatch == 1 ? 1.4f : 0f);
        float clsLL = 0f;
        if (c.exit.roadClass == MvtDecoder.CLS_SERVICE && c.nameMatch == 0) clsLL -= 0.6f;
        if (c.exit.ramp && (step.turnEvent == NavFeed.TURN_ON_RAMP || step.turnEvent == NavFeed.TURN_OFF_RAMP)) clsLL += 0.7f;
        return dirLL + nameLL + clsLL;
    }

    /**
     * Fail-closed lookahead for an upcoming maneuver starting from {@code startEdge}.
     * Walks unambiguous continuations up to {@code maxSearchM} and returns the matched {@link Candidate}
     * (whose {@code chain} begins at {@code startEdge}) only when unambiguous; otherwise returns {@code null}.
     */
    private static Candidate findNextStepCandidate(RoadGraph graph, RoadGraph.Edge startEdge,
                                                   NavFeed.Step step, float maxSearchM) {
        if (graph == null || startEdge == null || step == null) return null;
        int ev = step.turnEvent;
        if (!isManeuverWithChoice(ev)) return null;
        boolean roundabout = ev == NavFeed.TURN_ROUNDABOUT_ENTER || ev == NavFeed.TURN_ROUNDABOUT_EXIT
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
        boolean branch = ev == NavFeed.TURN_FORK || ev == NavFeed.TURN_OFF_RAMP;
        int signedAngle = step.turnAngle;
        if (signedAngle > 180 && signedAngle < 360) signedAngle -= 360;
        if (!roundabout && (signedAngle == 0 || Math.abs(signedAngle) >= 180)) return null;
        int turnSide = signedAngle < 0 ? NavFeed.SIDE_LEFT : (signedAngle > 0 ? NavFeed.SIDE_RIGHT : 0);
        String target = normalize(step.road);
        NavFeed.NavInfo stepNav = new NavFeed.NavInfo(true, step.road, "", 0, turnSide,
                ev, step.turnNumber, signedAngle, null);

        List<RoadGraph.Edge> chain = new ArrayList<>(6);
        Set<RoadGraph.Node> visited = new HashSet<>(8);
        List<Candidate> cands = new ArrayList<>(4);
        RoadGraph.Edge cur = startEdge;
        float dist = cur.lengthM;
        for (int i = 0; i < MAX_WALK_EDGES && dist <= maxSearchM; i++) {
            chain.add(cur);
            RoadGraph.Node node = cur.to;
            if (!visited.add(node)) break;
            int before = cands.size();
            if (roundabout) {
                evalRoundabout(node, cur, chain, dist, 0f, 0f, stepNav, target, false, cands);
            } else {
                evalNode(node, cur, chain, dist, 0f, 0f, stepNav, target, branch, false, cands);
            }
            RoadGraph.Edge next = continuation(node, cur);
            if (next == null || next == AMBIGUOUS) break;
            if (next.roundabout && !cur.roundabout) break;
            if (cands.size() > before) chain = new ArrayList<>(chain);
            cur = next;
            dist += cur.lengthM;
        }
        if (cands.isEmpty()) return null;
        if (cands.size() == 1) {
            Candidate c0 = cands.get(0);
            if (c0.exit.roadClass == MvtDecoder.CLS_SERVICE && c0.nameMatch == 0) return null;
            if (!roundabout && c0.ring.isEmpty() && signedAngle != 0) {
                float turnDeg = RoadGraph.angleDiff(c0.approach.endBearingDeg, c0.exit.startBearingDeg);
                if (Math.abs(RoadGraph.angleDiff(turnDeg, signedAngle)) > 65f) return null;
            }
            return c0;
        }
        Candidate c0 = null, c1 = null;
        float s0 = Float.NEGATIVE_INFINITY, s1 = Float.NEGATIVE_INFINITY;
        for (int i = 0, n = cands.size(); i < n; i++) {
            Candidate c = cands.get(i);
            float sc = scoreNextStepCandidate(c, step, roundabout, signedAngle);
            if (sc > s0) {
                c1 = c0; s1 = s0;
                c0 = c; s0 = sc;
            } else if (sc > s1) {
                c1 = c; s1 = sc;
            }
        }
        if (c0 == null || (c0.exit.roadClass == MvtDecoder.CLS_SERVICE && c0.nameMatch == 0)) return null;
        if (!roundabout && c0.ring.isEmpty() && signedAngle != 0) {
            float turnDeg = RoadGraph.angleDiff(c0.approach.endBearingDeg, c0.exit.startBearingDeg);
            if (Math.abs(RoadGraph.angleDiff(turnDeg, signedAngle)) > 65f) return null;
        }
        if (c0.node != c1.node) {
            if (c0.nameMatch >= 1 && c1.nameMatch == 0 && (s0 - s1) >= 1.2f
                    && (c1.exit.roadClass == MvtDecoder.CLS_SERVICE || c0.dist < c1.dist)) {
                return c0;
            }
            return null;
        }
        return (s0 - s1) >= 1.0f ? c0 : null;
    }

    /** -1 if not matching turn type; 0..1 fit score. Widens turn-type boundaries only when street name confirms. */
    private static float directionScore(int event, boolean right, float delta, boolean nameConfirmed) {
        float d = right ? delta : -delta;
        float lo, hi, ideal;
        switch (event) {
            case NavFeed.TURN_SLIGHT_TURN:
                lo = 8f;
                hi = nameConfirmed ? 110f : 65f;
                ideal = 35f;
                break;
            case NavFeed.TURN_SHARP_TURN:
                lo = nameConfirmed ? 75f : 95f;
                hi = 178f;
                ideal = 130f;
                break;
            case NavFeed.TURN_ON_RAMP:
                lo = 8f;
                hi = 155f;
                ideal = 70f;
                break;
            default:
                lo = nameConfirmed ? 18f : 30f;
                hi = nameConfirmed ? 155f : 140f;
                ideal = 85f;
                break;
        }
        if (d < lo || d > hi) return -1f;
        float span = (event == NavFeed.TURN_SLIGHT_TURN && nameConfirmed) ? 105f : 70f;
        return Math.max(0.15f, 1f - Math.abs(d - ideal) / span);
    }

    /**
     * Look-ahead street name match:
     *   2 = immediate edge matches target
     *   1 = short stub edge (<= 45m) whose unambiguous straight continuation (within 65m) matches target
     *   0 = unnamed (no conflict)
     *  -1 = contradictory known name
     */
    private static int nameMatchAhead(String rawTarget, String target, RoadGraph.Edge o) {
        if (target.isEmpty()) return 0;
        if (nameMatches(rawTarget, target, o)) return 2;
        // Walk up to 2 short stub continuations (dual-carriageway crossover / street-name transition stub)
        if (o.lengthM <= 45f) {
            RoadGraph.Edge cur = o;
            float walked = o.lengthM;
            for (int step = 0; step < 2 && walked <= 65f; step++) {
                RoadGraph.Edge next = straightestContinuation(cur.to, cur);
                if (next == null) break;
                if (nameMatches(rawTarget, target, next)) return 1;
                walked += next.lengthM;
                cur = next;
                if (cur.lengthM > 45f) break;
            }
        }
        return unnamed(o) ? 0 : -1;
    }

    private static RoadGraph.Edge straightestContinuation(RoadGraph.Node node, RoadGraph.Edge in) {
        RoadGraph.Edge best = null;
        float bestDiff = 42f;
        for (RoadGraph.Edge o : node.out) {
            if (o == in.reverse || o.roundabout) continue;
            float d = Math.abs(RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg));
            if (d < bestDiff) { bestDiff = d; best = o; }
        }
        return best;
    }

    private static boolean hasAlphaNum(String s) {
        if (s == null) return false;
        for (int i = 0, n = s.length(); i < n; i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) return true;
        }
        return false;
    }

    private static boolean unnamed(RoadGraph.Edge e) {
        return !hasAlphaNum(e.name) && !hasAlphaNum(e.ref);
    }

    private static boolean hasMultiNameSep(String s) {
        if (s == null) return false;
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (c == '/' || c == ',' || c == ';' || c == '|' || c == '(' || c == ')') return true;
        }
        return false;
    }

    private static boolean partMatches(String normPart, String normCandidate) {
        if (normCandidate.isEmpty() || normPart.isEmpty()) return false;
        if (normCandidate.equals(normPart)) return true;
        return normPart.length() >= 4 && normCandidate.length() >= 4
                && (normCandidate.contains(normPart) || normPart.contains(normCandidate));
    }

    private static boolean roadNamesCompatible(String rawA, String rawB) {
        String a = normalize(rawA), b = normalize(rawB);
        if (a.isEmpty() || b.isEmpty()) return true;
        if (a.contains(b) || b.contains(a)) return true;
        if (hasMultiNameSep(rawA)) {
            for (String piece : rawA.split("[/,;|()]+")) {
                String p = normalize(piece);
                if (isUsefulNamePart(p) && partMatches(p, b)) return true;
            }
        }
        if (hasMultiNameSep(rawB)) {
            for (String piece : rawB.split("[/,;|()]+")) {
                String p = normalize(piece);
                if (isUsefulNamePart(p) && partMatches(p, a)) return true;
            }
        }
        return false;
    }

    private static boolean isUsefulNamePart(String p) {
        if (p.length() >= 3) return true;
        return p.length() == 2 && Character.isLetter(p.charAt(0)) && Character.isDigit(p.charAt(1));
    }

    private static boolean nameMatches(String rawTarget, String normTarget, RoadGraph.Edge e) {
        String a = normalize(e.name);
        if (!a.isEmpty() && (a.contains(normTarget) || normTarget.contains(a))) return true;
        String r = normalize(e.ref);
        if (!r.isEmpty() && (r.contains(normTarget) || normTarget.contains(r))) return true;
        if (hasMultiNameSep(rawTarget)) {
            for (String piece : rawTarget.split("[/,;|()]+")) {
                String p = normalize(piece);
                if (!isUsefulNamePart(p)) continue;
                if (partMatches(p, a) || partMatches(p, r)) return true;
            }
        }
        return false;
    }

    private static boolean isAlphaWord(String w) {
        if (w.length() < 3) return false;
        for (int i = 0; i < w.length(); i++) {
            if (!Character.isLetter(w.charAt(i))) return false;
        }
        return true;
    }

    private static String expandRoadWord(List<String> words, int idx) {
        int totalWords = words.size();
        String w = words.get(idx);
        if (totalWords < 2) return w;
        switch (w) {
            case "rd": return "road";
            case "st": return idx > 0 ? "street" : w;
            case "ave":
            case "av": return "avenue";
            case "dr": return "drive";
            case "blvd": return "boulevard";
            case "ln": return "lane";
            case "ct": return "court";
            case "pl": return "place";
            case "pkwy": return "parkway";
            case "hwy": return "highway";
            case "cir": return "circle";
            case "ter": return "terrace";
            case "sq": return "square";
            case "n":
            case "s":
            case "e":
            case "w": {
                boolean hasAlphaNeighbor = (idx == 0 && isAlphaWord(words.get(1)))
                        || (idx == totalWords - 1 && isAlphaWord(words.get(idx - 1)));
                if (!hasAlphaNeighbor) return w;
                return w.equals("n") ? "north" : w.equals("s") ? "south" : w.equals("e") ? "east" : "west";
            }
            case "g": return idx == totalWords - 1 && isAlphaWord(words.get(idx - 1)) ? "gatan" : w;
            case "v": return idx == totalWords - 1 && isAlphaWord(words.get(idx - 1)) ? "vagen" : w;
            default: return w;
        }
    }

    static String normalize(String s) {
        if (s == null || s.isEmpty()) return "";
        boolean nonAscii = false;
        for (int i = 0, n = s.length(); i < n; i++) {
            if (s.charAt(i) > 127) { nonAscii = true; break; }
        }
        String src = nonAscii ? Normalizer.normalize(s, Normalizer.Form.NFD) : s;
        List<String> words = new ArrayList<>(4);
        StringBuilder cur = new StringBuilder(src.length());
        for (int i = 0, n = src.length(); i < n; i++) {
            char ch = src.charAt(i);
            if (nonAscii && Character.getType(ch) == Character.NON_SPACING_MARK) continue;
            char c = Character.toLowerCase(ch);
            if (c == '\u00f8') { cur.append('o'); continue; }
            if (c == '\u00e6') { cur.append("ae"); continue; }
            if (c == '\u00df') { cur.append("ss"); continue; }
            if (Character.isLetterOrDigit(c)) {
                cur.append(c);
            } else if (cur.length() > 0) {
                words.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) words.add(cur.toString());
        if (words.isEmpty()) return "";
        int nw = words.size();
        if (nw == 1) return words.get(0);
        StringBuilder out = new StringBuilder(src.length() + 8);
        for (int i = 0; i < nw; i++) out.append(expandRoadWord(words, i));
        return out.toString();
    }

    private static String describe(NavFeed.NavInfo nav, float dist, RoadGraph.Edge exit) {
        return "ev" + nav.turnEvent + (nav.turnSide == NavFeed.SIDE_LEFT ? "L" : "R") + (nav.turnNumber > 0 ? "#" + nav.turnNumber : "")
                + "@" + Math.round(dist) + "m->" + (exit.name.isEmpty() ? "?" : exit.name);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Blockers (kept intact for NavMatcherTest compatibility!)

    static volatile boolean BLOCKERS = true;
    static final int MAX_BLOCKERS = 24;
    private static final int MAX_GUARDS = 28;
    static final float BLOCK_MIN_AHEAD_M = 15.0f;
    static final float BLOCK_MAX_AHEAD_M = 180f;
    static final float BLOCK_MANEUVER_MARGIN_M = 5f;
    static final float BLOCK_WALL_CLEAR_M = 9f;
    /** A side road closer than this to the straight-on direction might be what the phone calls 'continue': no guard. */
    static final float BLOCK_MIN_SIDE_ANGLE_DEG = 40f;
    static final float BLOCK_CLEARANCE_M = 4.6f;
    private static final float SERVICE_BLOCK_CLEARANCE_M = 5.2f;
    private static final float SERVICE_MIN_LENGTH_M = 7.0f;
    static final float BLOCK_MAX_ACCURACY_M = MAX_ACCURACY_M;

    static boolean nearWall(GuidanceWall wall, float x, float y, float minDist) {
        if (wall == null) return false;
        float minDistSq = minDist * minDist;
        if (distSqToPolyline(wall.xy, x, y) < minDistSq) return true;
        List<float[]> extras = wall.extraWalls;
        for (int i = 0, n = extras.size(); i < n; i++) {
            float[] ew = extras.get(i);
            if (ew != null && distSqToPolyline(ew, x, y) < minDistSq) return true;
        }
        return false;
    }

    private static void addCandidateRouteEdges(Candidate cand, List<float[]> route, Set<RoadGraph.Edge> routeEdges) {
        if (cand == null) return;
        for (RoadGraph.Edge e : cand.chain) {
            route.add(e.xy);
            routeEdges.add(e);
            if (e.reverse != null) routeEdges.add(e.reverse);
        }
        for (RoadGraph.Edge r : cand.ring) {
            route.add(r.xy);
            routeEdges.add(r);
            if (r.reverse != null) routeEdges.add(r.reverse);
        }
        route.add(cand.exit.xy);
        routeEdges.add(cand.exit);
        if (cand.exit.reverse != null) routeEdges.add(cand.exit.reverse);
        RoadGraph.Edge beyond = continuation(cand.exit.to, cand.exit);
        if (beyond != null && beyond != AMBIGUOUS) {
            route.add(headOf(beyond.xy, 60f));
            routeEdges.add(beyond);
            if (beyond.reverse != null) routeEdges.add(beyond.reverse);
        }
    }

    private static int forwardOutCount(RoadGraph.Node node, RoadGraph.Edge in) {
        int count = 0;
        for (RoadGraph.Edge out : node.out) {
            if (out == in.reverse || out.roundabout || out.roadClass == MvtDecoder.CLS_SERVICE) continue;
            if (Math.abs(RoadGraph.angleDiff(in.endBearingDeg, out.startBearingDeg)) <= 110f) count++;
        }
        return count;
    }

    private static float sideMinAngle(RoadGraph.Edge ine, RoadGraph.Edge keep, RoadGraph.Edge side, float rampMinAngle) {
        if (side.roadClass == MvtDecoder.CLS_SERVICE) return BLOCK_MIN_SIDE_ANGLE_DEG;
        float straightBend = Math.abs(RoadGraph.angleDiff(ine.endBearingDeg, keep.startBearingDeg));
        boolean sameThrough = sameRoadId(ine, keep)
                || (ine.name.isEmpty() && keep.name.isEmpty() && ine.roadClass == keep.roadClass
                        && keep.roadClass >= MvtDecoder.CLS_TERTIARY);
        if (sameThrough && !sameRoadId(ine, side)) {
            if (side.ramp && !keep.ramp && side.roadClass <= keep.roadClass && straightBend <= 12f) {
                return rampMinAngle;
            }
            if (!side.ramp && side.roadClass < keep.roadClass && straightBend <= 10f) {
                return 28f;
            }
        }
        return BLOCK_MIN_SIDE_ANGLE_DEG;
    }

    private static boolean canGuardServiceSide(RoadGraph.Edge ine, RoadGraph.Edge keep, RoadGraph.Edge side) {
        return keep.roadClass >= MvtDecoder.CLS_MINOR
                && side.lengthM >= SERVICE_MIN_LENGTH_M
                && Math.abs(RoadGraph.angleDiff(ine.endBearingDeg, keep.startBearingDeg)) <= 20f;
    }

    String blockReason = "";
    List<float[]> blockers(Input in, GuidanceWall wall) {
        return blockers(in, wall, null);
    }

    private List<float[]> blockers(Input in, GuidanceWall wall, Set<RoadGraph.Edge> guardedOut) {
        List<float[]> out = new ArrayList<>(MAX_BLOCKERS);
        blockReason = "";
        NavFeed.NavInfo nav = in.nav;
        if (!BLOCKERS || in.graph == null || in.graph.edges.isEmpty() || nav == null || !nav.active){ blockReason = "r1"; return out; }
        if (nav.distanceMeters < 0){ blockReason = "r2"; return out; }
        if (in.accuracyM <= 0f || in.accuracyM > BLOCK_MAX_ACCURACY_M){ blockReason = "r3"; return out; }
        long fixAge = in.nowMs - in.fixMs, headingAge = in.nowMs - in.headingMs, navAge = Math.max(0L, in.nowMs - in.navMs);
        long navAliveAge = Math.max(0L, in.nowMs - (in.navAliveMs > 0L ? in.navAliveMs : in.navMs));
        if (fixAge > MAX_FIX_AGE_MS || Float.isNaN(in.headingDeg) || headingAge > MAX_HEADING_AGE_MS){ blockReason = "r4"; return out; }
        float v = Math.max(0f, in.speedMps);
        if (navStale(navAliveAge, nav.distanceMeters, v)){ blockReason = "r5"; return out; }
        float cx = (float) ((in.carXm - in.originXm) * in.cosLat), cy = (float) ((in.carYm - in.originYm) * in.cosLat);
        String currentRoadNorm = normalizeCurrentRoad(nav.currentRoad);
        Snap snap = updateHmm(in.graph, cx, cy, in.carXm, in.carYm, in.cosLat, in.headingDeg, in.accuracyM, v, in.fixMs, currentRoadNorm);
        if (snap == null || snap.ambiguous){ blockReason = "r6"; return out; }
        float expect = nav.distanceMeters + v * (fixAge - navAge) / 1000f;
        float tol = 8f + 0.10f * Math.max(0f, expect) + in.accuracyM + 0.35f * v;
        float rawLimit = Math.min(BLOCK_MAX_AHEAD_M, expect - tol - BLOCK_MANEUVER_MARGIN_M);
        if (rawLimit < BLOCK_MIN_AHEAD_M){ blockReason = "r7"; return out; }
        boolean canHoldLim = !lastGuardedEdges.isEmpty() && !Float.isNaN(lastBlockerLimitM) && expect > 45f;
        float walkLimit = canHoldLim ? Math.min(BLOCK_MAX_AHEAD_M, Math.max(rawLimit, Math.min(rawLimit + 12f, expect - 18f))) : rawLimit;

        List<RoadGraph.Edge> chain = new ArrayList<>(8);
        List<Float> at = new ArrayList<>(8);
        RoadGraph.Edge cur = snap.edge;
        if (cur.roundabout) { blockReason = "walk:round@0"; return out; }
        float dist = snap.distToEnd;
        chain.add(cur); at.add(dist);
        for (int step = 0; step < MAX_WALK_EDGES && dist <= walkLimit; step++) {
            RoadGraph.Edge next = continuation(cur.to, cur);
            if (next == null || next == AMBIGUOUS || next.roundabout || cur.roundabout) { blockReason = "walk:" + (next == null ? "null" : next == AMBIGUOUS ? "amb" : "round") + "@" + Math.round(dist); break; }
            if ((forwardOutCount(cur.to, cur) >= 2 || (!sameRoadId(cur, next) && cur.to.in.size() >= 2))
                    && Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, next.startBearingDeg)) > 35f) { blockReason = "walk:bend@" + Math.round(dist); break; }
            cur = next; dist += cur.lengthM; chain.add(cur); at.add(dist);
        }
        List<float[]> route = new ArrayList<>(chain.size() * 2 + 4);
        Set<RoadGraph.Edge> routeEdges = new HashSet<>(chain.size() * 2 + 2);
        addTrailingRoute(route, snap.edge, snap.edge.lengthM - snap.distToEnd);
        for (RoadGraph.Edge e : chain) {
            route.add(e.xy);
            routeEdges.add(e);
            if (e.reverse != null) { route.add(e.reverse.xy); routeEdges.add(e.reverse); }
        }
        RoadGraph.Edge last = chain.get(chain.size() - 1);
        RoadGraph.Edge beyond = continuation(last.to, last);
        RoadGraph.Edge bprev = last, bcur = beyond;
        float brem = 60f;
        for (int bstep = 0; bstep < 4 && bcur != null && bcur != AMBIGUOUS && brem > 0f; bstep++) {
            route.add(headOf(bcur.xy, brem));
            routeEdges.add(bcur);
            if (bcur.reverse != null) routeEdges.add(bcur.reverse);
            brem -= bcur.lengthM;
            bprev = bcur;
            bcur = brem > 0f ? continuation(bcur.to, bcur) : null;
        }
        if (bcur == AMBIGUOUS && brem > 0f) {
            for (RoadGraph.Edge eo : bprev.to.out) {
                if (eo != bprev.reverse) route.add(headOf(eo.xy, brem));
            }
        }
        if (wall != null && wall == lastLockedWall && candidateGraph == in.graph) {
            if (lastCandidate != null) addCandidateRouteEdges(lastCandidate, route, routeEdges);
            if (lastNextCandidate != null) addCandidateRouteEdges(lastNextCandidate, route, routeEdges);
        }
        Set<RoadGraph.Edge> newlyGuarded = new HashSet<>(8);
        for (int i = 0; i < chain.size() && out.size() < MAX_BLOCKERS; i++) {
            float junction = at.get(i);
            if (junction < BLOCK_MIN_AHEAD_M) continue;
            boolean inHystBand = junction > rawLimit;
            if (inHystBand && (!canHoldLim || junction > walkLimit)) break;
            RoadGraph.Edge ine = chain.get(i);
            RoadGraph.Edge keep = i + 1 < chain.size() ? chain.get(i + 1) : beyond;
            if (keep == null || keep == AMBIGUOUS) { blockReason = "keep-" + (keep == null ? "null" : "amb") + "@" + Math.round(junction); break; }
            if (ine.roundabout || keep.roundabout) { blockReason = "walk:round@" + Math.round(junction); break; }
            if ((forwardOutCount(ine.to, ine) >= 2 || (!sameRoadId(ine, keep) && ine.to.in.size() >= 2))
                    && Math.abs(RoadGraph.angleDiff(ine.endBearingDeg, keep.startBearingDeg)) > 35f) { blockReason = "keepbend@" + Math.round(junction); break; }
            if (nearWall(wall, ine.to.x, ine.to.y, BLOCK_WALL_CLEAR_M)) continue;
            for (RoadGraph.Edge o : ine.to.out) {
                if (out.size() >= MAX_BLOCKERS) break;
                if (o == keep || o == ine.reverse || o.roundabout || o.suspectWrongWay) continue;
                if (o.roadClass == MvtDecoder.CLS_SERVICE && !canGuardServiceSide(ine, keep, o)) continue;
                if (inHystBand && !lastGuardedEdges.contains(o)) continue;
                if (routeEdges.contains(o)) continue;
                if (o.roadClass != MvtDecoder.CLS_SERVICE && !sameRoadId(ine, keep) && o.roadClass > keep.roadClass) continue;
                float minAngle = sideMinAngle(ine, keep, o, 22f);
                if (Math.abs(RoadGraph.angleDiff(keep.startBearingDeg, o.startBearingDeg)) < minAngle) continue;
                if (addBlocker(out, o, route, routeEdges, wall, ine.to.x, ine.to.y, keep.startBearingDeg)) {
                    newlyGuarded.add(o);
                    if (guardedOut != null) guardedOut.add(o);
                }
            }
        }
        lastBlockerLimitM = rawLimit;
        lastGuardedEdges.clear();
        lastGuardedEdges.addAll(newlyGuarded);
        return out;
    }

    /** Side exits from the matched route chain, plus other exits at the matched turn and roundabout exits. */
    List<float[]> guards(Input in, GuidanceWall wall) {
        Set<RoadGraph.Edge> guarded = new HashSet<>(16);
        List<float[]> out = blockers(in, wall, guarded);
        Candidate c = lastCandidate;
        if (!BLOCKERS || wall == null || wall != lastLockedWall || c == null || candidateGraph != in.graph
                || in.accuracyM <= 0f || in.accuracyM > KEEP_ACCURACY_M) return out;
        long fixAge = in.nowMs - in.fixMs, headingAge = in.nowMs - in.headingMs;
        long navAliveAge = Math.max(0L, in.nowMs - (in.navAliveMs > 0L ? in.navAliveMs : in.navMs));
        if (fixAge > MAX_FIX_AGE_MS || Float.isNaN(in.headingDeg) || headingAge > MAX_HEADING_AGE_MS) return out;
        float v = Math.max(0f, in.speedMps);
        if (navStale(navAliveAge, in.nav.distanceMeters, v)) return out;

        float x = (float) ((in.carXm - in.originXm) * in.cosLat), y = (float) ((in.carYm - in.originYm) * in.cosLat);
        Snap snap = updateHmm(in.graph, x, y, in.carXm, in.carYm, in.cosLat, in.headingDeg, in.accuracyM, v, in.fixMs, normalizeCurrentRoad(in.nav.currentRoad));
        if (snap == null || snap.ambiguous || c.chain.isEmpty()) return out;
        int startIdx = c.chain.indexOf(snap.edge);
        int ringStartIdx = (startIdx < 0 && !c.ring.isEmpty()) ? c.ring.indexOf(snap.edge) : -1;
        if (startIdx < 0 && ringStartIdx < 0) return out;

        List<float[]> route = new ArrayList<>(c.chain.size() + c.ring.size() + 8);
        Set<RoadGraph.Edge> routeEdges = new HashSet<>(c.chain.size() * 2 + c.ring.size() * 2 + 6);
        RoadGraph.Edge headEdge = c.chain.get(0);
        addTrailingRoute(route, headEdge, headEdge == snap.edge ? (snap.edge.lengthM - snap.distToEnd) : 35f);
        for (RoadGraph.Edge e : c.chain) {
            route.add(e.xy);
            routeEdges.add(e);
            if (e.reverse != null) routeEdges.add(e.reverse);
        }
        for (RoadGraph.Edge r : c.ring) {
            route.add(r.xy);
            routeEdges.add(r);
            if (r.reverse != null) routeEdges.add(r.reverse);
        }
        route.add(c.exit.xy);
        routeEdges.add(c.exit);
        if (c.exit.reverse != null) routeEdges.add(c.exit.reverse);

        RoadGraph.Edge beyond = continuation(c.exit.to, c.exit);
        if (beyond != null && beyond != AMBIGUOUS) {
            route.add(headOf(beyond.xy, 60f));
            routeEdges.add(beyond);
            if (beyond.reverse != null) routeEdges.add(beyond.reverse);
        } else if (c.exit.lengthM < 55f) {
            float rem = 60f - c.exit.lengthM;
            for (RoadGraph.Edge eo : c.exit.to.out) {
                if (eo == c.exit.reverse) continue;
                route.add(headOf(eo.xy, rem));
            }
        }
        if (lastNextCandidate != null) {
            addCandidateRouteEdges(lastNextCandidate, route, routeEdges);
        }

        float dist = snap.distToEnd;
        if (startIdx >= 0) {
            for (int i = startIdx; i < c.chain.size() && out.size() < MAX_GUARDS; i++) {
                RoadGraph.Edge approach = c.chain.get(i);
                boolean isTurnNode = (i == c.chain.size() - 1) && c.ring.isEmpty();
                if (isTurnNode) continue;
                RoadGraph.Edge keep = i + 1 < c.chain.size() ? c.chain.get(i + 1) : c.ring.get(0);
                boolean nearTurnNode = c.ring.isEmpty() && c.node != null
                        && Math.hypot(approach.to.x - c.node.x, approach.to.y - c.node.y) < 12f;
                if (dist >= 0.5f && dist <= BLOCK_MAX_AHEAD_M && !approach.roundabout && (!keep.roundabout || !c.ring.isEmpty())
                        && !nearTurnNode) {
                    for (RoadGraph.Edge side : approach.to.out) {
                        if (out.size() >= MAX_GUARDS) break;
                        if (side == keep || side == approach.reverse || side.roundabout || side.suspectWrongWay) continue;
                        if (side.roadClass == MvtDecoder.CLS_SERVICE && !canGuardServiceSide(approach, keep, side)) continue;
                        if (routeEdges.contains(side) || guarded.contains(side)) continue;
                        float angleDiff = Math.abs(RoadGraph.angleDiff(keep.startBearingDeg, side.startBearingDeg));
                        float minAngle = sideMinAngle(approach, keep, side, 20f);
                        if (angleDiff < minAngle) continue;
                        if (addBlocker(out, side, route, routeEdges, wall, approach.to.x, approach.to.y, keep.startBearingDeg)) {
                            guarded.add(side);
                        }
                    }
                }
                if (i + 1 < c.chain.size()) dist += c.chain.get(i + 1).lengthM;
            }
        }

        if (!c.ring.isEmpty() && out.size() < MAX_GUARDS) {
            float rDist = startIdx >= 0 ? dist : snap.distToEnd;
            int rStart = startIdx >= 0 ? 0 : ringStartIdx;
            for (int ri = rStart; ri < c.ring.size() - 1 && out.size() < MAX_GUARDS; ri++) {
                RoadGraph.Edge ringEdge = c.ring.get(ri);
                if (startIdx >= 0 || ri > rStart) rDist += ringEdge.lengthM;
                RoadGraph.Edge keep = c.ring.get(ri + 1);
                if (rDist >= 3f && rDist <= BLOCK_MAX_AHEAD_M) {
                    for (RoadGraph.Edge side : ringEdge.to.out) {
                        if (out.size() >= MAX_GUARDS) break;
                        if (side == keep || side == ringEdge.reverse || side.roundabout || side.suspectWrongWay) continue;
                        if (side.roadClass == MvtDecoder.CLS_SERVICE && side.lengthM < SERVICE_MIN_LENGTH_M) continue;
                        if (routeEdges.contains(side) || guarded.contains(side)) continue;
                        float minRingAngle = side.roadClass == MvtDecoder.CLS_SERVICE ? 35f : 25f;
                        if (Math.abs(RoadGraph.angleDiff(keep.startBearingDeg, side.startBearingDeg)) < minRingAngle) continue;
                        if (addBlocker(out, side, route, routeEdges, wall, ringEdge.to.x, ringEdge.to.y, keep.startBearingDeg, true)) {
                            guarded.add(side);
                        }
                    }
                }
            }
        }
        return out;
    }

    private void pushTrail(RoadGraph.Edge e) {
        if (hmmTrail.isEmpty() || hmmTrail.get(hmmTrail.size() - 1) != e) {
            hmmTrail.add(e);
            if (hmmTrail.size() > 6) hmmTrail.remove(0);
        }
    }

    private void addTrailingRoute(List<float[]> route, RoadGraph.Edge startEdge, float alongStart) {
        float covered = Math.max(0f, alongStart);
        if (covered >= 35f || startEdge == null) return;
        RoadGraph.Edge cur = startEdge;
        boolean matched = false;
        for (int i = hmmTrail.size() - 1; i >= 0 && covered < 35f; i--) {
            RoadGraph.Edge t = hmmTrail.get(i);
            if (t.to == cur.from && t != cur.reverse) {
                route.add(tailOf(t.xy, 35f - covered));
                covered += t.lengthM;
                cur = t;
                matched = true;
            }
        }
        if (!matched && covered < 15f) {
            RoadGraph.Edge uniqueIn = null;
            int count = 0;
            for (RoadGraph.Edge in : cur.from.in) {
                if (in != cur.reverse) { uniqueIn = in; count++; }
            }
            if (count == 1 && uniqueIn != null) {
                route.add(tailOf(uniqueIn.xy, 35f - covered));
            }
        }
    }

    private static boolean nodeOnRoute(RoadGraph.Node n, Set<RoadGraph.Edge> routeEdges) {
        for (RoadGraph.Edge e : n.out) if (routeEdges.contains(e)) return true;
        for (RoadGraph.Edge e : n.in) if (routeEdges.contains(e)) return true;
        return false;
    }

    private static boolean addBlocker(List<float[]> out, RoadGraph.Edge o, List<float[]> route, Set<RoadGraph.Edge> routeEdges,
                                      GuidanceWall wall, float jx, float jy, float direction) {
        return addBlocker(out, o, route, routeEdges, wall, jx, jy, direction, false);
    }

    private static boolean addBlocker(List<float[]> out, RoadGraph.Edge o, List<float[]> route, Set<RoadGraph.Edge> routeEdges,
                                      GuidanceWall wall, float jx, float jy, float direction, boolean ringExit) {
        float baseHalf = MapMesh.halfWidth(o.roadClass, o.oneway, o.ramp);
        float maxD = o.ramp ? 32f : (baseHalf <= 3.1f ? 24f : 22f);
        return tryBlockerOnEdge(out, o, 3.5f, maxD, route, routeEdges, wall, jx, jy, direction, ringExit);
    }

    private static boolean tryBlockerOnEdge(List<float[]> out, RoadGraph.Edge o, float minD, float maxD, List<float[]> route,
                                            Set<RoadGraph.Edge> routeEdges, GuidanceWall wall, float jx, float jy, float direction,
                                            boolean ringExit) {
        boolean isService = o.roadClass == MvtDecoder.CLS_SERVICE;
        float clearM = isService ? SERVICE_BLOCK_CLEARANCE_M : BLOCK_CLEARANCE_M;
        boolean endOnRoute = nodeOnRoute(o.to, routeEdges);
        float endMargin = endOnRoute ? clearM : 1f;
        for (RoadGraph.Edge e : o.to.out) {
            if (e != o.reverse && Math.abs(RoadGraph.angleDiff(o.endBearingDeg, e.startBearingDeg)) > 25f) {
                endMargin = Math.max(endMargin, MapMesh.halfWidth(e.roadClass, e.oneway, e.ramp) + 0.5f);
            }
        }
        for (RoadGraph.Edge e : o.to.in) {
            if (e != o && Math.abs(RoadGraph.angleDiff(o.endBearingDeg, e.endBearingDeg)) > 25f
                    && Math.abs(RoadGraph.angleDiff(o.endBearingDeg + 180f, e.endBearingDeg)) > 25f) {
                endMargin = Math.max(endMargin, MapMesh.halfWidth(e.roadClass, e.oneway, e.ramp) + 0.5f);
            }
        }
        float baseHalf = MapMesh.halfWidth(o.roadClass, o.oneway, o.ramp);
        float parallelHalf = isService ? Math.max(2.6f, Math.min(4.2f, baseHalf + 0.9f)) : Math.max(3.8f, Math.min(5.2f, baseHalf + 1.2f));
        float fullHalf = isService ? Math.max(3.2f, baseHalf + 1.0f) : Math.max(4.6f, baseHalf + 1.4f);
        float compactHalf = isService ? Math.max(2.3f, baseHalf * 0.95f) : Math.max(3.3f, baseHalf * 0.95f);
        float narrowHalf = Math.max(2.2f, baseHalf * 0.78f);
        float asymFarHalf = isService ? Math.min(4.5f, fullHalf + 1.2f) : Math.min(5.8f, fullHalf + 1.8f);
        float[] oxy = o.xy;
        float olen = o.lengthM;
        float[] p = new float[2], p0 = new float[2], p1 = new float[2];
        float wallCenterClear = ringExit ? 6f : BLOCK_WALL_CLEAR_M;
        float wallEndClear = ringExit ? 6f : 7f;
        double bearing = Math.toRadians(direction);
        float dirX = (float) Math.sin(bearing), dirY = (float) Math.cos(bearing);
        float[] bestFallback = null;
        float[] bestNarrowFallback = null;
        float bestFallbackD = -1f;
        float bestFallbackWidth = 0f;
        for (float d = minD; d <= maxD && d + endMargin <= olen; d += 0.5f) {
            if (bestFallback != null && d > bestFallbackD + 8f) break;
            RoadGraph.pointAt(oxy, d, p);
            if (d <= 8.5f && !o.ramp) {
                float hx = dirX * parallelHalf, hy = dirY * parallelHalf;
                if (tryPlaceBlocker(out, p[0] - hx, p[1] - hy, p[0] + hx, p[1] + hy, p[0], p[1],
                        route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy)) {
                    return true;
                }
            }
            RoadGraph.pointAt(oxy, Math.max(0f, d - 1.5f), p0);
            RoadGraph.pointAt(oxy, Math.min(olen, d + 1.5f), p1);
            float tx = p1[0] - p0[0], ty = p1[1] - p0[1], tl = (float) Math.hypot(tx, ty);
            if (tl < 0.5f) continue;
            float nx = -ty / tl, ny = tx / tl;
            if (tryPlaceBlocker(out, p[0] + nx * fullHalf, p[1] + ny * fullHalf,
                    p[0] - nx * fullHalf, p[1] - ny * fullHalf, p[0], p[1],
                    route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy)) {
                return true;
            }
            float[] asym = tryPlaceBlockerAsym(p[0], p[1], nx, ny, fullHalf, compactHalf, asymFarHalf,
                    route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy);
            if (asym != null) {
                float w = (float) Math.hypot(asym[2] - asym[0], asym[3] - asym[1]);
                if (bestFallback == null || (!o.ramp && w > bestFallbackWidth + 0.5f)) {
                    bestFallback = asym;
                    if (bestFallbackD < 0f) bestFallbackD = d;
                    bestFallbackWidth = w;
                }
            }
            if (compactHalf < fullHalf - 0.05f) {
                float[] compact = makeBlockerIfClear(p[0] + nx * compactHalf, p[1] + ny * compactHalf,
                        p[0] - nx * compactHalf, p[1] - ny * compactHalf,
                        route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy);
                if (compact != null) {
                    float w = 2f * compactHalf;
                    if (bestFallback == null || (o.ramp && w > bestFallbackWidth - 0.1f) || w > bestFallbackWidth + 0.5f) {
                        bestFallback = compact;
                        if (bestFallbackD < 0f) bestFallbackD = d;
                        bestFallbackWidth = w;
                    }
                }
            }
            if (bestFallback == null && bestNarrowFallback == null && narrowHalf < compactHalf - 0.15f) {
                bestNarrowFallback = makeBlockerIfClear(p[0] + nx * narrowHalf, p[1] + ny * narrowHalf,
                        p[0] - nx * narrowHalf, p[1] - ny * narrowHalf,
                        route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy);
            }
        }
        if (bestFallback != null) {
            out.add(bestFallback);
            return true;
        }
        if (bestNarrowFallback != null) {
            out.add(bestNarrowFallback);
            return true;
        }
        return false;
    }

    private static float[] tryPlaceBlockerAsym(float px, float py, float nx, float ny,
                                                 float probeHalf, float compactHalf, float farHalf,
                                                 List<float[]> route, GuidanceWall wall, float clearM,
                                                 float wallCenterClear, float wallEndClear,
                                                 float dirX, float dirY, float jx, float jy) {
        float dPlus = distToRoute(route, px + nx * probeHalf, py + ny * probeHalf);
        float dMinus = distToRoute(route, px - nx * probeHalf, py - ny * probeHalf);
        if (Math.abs(dPlus - dMinus) < 0.2f) return null;
        float farSign = dPlus > dMinus ? 1f : -1f;
        float nearSign = -farSign;
        float[] nearOptions = {compactHalf, 2.2f};
        for (float nearHalf : nearOptions) {
            if (nearHalf > compactHalf + 0.01f) continue;
            float x0 = px + nx * (farSign * farHalf), y0 = py + ny * (farSign * farHalf);
            float x1 = px + nx * (nearSign * nearHalf), y1 = py + ny * (nearSign * nearHalf);
            float[] seg = makeBlockerIfClear(x0, y0, x1, y1, route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy);
            if (seg != null) return seg;
        }
        return null;
    }

    private static boolean tryPlaceBlocker(List<float[]> out, float x0, float y0, float x1, float y1,
                                           float mx, float my, List<float[]> route, GuidanceWall wall, float clearM,
                                           float wallCenterClear, float wallEndClear,
                                           float dirX, float dirY, float jx, float jy) {
        if (distToRoute(route, mx, my) < clearM) return false;
        float[] seg = makeBlockerIfClear(x0, y0, x1, y1, route, wall, clearM, wallCenterClear, wallEndClear, dirX, dirY, jx, jy);
        if (seg == null) return false;
        out.add(seg);
        return true;
    }

    private static float[] makeBlockerIfClear(float x0, float y0, float x1, float y1,
                                              List<float[]> route, GuidanceWall wall, float clearM,
                                              float wallCenterClear, float wallEndClear,
                                              float dirX, float dirY, float jx, float jy) {
        for (int s = 0; s <= 4; s++) {
            float t = s * 0.25f;
            if (distToRoute(route, x0 + t * (x1 - x0), y0 + t * (y1 - y0)) < clearM) return null;
        }
        float mx = (x0 + x1) * 0.5f, my = (y0 + y1) * 0.5f;
        if (nearWall(wall, mx, my, wallCenterClear)
                || nearWall(wall, x0, y0, wallEndClear)
                || nearWall(wall, x1, y1, wallEndClear)) {
            return null;
        }
        if ((x1 - x0) * dirX + (y1 - y0) * dirY < 0) {
            float x = x0, y = y0; x0 = x1; y0 = y1; x1 = x; y1 = y;
        }
        return new float[]{x0, y0, x1, y1, jx, jy};
    }

    private static float distSqToPolyline(float[] xy, float x, float y) {
        float best2 = Float.MAX_VALUE;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
            float l2 = vx * vx + vy * vy;
            float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / l2));
            float dx = x - ax - t * vx, dy = y - ay - t * vy;
            float d2 = dx * dx + dy * dy;
            if (d2 < best2) best2 = d2;
        }
        return best2;
    }

    private static float distToRoute(List<float[]> route, float x, float y) {
        float best2 = Float.MAX_VALUE;
        for (int j = 0, m = route.size(); j < m; j++) {
            float d2 = distSqToPolyline(route.get(j), x, y);
            if (d2 < best2) best2 = d2;
        }
        return best2 == Float.MAX_VALUE ? Float.MAX_VALUE : (float) Math.sqrt(best2);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Wall Path Builder

    private static float[] buildPath(Candidate c, List<RoadGraph.Edge> chain) {
        List<Float> pts = new ArrayList<>(64);
        int ci = chain.indexOf(c.approach);
        if (ci < 0) ci = chain.size() - 1;
        float need = APPROACH_M;
        List<float[]> tails = new ArrayList<>(3);
        for (int i = ci; i >= 0 && need > 0f; i--) {
            RoadGraph.Edge e = chain.get(i);
            float take = Math.min(need, e.lengthM);
            tails.add(0, tailOf(e.xy, take));
            need -= take;
        }
        for (float[] t : tails) append(pts, t);
        for (RoadGraph.Edge arc : c.ring) {
            if (arc == c.approach) continue;
            append(pts, arc.xy);
        }
        append(pts, headOf(c.exit.xy, EXIT_M));
        if (pts.size() < 6) return null;

        float[] anchored = anchorCorners(dedupe(toArray(pts)), 3.8f);
        float[] centre = chaikin(anchored, 2);
        float[] path = resample(centre, 2.0f);
        if (path.length < 8) return null;

        float net = RoadGraph.angleDiff(RoadGraph.bearing(path[2] - path[0], path[3] - path[1]),
                RoadGraph.bearing(path[path.length - 2] - path[path.length - 4], path[path.length - 1] - path[path.length - 3]));
        float turnDeg = c.ring.isEmpty() ? RoadGraph.angleDiff(c.approach.endBearingDeg, c.exit.startBearingDeg) : net;
        float offset = turnDeg > 5f ? -WALL_OFFSET_M : (turnDeg < -5f ? WALL_OFFSET_M : (net >= 0f ? -WALL_OFFSET_M : WALL_OFFSET_M));
        return offset(path, offset);
    }

    /** Inserts anchor vertices {@code anchorM} before/after sharp corners (&gt; 22 deg) so Chaikin never cuts across near carriageways. */
    private static float[] anchorCorners(float[] xy, float anchorM) {
        int n = xy.length / 2;
        if (n < 3) return xy;
        float[] segLen = new float[n - 1];
        float[] ux = new float[n - 1], uy = new float[n - 1], bear = new float[n - 1];
        for (int i = 0; i < n - 1; i++) {
            float dx = xy[(i + 1) * 2] - xy[i * 2], dy = xy[(i + 1) * 2 + 1] - xy[i * 2 + 1];
            float l = (float) Math.hypot(dx, dy);
            segLen[i] = l;
            if (l > 1e-4f) {
                ux[i] = dx / l;
                uy[i] = dy / l;
                bear[i] = RoadGraph.bearing(dx, dy);
            }
        }
        boolean[] sharp = new boolean[n];
        for (int i = 1; i < n - 1; i++) {
            if (segLen[i - 1] < 0.05f || segLen[i] < 0.05f) continue;
            if (Math.abs(RoadGraph.angleDiff(bear[i - 1], bear[i])) > 22f
                    && (segLen[i - 1] > 4.5f || segLen[i] > 4.5f)) {
                sharp[i] = true;
            }
        }
        List<Float> out = new ArrayList<>(xy.length + 16);
        out.add(xy[0]);
        out.add(xy[1]);
        for (int i = 0; i < n - 1; i++) {
            float l = segLen[i];
            if (l > 0.05f) {
                if (sharp[i] && l > anchorM + 0.5f) {
                    float t = Math.min(anchorM, 0.4f * l);
                    out.add(xy[i * 2] + ux[i] * t);
                    out.add(xy[i * 2 + 1] + uy[i] * t);
                }
                if (sharp[i + 1] && l > anchorM + 0.5f) {
                    float t = Math.min(anchorM, 0.4f * l);
                    out.add(xy[(i + 1) * 2] - ux[i] * t);
                    out.add(xy[(i + 1) * 2 + 1] - uy[i] * t);
                }
            }
            out.add(xy[(i + 1) * 2]);
            out.add(xy[(i + 1) * 2 + 1]);
        }
        return toArray(out);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Road-Surface Navigation Route Extraction (3D Route Highlight)

    private static final class RoutePiece {
        final float[] xy;
        final float halfW;
        RoutePiece(float[] xy, float halfW) {
            this.xy = xy;
            this.halfW = halfW;
        }
    }

    static float routeHalfWidth(RoadGraph.Edge e) {
        float w = MapMesh.halfWidth(e.roadClass, e.oneway, e.ramp) * ROUTE_WIDTH_RATIO;
        return Math.max(1.35f, Math.min(4.85f, w));
    }

    /**
     * Extracts a confident road-surface route ribbon ahead of the car (plus 14 m trail behind):
     * Regime 1 when {@code wall} is locked on {@code lastCandidate}, or Regime 2 straight continuation
     * prior to a distant maneuver. Returns {@code null} whenever inputs are stale, ambiguous, or uncertain.
     */
    NavRoute route(Input in, GuidanceWall wall) {
        if (in == null || in.graph == null || in.graph.edges.isEmpty()) return null;
        NavFeed.NavInfo nav = in.nav;
        if (nav == null || !nav.active || nav.distanceMeters < 0) return null;
        boolean inLockedHold = wall != null && wall == lastLockedWall
                && lastCandidate != null && candidateGraph == in.graph;
        float maxAcc = inLockedHold ? KEEP_ACCURACY_M : MAX_ACCURACY_M;
        if (in.accuracyM <= 0f || in.accuracyM > maxAcc) return null;
        long fixAge = in.nowMs - in.fixMs, headingAge = in.nowMs - in.headingMs, navAge = Math.max(0L, in.nowMs - in.navMs);
        long navAliveAge = Math.max(0L, in.nowMs - (in.navAliveMs > 0L ? in.navAliveMs : in.navMs));
        if (fixAge > MAX_FIX_AGE_MS) return null;
        if (Float.isNaN(in.headingDeg) || headingAge > MAX_HEADING_AGE_MS) return null;
        float v = Math.max(0f, in.speedMps);
        if (navStale(navAliveAge, nav.distanceMeters, v)) return null;

        float cx = (float) ((in.carXm - in.originXm) * in.cosLat), cy = (float) ((in.carYm - in.originYm) * in.cosLat);
        String currentRoadNorm = normalizeCurrentRoad(nav.currentRoad);
        Snap snap = updateHmm(in.graph, cx, cy, in.carXm, in.carYm, in.cosLat, in.headingDeg, in.accuracyM, v, in.fixMs, currentRoadNorm);
        if (snap == null || snap.ambiguous) return null;
        if (!inLockedHold && snap.posterior < MIN_POSTERIOR) return null;

        if (inLockedHold) {
            Candidate c = lastCandidate;
            int startIdx = c.chain.indexOf(snap.edge);
            int ringStartIdx = (startIdx < 0 && !c.ring.isEmpty()) ? c.ring.indexOf(snap.edge) : -1;
            if (startIdx >= 0 || ringStartIdx >= 0) {
                return buildRegime1Route(in, snap, c, startIdx, ringStartIdx);
            }
        }
        return buildRegime2Route(in, snap, nav, v, fixAge, navAge);
    }

    private NavRoute buildRegime1Route(Input in, Snap snap, Candidate c, int startIdx, int ringStartIdx) {
        float alongSnap = Math.max(0f, snap.edge.lengthM - snap.distToEnd);
        float startOnSnap = Math.max(0f, alongSnap - ROUTE_TRAIL_M);
        List<RoutePiece> trailPieces = new ArrayList<>(4);
        float carAlongM = Math.min(ROUTE_TRAIL_M, alongSnap);
        if (alongSnap < ROUTE_TRAIL_M) {
            List<RoadGraph.Edge> pred = new ArrayList<>(4);
            if (ringStartIdx > 0) {
                for (int i = ringStartIdx - 1; i >= 0; i--) pred.add(c.ring.get(i));
                for (int i = c.chain.size() - 1; i >= 0; i--) pred.add(c.chain.get(i));
            } else if (ringStartIdx == 0) {
                for (int i = c.chain.size() - 1; i >= 0; i--) pred.add(c.chain.get(i));
            } else {
                for (int i = startIdx - 1; i >= 0; i--) pred.add(c.chain.get(i));
            }
            carAlongM += collectTrailPieces(snap.edge, ROUTE_TRAIL_M - alongSnap, pred, trailPieces);
        }

        List<RoutePiece> pieces = new ArrayList<>(trailPieces.size() + 8);
        pieces.addAll(trailPieces);
        float fwdRem = ROUTE_MAX_AHEAD_M;
        boolean clippedEarly = false;

        // First forward edge (snap.edge, starting at startOnSnap)
        float snapTake = Math.min(snap.edge.lengthM, alongSnap + fwdRem);
        float[] firstSlice = sliceOf(snap.edge.xy, startOnSnap, snapTake);
        if (firstSlice != null) pieces.add(new RoutePiece(firstSlice, routeHalfWidth(snap.edge)));
        float snapFwd = Math.max(0f, snapTake - alongSnap);
        fwdRem -= snapFwd;
        if (snap.distToEnd > snapFwd + 0.05f) clippedEarly = true;

        if (!clippedEarly && startIdx >= 0) {
            for (int i = startIdx + 1; i < c.chain.size(); i++) {
                RoadGraph.Edge e = c.chain.get(i);
                float take = Math.min(e.lengthM, fwdRem);
                if (take > 0.05f) pieces.add(new RoutePiece(headOf(e.xy, take), routeHalfWidth(e)));
                fwdRem -= take;
                if (take < e.lengthM - 0.05f || (fwdRem <= 0.05f && i + 1 < c.chain.size())) {
                    clippedEarly = true;
                    break;
                }
            }
            if (!clippedEarly) {
                for (RoadGraph.Edge r : c.ring) {
                    if (r == c.approach) continue;
                    pieces.add(new RoutePiece(r.xy, routeHalfWidth(r)));
                    fwdRem = Math.max(0f, fwdRem - r.lengthM);
                }
            }
        } else if (!clippedEarly && ringStartIdx >= 0) {
            for (int i = ringStartIdx + 1; i < c.ring.size(); i++) {
                RoadGraph.Edge r = c.ring.get(i);
                pieces.add(new RoutePiece(r.xy, routeHalfWidth(r)));
                fwdRem = Math.max(0f, fwdRem - r.lengthM);
            }
        }

        if (!clippedEarly) {
            Candidate nextCand = null;
            if (in.nav != null && !in.nav.upcomingSteps.isEmpty()) {
                NavFeed.Step step0 = in.nav.upcomingSteps.get(0);
                if (c == lastCandidate && candidateGraph == in.graph && step0.equals(lastNextStepSearched)) {
                    nextCand = lastNextCandidate;
                } else {
                    Candidate cand2 = findNextStepCandidate(in.graph, c.exit, step0, NEXT_STEP_MAX_SEARCH_M);
                    if (cand2 != null && cand2.node != c.node && !c.chain.contains(cand2.exit)) {
                        nextCand = cand2;
                    }
                }
            }
            if (nextCand != null) {
                float rem = Math.min(ROUTE_MAX_AHEAD_M, Math.max(fwdRem, ROUTE_EXIT_M));
                for (int i = 0; i < nextCand.chain.size() && rem > 0.05f; i++) {
                    RoadGraph.Edge e = nextCand.chain.get(i);
                    float take = Math.min(e.lengthM, rem);
                    if (take > 0.05f) pieces.add(new RoutePiece(headOf(e.xy, take), routeHalfWidth(e)));
                    rem -= take;
                    if (take < e.lengthM - 0.05f || (rem <= 0.05f && i + 1 < nextCand.chain.size())) {
                        clippedEarly = true;
                        break;
                    }
                }
                if (!clippedEarly) {
                    for (int ri = 0, rn = nextCand.ring.size(); ri < rn; ri++) {
                        RoadGraph.Edge r = nextCand.ring.get(ri);
                        if (r == nextCand.approach) continue;
                        float take = Math.min(r.lengthM, rem);
                        if (take > 0.05f) pieces.add(new RoutePiece(headOf(r.xy, take), routeHalfWidth(r)));
                        rem -= take;
                        if (take < r.lengthM - 0.05f || (rem <= 0.05f && ri + 1 < rn)) {
                            clippedEarly = true;
                            break;
                        }
                    }
                }
                if (!clippedEarly && rem > 0.05f) {
                    float takeExit = Math.min(nextCand.exit.lengthM, Math.min(ROUTE_EXIT_M, rem));
                    if (takeExit > 0.05f) {
                        pieces.add(new RoutePiece(headOf(nextCand.exit.xy, takeExit), routeHalfWidth(nextCand.exit)));
                    }
                }
            } else {
                float exitTake = ROUTE_EXIT_M;
                float take0 = Math.min(c.exit.lengthM, exitTake);
                if (take0 > 0.05f) pieces.add(new RoutePiece(headOf(c.exit.xy, take0), routeHalfWidth(c.exit)));
                float remAfterExit = exitTake - take0;
                if (remAfterExit > 0.5f && c.exit.lengthM < 18f) {
                    // Strict no-guess rule across c.exit.to: only cross if c.exit.to has a single non-service straight continuation and no other exits
                    int outCount = 0;
                    RoadGraph.Edge singleNext = null;
                    for (RoadGraph.Edge o : c.exit.to.out) {
                        if (o == c.exit.reverse || o.suspectWrongWay) continue;
                        outCount++;
                        singleNext = o;
                    }
                    if (outCount == 1 && singleNext != null && !singleNext.roundabout
                            && singleNext.roadClass != MvtDecoder.CLS_SERVICE
                            && Math.abs(RoadGraph.angleDiff(c.exit.endBearingDeg, singleNext.startBearingDeg)) <= 20f
                            && singleNext == continuation(c.exit.to, c.exit)) {
                        float take1 = Math.min(singleNext.lengthM, remAfterExit);
                        if (take1 > 0.05f) pieces.add(new RoutePiece(headOf(singleNext.xy, take1), routeHalfWidth(singleNext)));
                    }
                }
            }
        }
        return assembleNavRoute(in, pieces, carAlongM, clippedEarly ? 14f : 8f, true);
    }

    private NavRoute buildRegime2Route(Input in, Snap snap, NavFeed.NavInfo nav, float v, long fixAge, long navAge) {
        if (snap.edge.roundabout) return null;
        float expect = nav.distanceMeters + v * (fixAge - navAge) / 1000f;
        float tol = 8f + 0.10f * Math.max(0f, expect) + in.accuracyM + 0.35f * v;
        float safeLimit = Math.min(ROUTE_MAX_AHEAD_M, expect - tol - ROUTE_MANEUVER_MARGIN_M);
        if (safeLimit < ROUTE_MIN_AHEAD_M) return null;

        List<RoadGraph.Edge> fwdChain = new ArrayList<>(8);
        RoadGraph.Edge cur = snap.edge;
        fwdChain.add(cur);
        float dist = snap.distToEnd;
        boolean hitStopNode = false;

        for (int step = 0; step < MAX_WALK_EDGES && dist < safeLimit; step++) {
            RoadGraph.Edge next = continuation(cur.to, cur);
            boolean stop = (next == null || next == AMBIGUOUS || next.roundabout);
            if (!stop && predictedExitEdge != null && cur.to == predictedExitEdge.from && next != predictedExitEdge) {
                stop = true;
            }
            if (!stop && (forwardOutCount(cur.to, cur) >= 2 || (!sameRoadId(cur, next) && cur.to.in.size() >= 2))
                    && Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, next.startBearingDeg)) > 35f) {
                stop = true;
            }
            if (!stop && !sameRoadId(cur, next)) {
                for (RoadGraph.Edge o : cur.to.out) {
                    if (o != cur.reverse && !o.suspectWrongWay && o.roadClass > next.roadClass) {
                        stop = true;
                        break;
                    }
                }
            }
            if (!stop) {
                for (RoadGraph.Edge o : cur.to.out) {
                    if (o != next && o != cur.reverse && !o.suspectWrongWay
                            && o.roadClass != MvtDecoder.CLS_SERVICE
                            && Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, o.startBearingDeg)) < 28f) {
                        stop = true;
                        break;
                    }
                }
            }
            if (stop) {
                hitStopNode = true;
                break;
            }
            fwdChain.add(next);
            cur = next;
            dist += cur.lengthM;
        }

        float targetFwd = hitStopNode ? Math.min(safeLimit, dist - ROUTE_FORK_SETBACK_M) : safeLimit;
        if (targetFwd < ROUTE_MIN_AHEAD_M) return null;

        float alongSnap = Math.max(0f, snap.edge.lengthM - snap.distToEnd);
        float startOnSnap = Math.max(0f, alongSnap - ROUTE_TRAIL_M);
        List<RoutePiece> pieces = new ArrayList<>(fwdChain.size() + 4);
        float carAlongM = Math.min(ROUTE_TRAIL_M, alongSnap);
        if (alongSnap < ROUTE_TRAIL_M) {
            carAlongM += collectTrailPieces(snap.edge, ROUTE_TRAIL_M - alongSnap, Collections.emptyList(), pieces);
        }

        float fwdRem = targetFwd;
        float firstEnd = Math.min(snap.edge.lengthM, alongSnap + fwdRem);
        float[] firstSlice = sliceOf(snap.edge.xy, startOnSnap, firstEnd);
        if (firstSlice != null) pieces.add(new RoutePiece(firstSlice, routeHalfWidth(snap.edge)));
        fwdRem -= Math.max(0f, firstEnd - alongSnap);

        for (int i = 1; i < fwdChain.size() && fwdRem > 0.05f; i++) {
            RoadGraph.Edge e = fwdChain.get(i);
            float take = Math.min(e.lengthM, fwdRem);
            if (take > 0.05f) pieces.add(new RoutePiece(headOf(e.xy, take), routeHalfWidth(e)));
            fwdRem -= take;
        }
        return assembleNavRoute(in, pieces, carAlongM, 14f, false);
    }

    private float collectTrailPieces(RoadGraph.Edge startEdge, float needM, List<RoadGraph.Edge> explicitPred,
                                     List<RoutePiece> outPieces) {
        if (needM <= 0.1f || startEdge == null) return 0f;
        List<RoutePiece> rev = new ArrayList<>(4);
        float covered = 0f;
        RoadGraph.Edge cur = startEdge;

        for (int i = 0; i < explicitPred.size() && covered < needM; i++) {
            RoadGraph.Edge p = explicitPred.get(i);
            if (p.to == cur.from && p != cur.reverse) {
                float take = Math.min(needM - covered, p.lengthM);
                rev.add(new RoutePiece(tailOf(p.xy, take), routeHalfWidth(p)));
                covered += take;
                cur = p;
            }
        }
        for (int i = hmmTrail.size() - 1; i >= 0 && covered < needM; i--) {
            RoadGraph.Edge t = hmmTrail.get(i);
            if (t.to == cur.from && t != cur.reverse) {
                float take = Math.min(needM - covered, t.lengthM);
                rev.add(new RoutePiece(tailOf(t.xy, take), routeHalfWidth(t)));
                covered += take;
                cur = t;
            }
        }
        if (covered < needM && cur == startEdge) {
            RoadGraph.Edge uniqueIn = null;
            int count = 0;
            for (RoadGraph.Edge inc : cur.from.in) {
                if (inc != cur.reverse && !inc.suspectWrongWay) {
                    uniqueIn = inc;
                    count++;
                }
            }
            if (count == 1 && uniqueIn != null) {
                float take = Math.min(needM - covered, uniqueIn.lengthM);
                rev.add(new RoutePiece(tailOf(uniqueIn.xy, take), routeHalfWidth(uniqueIn)));
                covered += take;
            }
        }
        for (int i = rev.size() - 1; i >= 0; i--) outPieces.add(rev.get(i));
        return covered;
    }

    private static NavRoute assembleNavRoute(Input in, List<RoutePiece> pieces, float carAlongM,
                                             float endFadeM, boolean hasManeuver) {
        if (pieces.isEmpty()) return null;
        List<Float> pts = new ArrayList<>(64);
        List<Float> ws = new ArrayList<>(32);
        for (int p = 0; p < pieces.size(); p++) {
            RoutePiece rp = pieces.get(p);
            if (rp.xy == null || rp.xy.length < 4) continue;
            float w = rp.halfW;
            boolean widthStep = p > 0 && !ws.isEmpty() && Math.abs(w - ws.get(ws.size() - 1)) > 0.15f;
            float prevW = ws.isEmpty() ? w : ws.get(ws.size() - 1);
            int startIdx = 0;
            if (!pts.isEmpty()) {
                float lx = pts.get(pts.size() - 2), ly = pts.get(pts.size() - 1);
                if (Math.hypot(rp.xy[0] - lx, rp.xy[1] - ly) < 0.25) startIdx = 2;
            }
            if (widthStep && pts.size() >= 4) {
                // Ramp half-width smoothly over 6 m centered at junction vertex (3 m before -> 3 m after)
                float jx = pts.get(pts.size() - 2), jy = pts.get(pts.size() - 1);
                float px0 = pts.get(pts.size() - 4), py0 = pts.get(pts.size() - 3);
                float segBefore = (float) Math.hypot(jx - px0, jy - py0);
                if (segBefore >= 3.2f) {
                    float tPre = (segBefore - 3.0f) / segBefore;
                    pts.set(pts.size() - 2, px0 + (jx - px0) * tPre);
                    pts.set(pts.size() - 1, py0 + (jy - py0) * tPre);
                    pts.add(jx);
                    pts.add(jy);
                    ws.add(0.5f * (prevW + w));
                } else {
                    ws.set(ws.size() - 1, 0.5f * (prevW + w));
                }
            }
            boolean needPostRamp = widthStep;
            float postAcc = 0f;
            for (int i = startIdx; i + 1 < rp.xy.length; i += 2) {
                float nx = rp.xy[i], ny = rp.xy[i + 1];
                if (!pts.isEmpty()) {
                    float lx = pts.get(pts.size() - 2), ly = pts.get(pts.size() - 1);
                    float seg = (float) Math.hypot(nx - lx, ny - ly);
                    if (seg < 0.25f) {
                        if (i + 2 >= rp.xy.length && pts.size() >= 2) {
                            pts.set(pts.size() - 2, nx);
                            pts.set(pts.size() - 1, ny);
                        }
                        continue;
                    }
                    if (needPostRamp) {
                        if (postAcc + seg >= 3.0f) {
                            float rem = 3.0f - postAcc;
                            if (rem > 0.25f && rem < seg - 0.25f) {
                                float tPost = rem / seg;
                                pts.add(lx + (nx - lx) * tPost);
                                pts.add(ly + (ny - ly) * tPost);
                                ws.add(w);
                            }
                            needPostRamp = false;
                        } else {
                            postAcc += seg;
                        }
                    }
                }
                pts.add(nx);
                pts.add(ny);
                ws.add(needPostRamp ? prevW + (w - prevW) * (0.5f + 0.5f * Math.min(1f, postAcc / 3.0f)) : w);
            }
        }
        if (pts.size() < 4) return null;
        float[] xy = toArray(pts);
        float[] halfW = toArray(ws);
        float totalLen = RoadGraph.length(xy);
        if (totalLen < 2f) return null;
        float clampedAlong = Math.max(0f, Math.min(carAlongM, totalLen));
        float[] ap = new float[2];
        RoadGraph.pointAt(xy, Math.min(clampedAlong + 15f, Math.max(0f, totalLen - 2f)), ap);
        double anchorXm = in.originXm + ap[0] / in.cosLat;
        double anchorYm = in.originYm + ap[1] / in.cosLat;
        return new NavRoute(in.originXm, in.originYm, in.cosLat, xy, halfW, clampedAlong, totalLen,
                endFadeM, hasManeuver, anchorXm, anchorYm);
    }

    private static float[] sliceOf(float[] xy, float fromD, float toD) {
        if (xy == null || xy.length < 4 || toD - fromD < 0.05f) return null;
        float total = RoadGraph.length(xy);
        float f = Math.max(0f, Math.min(fromD, total));
        float t = Math.max(f, Math.min(toD, total));
        if (t - f < 0.05f) return null;
        float[] pStart = new float[2], pEnd = new float[2];
        RoadGraph.pointAt(xy, f, pStart);
        RoadGraph.pointAt(xy, t, pEnd);
        List<Float> out = new ArrayList<>(xy.length + 4);
        out.add(pStart[0]);
        out.add(pStart[1]);
        float acc = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float seg = (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
            acc += seg;
            if (acc > f + 0.01f && acc < t - 0.01f) {
                out.add(xy[i + 2]);
                out.add(xy[i + 3]);
            }
        }
        out.add(pEnd[0]);
        out.add(pEnd[1]);
        return toArray(out);
    }

    private static float[] tailOf(float[] xy, float len) {
        float total = RoadGraph.length(xy);
        float[] p = new float[2];
        RoadGraph.pointAt(xy, Math.max(0f, total - len), p);
        return clipFrom(xy, Math.max(0f, total - len), p);
    }

    private static float[] headOf(float[] xy, float len) {
        float total = RoadGraph.length(xy);
        if (total <= len) return xy;
        float[] p = new float[2];
        RoadGraph.pointAt(xy, len, p);
        List<Float> out = new ArrayList<>(xy.length / 2 + 2);
        float acc = 0f;
        out.add(xy[0]); out.add(xy[1]);
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float seg = (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
            if (acc + seg >= len) break;
            acc += seg;
            out.add(xy[i + 2]); out.add(xy[i + 3]);
        }
        out.add(p[0]); out.add(p[1]);
        return toArray(out);
    }

    private static float[] clipFrom(float[] xy, float from, float[] startPoint) {
        List<Float> out = new ArrayList<>(xy.length / 2 + 2);
        out.add(startPoint[0]); out.add(startPoint[1]);
        float acc = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float seg = (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
            acc += seg;
            if (acc > from + 0.01f) { out.add(xy[i + 2]); out.add(xy[i + 3]); }
        }
        return toArray(out);
    }

    private static void append(List<Float> out, float[] xy) {
        for (int i = 0; i + 1 < xy.length; i += 2) {
            int n = out.size();
            if (n >= 2 && Math.abs(out.get(n - 2) - xy[i]) < 0.05f && Math.abs(out.get(n - 1) - xy[i + 1]) < 0.05f) continue;
            out.add(xy[i]); out.add(xy[i + 1]);
        }
    }

    private static float[] dedupe(float[] xy) { List<Float> out = new ArrayList<>(xy.length); append(out, xy); return toArray(out); }

    private static float[] chaikin(float[] xy, int iters) {
        float[] cur = xy;
        for (int it = 0; it < iters; it++) {
            if (cur.length < 6) break;
            float[] next = new float[cur.length * 2];
            int p = 0;
            next[p++] = cur[0]; next[p++] = cur[1];
            for (int i = 0; i + 3 < cur.length; i += 2) {
                float ax = cur[i], ay = cur[i + 1], bx = cur[i + 2], by = cur[i + 3];
                next[p++] = 0.75f * ax + 0.25f * bx; next[p++] = 0.75f * ay + 0.25f * by;
                next[p++] = 0.25f * ax + 0.75f * bx; next[p++] = 0.25f * ay + 0.75f * by;
            }
            next[p++] = cur[cur.length - 2]; next[p++] = cur[cur.length - 1];
            cur = java.util.Arrays.copyOf(next, p);
        }
        return cur;
    }

    private static float[] resample(float[] xy, float step) {
        List<Float> out = new ArrayList<>(xy.length);
        out.add(xy[0]); out.add(xy[1]);
        float next = step, acc = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], bx = xy[i + 2], by = xy[i + 3];
            float seg = (float) Math.hypot(bx - ax, by - ay);
            if (seg < 0.01f) continue;
            while (next <= acc + seg) {
                float t = (next - acc) / seg;
                out.add(ax + t * (bx - ax)); out.add(ay + t * (by - ay));
                next += step;
            }
            acc += seg;
        }
        out.add(xy[xy.length - 2]); out.add(xy[xy.length - 1]);
        return toArray(out);
    }

    private static float[] offset(float[] xy, float right) {
        int n = xy.length / 2;
        float[] out = new float[xy.length];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 1) * 2, b = Math.min(n - 1, i + 1) * 2;
            float dx = xy[b] - xy[a], dy = xy[b + 1] - xy[a + 1];
            float len = (float) Math.hypot(dx, dy);
            if (len < 0.01f) { out[i * 2] = xy[i * 2]; out[i * 2 + 1] = xy[i * 2 + 1]; }
            else { out[i * 2] = xy[i * 2] + dy / len * right; out[i * 2 + 1] = xy[i * 2 + 1] - dx / len * right; }
        }
        return out;
    }

    private static float[] toArray(List<Float> l) {
        float[] a = new float[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }
}
