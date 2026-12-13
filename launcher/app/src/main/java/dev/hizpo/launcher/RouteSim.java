package dev.hizpo.launcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * A made-up but realistic drive for testing the driving view without a car: a route along the real roads of a
 * {@link RoadGraph}, driven at a steady speed, with what the car would receive on the way: a GPS fix a second
 * (a few metres off, the error drifting rather than jumping, a little late, speed and course noisy) and the
 * navigation's next turn counting down. Ground truth is exact, so a test can say how far the drawn car is from it.
 *
 * <p>Pure Java. Local metres, x east, y north.
 */
final class RouteSim {
    static final class Maneuver {
        final float atM;       // metres from the start of the route
        final int event, side, number;
        final String road;

        Maneuver(float atM, int event, int side, int number, String road) {
            this.atM = atM;
            this.event = event;
            this.side = side;
            this.number = number;
            this.road = road;
        }
    }

    /** One second's input, as the car would get it. */
    static final class Fix {
        double x, y;             // noisy position
        float bearing, speed, accuracy;
        double truthX, truthY;   // where the car really is
        float truthBearing;
    }

    final float[] route;
    final float lengthM;
    final List<Maneuver> maneuvers = new ArrayList<>();
    final String summary;
    String trail = ""; // every edge with the metres at its end (tests)

    private final Random rnd;
    private double nx, ny;
    private final float[] p = new float[2], q = new float[2];

    RouteSim(float[] route, List<Maneuver> maneuvers, long seed, String summary) {
        this.route = route;
        this.lengthM = RoadGraph.length(route);
        this.maneuvers.addAll(maneuvers);
        this.rnd = new Random(seed);
        this.summary = summary;
    }

    /** A drive along a given polyline (tests). */
    static RouteSim ofPolyline(float[] route, long seed) {
        return new RouteSim(route, new ArrayList<>(), seed, "");
    }

    private static final String[] SCRIPTS = {"RSLS", "LSRS", "SSRS", "RRLL", "LLRR", "2RSL", "SRSL", "LSLS", "RSRS", "S2LR", "S"};

    /** {@link #plan} with the given turns, or, when none are given, whichever of a few scripts makes the longest route. */
    static RouteSim planBest(RoadGraph g, float sx, float sy, float heading, String turns, float maxLen, long seed) {
        if (turns != null && !turns.isEmpty()) return plan(g, sx, sy, heading, turns, maxLen, seed);
        RouteSim best = null;
        for (String script : SCRIPTS) {
            RouteSim r = plan(g, sx, sy, heading, script, maxLen, seed);
            if (r == null) continue;
            float score = Math.min(r.lengthM, maxLen) + 40f * r.maneuvers.size();
            float bestScore = best == null ? -1f : Math.min(best.lengthM, maxLen) + 40f * best.maneuvers.size();
            if (score > bestScore) best = r;
        }
        return best;
    }

    /**
     * Plans from (sx, sy) heading {@code heading}: along the road, and at each junction with a choice, the next of
     * {@code turns} ('L', 'R' or 'S' for straight on; digits set the exit of the next roundabout) until the route is
     * {@code maxLen} long. Returns null if there is no road at the start.
     */
    static RouteSim plan(RoadGraph g, float sx, float sy, float heading, String turns, float maxLen, long seed) {
        List<RoadGraph.Edge> near = new ArrayList<>();
        g.nearEdges(sx, sy, 40f, near);
        RoadGraph.Edge start = null;
        float bestScore = Float.MAX_VALUE, startAlong = 0f;
        for (RoadGraph.Edge e : near) {
            for (int i = 0; i + 3 < e.xy.length; i += 2) {
                float ax = e.xy[i], ay = e.xy[i + 1], vx = e.xy[i + 2] - ax, vy = e.xy[i + 3] - ay;
                float seg = (float) Math.hypot(vx, vy);
                if (seg < 0.05f) continue;
                float t = Math.max(0f, Math.min(1f, ((sx - ax) * vx + (sy - ay) * vy) / (seg * seg)));
                float d = (float) Math.hypot(sx - ax - t * vx, sy - ay - t * vy);
                float h = Math.abs(RoadGraph.angleDiff(heading, RoadGraph.bearing(vx, vy)));
                if (h > 45f) continue;
                float score = d + 0.25f * h;
                if (score < bestScore) {
                    bestScore = score;
                    start = e;
                    float acc = 0f;
                    for (int k = 0; k < i; k += 2) acc += (float) Math.hypot(e.xy[k + 2] - e.xy[k], e.xy[k + 3] - e.xy[k + 1]);
                    startAlong = acc + t * seg;
                }
            }
        }
        if (start == null) return null;

        List<Float> pts = new ArrayList<>();
        List<Maneuver> ms = new ArrayList<>();
        StringBuilder names = new StringBuilder(), trail = new StringBuilder();
        float[] first = new float[2];
        float walked = 0f;
        RoadGraph.Edge cur = start;
        float from = startAlong;
        int turnIdx = 0, ringExit = 1;
        boolean onRing = false;
        float ringEnteredAt = 0f;
        int ringExitsSeen = 0, wantedExit = 1;
        String script = turns == null || turns.isEmpty() ? "RSLS" : turns.toUpperCase();
        int guard = 0;
        while (walked < maxLen && guard++ < 400) {
            // the piece of this edge from `from` to its end
            float[] piece = tail(cur.xy, from);
            for (int i = 0; i + 1 < piece.length; i += 2) {
                if (!pts.isEmpty() && Math.abs(pts.get(pts.size() - 2) - piece[i]) < 0.01f
                        && Math.abs(pts.get(pts.size() - 1) - piece[i + 1]) < 0.01f) continue;
                pts.add(piece[i]);
                pts.add(piece[i + 1]);
            }
            walked += RoadGraph.length(piece);
            if (names.indexOf(cur.name) < 0 && !cur.name.isEmpty() && names.length() < 120) names.append(names.length() > 0 ? ", " : "").append(cur.name);
            from = 0f;
            trail.append(' ').append(cur.name.isEmpty() ? "?" : cur.name).append(cur.roundabout ? "(ring)" : "").append('@').append(Math.round(walked));

            RoadGraph.Node node = cur.to;
            List<RoadGraph.Edge> outs = new ArrayList<>();
            for (RoadGraph.Edge o : node.out) if (o != cur.reverse) outs.add(o);
            if (outs.isEmpty()) break;
            RoadGraph.Edge pick = null;
            if (cur.roundabout) {
                // leave at the wanted exit: the ring's next edge is the one that stays on the ring
                RoadGraph.Edge ring = null, exit = null;
                float exitDiff = Float.MAX_VALUE;
                for (RoadGraph.Edge o : outs) {
                    if (o.roundabout) ring = o;
                    else {
                        float d = Math.abs(RoadGraph.angleDiff(cur.endBearingDeg, o.startBearingDeg));
                        if (d < exitDiff) { exitDiff = d; exit = o; }
                    }
                }
                if (exit != null) ringExitsSeen++;
                if (exit != null && ringExitsSeen >= wantedExit) {
                    pick = exit;
                    ms.add(new Maneuver(ringEnteredAt, NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT,
                            RoadGraph.rightHandTraffic ? NavFeed.SIDE_RIGHT : NavFeed.SIDE_LEFT, wantedExit, exit.name));
                } else {
                    pick = ring != null ? ring : outs.get(0);
                }
            } else if (outs.size() >= 2) {
                char c = script.charAt(turnIdx % script.length());
                turnIdx++;
                if (c >= '1' && c <= '9') {
                    ringExit = c - '0';
                    c = script.charAt(turnIdx % script.length());
                    turnIdx++;
                }
                pick = choose(cur, outs, c);
                float diff = RoadGraph.angleDiff(cur.endBearingDeg, pick.startBearingDeg);
                if (pick.roundabout) {
                    onRing = true;
                    ringEnteredAt = walked;
                    ringExitsSeen = 0;
                    wantedExit = ringExit;
                    ringExit = 1;
                } else if (Math.abs(diff) >= 20f) {
                    int ev = Math.abs(diff) < 60f ? NavFeed.TURN_SLIGHT_TURN : Math.abs(diff) < 125f ? NavFeed.TURN_TURN : NavFeed.TURN_SHARP_TURN;
                    ms.add(new Maneuver(walked, ev, diff > 0 ? NavFeed.SIDE_RIGHT : NavFeed.SIDE_LEFT, 0, pick.name));
                }
            } else {
                pick = outs.get(0);
            }
            if (outs.size() >= 2) {
                trail.append(" {");
                for (RoadGraph.Edge o : outs) trail.append(o == pick ? "*" : "").append(o.name.isEmpty() ? "?" : o.name).append(Math.round(RoadGraph.angleDiff(cur.endBearingDeg, o.startBearingDeg))).append(o.roundabout ? "r" : "").append(' ');
                trail.append('}');
            }
            cur = pick;
        }
        if (pts.size() < 4) return null;
        float[] route = new float[pts.size()];
        for (int i = 0; i < route.length; i++) route[i] = pts.get(i);
        RouteSim sim = new RouteSim(route, ms, seed, names.toString());
        sim.trail = trail.toString();
        return sim;
    }

    private static RoadGraph.Edge choose(RoadGraph.Edge from, List<RoadGraph.Edge> outs, char want) {
        RoadGraph.Edge best = null;
        float bestScore = Float.MAX_VALUE;
        for (RoadGraph.Edge o : outs) {
            float d = RoadGraph.angleDiff(from.endBearingDeg, o.startBearingDeg); // positive: right
            float score;
            if (want == 'R') score = d > 15f && d < 150f ? Math.abs(d - 80f) : 1000f + Math.abs(d);
            else if (want == 'L') score = d < -15f && d > -150f ? Math.abs(d + 80f) : 1000f + Math.abs(d);
            else score = Math.abs(d) + (o.roundabout ? 60f : 0f);
            if (score < bestScore) {
                bestScore = score;
                best = o;
            }
        }
        return best;
    }

    private static float[] tail(float[] xy, float from) {
        List<Float> out = new ArrayList<>();
        float acc = 0f;
        boolean started = false;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float seg = (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
            if (!started && acc + seg >= from) {
                float t = seg > 0f ? (from - acc) / seg : 0f;
                out.add(xy[i] + t * (xy[i + 2] - xy[i]));
                out.add(xy[i + 1] + t * (xy[i + 3] - xy[i + 1]));
                started = true;
            }
            if (started) {
                out.add(xy[i + 2]);
                out.add(xy[i + 3]);
            }
            acc += seg;
        }
        if (out.size() < 4) {
            out.clear();
            out.add(xy[xy.length - 2]);
            out.add(xy[xy.length - 1]);
        }
        float[] a = new float[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // How fast the drive goes: as fast as the cruise speed allows on the straights, slower where the road bends

    static final float A_LAT_MPS2 = 2.6f;   // sideways acceleration a calm driver accepts
    static final float A_BRAKE_MPS2 = 2.2f;
    static final float A_ACCEL_MPS2 = 1.5f;
    static final float MIN_SPEED_MPS = 2.8f; // a hairpin is taken at a crawl, not stopped for
    private static final float PROFILE_STEP_M = 2f;
    private static final float CURVE_WINDOW_M = 8f; // curvature is measured over +- this

    private float[] vProfile, tProfile; // speed (m/s) and time (s) at every PROFILE_STEP_M
    private float[] kProfile;           // curvature, rad/m

    /**
     * Plans the speeds for a drive with cruise speed {@code vmax}: the limit at each point is what keeps the sideways
     * acceleration (speed squared times curvature) under {@link #A_LAT_MPS2}, where curvature is the turning of the
     * road over 16 m (a sharp corner at a junction counts as a tight arc); then braking before and accelerating after
     * every slow point at comfortable rates, so there is never full throttle into a hairpin.
     */
    RouteSim planSpeeds(float vmax, float startSpeed) {
        int n = Math.max(2, (int) Math.ceil(lengthM / PROFILE_STEP_M) + 1);
        float[] k = new float[n], v = new float[n];
        for (int i = 0; i < n; i++) {
            float at = Math.min(lengthM, i * PROFILE_STEP_M);
            float a = Math.max(0f, at - CURVE_WINDOW_M), b = Math.min(lengthM, at + CURVE_WINDOW_M);
            float turn = Math.abs(RoadGraph.angleDiff(bearingAt(a, 3f), bearingAt(Math.max(a, b - 3f), 3f)));
            float span = Math.max(b - a, 6f);
            k[i] = (float) Math.toRadians(turn) / span;
            float vl = (float) Math.sqrt(A_LAT_MPS2 / Math.max(k[i], 1e-4f));
            v[i] = Math.max(MIN_SPEED_MPS, Math.min(vmax, vl));
        }
        v[0] = Math.min(v[0], Math.max(MIN_SPEED_MPS, startSpeed));
        for (int i = n - 2; i >= 0; i--) v[i] = Math.min(v[i], (float) Math.sqrt(v[i + 1] * v[i + 1] + 2f * A_BRAKE_MPS2 * PROFILE_STEP_M));
        for (int i = 1; i < n; i++) v[i] = Math.min(v[i], (float) Math.sqrt(v[i - 1] * v[i - 1] + 2f * A_ACCEL_MPS2 * PROFILE_STEP_M));
        float[] t = new float[n];
        for (int i = 1; i < n; i++) t[i] = t[i - 1] + 2f * PROFILE_STEP_M / (v[i] + v[i - 1]);
        kProfile = k;
        vProfile = v;
        tProfile = t;
        return this;
    }

    private float bearingAt(float d, float len) {
        RoadGraph.pointAt(route, Math.max(0f, d - 0.01f), p);
        RoadGraph.pointAt(route, Math.min(lengthM, Math.max(d, 0f) + len), q);
        return RoadGraph.bearing(q[0] - p[0], q[1] - p[1]);
    }

    /** Speed in m/s at distance {@code d} along the route (planSpeeds first). */
    float speedAt(float d) {
        if (vProfile == null) return 10f;
        float f = Math.max(0f, Math.min(d / PROFILE_STEP_M, vProfile.length - 1.001f));
        int i = (int) f;
        return vProfile[i] + (f - i) * (vProfile[i + 1] - vProfile[i]);
    }

    /** Curvature in rad/m at distance {@code d}. */
    float curvatureAt(float d) {
        if (kProfile == null) return 0f;
        return kProfile[Math.max(0, Math.min(Math.round(d / PROFILE_STEP_M), kProfile.length - 1))];
    }

    /** Seconds the whole drive takes. */
    float duration() {
        return tProfile == null ? lengthM / 10f : tProfile[tProfile.length - 1];
    }

    /** How far along the route the car is {@code seconds} after the start. */
    float distanceAt(float seconds) {
        if (tProfile == null) return seconds * 10f;
        int lo = 0, hi = tProfile.length - 1;
        if (seconds >= tProfile[hi]) return lengthM;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (tProfile[mid] <= seconds) lo = mid; else hi = mid;
        }
        float span = tProfile[hi] - tProfile[lo];
        return Math.min(lengthM, (lo + (span > 0f ? (seconds - tProfile[lo]) / span : 0f)) * PROFILE_STEP_M);
    }

    /** What the car receives when it has driven {@code d} metres at {@code speed} m/s. */
    Fix fixAt(float d, float speed) {
        Fix f = new Fix();
        d = Math.min(d, lengthM);
        RoadGraph.pointAt(route, d, p);
        RoadGraph.pointAt(route, Math.min(lengthM, d + 4f), q);
        f.truthX = p[0];
        f.truthY = p[1];
        f.truthBearing = q[0] == p[0] && q[1] == p[1] ? Float.NaN : RoadGraph.bearing(q[0] - p[0], q[1] - p[1]);
        // GPS error wanders: strongly correlated from one second to the next
        nx = 0.8 * nx + 1.6 * rnd.nextGaussian();
        ny = 0.8 * ny + 1.6 * rnd.nextGaussian();
        f.x = p[0] + nx;
        f.y = p[1] + ny;
        f.bearing = (f.truthBearing + (float) (rnd.nextGaussian() * 3.0) + 360f) % 360f;
        f.speed = Math.max(0f, speed + (float) (rnd.nextGaussian() * 0.25));
        f.accuracy = 4f + (float) Math.abs(rnd.nextGaussian() * 1.5);
        return f;
    }

    /** The next maneuver ahead of distance {@code d}, or null. */
    Maneuver next(float d) {
        for (Maneuver m : maneuvers) if (m.atM > d - 5f) return m;
        return null;
    }
}
