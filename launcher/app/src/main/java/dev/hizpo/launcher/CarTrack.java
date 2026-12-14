package dev.hizpo.launcher;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the car is drawn on the map. GPS gives a fix a second, a few metres off and sometimes behind; drawing
 * the car straight from it makes it hop and wander across the verges. So the car is placed ON a road of the
 * {@link RoadGraph} and driven along it at the speed it really has, and fixes only nudge it (gently, so the
 * speed on screen stays steady). At a junction it takes the road that GPS then says it took. Where there is no
 * road near (a car park, a tile that is missing) it is dead-reckoned in the open from the last heading.
 *
 * <p>Pure Java, one thread (the render thread). Positions in and out are web-mercator metres; inside, the
 * graph's local metres (x east, y north).
 */
final class CarTrack {
    private static final float SPEED_TAU = 0.25f;   // s: the speed on screen follows the real one this closely
    private static final float ALONG_TAU = 1.2f;    // s: a fix's correction along the road is spread over this
    private static final float CORRECT_S = 0.8f;      // s: a re-snap to another road is blended over this (smoothstep)
    private static final float A_LAT_MAX = 6.5f;      // m/s2: baseline lateral accel limit at low/medium speeds
    private static final float YAW_P_S = 0.06f;       // s: the heading closes its gap to the filleted road tangent
    private static final float YAW_RATE_TAU = 0.042f; // s: the yaw rate itself is smoothed (no jerk)
    private static final float YAW_ACCEL_MAX = 500f;  // deg/s2: caps yaw-rate steps (smooth flare into/out of hairpins)
    private static final float MAX_YAW_RATE_NORMAL = 140f;  // deg/s: clean slew cap on normal turns
    private static final float MAX_YAW_RATE_HAIRPIN = 155f; // deg/s: tight hairpins (>105°), <3°/frame at 60 fps
    private static final float CORNER_FILLET_90_M = 6.3f;   // m: half-window for 90° corners (~0.94 m cut, ~12.6 m arc)
    private static final float CORNER_FILLET_HAIRPIN_M = 5.0f; // m: half-window for tight hairpins (>=150°)
    private static final float WHEELBASE_M = 2.44f;
    static final int AHEAD_N = 41;                    // the way ahead, sampled every AHEAD_STEP_M
    static final float AHEAD_STEP_M = 3f;
    private static final float MIN_POS_FIX_MPS = 0.6f; // position matching allowed down to creeping speeds
    private static final float MIN_HEADING_MPS = 2f;  // GPS course is only believed above this speed
    private static final float MAX_CORRECTION_M = 40f;

    private RoadGraph graph;
    private double ox, oy, cosLat = 1.0;

    private RoadGraph.Edge edge;       // null: in the open
    private float s;                   // metres along edge
    private float pendingAlong;        // correction still to apply to s
    private double offE, offN;         // visual offset in local metres, decays to zero
    private double freeXm, freeYm;     // position in the open (web-mercator)
    private double pendXm, pendYm;     // correction still to apply in the open
    private boolean hasPos;
    private float speed;
    private double renderLagM;
    private float heading = Float.NaN; // drawn heading
    private float freeHeading = Float.NaN;
    private int misses;
    private int intentSide;            // -1 left, +1 right, 0 none: the turn the navigation says is next
    private float intentDist;          // metres to it when it was given
    private float intentTravelled;     // metres driven since
    private boolean intentUsed;        // the last step through a junction was the navigation's turn
    private RoadGraph.Edge prevEdge;   // the road just left (for the smoothing behind the car), null if unknown
    private RoadGraph.Edge prevPrevEdge; // one edge further back (smooths short U-turn connectors)
    private RoadGraph.Edge lockEdge;   // the road the navigation sent the car onto: GPS may not move it to a sibling for a while
    private boolean lockVerified;      // true if lockEdge came from verified NavMatcher exit/route (not raw intentSide)
    private float lockTravel;          // metres driven since
    private float sinceNodeM = 1e9f;   // metres driven since the car last passed a junction
    private RoadGraph.Edge candidate;
    private int candidateCount;
    private RoadGraph.Edge predictedExitEdge; // explicit navigation exit edge ahead
    private RoadGraph.Node predictedTurnNode; // junction node where predictedExitEdge departs
    private boolean explicitPredictedExit;    // true when set via setPredictedExit / setNavHint
    private final List<RoadGraph.Edge> navRoute = new ArrayList<>(); // optional matched navigation route chain
    private RoadGraph.Edge missedExitEdge;    // exit edge decisively bypassed (fail-safe)
    private RoadGraph.Edge pendingTurnEdge;   // imminent intent edge preserved briefly across late intent clearing
    private RoadGraph.Node pendingTurnNode;
    private float pendingTurnRemM;
    private int lastConsumedSide;
    private int divergeCount;                 // consecutive fixes clearly diverged from predicted nav path

    // Dynamics of the drawn car
    private float yawRate;             // deg/s, clockwise positive
    private float lastSpeed, accel;    // m/s2, smoothed
    private float steer;               // rad, positive = wheels turned left (rotation about +Y)
    private float corrE, corrN, corrT = 1e9f, corrDur = CORRECT_S; // blended re-snap: offset at the moment of it, seconds since
    private float sinceCorrectionS = 1e9f;
    private boolean corrReal;          // the blend in progress is a correction to another road, not a nudge along this one
    private final float[] ahead = new float[AHEAD_N * 2]; // local metres
    private final RoadGraph.Edge[] chain = new RoadGraph.Edge[24]; // the roads ahead, to place points on them exactly
    private final float[] chainStart = new float[24];       // metres from the car to the start of each (negative for the first)
    private int chainN;
    private boolean aheadOk;
    private float cornerDeg;

    private boolean fixPending, fixHeadingOk;
    private double fixXm, fixYm;
    private float fixHeading, fixAccuracy, fixSpeed;
    private long fixMs;

    // Output
    private double outXm, outYm;
    private final float[] pt = new float[2], pt2 = new float[2];
    private final double[] smoothPos = new double[2], smoothTan = new double[2];
    private final double[] smoothTmp0 = new double[2], smoothTmp1 = new double[2], smoothTmp2 = new double[2];

    /** Hard reset (e.g., starting/ending a route test or teleporting > 500 m to another city). */
    void reset() {
        edge = null;
        prevEdge = null;
        prevPrevEdge = null;
        lockEdge = null;
        lockVerified = false;
        lockTravel = 0f;
        sinceNodeM = 1e9f;
        intentSide = 0;
        intentDist = 0f;
        intentTravelled = 0f;
        intentUsed = false;
        predictedExitEdge = null;
        predictedTurnNode = null;
        explicitPredictedExit = false;
        navRoute.clear();
        missedExitEdge = null;
        pendingTurnEdge = null;
        pendingTurnNode = null;
        pendingTurnRemM = 0f;
        lastConsumedSide = 0;
        divergeCount = 0;
        candidate = null;
        candidateCount = 0;
        misses = 0;
        hasPos = false;
        s = 0f;
        pendingAlong = 0f;
        offE = offN = 0.0;
        pendXm = pendYm = 0.0;
        heading = Float.NaN;
        freeHeading = Float.NaN;
        yawRate = 0f;
        steer = 0f;
        corrT = 1e9f;
        sinceCorrectionS = 1e9f;
        corrReal = false;
        renderLagM = 0.0;
        smoothLen = 14f;
        cornerDeg = 0f;
        aheadOk = false;
        chainN = 0;
    }

    boolean hasPosition() {
        return hasPos && !Float.isNaN(heading);
    }

    double xm() { return outXm; }
    double ym() { return outYm; }
    float headingDeg() { return heading; }
    boolean onRoad() { return edge != null; }

    /** Yaw rate of the drawn car, deg/s, clockwise positive. */
    float yawRateDegS() { return yawRate; }
    /** Steering angle of the front wheels in radians (rotation about +Y: positive = left), exaggerated a little to be seen. */
    float steerRad() { return steer; }
    /** Sideways acceleration, m/s2, positive when turning right (the body leans left, outwards). */
    float lateralAccel() { return (float) Math.toRadians(yawRate) * speed; }
    /** Forward acceleration, m/s2, smoothed. */
    float longitudinalAccel() { return accel; }
    /** Seconds since the drawn car was last moved onto another road or place (a correction), large when never. */
    float secondsSinceCorrection() { return sinceCorrectionS; }

    /**
     * True when it is not safe to show anything anchored to roads (arrow walls): off the roads, a correction
     * still blending, or GPS pointing at another road than the one the car is drawn on.
     */
    /** Debug: bit 0 off road, 1 candidate, 2 misses>=2, 3 correction recent, 4 blending, 5 lag, 6 candidateCount>=2, 7 misses==1. */
    int uncertainBits() {
        return (edge == null ? 1 : 0)
                | (candidate != null ? 2 : 0)
                | (misses >= 2 ? 4 : 0)
                | (sinceCorrectionS < 1.2f ? 8 : 0)
                | (corrReal && corrT < CORRECT_S + 0.3f ? 16 : 0)
                | (renderLagM > 2.0 ? 32 : 0)
                | (candidate != null && candidateCount >= 2 ? 64 : 0)
                | (misses == 1 ? 128 : 0);
    }

    boolean hardUncertain() {
        return edge == null || misses >= 2 || (candidate != null && candidateCount >= 2)
                || sinceCorrectionS < 1.2f || (corrReal && corrT < CORRECT_S + 0.3f);
    }

    boolean uncertain() {
        return edge == null || candidate != null || misses > 0 || sinceCorrectionS < 1.2f || corrReal && corrT < CORRECT_S + 0.3f || renderLagM > 2.0;
    }

    /**
     * The way ahead as local points every {@link #AHEAD_STEP_M} (index 0 is the car), from the drawn car along the road
     * (following the navigation's turn when it is near). Valid after {@link #step}; in the open it is straight on.
     */
    float[] ahead() { return ahead; }

    /** Mercator x/y to the local metres {@link #ahead()} uses. */
    double localE(double xm) { return (xm - ox) * cosLat; }
    double localN(double ym) { return (ym - oy) * cosLat; }

    /** Where {@code dist} metres ahead lies, relative to the heading in degrees (right positive), from {@link #ahead()}. */
    float aheadRelativeBearing(float dist) {
        if (Float.isNaN(heading)) return 0f;
        float fi = Math.max(0f, Math.min(dist / AHEAD_STEP_M, AHEAD_N - 1.001f));
        int i = (int) fi;
        float t = fi - i;
        float px = ahead[i * 2] + t * (ahead[i * 2 + 2] - ahead[i * 2]), py = ahead[i * 2 + 1] + t * (ahead[i * 2 + 3] - ahead[i * 2 + 1]);
        float dx = px - ahead[0], dy = py - ahead[1];
        if (dx * dx + dy * dy < 0.25f) return 0f;
        return RoadGraph.angleDiff(heading, RoadGraph.bearing(dx, dy));
    }

    /**
     * Metres from web-mercator point (xm, ym) to the road the car is on and about to follow (the rest of its edge
     * and the edges after it for {@code reach} metres, following the navigation's turn, and the edge it came from
     * is not included), or 999 when the car is not on a road.
     */
    float distanceToPathAhead(double xm, double ym, float reach) {
        if (edge == null || graph == null) return 999f;
        float x = (float) ((xm - ox) * cosLat), y = (float) ((ym - oy) * cosLat);
        float best = polyDist(edge.xy, x, y); // the whole edge: the wall starts a little before the car at times
        RoadGraph.Edge e = edge;
        float walked = edge.lengthM - s;
        for (int guard = 0; guard < 48 && walked < reach; guard++) {
            e = nextEdge(e, intentTravelled + walked, false);
            if (e == null) break;
            best = Math.min(best, polyDist(e.xy, x, y));
            walked += e.lengthM;
        }
        // the edge(s) behind (the junction just passed)
        if (s < 30f) {
            for (RoadGraph.Edge in : edge.from.in) best = Math.min(best, polyDist(in.xy, x, y));
        }
        if (prevEdge != null && s < 35f) {
            best = Math.min(best, polyDist(prevEdge.xy, x, y));
            if (prevPrevEdge != null && s + prevEdge.lengthM < 35f) {
                best = Math.min(best, polyDist(prevPrevEdge.xy, x, y));
            }
        }
        return best;
    }

    /** Still easing towards where it should be (so the screen must keep drawing). */
    boolean busy() {
        return speed > 0.05f || Math.abs(offE) + Math.abs(offN) > 0.01 || Math.abs(pendingAlong) > 0.01f
                || Math.abs(pendXm) + Math.abs(pendYm) > 1e-8 || Math.abs(yawRate) > 0.2f || Math.abs(steer) > 0.002f
                || Math.abs(accel) > 0.05f;
    }

    private static float polyDist(float[] xy, float x, float y) {
        float best = 999f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
            float l2 = vx * vx + vy * vy;
            if (l2 < 1e-6f) continue;
            float t = Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / l2));
            best = Math.min(best, (float) Math.hypot(x - ax - t * vx, y - ay - t * vy));
        }
        return best;
    }

    /** Debug: metres from the drawn car to the nearest road of any kind or direction, 99 if none within 40 m. */
    float distanceToRoad() {
        if (graph == null || !hasPos) return 99f;
        double x = (outXm - ox) * cosLat, y = (outYm - oy) * cosLat;
        near.clear();
        graph.nearEdges((float) x, (float) y, 40f, near);
        double best = 99.0;
        for (RoadGraph.Edge e : near) {
            for (int i = 0; i + 3 < e.xy.length; i += 2) {
                double ax = e.xy[i], ay = e.xy[i + 1], vx = e.xy[i + 2] - ax, vy = e.xy[i + 3] - ay;
                double l2 = vx * vx + vy * vy;
                if (l2 < 1e-6) continue;
                double t = Math.max(0, Math.min(1, ((x - ax) * vx + (y - ay) * vy) / l2));
                best = Math.min(best, Math.hypot(x - ax - t * vx, y - ay - t * vy));
            }
        }
        return (float) best;
    }
    RoadGraph graph() { return graph; }
    RoadGraph.Edge edge() { return edge; }
    float speed() { return speed; }

    /** A new graph (the map was rebuilt around a new origin). The car keeps where it is and finds its road again. */
    void setGraph(RoadGraph g, double originXm, double originYm, double cosLat) {
        RoadGraph oldGraph = this.graph;
        double oldOx = this.ox, oldOy = this.oy, oldCos = this.cosLat;
        RoadGraph.Edge oldEdge = this.edge;
        RoadGraph.Edge oldPrevEdge = this.prevEdge;
        RoadGraph.Edge oldPrevPrevEdge = this.prevPrevEdge;
        RoadGraph.Edge oldLockEdge = this.lockEdge;
        float oldS = this.s;
        RoadGraph.Edge oldPred = predictedExitEdge;
        RoadGraph.Edge oldPend = pendingTurnEdge;
        List<RoadGraph.Edge> oldRoute = navRoute.isEmpty() ? null : new ArrayList<>(navRoute);
        this.graph = g;
        this.ox = originXm;
        this.oy = originYm;
        this.cosLat = cosLat;
        candidate = null;
        candidateCount = 0;
        misses = 0;
        divergeCount = 0;
        missedExitEdge = null;
        if (oldGraph != null && oldGraph != g) {
            if (explicitPredictedExit) {
                predictedExitEdge = remapEdge(g, oldOx, oldOy, oldCos, oldPred);
                predictedTurnNode = predictedExitEdge != null ? predictedExitEdge.from : null;
                if (predictedExitEdge == null) explicitPredictedExit = false;
            }
            pendingTurnEdge = remapEdge(g, oldOx, oldOy, oldCos, oldPend);
            pendingTurnNode = pendingTurnEdge != null ? pendingTurnEdge.from : null;
            if (pendingTurnEdge == null) pendingTurnRemM = 0f;
            if (oldRoute != null) {
                navRoute.clear();
                for (RoadGraph.Edge re : oldRoute) {
                    RoadGraph.Edge mapped = remapEdge(g, oldOx, oldOy, oldCos, re);
                    if (mapped != null) navRoute.add(mapped);
                }
            }
        }
        if (hasPos && oldEdge != null && oldGraph != null && oldGraph != g) {
            RoadGraph.pointAt(oldEdge.xy, oldS, pt);
            double roadXm = oldOx + pt[0] / oldCos, roadYm = oldOy + pt[1] / oldCos;
            float rx = (float) ((roadXm - ox) * cosLat), ry = (float) ((roadYm - oy) * cosLat);
            RoadGraph.Edge mapped = remapEdge(g, oldOx, oldOy, oldCos, oldEdge);
            if (mapped == null) {
                mapped = remapEdgeAt(g, oldEdge, roadBearing(oldEdge, oldS), rx, ry);
            }
            if (mapped != null) {
                if (polyDist(mapped.xy, rx, ry) <= 3.5f) {
                    double curE = (outXm - ox) * cosLat, curN = (outYm - oy) * cosLat;
                    this.edge = mapped;
                    this.s = Math.max(0f, Math.min(projectAlong(mapped.xy, rx, ry), mapped.lengthM));
                    this.prevEdge = remapEdge(g, oldOx, oldOy, oldCos, oldPrevEdge);
                    this.prevPrevEdge = remapEdge(g, oldOx, oldOy, oldCos, oldPrevPrevEdge);
                    this.lockEdge = oldLockEdge == oldEdge ? mapped : remapEdge(g, oldOx, oldOy, oldCos, oldLockEdge);
                    RoadGraph.pointAt(mapped.xy, this.s, pt);
                    buildAhead(pt[0], pt[1]);
                    double sx = pt[0], sy = pt[1];
                    if (aheadOk) {
                        float wWant = Math.max(7f, Math.min(speed, 14f));
                        float wLen = Math.min(wWant, Math.min(smoothLen, cornerWindow(wWant)));
                        integrateSmooth(0f, wLen, smoothPos, null);
                        sx = smoothPos[0];
                        sy = smoothPos[1];
                    }
                    this.offE = curE - sx;
                    this.offN = curN - sy;
                    this.freeXm = outXm;
                    this.freeYm = outYm;
                    return;
                }
            }
        }
        if (hasPos) goFree();
        if (hasPos && !Float.isNaN(heading)) {
            double e = (freeXm - ox) * cosLat, n = (freeYm - oy) * cosLat;
            Hit hit = find(e, n, heading, 12f, null, activeNavExit());
            if (hit != null) enter(hit.edge, hit.along);
        }
    }

    /** Tells CarTrack the exact outgoing edge navigation expects at the upcoming junction (or null to clear). */
    void setPredictedExit(RoadGraph.Edge exit) {
        setPredictedExit(exit, exit != null ? exit.from : null);
    }

    /** Tells CarTrack the predicted navigation exit edge and its junction node (or null to clear). */
    void setPredictedExit(RoadGraph.Edge exit, RoadGraph.Node turnNode) {
        if (exit != null && exit == missedExitEdge) return;
        if (exit == null) {
            explicitPredictedExit = false;
            predictedExitEdge = null;
            predictedTurnNode = null;
            missedExitEdge = null;
            divergeCount = 0;
            return;
        }
        if (exit != predictedExitEdge) divergeCount = 0;
        explicitPredictedExit = true;
        predictedExitEdge = exit;
        predictedTurnNode = turnNode != null ? turnNode : exit.from;
        missedExitEdge = null;
    }

    /** Hands CarTrack the matched navigation route chain ahead (copies list; null/empty clears). */
    void setNavRoute(List<RoadGraph.Edge> route) {
        navRoute.clear();
        if (route != null) {
            for (RoadGraph.Edge e : route) {
                if (e != null) navRoute.add(e);
            }
        }
        divergeCount = 0;
        missedExitEdge = null;
    }

    /** Sets both the predicted exit edge and the matched navigation route chain. */
    void setNavHint(RoadGraph.Edge exit, List<RoadGraph.Edge> route) {
        setNavRoute(route);
        setPredictedExit(exit, exit != null ? exit.from : null);
    }

    /**
     * The navigation's next turn: {@code side} -1 left, +1 right (0 none), {@code metres} away now. When the car
     * comes to a junction at about that distance, it takes that way instead of waiting for GPS to say so.
     */
    void setIntent(int side, float metres) {
        if (side == 0) {
            if (edge != null && intentSide != 0) {
                float rem = intentDist - intentTravelled;
                if (rem >= -8f && rem <= 22f) {
                    RoadGraph.Edge imminent = findIntentExitAhead(edge, s, intentSide, rem);
                    if (imminent != null && imminent != missedExitEdge) {
                        pendingTurnEdge = imminent;
                        pendingTurnNode = imminent.from;
                        pendingTurnRemM = Math.max(8f, Math.min(24f, distToNodeAlongApproach(edge, s, imminent.from) + 8f));
                    }
                }
            }
            intentSide = 0;
            intentDist = 0f;
            intentTravelled = 0f;
            return;
        }
        if (side == lastConsumedSide && lockEdge != null && lockEdge == edge && lockTravel < 10f
                && metres < 8f && (s < edge.lengthM - 6f || (lockTravel < 8f && metres <= 4f))) {
            return;
        }
        pendingTurnEdge = null;
        pendingTurnNode = null;
        pendingTurnRemM = 0f;
        if (side != intentSide || Math.abs((intentDist - intentTravelled) - metres) > 15f) {
            divergeCount = 0;
            missedExitEdge = null;
        }
        intentSide = side;
        intentDist = metres;
        intentTravelled = 0f;
    }

    /** A GPS fix. {@code speedMps} < 0: the fix has no speed. Applied on the next {@link #step}. */
    void onFix(double xm, double ym, float headingDeg, boolean headingOk, float accuracyM, float speedMps, long fixMs) {
        fixXm = xm;
        fixYm = ym;
        fixHeading = headingDeg;
        fixHeadingOk = headingOk && !Float.isNaN(headingDeg);
        fixAccuracy = accuracyM > 0f ? accuracyM : 15f;
        fixSpeed = speedMps;
        this.fixMs = fixMs;
        fixPending = true;
        if (!hasPos) {
            freeXm = xm;
            freeYm = ym;
            outXm = xm;
            outYm = ym;
            speed = speedMps >= MIN_HEADING_MPS ? speedMps : 0f;
            hasPos = true;
        }
        if (Float.isNaN(heading) && fixHeadingOk) {
            heading = freeHeading = fixHeading;
        }
    }

    /** Advance by {@code dt} seconds; {@code speedMps} is how fast the car is going now (0 when not driving forwards). */
    void step(long nowMs, float dt, float speedMps) {
        if (!hasPos) return;
        double priorXm = outXm, priorYm = outYm;
        dt = Math.max(0f, Math.min(dt, 0.25f));
        speed += (Math.max(0f, speedMps) - speed) * (1f - (float) Math.exp(-dt / SPEED_TAU));
        if (speed < 0.05f && speedMps <= 0f) speed = 0f;
        if (dt > 0f) {
            float a = (speed - lastSpeed) / dt;
            accel += (a - accel) * (1f - (float) Math.exp(-dt / 0.35f));
            lastSpeed = speed;
        }
        sinceCorrectionS += dt;
        corrT += dt;
        if (fixPending) {
            fixPending = false;
            processFix(nowMs);
        }
        float adv = speed > 0.3f ? speed * dt : 0f;

        if (edge != null) {
            float c = 0f;
            if (adv > 0f) {
                c = pendingAlong * (1f - (float) Math.exp(-dt / ALONG_TAU));
                pendingAlong -= c;
            } else if (speed <= 0f) {
                pendingAlong = 0f;
            }
            // Build the road chain at the current position first so window sizing and arc pacing use a single,
            // fixed smoothing width without 1-frame lag or overshoot when entering/exiting tight hairpins.
            RoadGraph.pointAt(edge.xy, s, pt);
            buildAhead(pt[0], pt[1]);
            float wWant = Math.max(7f, Math.min(speed, 14f));
            float limitW = cornerWindow(wWant);
            if (limitW < smoothLen) smoothLen = Math.max(limitW, smoothLen - 24f * dt);
            else smoothLen = Math.min(limitW, smoothLen + 6f * dt);
            float wLen = Math.min(wWant, smoothLen);

            float pace = 1f;
            if (adv > 0.005f) {
                integrateSmooth(0f, wLen, smoothTmp0, null);
                integrateSmooth(adv, wLen, smoothTmp1, null);
                double moved = Math.hypot(smoothTmp1[0] - smoothTmp0[0], smoothTmp1[1] - smoothTmp0[1]);
                pace = Math.max(0.75f, Math.min(4.5f, (float) (adv / Math.max(1e-4, moved))));
                if (pace > 1.05f) {
                    integrateSmooth(adv * pace, wLen, smoothTmp2, null);
                    double moved2 = Math.hypot(smoothTmp2[0] - smoothTmp0[0], smoothTmp2[1] - smoothTmp0[1]);
                    if (moved2 > 1e-4) pace = Math.max(0.75f, Math.min(4.5f, (float) (pace * adv / moved2)));
                }
            }
            s += adv * pace + c;
            intentTravelled += adv + c;
            if (pendingTurnEdge != null) {
                pendingTurnRemM -= adv + c;
                if (pendingTurnRemM <= 0f) {
                    pendingTurnEdge = null;
                    pendingTurnNode = null;
                    pendingTurnRemM = 0f;
                }
            }
            int guard = 0;
            while (s > edge.lengthM && guard++ < 8) {
                RoadGraph.Edge next = next(edge);
                if (next == null) {
                    s = edge.lengthM;
                    pendingAlong = 0f;
                    break;
                }
                s -= edge.lengthM;
                prevPrevEdge = prevEdge;
                prevEdge = edge;
                edge = next;
                sinceNodeM = 0f;
                if (intentUsed) {
                    lockEdge = next;
                    lockVerified = (explicitPredictedExit && next == predictedExitEdge) || isNavRouteEdge(next);
                    lockTravel = 0f;
                    intentUsed = false;
                } else if (lockEdge == prevEdge && lockTravel < 35f) {
                    if (NavMatcher.continuation(prevEdge.to, prevEdge) == next
                            && Math.abs(RoadGraph.angleDiff(prevEdge.endBearingDeg, next.startBearingDeg)) < 18f
                            && !prevEdge.name.isEmpty() && prevEdge.name.equals(next.name)) {
                        lockEdge = next;
                    } else {
                        lockEdge = null;
                        lockVerified = false;
                    }
                }
                if (explicitPredictedExit && predictedExitEdge != null
                        && prevEdge == predictedExitEdge && edge != predictedExitEdge) {
                    explicitPredictedExit = false;
                    predictedExitEdge = null;
                    predictedTurnNode = null;
                }
            }
            sinceNodeM += adv;
            lockTravel += adv;
            if (s < 0f) s = 0f;
            RoadGraph.pointAt(edge.xy, s, pt);
            // a correction (new road, new map) is blended with a smoothstep: no teleport, no sudden speed
            double w = corrT >= corrDur ? 0.0 : 1.0 - smooth(corrT / corrDur);
            offE = corrE * w;
            offN = corrN * w;
            buildAhead(pt[0], pt[1]);
            // The car does not run into the corner of the map's polyline and spin: it follows an exact C1-smooth
            // Hann-convolved corner fillet along prevEdge -> edge -> nextEdge, and points along its tangent.
            float target = !Float.isNaN(heading) ? heading : roadBearing(edge, s);
            double sx = pt[0], sy = pt[1];
            if (aheadOk) {
                integrateSmooth(0f, wLen, smoothPos, smoothTan);
                sx = smoothPos[0];
                sy = smoothPos[1];
                float tanOff = speed > 0.5f ? Math.min(1.4f, speed * 0.14f) : 0f;
                if (tanOff > 0.05f) {
                    integrateSmooth(tanOff, wLen, null, smoothTan);
                }
                if (smoothTan[0] * smoothTan[0] + smoothTan[1] * smoothTan[1] > 1e-4) {
                    target = RoadGraph.bearing((float) smoothTan[0], (float) smoothTan[1]);
                } else if (tanOff > 0.05f) {
                    target = roadBearing(edge, Math.min(edge.lengthM, s + tanOff));
                }
            }
            double e = sx + offE, n = sy + offN;
            outXm = ox + e / cosLat;
            outYm = oy + n / cosLat;
            freeXm = outXm;
            freeYm = outYm;
            followHeading(target, dt);
            freeHeading = heading;
        } else {
            if (!Float.isNaN(freeHeading) && adv > 0f) {
                double rad = Math.toRadians(freeHeading);
                freeXm += Math.sin(rad) * adv / cosLat;
                freeYm += Math.cos(rad) * adv / cosLat;
            }
            if (adv > 0f) {
                double k = 1.0 - Math.exp(-dt / ALONG_TAU);
                double cx = pendXm * k, cy = pendYm * k;
                pendXm -= cx;
                pendYm -= cy;
                freeXm += cx;
                freeYm += cy;
            } else if (speed <= 0f) {
                pendXm = pendYm = 0.0;
            }
            outXm = freeXm;
            outYm = freeYm;
            if (!Float.isNaN(freeHeading)) followHeading(freeHeading, dt);
            aheadOk = false;
            if (!Float.isNaN(heading)) {
                double rad = Math.toRadians(heading);
                for (int i = 0; i < AHEAD_N; i++) {
                    ahead[i * 2] = (float) ((freeXm - ox) * cosLat + Math.sin(rad) * i * AHEAD_STEP_M);
                    ahead[i * 2 + 1] = (float) ((freeYm - oy) * cosLat + Math.cos(rad) * i * AHEAD_STEP_M);
                }
                aheadOk = true;
            }
        }
        // Limit visible displacement during a graph re-snap or correction; keep the gate closed if the
        // rendered car has not caught up with its tracked road position yet. A true teleport (> 150 m,
        // e.g. starting a test drive in another city or jumping to the next turn) snaps immediately.
        double de=(outXm-priorXm)*cosLat, dn=(outYm-priorYm)*cosLat, displacement=Math.hypot(de,dn);
        if (displacement > 150.0) {
            renderLagM = 0.0;
        } else {
            double limit=Math.max(.02, Math.max(0f,speedMps)*dt*1.65 + .01);
            renderLagM=Math.max(0,displacement-limit);
            if (displacement>limit && dt>0f) {
                double fraction=limit/displacement;
                outXm=priorXm+(outXm-priorXm)*fraction;
                outYm=priorYm+(outYm-priorYm)*fraction;
                freeXm=outXm; freeYm=outYm;
            }
        }
        updateSteer(dt);
    }

    private float smoothLen = 14f; // the half-length of the smoothing window in use, metres

    private final double[] smoothAccum = new double[4]; // px, py, tx, ty

    private static double edgeActualLength(RoadGraph.Edge e) {
        float[] xy = e.xy;
        double sum = 0.0;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            sum += Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
        }
        return sum > 0.0 ? sum : e.lengthM;
    }

    private static void addHannSegment(double xA, double yA, double ux, double uy, double u0, double c0, double c1,
                                       double centerOff, double w, double[] accum) {
        double inv2w = 0.5 / w;
        double k = Math.PI / w;
        double invK = w / Math.PI;
        double invK2 = invK * invK;
        double x0 = xA + ux * (c0 - u0), y0 = yA + uy * (c0 - u0);
        double x1 = xA + ux * (c1 - u0), y1 = yA + uy * (c1 - u0);
        double a = c0 - centerOff, b = c1 - centerOff;
        double sinA = Math.sin(k * a), sinB = Math.sin(k * b);
        double m0 = ((b + invK * sinB) - (a + invK * sinA)) * inv2w;
        double m1 = ((0.5 * b * b + invK * b * sinB + invK2 * Math.cos(k * b))
                - (0.5 * a * a + invK * a * sinA + invK2 * Math.cos(k * a))) * inv2w;
        double um = 0.5 * (a + b);
        accum[0] += 0.5 * (x0 + x1) * m0 + ux * (m1 - um * m0);
        accum[1] += 0.5 * (y0 + y1) * m0 + uy * (m1 - um * m0);
        accum[2] += ux * m0;
        accum[3] += uy * m0;
    }

    /**
     * Exact analytical convolution of the road polyline with the C1-smooth Hann kernel
     * {@code W(u) = (1 + cos(pi*u/w)) / (2w)} over {@code [centerOff - wLen, centerOff + wLen]}.
     * Uses bit-exact edge chaining and local origin {@code (refX, refY)} to prevent floating-point step kinks.
     */
    private void integrateSmooth(float centerOff, float wLen, double[] posOut, double[] tanOut) {
        double w = Math.max(0.5, wLen);
        double uLo = centerOff - w, uHi = centerOff + w;
        double refX = edge.from.x, refY = edge.from.y;
        smoothAccum[0] = smoothAccum[1] = smoothAccum[2] = smoothAccum[3] = 0.0;

        double edgeBaseU = -(double) s;
        double prevBaseU = prevEdge != null ? edgeBaseU - edgeActualLength(prevEdge) : edgeBaseU;
        double prevPrevBaseU = (prevEdge != null && prevPrevEdge != null)
                ? prevBaseU - edgeActualLength(prevPrevEdge) : prevBaseU;

        RoadGraph.Edge first = edge;
        double firstBase = edgeBaseU;
        if (prevEdge != null) {
            first = prevEdge;
            firstBase = prevBaseU;
            if (prevPrevEdge != null) {
                first = prevPrevEdge;
                firstBase = prevPrevBaseU;
            }
        }
        if (uLo < firstBase) {
            firstSegmentDir(first, smoothTmp2);
            addHannSegment(first.xy[0] - refX, first.xy[1] - refY, smoothTmp2[0], smoothTmp2[1], firstBase,
                    uLo, Math.min(uHi, firstBase), centerOff, w, smoothAccum);
        }

        double curBaseU = firstBase;
        double endX = first.xy[0] - refX, endY = first.xy[1] - refY;
        for (int pass = 0; pass < 2 + chainN; pass++) {
            RoadGraph.Edge e;
            if (pass == 0) {
                if (prevEdge == null || prevPrevEdge == null) continue;
                e = prevPrevEdge;
            } else if (pass == 1) {
                if (prevEdge == null) continue;
                e = prevEdge;
            } else {
                e = chain[pass - 2];
            }
            if (curBaseU >= uHi) break;
            float[] xy = e.xy;
            double accU = curBaseU;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                double ax = xy[i] - refX, ay = xy[i + 1] - refY;
                double bx = xy[i + 2] - refX, by = xy[i + 3] - refY;
                double seg = Math.hypot(bx - ax, by - ay);
                if (seg < 1e-5) continue;
                double segU0 = accU, segU1 = accU + seg;
                accU = segU1;
                if (segU1 <= uLo) continue;
                if (segU0 >= uHi) break;
                double c0 = Math.max(uLo, segU0), c1 = Math.min(uHi, segU1);
                if (c1 > c0) {
                    addHannSegment(ax, ay, (bx - ax) / seg, (by - ay) / seg, segU0, c0, c1, centerOff, w, smoothAccum);
                }
            }
            curBaseU = accU;
            endX = xy[xy.length - 2] - refX;
            endY = xy[xy.length - 1] - refY;
        }
        if (curBaseU < uHi) {
            double a = Math.max(uLo, curBaseU) - centerOff, b = uHi - centerOff;
            double inv2w = 0.5 / w, invK = w / Math.PI, k = Math.PI / w;
            double m0 = ((b + invK * Math.sin(k * b)) - (a + invK * Math.sin(k * a))) * inv2w;
            smoothAccum[0] += endX * m0;
            smoothAccum[1] += endY * m0;
        }
        if (posOut != null) {
            posOut[0] = refX + smoothAccum[0];
            posOut[1] = refY + smoothAccum[1];
        }
        if (tanOut != null) {
            tanOut[0] = smoothAccum[2];
            tanOut[1] = smoothAccum[3];
        }
    }

    /**
     * Scans behind and ahead of the car to detect bends/junction corners early so {@link #smoothLen} settles
     * before a sharp corner enters the smoothing window and stays steady through the entire fillet.
     */
    private float cornerWindow(float want) {
        final float step = 1.5f;
        final int kMin = -5; // -7.5 m behind (covers full fillet exit)
        final int kMax = Math.max(14, Math.round((want + 10f) / step)); // >= 21 m ahead (settles before entry)
        float worst = 0f;
        float prevX = 0f, prevY = 0f;
        float prevB1 = Float.NaN, prevB2 = Float.NaN;
        for (int k = kMin; k <= kMax; k++) {
            pointAlong(k * step, pt2);
            if (k > kMin) {
                float dx = pt2[0] - prevX, dy = pt2[1] - prevY;
                if (dx * dx + dy * dy > 1e-4f) {
                    float b = RoadGraph.bearing(dx, dy);
                    if (!Float.isNaN(prevB1)) {
                        worst = Math.max(worst, Math.abs(RoadGraph.angleDiff(prevB1, b)));
                    }
                    if (!Float.isNaN(prevB2)) {
                        // 2-step chord comparison is phase-invariant when a vertex lands between samples
                        worst = Math.max(worst, Math.abs(RoadGraph.angleDiff(prevB2, b)));
                    }
                    prevB2 = prevB1;
                    prevB1 = b;
                }
            }
            prevX = pt2[0];
            prevY = pt2[1];
        }
        cornerDeg = worst;
        if (worst <= 15f) return want;
        float t = Math.min(1f, (worst - 15f) / 75f);
        float blend = t * t * (3f - 2f * t);
        float h = Math.max(0f, Math.min(1f, (worst - 90f) / 60f));
        float cornerW = CORNER_FILLET_90_M + (CORNER_FILLET_HAIRPIN_M - CORNER_FILLET_90_M) * h;
        return Math.min(want, want + (cornerW - want) * blend);
    }

    private static double smooth(double t) {
        t = Math.max(0.0, Math.min(1.0, t));
        return t * t * (3.0 - 2.0 * t);
    }

    /**
     * Heading follows {@code target} like a car does: the yaw rate is limited by the sideways acceleration the car can
     * take at this speed (so a bend taken fast is understeered a little, a slow hairpin is quick), and the rate is
     * smoothed and jerk-limited, so the car eases into a turn and flares cleanly out of it without snapping or overshooting.
     */
    private void followHeading(float target, float dt) {
        if (Float.isNaN(heading)) {
            heading = target;
            yawRate = 0f;
            return;
        }
        float err = RoadGraph.angleDiff(heading, target);
        if (Math.abs(err) > 165f && Math.abs(yawRate) > 15f && err * yawRate < 0f) {
            err = Math.copySign(Math.abs(err), yawRate);
        }
        boolean hairpin = cornerDeg > 105f || Math.abs(err) > 65f;
        float physRate = (float) Math.toDegrees(A_LAT_MAX / Math.max(speed, 2.5f));
        float rBoost = Math.max(0f, Math.min(1f, (speed - 5.2f) / 1.5f));
        float effRadius = hairpin ? 2.1f : (5.0f - 1.5f * rBoost);
        float geomRate = (float) Math.toDegrees(speed / effRadius);
        float cap = hairpin ? MAX_YAW_RATE_HAIRPIN : MAX_YAW_RATE_NORMAL;
        float maxRate = Math.min(cap, Math.max(physRate, geomRate));
        float want = Math.max(-maxRate, Math.min(err / YAW_P_S, maxRate));
        // Smooth continuous braking envelope (no bang-bang stopAngle switching) so yawRate flares cleanly to 0.
        float remErr = err * yawRate > 0f ? Math.max(0f, Math.abs(err) - 0.5f * Math.abs(yawRate) * dt) : Math.abs(err);
        float brakeLimit = (float) Math.sqrt(2f * 0.85f * YAW_ACCEL_MAX * remErr);
        if (Math.abs(want) > brakeLimit) {
            want = Math.copySign(brakeLimit, err);
        }
        if (speed < 0.3f) want = 0f; // standing still the car does not turn on the spot
        float nextRate = yawRate + (want - yawRate) * (1f - (float) Math.exp(-dt / YAW_RATE_TAU));
        float maxStep = YAW_ACCEL_MAX * dt;
        if (dt > 0f && Math.abs(nextRate - yawRate) > maxStep) {
            nextRate = yawRate + Math.copySign(maxStep, nextRate - yawRate);
        }
        yawRate = nextRate;
        heading = ((heading + yawRate * dt) % 360f + 360f) % 360f;
        float after = RoadGraph.angleDiff(heading, target);
        if (err * after < 0f && Math.abs(after) < 1.5f && Math.abs(yawRate) < 12f) { // do not run past it
            heading = target;
        }
    }

    private void updateSteer(float dt) {
        float v = Math.max(speed, 1.5f);
        float raw = (float) -Math.atan(WHEELBASE_M * Math.toRadians(yawRate) / v) * 1.7f; // right turn: negative
        raw = Math.max(-0.6f, Math.min(raw, 0.6f));
        steer += (raw - steer) * (1f - (float) Math.exp(-dt / 0.12f));
        if (speed < 0.3f) steer *= 0.9f;
    }

    /** The way ahead along the road the car is on (and where it goes next), every AHEAD_STEP_M. */
    private void buildAhead(float cx, float cy) {
        ahead[0] = cx;
        ahead[1] = cy;
        RoadGraph.Edge e = edge;
        float at = s;
        float walked = 0f;
        chainN = 1;
        chain[0] = edge;
        chainStart[0] = -s;
        for (int i = 1; i < AHEAD_N; i++) {
            float need = AHEAD_STEP_M;
            while (e != null && at + need > e.lengthM) {
                need -= e.lengthM - at;
                walked += e.lengthM - at;
                e = nextEdge(e, intentTravelled + walked, false);
                at = 0f;
                if (e != null && chainN < chain.length) {
                    chain[chainN] = e;
                    chainStart[chainN] = walked;
                    chainN++;
                }
            }
            if (e == null) { // the road ends: stay at its end
                ahead[i * 2] = ahead[i * 2 - 2];
                ahead[i * 2 + 1] = ahead[i * 2 - 1];
                continue;
            }
            at += need;
            walked += need;
            RoadGraph.pointAt(e.xy, at, pt2);
            ahead[i * 2] = pt2[0];
            ahead[i * 2 + 1] = pt2[1];
        }
        aheadOk = true;
    }

    /** The point {@code off} metres along the road from the car: ahead if positive, behind if negative. */
    private void pointAlong(float off, float[] out) {
        if (off >= 0f) pointAheadOf(off, out);
        else pointBehind(-off, out);
    }

    /** The point {@code dist} metres ahead along the roads ahead, exactly (not between the coarse samples of {@link #ahead}). */
    private void pointAheadOf(float dist, float[] out) {
        for (int k = chainN - 1; k >= 0; k--) {
            if (dist >= chainStart[k] || k == 0) {
                RoadGraph.Edge e = chain[k];
                RoadGraph.pointAt(e.xy, Math.min(e.lengthM, Math.max(0f, dist - chainStart[k])), out);
                return;
            }
        }
    }

    /** The point {@code dist} metres behind the car along the road it came by (straight on beyond what is known). */
    private void pointBehind(float dist, float[] out) {
        if (dist <= s) {
            RoadGraph.pointAt(edge.xy, s - dist, out);
            return;
        }
        float rem = dist - s;
        if (prevEdge != null && rem <= prevEdge.lengthM) {
            RoadGraph.pointAt(prevEdge.xy, prevEdge.lengthM - rem, out);
            return;
        }
        if (prevEdge != null && prevPrevEdge != null) {
            float rem2 = rem - prevEdge.lengthM;
            if (rem2 <= prevPrevEdge.lengthM) {
                RoadGraph.pointAt(prevPrevEdge.xy, prevPrevEdge.lengthM - rem2, out);
                return;
            }
            extrapolateBackward(prevPrevEdge, rem2 - prevPrevEdge.lengthM, out);
            return;
        }
        RoadGraph.Edge e = prevEdge != null ? prevEdge : edge;
        float beyond = prevEdge != null ? rem - prevEdge.lengthM : rem;
        extrapolateBackward(e, beyond, out);
    }

    private static void firstSegmentDir(RoadGraph.Edge e, double[] dirOut) {
        float dx = 0f, dy = 0f;
        for (int i = 0; i + 3 < e.xy.length; i += 2) {
            dx = e.xy[i + 2] - e.xy[i];
            dy = e.xy[i + 3] - e.xy[i + 1];
            if (dx * dx + dy * dy > 1e-4f) break;
        }
        double len = Math.hypot(dx, dy);
        if (len > 1e-3) {
            dirOut[0] = dx / len;
            dirOut[1] = dy / len;
        } else {
            double b = Math.toRadians(e.startBearingDeg);
            dirOut[0] = Math.sin(b);
            dirOut[1] = Math.cos(b);
        }
    }

    private void extrapolateBackward(RoadGraph.Edge e, float beyond, float[] out) {
        RoadGraph.pointAt(e.xy, 0f, out);
        firstSegmentDir(e, smoothTmp2);
        out[0] -= (float) (smoothTmp2[0] * beyond);
        out[1] -= (float) (smoothTmp2[1] * beyond);
    }

    // ---------------------------------------------------------------------------------------------------------------

    private void processFix(long nowMs) {
        double lx = (fixXm - ox) * cosLat, ly = (fixYm - oy) * cosLat;
        float age = Math.max(0f, Math.min((nowMs - fixMs) / 1000f, 3f));
        float v = fixSpeed >= 0f ? fixSpeed : speed;
        float topV = Math.max(v, speed);
        boolean headingTrusted = fixHeadingOk && topV >= MIN_HEADING_MPS;
        boolean moving = topV >= MIN_HEADING_MPS || (topV >= MIN_POS_FIX_MPS && fixAccuracy <= 12f);
        if (headingTrusted) {
            freeHeading = fixHeading;
        }
        if (!moving) return; // standing still GPS only wanders: the car stays where it is
        if (edge != null && fixAccuracy > 25f) return; // ignore severe multipath spikes while already road-locked
        if (edge != null && speed < 0.3f && v < MIN_HEADING_MPS) return; // stopped on a road: ignore low-speed GPS creep
        float h = headingTrusted ? fixHeading : heading;
        if (Float.isNaN(h)) return;

        RoadGraph.Edge navExit = activeNavExit();
        float radius = Math.max(12f, Math.min(30f, 8f + 1.5f * fixAccuracy));
        Hit hit = graph == null ? null : find(lx, ly, h, radius, edge, navExit);
        if (hit == null) {
            if (edge != null && navExit != null && (edge == navExit || isApproachingNavTurn(edge, s, navExit))
                    && polyDist(navExit.xy, (float) lx, (float) ly) <= 16f) {
                misses = 0;
                return;
            }
            misses++;
            if (edge != null && misses >= 3) goFree();
            if (edge == null) {
                // in the open: follow GPS, ahead by what the fix's age has cost
                double rad = Math.toRadians(h);
                double ex = fixXm + Math.sin(rad) * v * age / cosLat, ey = fixYm + Math.cos(rad) * v * age / cosLat;
                double dx = ex - freeXm - pendXm, dy = ey - freeYm - pendYm;
                if (Math.hypot(dx, dy) * cosLat > 60.0) { // lost it: jump, eased
                    pendXm += dx;
                    pendYm += dy;
                } else {
                    pendXm += 0.2 * dx;
                    pendYm += 0.2 * dy;
                }
            }
            return;
        }
        misses = 0;
        float along = Math.min(hit.edge.lengthM, hit.along + v * age);
        if (hit.edge == edge) {
            divergeCount = 0;
            float err = along - (s + pendingAlong);
            if (Math.abs(err) > MAX_CORRECTION_M) {
                enter(edge, along); // far off: take it; the visual offset hides the jump
            } else {
                pendingAlong += 0.15f * err;
            }
            candidate = null;
            candidateCount = 0;
            return;
        }
        boolean navExitReady = navExit != null && hit.edge == navExit
                && (edge.to == hit.edge.from
                    || (Math.hypot(lx - hit.edge.from.x, ly - hit.edge.from.y) <= 18f && edge.lengthM - s <= 20f));
        if (edge != null && (navExitReady
                || isExpectedNextOnNavRoute(edge, hit.edge)
                || (edge.to == hit.edge.from && edge.lengthM - s <= 16f && hit.along <= 18f
                    && hit.edge == nextEdge(edge, intentTravelled + Math.max(0f, edge.lengthM - s), false)))) {
            divergeCount = 0;
            if (edge.to == hit.edge.from && edge.lengthM - s <= 16f && hit.along <= 18f) {
                float err = (edge.lengthM + along) - (s + pendingAlong);
                pendingAlong += 0.15f * Math.max(-8f, Math.min(8f, err));
                candidate = null;
                candidateCount = 0;
                return;
            }
            enter(hit.edge, along);
            candidate = null;
            candidateCount = 0;
            return;
        }
        if (edge != null && isProtectedByNav(edge, s, navExit)) {
            if (!hasClearlyDiverged((float) lx, (float) ly, h, hit.edge, hit.along, navExit)) {
                divergeCount = 0;
                candidate = null;
                candidateCount = 0;
                if (navExit != null && edge == navExit) {
                    float proj = projectAlong(edge.xy, (float) lx, (float) ly);
                    float err = Math.min(edge.lengthM, proj + v * age) - (s + pendingAlong);
                    pendingAlong += 0.15f * Math.max(-10f, Math.min(10f, err));
                }
                return;
            }
            if (hit.edge == candidate) candidateCount++;
            else {
                candidate = hit.edge;
                candidateCount = 1;
            }
            divergeCount++;
            if (divergeCount < 2 || candidateCount < 2) {
                return;
            }
            enter(hit.edge, along);
            retireMissedNav(navExit);
            candidate = null;
            candidateCount = 0;
            divergeCount = 0;
            return;
        }
        divergeCount = 0;
        // GPS says another road. Distinguish true forward turns, recent junction sibling corrections,
        // and disconnected parallel roads so free-drive never jumps across medians/frontage roads on GPS drift.
        int needed;
        if (edge == null) {
            needed = 1;
        } else {
            float dStay = polyDist(edge.xy, (float) lx, (float) ly);
            float projStay = projectAlong(edge.xy, (float) lx, (float) ly);
            float stayB = roadBearing(edge, projStay);
            float hStay = Math.abs(RoadGraph.angleDiff(h, stayB));
            float dHit = polyDist(hit.edge.xy, (float) lx, (float) ly);
            float hitB = roadBearing(hit.edge, hit.along);
            float hHit = Math.abs(RoadGraph.angleDiff(h, hitB));

            boolean fwdDirect = edge.to == hit.edge.from && hit.edge != edge.reverse;
            boolean fwdShort = !fwdDirect && isForwardReachable(edge, hit.edge);
            // Only treat a shared-origin edge as a turn-sibling right after the junction and at a real turn angle;
            // parallel frontage/service roads sharing an upstream node are treated as parallel roads, not 1-fix turns.
            boolean sibling = edge.from == hit.edge.from && hit.edge != edge.reverse
                    && sinceNodeM < 35f
                    && Math.abs(RoadGraph.angleDiff(edge.startBearingDeg, hit.edge.startBearingDeg)) >= 25f;
            boolean reverseFlip = hit.edge == edge.reverse;
            boolean isParallelUnconn = !fwdDirect && !fwdShort && !sibling && !reverseFlip
                    && Math.abs(RoadGraph.angleDiff(stayB, hitB)) < 35f;

            if (!fwdDirect && !fwdShort && !sibling) {
                // While crawling without a trusted heading, never jump sideways onto an unconnected road.
                if (!headingTrusted && topV < MIN_HEADING_MPS) {
                    candidate = null;
                    candidateCount = 0;
                    return;
                }
                // Current road is still comfortably inside the GPS error circle and heading aligns with it:
                // ignore parallel-road GPS drift completely and stay smoothly on the current road.
                if (isParallelUnconn && dStay <= Math.max(8.5f, 1.25f * fixAccuracy) && hStay <= 22f
                        && (dStay - dHit) < 6.0f) {
                    float err = Math.min(edge.lengthM, projStay + v * age) - (s + pendingAlong);
                    if (Math.abs(err) <= MAX_CORRECTION_M) pendingAlong += 0.15f * err;
                    candidate = null;
                    candidateCount = 0;
                    return;
                }
            }

            if (reverseFlip) {
                needed = (headingTrusted && hHit < 35f) ? 2 : 3;
            } else if (fwdDirect) {
                float turnAng = Math.abs(RoadGraph.angleDiff(edge.endBearingDeg, hit.edge.startBearingDeg));
                boolean prematureTurn = turnAng >= 25f
                        && ((edge.lengthM - s > 10f && hStay < 18f && hHit > 25f)
                            || (hStay + 12f < hHit && hStay < 20f && hHit > 22f));
                needed = prematureTurn ? 2 : 1;
            } else if (fwdShort) {
                needed = (hHit < 30f && hStay > 30f) ? 1 : 2;
            } else if (sibling) {
                boolean laggingBack = false;
                if (sinceNodeM < 35f && prevEdge != null) {
                    boolean leavingRoundabout = edge.roundabout && !hit.edge.roundabout
                            && hit.edge != prevEdge && hit.edge != prevEdge.reverse;
                    if (!leavingRoundabout) {
                        float fromPrev = Math.abs(RoadGraph.angleDiff(prevEdge.endBearingDeg, hit.edge.startBearingDeg));
                        float fromEdge = Math.abs(RoadGraph.angleDiff(edge.startBearingDeg, hit.edge.startBearingDeg));
                        laggingBack = hit.edge == prevEdge || hit.edge == prevEdge.reverse
                                || fromPrev < 45f || fromEdge < 35f;
                    }
                }
                boolean stayBetterAligned = hStay + 10f < hHit && dStay < Math.max(7f, fixAccuracy);
                needed = (laggingBack || stayBetterAligned) ? 2 : 1;
            } else if (isParallelUnconn && dStay <= Math.max(9.5f, 1.35f * fixAccuracy) && hStay <= 30f) {
                needed = (hit.edge.roadClass == MvtDecoder.CLS_SERVICE && edge.roadClass != MvtDecoder.CLS_SERVICE) ? 5 : 4;
            } else {
                needed = 2;
            }
        }
        boolean sameCandidateChain = hit.edge == candidate
                || (candidate != null && candidate.to == hit.edge.from && candidate.reverse != hit.edge);
        if (sameCandidateChain) {
            candidate = hit.edge;
            candidateCount++;
        } else {
            candidate = hit.edge;
            candidateCount = 1;
        }
        if (candidateCount >= needed) {
            enter(hit.edge, along);
            candidate = null;
            candidateCount = 0;
        }
    }

    private static boolean connected(RoadGraph.Edge a, RoadGraph.Edge b) {
        return a.to == b.from || a.from == b.to || a.from == b.from || a.to == b.to;
    }

    /** True if {@code b} is directly ahead of {@code a} or reachable via one short (<= 25 m) non-reversing connector. */
    private static boolean isForwardReachable(RoadGraph.Edge a, RoadGraph.Edge b) {
        if (a == null || b == null) return false;
        if (a.to == b.from && b != a.reverse) return true;
        for (RoadGraph.Edge mid : a.to.out) {
            if (mid == a.reverse || mid.lengthM > 25f) continue;
            if (mid.to == b.from && b != mid.reverse) return true;
        }
        return false;
    }

    /** Put the car on {@code e} at {@code along}, with the picture blended (not jumped) from where it was. */
    private void enter(RoadGraph.Edge e, float along) {
        double oldE = (outXm - ox) * cosLat, oldN = (outYm - oy) * cosLat;
        boolean had = hasPos;
        RoadGraph.Edge was = edge;
        if (was != e) {
            if (was != null && connected(was, e) && was.to == e.from) {
                prevPrevEdge = prevEdge;
                prevEdge = was;
            } else if (was != null && was.from == e.from && prevEdge != null && prevEdge.to == e.from) {
                // Switched between sibling exits of the same junction: preserve the approach edge behind us.
            } else {
                prevPrevEdge = null;
                prevEdge = null;
            }
        }
        edge = e;
        s = Math.max(0f, Math.min(along, e.lengthM));
        pendingAlong = 0f;
        RoadGraph.pointAt(e.xy, s, pt);
        buildAhead(pt[0], pt[1]);
        double sx = pt[0], sy = pt[1];
        if (aheadOk) {
            float wWant = Math.max(7f, Math.min(speed, 14f));
            float limitW = cornerWindow(wWant);
            smoothLen = Math.min(smoothLen, limitW);
            float wLen = Math.min(wWant, smoothLen);
            integrateSmooth(0f, wLen, smoothPos, null);
            sx = smoothPos[0];
            sy = smoothPos[1];
        }
        float jump = 0f;
        if (had) {
            offE = oldE - sx;
            offN = oldN - sy;
            jump = (float) Math.hypot(offE, offN);
            if (jump > 80f) { offE = offN = 0.0; jump = 0f; }
        } else {
            offE = offN = 0.0;
        }
        corrE = (float) offE;
        corrN = (float) offN;
        corrT = 0f;
        corrDur = CORRECT_S;
        // A real correction: the car was on another road (or beside this one). Not one that only moves it along the road
        // it is already on (the same road, or the next piece of it): GPS lag in a turn does that all the time, and the
        // arrows must not blink out because of it.
        boolean benign = had && (was == e || was != null && was.to == e.from && was.reverse != e);
        if (benign && jump > 0f) {
            float b = (float) Math.toRadians(roadBearing(e, s));
            float lateral = (float) Math.abs(offE * Math.cos(b) - offN * Math.sin(b));
            benign = lateral < 4f;
        }
        corrReal = !benign;
        if (!benign && (jump > 2.5f || (was != null && was != e && !connected(was, e)))) sinceCorrectionS = 0f;
        else if (!benign && was != null && was != e) sinceCorrectionS = 0f;
        outXm = ox + (sx + offE) / cosLat;
        outYm = oy + (sy + offN) / cosLat;
        misses = 0;
        if (explicitPredictedExit && e == predictedExitEdge && lockEdge != e) {
            lockEdge = e;
            lockVerified = true;
            lockTravel = Math.max(0f, s);
        } else if (e == pendingTurnEdge) {
            pendingTurnEdge = null;
            pendingTurnNode = null;
            pendingTurnRemM = 0f;
            lockEdge = e;
            lockVerified = false;
            lockTravel = Math.max(0f, s);
        }
    }

    private void goFree() {
        if (edge == null) return;
        freeXm = outXm;
        freeYm = outYm;
        freeHeading = heading;
        pendXm = pendYm = 0.0;
        prevPrevEdge = prevEdge = lockEdge = null;
        lockVerified = false;
        edge = null;
        offE = offN = 0.0;
        corrE = corrN = 0f;
        corrT = 1e9f;
        pendingAlong = 0f;
        sinceCorrectionS = 0f;
    }

    /** The road after the end of {@code from}, taken now: the navigation's turn is used up when it is made. */
    private RoadGraph.Edge next(RoadGraph.Edge from) {
        return nextEdge(from, intentTravelled, true);
    }

    /**
     * The road after the end of {@code from}: the navigation's turn when the car will be at about that distance by
     * then ({@code travelled} is the metres driven since it was given), else the straightest, in a ring the next
     * piece of the ring. {@code commit} false only looks (for drawing the way ahead).
     */
    private RoadGraph.Edge nextEdge(RoadGraph.Edge from, float travelled, boolean commit) {
        if (!navRoute.isEmpty()) {
            for (int i = 0; i + 1 < navRoute.size(); i++) {
                if (navRoute.get(i) == from) {
                    RoadGraph.Edge next = navRoute.get(i + 1);
                    if (next != null && next.from == from.to && next != missedExitEdge) {
                        if (commit) intentUsed = true;
                        return next;
                    }
                }
            }
        }
        boolean hasVerifiedTurnAhead = explicitPredictedExit && predictedExitEdge != null
                && predictedExitEdge != missedExitEdge;
        if (hasVerifiedTurnAhead) {
            if (predictedExitEdge.from == from.to) {
                if (commit) {
                    intentSide = 0;
                    intentUsed = true;
                }
                return predictedExitEdge;
            }
            for (RoadGraph.Edge out : from.to.out) {
                if (out != from.reverse && out.lengthM <= 35f && out.to == predictedExitEdge.from) {
                    if (commit) intentUsed = true;
                    return out;
                }
            }
        }
        if (pendingTurnEdge != null && pendingTurnEdge != missedExitEdge
                && pendingTurnEdge.from == from.to && pendingTurnEdge != from.reverse) {
            RoadGraph.Edge pick = pendingTurnEdge;
            if (commit) {
                pendingTurnEdge = null;
                pendingTurnNode = null;
                pendingTurnRemM = 0f;
                intentUsed = true;
            }
            return pick;
        }
        // Never let raw unverified intentSide turn at an earlier junction when NavMatcher already locked a turn further ahead.
        if (!hasVerifiedTurnAhead && intentSide != 0 && Math.abs(intentDist - travelled) < 22f) {
            RoadGraph.Edge pick = pickIntentTurn(from, intentSide);
            if (pick != null && pick != missedExitEdge) {
                boolean deferToAhead = false;
                float rem = intentDist - travelled;
                if (rem > 4f) {
                    RoadGraph.Edge cur = from;
                    float aheadDist = 0f;
                    for (int hop = 0; hop < 4 && aheadDist < 60f; hop++) {
                        RoadGraph.Edge cont = NavMatcher.continuation(cur.to, cur);
                        if (cont == null || cont == NavMatcher.AMBIGUOUS) break;
                        aheadDist += cont.lengthM;
                        if (aheadDist > rem + 22f) break;
                        if (Math.abs(rem - aheadDist) + 4f < Math.abs(rem)
                                && pickIntentTurn(cont, intentSide) != null) {
                            deferToAhead = true;
                            break;
                        }
                        cur = cont;
                    }
                }
                if (!deferToAhead) {
                    if (commit) {
                        lastConsumedSide = intentSide;
                        intentSide = 0;
                        intentUsed = true;
                    }
                    return pick;
                }
            }
        }
        RoadGraph.Edge n = NavMatcher.continuation(from.to, from);
        if (n == NavMatcher.AMBIGUOUS || n == null) {
            float best = Float.MAX_VALUE;
            n = null;
            for (RoadGraph.Edge out : from.to.out) {
                if (out == from.reverse || out.suspectWrongWay) continue;
                float score = Math.abs(RoadGraph.angleDiff(from.endBearingDeg, out.startBearingDeg));
                if (!from.name.isEmpty() && from.name.equals(out.name)) score -= 12f;
                if (out.roadClass >= from.roadClass) score -= 5f;
                if (out.roadClass == MvtDecoder.CLS_SERVICE && from.roadClass != MvtDecoder.CLS_SERVICE) score += 18f;
                if (out.ramp && !from.ramp) score += 10f;
                if (score < best) {
                    best = score;
                    n = out;
                }
            }
        }
        return n;
    }

    private static RoadGraph.Edge pickIntentTurn(RoadGraph.Edge from, int side) {
        if (side == 0 || from == null) return null;
        RoadGraph.Edge bestNonService = null, bestAny = null;
        float bestNonServiceAngle = Float.MAX_VALUE, bestAnyAngle = Float.MAX_VALUE;
        int choices = 0;
        for (RoadGraph.Edge out : from.to.out) {
            if (out == from.reverse || out.suspectWrongWay || out.roundabout) continue;
            choices++;
            float d = RoadGraph.angleDiff(from.endBearingDeg, out.startBearingDeg) * side; // positive: that way
            if (d >= 18f && d <= 172f) {
                if (d < bestAnyAngle) {
                    bestAnyAngle = d;
                    bestAny = out;
                }
                if (out.roadClass != MvtDecoder.CLS_SERVICE && d < bestNonServiceAngle) {
                    bestNonServiceAngle = d;
                    bestNonService = out;
                }
            }
        }
        if (choices < 2) return null;
        if (bestNonService != null) return bestNonService;
        // Avoid hijacking an unverified intentSide turn onto an unnamed driveway/service road from a real road.
        if (from.roadClass > MvtDecoder.CLS_SERVICE && bestAny != null
                && bestAny.roadClass == MvtDecoder.CLS_SERVICE && bestAny.name.isEmpty()) {
            return null;
        }
        return bestAny;
    }

    private RoadGraph.Edge findIntentExitAhead(RoadGraph.Edge start, float startS, int side, float rem) {
        if (start == null || side == 0) return null;
        RoadGraph.Edge cur = start;
        RoadGraph.Edge best = null;
        float bestErr = Float.MAX_VALUE;
        float dist = Math.max(0f, start.lengthM - startS);
        for (int hop = 0; hop < 4 && cur != null && dist <= rem + 24f && dist <= 60f; hop++) {
            float err = Math.abs(rem - dist);
            if (err < 22f) {
                RoadGraph.Edge pick = pickIntentTurn(cur, side);
                if (pick != null && err + 4f < bestErr) {
                    best = pick;
                    bestErr = err;
                }
            }
            RoadGraph.Edge cont = NavMatcher.continuation(cur.to, cur);
            if (cont == null || cont == NavMatcher.AMBIGUOUS) break;
            cur = cont;
            dist += cont.lengthM;
        }
        return best;
    }

    private static float distToNodeAlongApproach(RoadGraph.Edge start, float startS, RoadGraph.Node target) {
        if (start == null || target == null) return 0f;
        RoadGraph.Edge cur = start;
        float dist = Math.max(0f, start.lengthM - startS);
        for (int hop = 0; hop < 4 && cur != null; hop++) {
            if (cur.to == target) return dist;
            RoadGraph.Edge cont = NavMatcher.continuation(cur.to, cur);
            if (cont == null || cont == NavMatcher.AMBIGUOUS) break;
            cur = cont;
            dist += cont.lengthM;
        }
        return (float) Math.hypot(target.x - start.to.x, target.y - start.to.y) + Math.max(0f, start.lengthM - startS);
    }

    private RoadGraph.Edge activeNavExit() {
        if (explicitPredictedExit && predictedExitEdge != null && predictedExitEdge != missedExitEdge) {
            return predictedExitEdge;
        }
        if (pendingTurnEdge != null && pendingTurnEdge != missedExitEdge) {
            return pendingTurnEdge;
        }
        if (edge != null && intentSide != 0) {
            float rem = intentDist - intentTravelled;
            if (rem >= -10f && rem <= 30f) {
                RoadGraph.Edge e = findIntentExitAhead(edge, s, intentSide, rem);
                if (e != null && e != missedExitEdge) return e;
            }
        }
        if (edge != null && !navRoute.isEmpty()) {
            for (int i = 0; i + 1 < navRoute.size(); i++) {
                if (navRoute.get(i) == edge) {
                    RoadGraph.Edge next = navRoute.get(i + 1);
                    return next != missedExitEdge ? next : null;
                }
            }
        }
        return null;
    }

    private boolean isNavRouteEdge(RoadGraph.Edge e) {
        if (e == null || navRoute.isEmpty()) return false;
        for (int i = 0; i < navRoute.size(); i++) {
            if (navRoute.get(i) == e) return true;
        }
        return false;
    }

    private RoadGraph.Node navTurnNode(RoadGraph.Edge navExit) {
        if (explicitPredictedExit && navExit == predictedExitEdge && predictedTurnNode != null) {
            return predictedTurnNode;
        }
        if (pendingTurnEdge != null && navExit == pendingTurnEdge && pendingTurnNode != null) {
            return pendingTurnNode;
        }
        return navExit != null ? navExit.from : null;
    }

    private boolean isApproachingNavTurn(RoadGraph.Edge cur, float curS, RoadGraph.Edge navExit) {
        if (cur == null || navExit == null) return false;
        RoadGraph.Node tn = navTurnNode(navExit);
        if (cur.to == navExit.from || (tn != null && cur.to == tn)) {
            return cur.lengthM - curS <= 22f;
        }
        if (cur.lengthM - curS <= 22f) {
            for (RoadGraph.Edge out : cur.to.out) {
                if (out != cur.reverse && out.lengthM <= 35f && (out.to == navExit.from || out.to == tn)) {
                    return (cur.lengthM - curS) + out.lengthM <= 35f;
                }
            }
        }
        return false;
    }

    private boolean isProtectedByNav(RoadGraph.Edge cur, float curS, RoadGraph.Edge navExit) {
        if (cur == null) return false;
        if (navExit != null && (cur == navExit || isApproachingNavTurn(cur, curS, navExit))) return true;
        if (lockEdge == cur && lockTravel < 35f) return true;
        return isNavRouteEdge(cur);
    }

    private boolean isExpectedNextOnNavRoute(RoadGraph.Edge cur, RoadGraph.Edge cand) {
        if (cur == null || cand == null) return false;
        if (!navRoute.isEmpty()) {
            for (int i = 0; i + 1 < navRoute.size(); i++) {
                if (navRoute.get(i) == cur) {
                    RoadGraph.Edge next = navRoute.get(i + 1);
                    if (next == cand) return true;
                    if (i + 2 < navRoute.size() && next != null && next.lengthM <= 35f && navRoute.get(i + 2) == cand) {
                        return true;
                    }
                }
            }
        }
        return cur == predictedExitEdge && cur.to == cand.from && cur.lengthM - s <= 15f
                && cand == nextEdge(cur, intentTravelled, false);
    }

    private boolean hasClearlyDiverged(float lx, float ly, float h, RoadGraph.Edge hitEdge, float hitAlong, RoadGraph.Edge navExit) {
        float dCur = edge != null ? polyDist(edge.xy, lx, ly) : 999f;
        float dNav = navExit != null ? polyDist(navExit.xy, lx, ly) : dCur;
        float dPath = Math.min(dCur, dNav);
        RoadGraph.Node tn = navExit != null ? navTurnNode(navExit) : null;
        float distPastNode = tn != null ? (float) Math.hypot(lx - tn.x, ly - tn.y) : 0f;
        boolean unverifiedLock = lockEdge != null && lockEdge == edge && !lockVerified
                && !explicitPredictedExit && navRoute.isEmpty();
        float dHit = polyDist(hitEdge.xy, lx, ly);
        boolean farOff = dPath > 16f
                || (navExit != null && tn != null && distPastNode > 24f && dNav > 8f && hitEdge != navExit)
                || (unverifiedLock && dCur > 8.5f && dHit <= 5f);
        if (!farOff) return false;

        if (fixHeadingOk) {
            float hitB = roadBearing(hitEdge, hitAlong);
            if (Math.abs(RoadGraph.angleDiff(h, hitB)) > 25f) return false;
            RoadGraph.Edge refEdge = navExit != null ? navExit : edge;
            if (refEdge != null && dPath <= 20f) {
                float refAlong = projectAlong(refEdge.xy, lx, ly);
                float refB = roadBearing(refEdge, refAlong);
                if (Math.abs(RoadGraph.angleDiff(h, refB)) < 20f) return false;
            }
        }
        return true;
    }

    private void retireMissedNav(RoadGraph.Edge navExit) {
        if (navExit != null) missedExitEdge = navExit;
        if (navExit != null && navExit == predictedExitEdge) {
            explicitPredictedExit = false;
            predictedExitEdge = null;
            predictedTurnNode = null;
        }
        if (navExit != null && navExit == pendingTurnEdge) {
            pendingTurnEdge = null;
            pendingTurnNode = null;
            pendingTurnRemM = 0f;
        }
        if (intentSide != 0 && Math.abs(intentDist - intentTravelled) < 25f) {
            intentSide = 0;
        }
        if (lockEdge != null && !isNavRouteEdge(edge)) {
            lockEdge = null;
            lockVerified = false;
            lockTravel = 0f;
        }
        navRoute.clear();
    }

    private static float projectAlong(float[] xy, float x, float y) {
        float acc = 0f, best = Float.MAX_VALUE, bestAlong = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
            float seg = (float) Math.hypot(vx, vy);
            if (seg < 0.05f) continue;
            float t = Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / (seg * seg)));
            float d = (float) Math.hypot(x - (ax + t * vx), y - (ay + t * vy));
            if (d < best) {
                best = d;
                bestAlong = acc + t * seg;
            }
            acc += seg;
        }
        return bestAlong;
    }

    private RoadGraph.Edge remapEdge(RoadGraph newG, double oldOx, double oldOy, double oldCos, RoadGraph.Edge oldEdge) {
        if (newG == null || oldEdge == null) return null;
        double mx = oldOx + 0.5 * (oldEdge.from.x + oldEdge.to.x) / oldCos;
        double my = oldOy + 0.5 * (oldEdge.from.y + oldEdge.to.y) / oldCos;
        float lx = (float) ((mx - ox) * cosLat), ly = (float) ((my - oy) * cosLat);
        near.clear();
        newG.nearEdges(lx, ly, 8f, near);
        RoadGraph.Edge best = null;
        float bestScore = Float.MAX_VALUE;
        for (RoadGraph.Edge cand : near) {
            if (cand.roadClass != oldEdge.roadClass) continue;
            if (!oldEdge.name.isEmpty() && !oldEdge.name.equals(cand.name)) continue;
            float bDiff = Math.abs(RoadGraph.angleDiff(oldEdge.startBearingDeg, cand.startBearingDeg));
            if (bDiff > 18f) continue;
            float cmx = 0.5f * (cand.from.x + cand.to.x), cmy = 0.5f * (cand.from.y + cand.to.y);
            float d = (float) Math.hypot(cmx - lx, cmy - ly);
            float lenDiff = Math.abs(cand.lengthM - oldEdge.lengthM);
            if (d <= 6f && lenDiff <= Math.max(4f, 0.25f * oldEdge.lengthM)) {
                float sc = d + 0.1f * bDiff;
                if (sc < bestScore) {
                    bestScore = sc;
                    best = cand;
                }
            }
        }
        return best;
    }

    /** Fallback edge remap across snapshot rebuilds when tile edges split/merge and change midpoint or length. */
    private RoadGraph.Edge remapEdgeAt(RoadGraph newG, RoadGraph.Edge oldEdge, float oldBearingDeg, float rx, float ry) {
        if (newG == null || oldEdge == null) return null;
        near.clear();
        newG.nearEdges(rx, ry, 6f, near);
        RoadGraph.Edge best = null;
        float bestScore = Float.MAX_VALUE;
        for (RoadGraph.Edge cand : near) {
            if (cand.roadClass != oldEdge.roadClass) continue;
            boolean nameMatch = !oldEdge.name.isEmpty() && oldEdge.name.equals(cand.name);
            boolean nameConflict = !oldEdge.name.isEmpty() && !cand.name.isEmpty() && !nameMatch;
            if (nameConflict) continue;
            float d = polyDist(cand.xy, rx, ry);
            if (d > (nameMatch || oldEdge.name.isEmpty() ? 3.5f : 2.0f)) continue;
            float along = projectAlong(cand.xy, rx, ry);
            float bDiff = Math.abs(RoadGraph.angleDiff(oldBearingDeg, roadBearing(cand, along)));
            if (bDiff > (nameMatch || oldEdge.name.isEmpty() ? 18f : 12f)) continue;
            float sc = d + 0.1f * bDiff - (nameMatch ? 2f : 0f);
            if (sc < bestScore) {
                bestScore = sc;
                best = cand;
            }
        }
        return best;
    }

    /** Bearing of the road at {@code s}, measured over a few metres so that vertices do not make it twitch. */
    private float roadBearing(RoadGraph.Edge e, float at) {
        float a = Math.max(0f, at - 2f), b = Math.min(e.lengthM, at + 4f);
        if (b - a < 1f) return at < e.lengthM / 2f ? e.startBearingDeg : e.endBearingDeg;
        RoadGraph.pointAt(e.xy, a, pt);
        RoadGraph.pointAt(e.xy, b, pt2);
        return RoadGraph.bearing(pt2[0] - pt[0], pt2[1] - pt[1]);
    }


    // ---------------------------------------------------------------------------------------------------------------

    private static final class Hit {
        RoadGraph.Edge edge;
        float along;
    }

    private final List<RoadGraph.Edge> near = new ArrayList<>(32);

    /** The road at (x, y) heading {@code heading}, nearest and most aligned; roads next to {@code stay} and nav exit win ties. */
    private Hit find(double x, double y, float heading, float radius, RoadGraph.Edge stay, RoadGraph.Edge navExit) {
        near.clear();
        graph.nearEdges((float) x, (float) y, radius, near);
        RoadGraph.Edge best = null;
        float bestScore = Float.MAX_VALUE, bestAlong = 0f;
        RoadGraph.Node tn = navExit != null ? navTurnNode(navExit) : null;
        boolean nearTurn = tn != null && Math.hypot(x - tn.x, y - tn.y) <= 25.0;
        for (RoadGraph.Edge e : near) {
            boolean isNav = e == navExit || isNavRouteEdge(e);
            boolean upcomingNav = e != stay && (e == navExit || (stay != null && isExpectedNextOnNavRoute(stay, e)))
                    && (nearTurn || Math.hypot(x - e.from.x, y - e.from.y) <= 25.0);
            boolean relaxedNav = isNav && (nearTurn || stay == e);
            float maxH = upcomingNav ? 145f : (relaxedNav ? 115f : (isNav ? 70f : 45f));
            float hWeight = relaxedNav || upcomingNav ? 0.08f : 0.25f;
            float[] xy = e.xy;
            float acc = 0f, edgeBest = Float.MAX_VALUE, edgeAlong = 0f, edgeDist = Float.MAX_VALUE, edgeH = 180f;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                float ax = xy[i], ay = xy[i + 1], vx = xy[i + 2] - ax, vy = xy[i + 3] - ay;
                float seg = (float) Math.hypot(vx, vy);
                if (seg < 0.05f) continue;
                float t = Math.max(0f, Math.min(1f, (float) (((x - ax) * vx + (y - ay) * vy) / (seg * seg))));
                float d = (float) Math.hypot(x - (ax + t * vx), y - (ay + t * vy));
                if (d <= radius) {
                    float h = Math.abs(RoadGraph.angleDiff(heading, RoadGraph.bearing(vx, vy)));
                    if (h <= maxH) {
                        float svcPen = e.roadClass == MvtDecoder.CLS_SERVICE
                                ? (stay != null && stay.roadClass != MvtDecoder.CLS_SERVICE && !isNav ? 6f : 4f) : 0f;
                        float score = d + hWeight * h + svcPen
                                + (e.suspectWrongWay ? 12f : 0f);
                        if (score < edgeBest) {
                            edgeBest = score;
                            edgeAlong = acc + t * seg;
                            edgeDist = d;
                            edgeH = h;
                        }
                    }
                }
                acc += seg;
            }
            if (edgeBest == Float.MAX_VALUE) continue;
            if (stay != null) {
                boolean freeDrive = navExit == null && navRoute.isEmpty();
                if (e == stay) {
                    edgeBest -= 6.5f;
                } else if (stay.to == e.from && e != stay.reverse) {
                    RoadGraph.Edge cont = NavMatcher.continuation(stay.to, stay);
                    if (e == cont) {
                        edgeBest -= 4.5f;
                    } else if (stay.lengthM - s <= 10f && edgeH <= 30f) {
                        edgeBest -= 1.5f;
                    }
                } else if (stay.from == e.from && sinceNodeM < 30f && e != stay.reverse
                        && Math.abs(RoadGraph.angleDiff(stay.startBearingDeg, e.startBearingDeg)) >= 25f) {
                    edgeBest -= 1.5f;
                } else if (!isNav && isForwardReachable(stay, e) && stay.lengthM - s <= 25f) {
                    edgeBest -= 2.5f;
                } else if (!isNav && !isForwardReachable(stay, e) && e != stay.reverse) {
                    if (freeDrive) edgeBest += 2.5f;
                    if (e.roadClass < stay.roadClass) {
                        edgeBest += Math.min(6f, 2f * (stay.roadClass - e.roadClass));
                    }
                }
            }
            if (isNav && edgeDist <= 14f) edgeBest -= 4f;
            if (edgeBest < bestScore) {
                bestScore = edgeBest;
                best = e;
                bestAlong = edgeAlong;
            }
        }
        if (best == null) return null;
        Hit h = new Hit();
        h.edge = best;
        h.along = bestAlong;
        return h;
    }
}
