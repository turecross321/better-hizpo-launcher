package dev.hizpo.launcher;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The drawn car through very sharp turns (90 degree corners, a hairpin, a U-turn through a connector street): it has
 * to stay on the road (no cutting through the corner), never jump or stall, and turn at a rate and a jerk a car can.
 */
public class SharpTurnTest {
    private static final double ORIGIN = 1_000_000.0;

    private static RoadGraph.Line street(String name, float... xy) {
        return new RoadGraph.Line(xy, MvtDecoder.CLS_MINOR, false, false, false, false, name, "");
    }

    private static RoadGraph graph(RoadGraph.Line... lines) {
        List<RoadGraph.Line> l = new ArrayList<>();
        for (RoadGraph.Line x : lines) l.add(x);
        return RoadGraph.build(l);
    }

    private static double dist(RoadGraph g, double x, double y) {
        double best = 1e9;
        for (RoadGraph.Edge e : g.edges) {
            for (int i = 0; i + 3 < e.xy.length; i += 2) {
                double ax = e.xy[i], ay = e.xy[i + 1], vx = e.xy[i + 2] - ax, vy = e.xy[i + 3] - ay, l2 = vx * vx + vy * vy;
                if (l2 < 1e-6) continue;
                double t = Math.max(0, Math.min(1, ((x - ax) * vx + (y - ay) * vy) / l2));
                best = Math.min(best, Math.hypot(x - ax - t * vx, y - ay - t * vy));
            }
        }
        return best;
    }

    static final class Result {
        double maxOff, minRatio = 9, maxRatio, maxYawRate, maxYawJerk, maxHeadingJump, maxStepM;
        int hiddenWall;
        float minAt;
        String summary;
    }

    /** Drives {@code route} at RouteSim's curvature-limited speeds with 1 Hz noisy GPS; {@code turns} are the navigation's turns. */
    private static Result drive(RoadGraph g, float[] route, float vmax, long seed, int[] sides, float[] atM) {
        RouteSim sim = RouteSim.ofPolyline(route, seed).planSpeeds(vmax, 8f);
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        Random rnd = new Random(seed);
        Result r = new Result();
        float d = 0f, prevHeading = Float.NaN, prevRate = 0f;
        double prevX = Double.NaN, prevY = Double.NaN;
        long now = 10_000;
        int frame = 0;
        int intent = 0;
        float stepDt = 1f / 60f;
        track.setIntent(sides[0], atM[0]);
        float sinceIntent = 0f;
        while (d < sim.lengthM - 2f && frame < 60 * 120) {
            float v = sim.speedAt(d);
            d += v * stepDt;
            sinceIntent += v * stepDt;
            now += 16;
            if (frame % 60 == 0) {
                RouteSim.Fix f = sim.fixAt(Math.max(0f, d - v * 0.15f), v);
                track.onFix(ORIGIN + f.x, ORIGIN + f.y, f.bearing, true, f.accuracy, f.speed, now - 150);
            }
            // the next navigation turn is given once the last one is behind us
            if (intent + 1 < sides.length && d > atM[intent] + 12f) {
                intent++;
                track.setIntent(sides[intent], atM[intent] - d);
            }
            track.step(now, stepDt, v);
            frame++;
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            if (frame > 300) {
                r.maxOff = Math.max(r.maxOff, dist(g, x, y));
                if (!Double.isNaN(prevX) && v > 1f && d < sim.lengthM - 12f) {
                    double step = Math.hypot(x - prevX, y - prevY), ratio = step / (v * stepDt);
                    if (ratio < r.minRatio) { r.minRatio = ratio; r.minAt = d; }
                    r.minRatio = Math.min(r.minRatio, ratio);
                    r.maxRatio = Math.max(r.maxRatio, ratio);
                    r.maxStepM = Math.max(r.maxStepM, step);
                }
                float h = track.headingDeg();
                if (!Float.isNaN(prevHeading)) r.maxHeadingJump = Math.max(r.maxHeadingJump, Math.abs(RoadGraph.angleDiff(prevHeading, h)));
                float rate = track.yawRateDegS();
                r.maxYawRate = Math.max(r.maxYawRate, Math.abs(rate));
                r.maxYawJerk = Math.max(r.maxYawJerk, Math.abs(rate - prevRate) / stepDt);
                prevRate = rate;
            }
            prevHeading = track.headingDeg();
            prevX = x;
            prevY = y;
        }
        r.summary = String.format(java.util.Locale.US, "off %.2f m, step ratio %.2f..%.2f, max step %.2f m, yaw %.0f deg/s, jerk %.0f, heading jump/frame %.1f, min ratio at %.0f m of %.0f",
                r.maxOff, r.minRatio, r.maxRatio, r.maxStepM, r.maxYawRate, r.maxYawJerk, r.maxHeadingJump, r.minAt, sim.lengthM);
        return r;
    }

    /** North on A, then east at y=300 (a sharp 90 degree corner, no fillet), then north again at x=200. */
    private static RoadGraph corners() {
        return graph(street("A", 0, -100, 0, 300), street("B", 0, 300, 200, 300), street("C", 200, 300, 200, 700));
    }

    /** North on A, U-turn through a 12 m connector at y=300, south on B (x=12). */
    private static RoadGraph uturn() {
        return graph(street("A", 0, -100, 0, 300), street("Link", 0, 300, 12, 300), street("B", 12, 300, 12, -100));
    }

    /** North, then back at a 150 degree turn onto a road leaving at a very tight angle. */
    private static RoadGraph hairpin() {
        return graph(street("A", 0, -100, 0, 300), street("Back", 0, 300, 70, 120), street("More", 70, 120, 200, -200));
    }

    private static void check(String name, Result r, double maxOff) {
        System.out.println("SHARP " + name + ": " + r.summary);
        assertTrue(name + ": cut the corner / left the road by " + r.maxOff + " m", r.maxOff < maxOff);
        assertTrue(name + ": jumped or stalled, step ratio " + r.minRatio + ".." + r.maxRatio, r.minRatio > 0.65 && r.maxRatio < 1.35);
        assertTrue(name + ": heading jumped " + r.maxHeadingJump + " deg in one frame", r.maxHeadingJump < 3f);
        assertTrue(name + ": yaw rate " + r.maxYawRate, r.maxYawRate <= 160f);
        assertTrue(name + ": yaw jerk " + r.maxYawJerk, r.maxYawJerk < 650f);
    }

    @Test public void ninetyDegreeCorners() {
        check("90 degree corners", drive(corners(), new float[]{0, -100, 0, 300, 200, 300, 200, 700}, 14f, 3, new int[]{1, -1}, new float[]{400f, 600f}), 1.1);
    }

    @Test public void uTurnThroughAConnector() {
        check("u-turn", drive(uturn(), new float[]{0, -100, 0, 300, 12, 300, 12, -100}, 14f, 4, new int[]{1, 1}, new float[]{400f, 412f}), 1.1);
    }

    @Test public void tightHairpin() {
        check("hairpin", drive(hairpin(), new float[]{0, -100, 0, 300, 70, 120, 200, -200}, 14f, 5, new int[]{1}, new float[]{400f}), 0.9);
    }
}
