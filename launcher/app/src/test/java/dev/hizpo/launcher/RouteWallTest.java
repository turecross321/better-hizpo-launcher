package dev.hizpo.launcher;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import org.junit.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Drives planned routes over real tiles (MVT_DIR with 14_x_y.pbf; START=lat,lon,bearing) and checks every arrow wall the
 * matcher draws against the route the car really takes: a wall that lies off the route is a misleading arrow.
 */
public class RouteWallTest {
    @Test public void wallsLieOnTheRouteTheCarTakes() throws Exception {
        String dir = System.getenv("MVT_DIR"), start = System.getenv("START");
        assumeNotNull(dir, start);
        String[] sp = start.split(",");
        double lat = Double.parseDouble(sp[0]), lon = Double.parseDouble(sp[1]);
        float bearing = Float.parseFloat(sp[2]);
        String turns = System.getenv("TURNS") == null ? "" : System.getenv("TURNS");
        double ox = MvtDecoder.lonToXm(lon), oy = MvtDecoder.latToYm(lat), cos = Math.cos(Math.toRadians(lat));
        int cx = MvtDecoder.lonToTileX(lon, MvtDecoder.ZOOM), cy = MvtDecoder.latToTileY(lat, MvtDecoder.ZOOM);
        List<RoadGraph.Line> lines = new ArrayList<>();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                java.io.File f = new java.io.File(dir, "14_" + (cx + dx) + "_" + (cy + dy) + ".pbf");
                if (!f.exists()) continue;
                MvtDecoder.DecodedTile t = MvtDecoder.decode(Files.readAllBytes(f.toPath()), MvtDecoder.ZOOM, cx + dx, cy + dy);
                double offX = (t.centerXm - ox) * cos, offY = (t.centerYm - oy) * cos;
                for (MvtDecoder.RoadWay r : t.roads) {
                    float[] p = new float[r.xy.length];
                    for (int i = 0; i < p.length; i += 2) {
                        p[i] = (float) (r.xy[i] * cos + offX);
                        p[i + 1] = (float) (r.xy[i + 1] * cos + offY);
                    }
                    lines.add(new RoadGraph.Line(p, r.roadClass, r.oneway, r.ramp, r.bridge, r.tunnel, r.name, r.ref));
                }
            }
        }
        NavMatcher.DEBUG = System.getenv("TRACE") != null;
        RoadGraph g = RoadGraph.build(lines);
        RouteSim sim = RouteSim.planBest(g, 0, 0, bearing, turns, 1500f, 1);
        assumeNotNull(sim);
        System.out.println("ROUTE " + Math.round(sim.lengthM) + " m along " + sim.summary);
        if (System.getenv("TRACE") != null) System.out.println("TRAIL" + sim.trail);
        int bad = 0, drawn = 0, refused = 0, blockers = 0;
        List<String> wallsOnly = new ArrayList<>();
        float[] pt = new float[2];
        float prevAt = -100f;
        for (RouteSim.Maneuver m : sim.maneuvers) {
            final float previous = prevAt;
            prevAt = m.atM;
            NavMatcher matcher = new NavMatcher();
            int shown = 0, wrong = 0;
            String firstWrong = "";
            for (float d = Math.max(0f, m.atM - 300f); d < m.atM - 4f; d += 1f) {
                float speed = 13.9f;
                RouteSim.Fix f = sim.fixAt(d, speed);
                int meters = Math.max(0, Math.round((m.atM - d) / 10f) * 10);
                NavMatcher.Input in = new NavMatcher.Input();
                in.graph = g;
                in.originXm = ox;
                in.originYm = oy;
                in.cosLat = cos;
                in.carXm = ox + f.truthX / cos;
                in.carYm = oy + f.truthY / cos;
                in.headingDeg = f.truthBearing;
                in.accuracyM = 4f;
                in.speedMps = speed;
                in.nowMs = 100_000L;
                in.fixMs = in.headingMs = in.navMs = in.nowMs - 100;
                in.nav = new NavFeed.NavInfo(true, m.road, meters + " m", meters, m.side, m.event, m.number, 0, null);
                NavMatcher.GuidanceWall w = matcher.match(in);
                if (System.getenv("TRACE") != null && Math.abs(m.atM - Float.parseFloat(System.getenv("TRACE"))) < 1f && (int) (m.atM - d) % 20 == 0)
                    System.out.println("TRACE " + (int) (m.atM - d) + " m: " + (w == null ? "-" : w.what) + " | " + matcher.debugInfo + " | " + matcher.reason);
                List<float[]> blk = matcher.blockers(in, w);
                if (d > previous + 5f) blockers += checkBlockers(sim, blk, m.atM - d, wallsOnly); // earlier, navigation would name the earlier maneuver
                if (w == null) continue;
                shown++;
                double worst = 0;
                for (int i = 0; i + 1 < w.xy.length; i += 2) {
                    double best = 1e9;
                    for (int k = 0; k + 3 < sim.route.length; k += 2) {
                        float ax = sim.route[k], ay = sim.route[k + 1], vx = sim.route[k + 2] - ax, vy = sim.route[k + 3] - ay;
                        double l2 = vx * vx + vy * vy;
                        if (l2 < 1e-6) continue;
                        double t = Math.max(0, Math.min(1, ((w.xy[i] - ax) * vx + (w.xy[i + 1] - ay) * vy) / l2));
                        best = Math.min(best, Math.hypot(w.xy[i] - ax - t * vx, w.xy[i + 1] - ay - t * vy));
                    }
                    worst = Math.max(worst, best);
                }
                if (worst > 8.0) {
                    wrong++;
                    if (firstWrong.isEmpty()) firstWrong = String.format(java.util.Locale.US, "at %.0f m before: %s, %.0f m off the route", m.atM - d, w.what, worst);
                }
            }
            drawn += shown;
            bad += wrong;
            System.out.println(String.format(java.util.Locale.US, "TURN at %4.0f m ev%d side %d onto %-16s walls %3d wrong %3d %s [%s]",
                    m.atM, m.event, m.side, m.road, shown, wrong, firstWrong, shown == 0 ? matcher.reason : ""));
        }
        System.out.println("WALLS drawn " + drawn + ", wrong " + bad + ", blockers drawn " + blockers + ", blockers on route " + wallsOnly.size());
        for (String w : wallsOnly) System.out.println("BLOCKER PROBLEM " + w);
        assertTrue("walls off the route: " + bad, bad == 0);
        assertTrue("barriers on the route: " + wallsOnly.size(), wallsOnly.isEmpty());
    }

    /** A barrier must never stand on, or next to, the route the car takes (it would block the road that is needed). Returns how many were drawn. */
    private static int checkBlockers(RouteSim sim, List<float[]> blk, float metresBefore, List<String> problems) {
        for (float[] k : blk) {
            float[] xs = {k[0], (k[0] + k[2]) / 2f, k[2]}, ys = {k[1], (k[1] + k[3]) / 2f, k[3]};
            for (int q = 0; q < 3; q++) {
                double best = 1e9;
                for (int kk = 0; kk + 3 < sim.route.length; kk += 2) {
                    float ax = sim.route[kk], ay = sim.route[kk + 1], vx = sim.route[kk + 2] - ax, vy = sim.route[kk + 3] - ay;
                    double l2 = vx * vx + vy * vy;
                    if (l2 < 1e-6) continue;
                    double t = Math.max(0, Math.min(1, ((xs[q] - ax) * vx + (ys[q] - ay) * vy) / l2));
                    best = Math.min(best, Math.hypot(xs[q] - ax - t * vx, ys[q] - ay - t * vy));
                }
                if (best < 4.0) problems.add(String.format(java.util.Locale.US, "%.1f m from the route, %.0f m before the maneuver", best, metresBefore));
            }
        }
        return blk.size();
    }
}
