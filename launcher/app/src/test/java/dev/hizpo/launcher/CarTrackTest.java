package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** The drawn car must stay on the road, keep a steady speed on screen and take the turn the car really takes. */
public class CarTrackTest {
    private static final double ORIGIN = 1_000_000.0;

    private static RoadGraph.Line street(String name, float... xy) {
        return new RoadGraph.Line(xy, MvtDecoder.CLS_MINOR, false, false, false, false, name, "");
    }

    private static RoadGraph graph(RoadGraph.Line... lines) {
        List<RoadGraph.Line> l = new ArrayList<>();
        for (RoadGraph.Line x : lines) l.add(x);
        return RoadGraph.build(l);
    }

    /** Main Street north, bending a little; a crossing at y=400 with a road to the east. */
    private static RoadGraph town() {
        return graph(
                street("Main", 0, -200, 0, 150, 6, 280, 6, 400),
                street("Main", 6, 400, 6, 900),
                street("East", 6, 400, 400, 400),
                street("East", 400, 400, 400, 900));
    }

    private static double dist(RoadGraph g, double xm, double ym) {
        double x = xm - ORIGIN, y = ym - ORIGIN, best = 1e9;
        for (RoadGraph.Edge e : g.edges) {
            for (int i = 0; i + 3 < e.xy.length; i += 2) {
                double ax = e.xy[i], ay = e.xy[i + 1], vx = e.xy[i + 2] - ax, vy = e.xy[i + 3] - ay;
                double l2 = vx * vx + vy * vy;
                if (l2 < 1e-6) continue;
                double t = Math.max(0, Math.min(1, ((x - ax) * vx + (y - ay) * vy) / l2));
                best = Math.min(best, Math.hypot(x - ax - t * vx, y - ay - t * vy));
            }
        }
        return best;
    }

    private static final class Run {
        double maxOff;                     // largest distance of the drawn car from any road, once settled
        double minRatio = 9, maxRatio = 0; // drawn step / (speed * dt)
        double lastXm, lastYm;
        final CarTrack track = new CarTrack();
    }

    /** Truth moves along the polyline at speed v; 1 Hz fixes with correlated noise; 60 Hz frames. */
    private static Run drive(RoadGraph g, float[] route, float speed, float seconds, long seed, float noise) {
        return drive(g, route, speed, seconds, seed, noise, 0, 0f);
    }

    private static Run drive(RoadGraph g, float[] route, float speed, float seconds, long seed, float noise, int intentSide, float intentAtM) {
        Run r = new Run();
        r.track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        if (intentSide != 0) r.track.setIntent(intentSide, intentAtM);
        Random rnd = new Random(seed);
        float[] pt = new float[2], ahead = new float[2];
        double nx = 0, ny = 0, prevX = Double.NaN, prevY = Double.NaN;
        int frames = (int) (seconds * 60);
        for (int f = 0; f < frames; f++) {
            float t = f / 60f;
            long now = 10_000 + Math.round(t * 1000);
            float d = speed * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
            if (f % 60 == 0) {
                nx = 0.7 * nx + noise * rnd.nextGaussian() * 0.7;
                ny = 0.7 * ny + noise * rnd.nextGaussian() * 0.7;
                r.track.onFix(ORIGIN + pt[0] + nx, ORIGIN + pt[1] + ny, hdg + (float) (rnd.nextGaussian() * 2), true,
                        5f, speed + (float) (rnd.nextGaussian() * 0.2), now - 150);
            }
            r.track.step(now, 1f / 60f, speed);
            if (!r.track.hasPosition()) continue;
            double x = r.track.xm(), y = r.track.ym();
            if (t > 6f) {
                r.maxOff = Math.max(r.maxOff, dist(g, x, y));
                if (!Double.isNaN(prevX)) {
                    double ratio = Math.hypot(x - prevX, y - prevY) / (speed / 60.0);
                    r.minRatio = Math.min(r.minRatio, ratio);
                    r.maxRatio = Math.max(r.maxRatio, ratio);
                }
            }
            prevX = x;
            prevY = y;
            r.lastXm = x;
            r.lastYm = y;
        }
        return r;
    }

    @Test public void noisyGpsStillDrawsTheCarOnTheRoadAtASteadySpeed() {
        RoadGraph g = town();
        Run r = drive(g, new float[]{0, -200, 0, 150, 6, 280, 6, 400, 6, 900}, 14f, 50f, 1, 4f);
        assertTrue("off the road by " + r.maxOff, r.maxOff < 0.5);
        assertTrue("speed on screen " + r.minRatio + ".." + r.maxRatio, r.minRatio > 0.8 && r.maxRatio < 1.2);
    }

    @Test public void turnsOntoTheRoadTheCarTakesWithoutNavigation() {
        RoadGraph g = town();
        Run r = drive(g, new float[]{6, 150, 6, 400, 400, 400, 400, 900}, 12f, 52f, 7, 3f);
        assertNotNull(r.track.edge());
        assertTrue("on East, at x=" + (r.lastXm - ORIGIN), r.lastXm - ORIGIN > 100);
        assertTrue("off the road by " + r.maxOff, r.maxOff < 14.0); // briefly goes straight on until GPS says otherwise
    }

    @Test public void turnsAtOnceAndStaysOnTheRoadWhenNavigationSaysSo() {
        RoadGraph g = town();
        // the route starts 250 m before the crossing; the turn is announced 250 m away
        Run r = drive(g, new float[]{6, 150, 6, 400, 400, 400, 400, 900}, 12f, 52f, 7, 3f, 1, 250f);
        assertTrue("on East, at x=" + (r.lastXm - ORIGIN), r.lastXm - ORIGIN > 100);
        assertTrue("off the road by " + r.maxOff, r.maxOff < 3.0); // the drawn car cuts the corner a little, like a car
    }

    @Test public void keepsStraightOnWhenTheCarDoes() {
        RoadGraph g = town();
        Run r = drive(g, new float[]{6, 150, 6, 900}, 12f, 55f, 3, 3f);
        assertTrue("x=" + (r.lastXm - ORIGIN), Math.abs(r.lastXm - ORIGIN - 6) < 1.0);
        assertTrue("y=" + (r.lastYm - ORIGIN), r.lastYm - ORIGIN > 700);
    }

    @Test public void staysWhereItIsWhenStanding() {
        RoadGraph g = town();
        CarTrack t = new CarTrack();
        t.setGraph(g, ORIGIN, ORIGIN, 1.0);
        t.onFix(ORIGIN + 1, ORIGIN + 100, 0f, true, 5f, 8f, 1000);
        for (int i = 0; i < 120; i++) t.step(1000 + i * 16L, 0.016f, 8f);
        Random rnd = new Random(1);
        for (int i = 0; i < 600; i++) { // brakes to a halt, GPS wanders
            if (i % 60 == 0) t.onFix(ORIGIN + rnd.nextGaussian() * 4, ORIGIN + 100 + rnd.nextGaussian() * 6, 0f, false, 8f, 0.3f, 3000 + i * 16L);
            t.step(3000 + i * 16L, 0.016f, 0f);
        }
        double y1 = t.ym();
        for (int i = 0; i < 600; i++) {
            if (i % 60 == 0) t.onFix(ORIGIN + rnd.nextGaussian() * 4, ORIGIN + 100 + rnd.nextGaussian() * 6, 0f, false, 8f, 0.3f, 20000 + i * 16L);
            t.step(20000 + i * 16L, 0.016f, 0f);
        }
        assertEquals(y1, t.ym(), 0.01);
    }

    @Test public void goesOnInTheOpenWhereThereIsNoRoad() {
        RoadGraph g = town();
        Run r = drive(g, new float[]{-300, 600, -300, 900}, 10f, 20f, 5, 3f);
        assertTrue(r.track.hasPosition());
        assertTrue("moved " + (r.lastYm - ORIGIN), r.lastYm - ORIGIN > 700);
        assertTrue("x=" + (r.lastXm - ORIGIN), Math.abs(r.lastXm - ORIGIN + 300) < 15);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Motion of the drawn car

    private static final class Trace {
        final List<float[]> rows = new ArrayList<>(); // t, heading, yawRate deg/s, steer rad, latAccel, drawn x, drawn y
        boolean uncertain[] = new boolean[0];
    }

    private static Trace trace(RoadGraph g, float[] route, float speed, float seconds, long seed, int intentSide, float intentAtM) {
        Trace tr = new Trace();
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        if (intentSide != 0) track.setIntent(intentSide, intentAtM);
        Random rnd = new Random(seed);
        float[] pt = new float[2], ahead = new float[2];
        double nx = 0, ny = 0;
        for (int f = 0; f < (int) (seconds * 60); f++) {
            float t = f / 60f;
            long now = 10_000 + Math.round(t * 1000);
            RoadGraph.pointAt(route, speed * t, pt);
            RoadGraph.pointAt(route, speed * t + 3f, ahead);
            float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
            if (f % 60 == 0) {
                nx = 0.7 * nx + 2 * rnd.nextGaussian() * 0.7;
                ny = 0.7 * ny + 2 * rnd.nextGaussian() * 0.7;
                track.onFix(ORIGIN + pt[0] + nx, ORIGIN + pt[1] + ny, hdg + (float) (rnd.nextGaussian() * 2), true, 5f, speed, now - 150);
            }
            track.step(now, 1f / 60f, speed);
            if (track.hasPosition()) tr.rows.add(new float[]{t, track.headingDeg(), track.yawRateDegS(), track.steerRad(), track.lateralAccel(),
                    (float) (track.xm() - ORIGIN), (float) (track.ym() - ORIGIN)});
        }
        return tr;
    }

    @Test public void yawsSmoothlyIntoACornerBeforeReachingItAndSteersTheRightWay() {
        // north on Main, then right (east) at y=400 with navigation telling so
        RoadGraph g = town();
        float v = 8f;
        Trace tr = trace(g, new float[]{6, 250, 6, 400, 400, 400}, v, 28f, 3, 1, 150f);
        float firstTurn = Float.NaN, maxRate = 0, maxJerk = 0, minSteer = 0, prevRate = 0;
        float cornerT = 150f / v;
        for (float[] r : tr.rows) {
            if (Float.isNaN(firstTurn) && Math.abs(RoadGraph.angleDiff(0f, r[1])) > 6f && r[0] > 4f) firstTurn = r[0];
            maxRate = Math.max(maxRate, Math.abs(r[2]));
            if (r[0] > 1f) maxJerk = Math.max(maxJerk, Math.abs(r[2] - prevRate) * 60f);
            prevRate = r[2];
            minSteer = Math.min(minSteer, r[3]);
        }
        float last = tr.rows.get(tr.rows.size() - 1)[1];
        assertTrue("heading ends along East: " + last, Math.abs(RoadGraph.angleDiff(90f, last)) < 6f);
        assertTrue("starts turning before the corner: " + firstTurn + " vs " + cornerT, firstTurn < cornerT + 0.2f && firstTurn > cornerT - 2.5f);
        assertTrue("yaw rate " + maxRate, maxRate <= Math.toDegrees(6.6 / 2.5) + 1);
        assertTrue("yaw rate steps " + maxJerk + " deg/s2", maxJerk < 520f);
        assertTrue("wheels turned right (negative): " + minSteer, minSteer < -0.12f);
    }

    @Test public void straightRoadKeepsHeadingAndWheelsStraight() {
        Trace tr = trace(town(), new float[]{0, -150, 0, 100}, 14f, 14f, 1, 0, 0f);
        for (float[] r : tr.rows) {
            if (r[0] < 3f) continue;
            assertTrue("steer " + r[3] + " at " + r[0], Math.abs(r[3]) < 0.05f);
            assertTrue("heading " + r[1], Math.abs(RoadGraph.angleDiff(0f, r[1])) < 3f);
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // Wrong road, then corrected

    /** Two parallel streets 14 m apart (x=0 "A", x=14 "B"), 600 m long, joined at the far end. */
    private static RoadGraph parallel() {
        return graph(street("A", 0, -100, 0, 600), street("B", 14, -100, 14, 600), street("Link", 0, 600, 14, 600));
    }

    @Test public void aWrongRoadIsCorrectedWithoutATeleportAndTheWallsGoMeanwhile() {
        RoadGraph g = parallel();
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        WallGate gate = new WallGate();
        Random rnd = new Random(5);
        float v = 12f;
        double prevX = Double.NaN, prevY = Double.NaN, maxStep = 0, maxStepAfter = 0;
        boolean wasOnA = false, gateClosedDuringCorrection = true, sawCorrection = false;
        long correctionFrame = -1;
        for (int f = 0; f < 60 * 40; f++) {
            float t = f / 60f;
            long now = 10_000 + Math.round(t * 1000);
            if (f % 60 == 0) {
                // the car is really on B (x=14); for 12 s GPS is 10 m to the west, so closer to A
                double bias = t < 12f ? -10.0 : 0.0;
                track.onFix(ORIGIN + 14 + bias + rnd.nextGaussian() * 0.3, ORIGIN + 20 + v * t, 0f, true, 5f, v, now - 100);
            }
            track.step(now, 1f / 60f, v);
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            if (t > 6f && t < 11.5f && Math.abs(x) < 1.5) wasOnA = true;
            if (!Double.isNaN(prevX)) {
                double step = Math.hypot(x - prevX, y - prevY);
                if (t > 2f) maxStep = Math.max(maxStep, step);
                if (t > 12f) maxStepAfter = Math.max(maxStepAfter, step);
            }
            prevX = x;
            prevY = y;
            if (t > 11.5f && t < 14f && track.secondsSinceCorrection() < 1.2f) sawCorrection = true;
            // a wall that starts on road A must not be shown while the car is being moved to B, nor ever once it is on B
            float off = track.distanceToPathAhead(ORIGIN + 0, ORIGIN + 60 + v * t, 80f);
            boolean show = gate.step(1f / 60f, !track.uncertain(), off);
            if (t > 14f && show && off > WallGate.MAX_OFF_PATH_M) gateClosedDuringCorrection = false;
            if (t > 13f && t < 13.4f && track.uncertain() && show) gateClosedDuringCorrection = false;
        }
        assertTrue("it believed A for a while (the test's premise)", wasOnA);
        assertTrue("the correction was noticed", sawCorrection);
        assertTrue("no teleport: biggest frame step " + maxStep + " m for " + v / 60.0 + " expected", maxStep < v / 60.0 + 0.65);
        assertTrue("and after: " + maxStepAfter, maxStepAfter < v / 60.0 + 0.65);
        assertTrue("walls hidden while correcting / off the road", gateClosedDuringCorrection);
        double endX = track.xm() - ORIGIN;
        assertEquals("finally on B", 14.0, endX, 0.6);
        assertTrue("settled again", !track.uncertain());
    }

    @Test public void wallGateOnlyShowsWhenEverythingAgreesForAMoment() {
        WallGate gate = new WallGate();
        assertTrue(!gate.step(0.1f, true, 2f));
        assertTrue(!gate.step(0.2f, true, 2f));
        assertTrue(gate.step(0.2f, true, 2f));                    // 0.5 s of agreement
        assertTrue(!gate.step(0.016f, false, 2f));                // the car is being corrected: gone at once
        assertTrue(!gate.step(0.3f, true, 2f));                   // back, but not yet
        assertTrue(!gate.step(0.5f, true, 30f));                  // the wall is on another road
        assertTrue(!gate.step(0.3f, true, 3f));
        assertTrue(gate.step(0.3f, true, 3f));
    }

    @Test public void carPointsTheWayItMovesThroughACornerAndNeverTurnsBack() {
        // GPS course lags the car at a corner, as in real life: the car must still go round once, smoothly, along its heading
        RoadGraph g = town();
        float v = 5f;
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setIntent(1, 100f);
        Random rnd = new Random(11);
        double px = Double.NaN, py = Double.NaN, nx = 0, ny = 0;
        float prevHeading = Float.NaN, worstCrab = 0f, worstBack = 0f, maxRate = 0f;
        float[] pt = new float[2], ahead = new float[2];
        float[] route = {6, 300, 6, 400, 400, 400};
        for (int f = 0; f < 60 * 40; f++) {
            float t = f / 60f;
            long now = 10_000 + Math.round(t * 1000);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                nx = 0.8 * nx + 1.6 * rnd.nextGaussian();
                ny = 0.8 * ny + 1.6 * rnd.nextGaussian();
                // the course in the fix is that of 1.5 s ago: it lags
                RoadGraph.pointAt(route, Math.max(0f, d - 7f), pt);
                float lagged = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                RoadGraph.pointAt(route, d, pt);
                track.onFix(ORIGIN + pt[0] + nx, ORIGIN + pt[1] + ny, lagged, true, 4f, v, now - 150);
            }
            track.step(now, 1f / 60f, v);
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            if (t > 3f) {
                if (!Double.isNaN(px) && Math.hypot(x - px, y - py) > 0.02) {
                    float moving = RoadGraph.bearing((float) (x - px), (float) (y - py));
                    float cr = Math.abs(RoadGraph.angleDiff(moving, track.headingDeg()));
                    worstCrab = Math.max(worstCrab, cr);
                }
                if (!Float.isNaN(prevHeading)) {
                    float dh = RoadGraph.angleDiff(prevHeading, track.headingDeg());
                    worstBack = Math.min(worstBack, dh * 60f); // deg/s, negative = turning left, which this corner never does
                    maxRate = Math.max(maxRate, Math.abs(dh) * 60f);
                }
            }
            prevHeading = track.headingDeg();
            px = x;
            py = y;
        }
        assertTrue("crab angle " + worstCrab, worstCrab < 25f); // a right-angle vertex at 5 m/s: the car cuts it ~1 m (see SharpTurnTest) rather than leaving the road
        assertTrue("turned back by " + worstBack + " deg/s", worstBack > -6f);
        assertTrue("yaw rate " + maxRate, maxRate < 75f);
        assertEquals(90f, track.headingDeg(), 6f);
        assertTrue("went east", track.xm() - ORIGIN > 100);
    }

    @Test public void takesTightHairpinBranchWhenNavigationIntendsItAndKeepsSteadyPace() {
        RoadGraph g = graph(
                street("Main", 0, -100, 0, 300),
                street("Main", 0, 300, 0, 700),
                street("Hairpin", 0, 300, 70, 120),
                street("Hairpin", 70, 120, 150, -90));
        Run r = drive(g, new float[]{0, 50, 0, 300, 70, 120, 150, -90}, 4.5f, 95f, 9, 2f, 1, 250f);
        assertTrue("on Hairpin, at x=" + (r.lastXm - ORIGIN) + " y=" + (r.lastYm - ORIGIN),
                r.lastXm - ORIGIN > 40 && r.lastYm - ORIGIN < 200);
        assertTrue("off the road by " + r.maxOff, r.maxOff < 1.0);
        assertTrue("steady pace " + r.minRatio + ".." + r.maxRatio, r.minRatio > 0.65 && r.maxRatio < 1.35);
    }

    private static RoadGraph.Edge findEdge(RoadGraph g, String name, float fromX, float fromY, float toY) {
        for (RoadGraph.Edge e : g.edges) {
            if (name.equals(e.name) && Math.abs(e.from.x - fromX) < 1f && Math.abs(e.from.y - fromY) < 1f
                    && (Float.isNaN(toY) || Math.abs(e.to.y - toY) < 1f)) {
                return e;
            }
        }
        return null;
    }

    @Test public void predictedExitEdgePreventsWrongBranchSnapWhenGpsHeadingLagsAtTurn() {
        RoadGraph g = town();
        RoadGraph.Edge eastEdge = findEdge(g, "East", 6f, 400f, Float.NaN);
        RoadGraph.Edge straightEdge = findEdge(g, "Main", 6f, 400f, 900f);
        assertNotNull(eastEdge);
        assertNotNull(straightEdge);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setPredictedExit(eastEdge);

        float v = 10f;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int f = 0; f < 60 * 14; f++) {
            float t = f / 60f;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                int sec = f / 60;
                double fx, fy;
                float fh;
                if (sec < 5) {
                    fx = 6.0;
                    fy = 348.0 + sec * 10.0;
                    fh = 0f;
                } else if (sec == 5) {
                    // Noisy fix overshoots slightly onto the straight branch while heading still lags at 0 deg
                    fx = 6.5;
                    fy = 404.0;
                    fh = 0f;
                } else if (sec == 6) {
                    // First fix after turning east: heading lags by 78 deg
                    fx = 10.0;
                    fy = 403.0;
                    fh = 12f;
                } else if (sec == 7) {
                    // Second fix: heading still lags by 48 deg
                    fx = 20.0;
                    fy = 402.0;
                    fh = 42f;
                } else {
                    fx = 6.0 + (sec - 5) * 10.0;
                    fy = 400.0;
                    fh = 90f;
                }
                track.onFix(ORIGIN + fx, ORIGIN + fy, fh, true, 5f, v, now - 100);
            }
            track.step(now, 1f / 60f, v);
            assertTrue("must never snap onto wrong straight branch at t=" + t, track.edge() != straightEdge);
            if (track.hasPosition()) {
                maxY = Math.max(maxY, track.ym() - ORIGIN);
            }
        }
        assertTrue("car overshot north onto wrong road: maxY=" + maxY, maxY <= 403.0);
        assertEquals("ended on predicted East edge", eastEdge, track.edge());
        assertTrue("moved east: x=" + (track.xm() - ORIGIN), track.xm() - ORIGIN > 70.0);
        assertEquals("on East y=400", 400.0, track.ym() - ORIGIN, 1.0);
        assertEquals(90f, track.headingDeg(), 5f);
    }

    @Test public void missedTurnWithPredictedExitRecoversOntoStraightRoadAfterDiverging() {
        RoadGraph g = town();
        RoadGraph.Edge eastEdge = findEdge(g, "East", 6f, 400f, Float.NaN);
        RoadGraph.Edge straightEdge = findEdge(g, "Main", 6f, 400f, 900f);
        assertNotNull(eastEdge);
        assertNotNull(straightEdge);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setPredictedExit(eastEdge);

        float v = 10f;
        RoadGraph.Edge edgeAt10mPast = null;
        for (int f = 0; f < 60 * 13; f++) {
            float t = f / 60f;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                int sec = f / 60;
                double fy = 360.0 + sec * 10.0; // genuinely drives straight past y=400
                track.onFix(ORIGIN + 6.0, ORIGIN + fy, 0f, true, 5f, v, now - 100);
            }
            track.step(now, 1f / 60f, v);
            if (f == 60 * 5 + 30) {
                edgeAt10mPast = track.edge();
            }
        }
        assertEquals("still adheres to predicted exit for first ~10 m past turn", eastEdge, edgeAt10mPast);
        assertEquals("recovers onto straight road after driving 25+ m past turn", straightEdge, track.edge());
        assertEquals("back on Main x=6", 6.0, track.xm() - ORIGIN, 1.0);
        assertTrue("moved north past turn: y=" + (track.ym() - ORIGIN), track.ym() - ORIGIN > 440.0);
        assertTrue("heading north: " + track.headingDeg(), Math.abs(RoadGraph.angleDiff(0f, track.headingDeg())) < 5f);
    }

    @Test public void setIntentStillTurnsEvenIfClearedMomentsBeforeJunctionWithNoisyStraightFix() {
        RoadGraph g = town();
        RoadGraph.Edge eastEdge = findEdge(g, "East", 6f, 400f, Float.NaN);
        RoadGraph.Edge straightEdge = findEdge(g, "Main", 6f, 400f, 900f);
        assertNotNull(eastEdge);
        assertNotNull(straightEdge);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setIntent(1, 50f);

        float v = 10f;
        for (int f = 0; f < 60 * 12; f++) {
            float t = f / 60f;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                int sec = f / 60;
                if (sec < 5) {
                    track.onFix(ORIGIN + 6.0, ORIGIN + 347.0 + sec * 10.0, 0f, true, 5f, v, now - 100);
                    if (sec == 4) track.setIntent(1, 12f);
                } else if (sec == 5) {
                    // GPS jumps slightly past junction straight while nav already clears intent right before CarTrack reaches node
                    track.onFix(ORIGIN + 6.4, ORIGIN + 403.5, 0f, true, 5f, v, now - 100);
                    track.setIntent(0, 0f);
                } else {
                    track.onFix(ORIGIN + 6.0 + (sec - 5) * 10.0, ORIGIN + 400.0, sec == 6 ? 25f : 90f, true, 5f, v, now - 100);
                }
            }
            track.step(now, 1f / 60f, v);
            assertTrue("must not take wrong straight branch at t=" + t, track.edge() != straightEdge);
        }
        assertEquals("ended on East", eastEdge, track.edge());
        assertTrue("moved east: x=" + (track.xm() - ORIGIN), track.xm() - ORIGIN > 50.0);
    }

    @Test public void sharpNinetyDegreeRightTurnAt60FpsHasSilkySmoothHeadingAndCurvature() {
        // Both a sharp 90° polyline vertex inside an edge and a 90° junction turn at 60 fps
        RoadGraph g = graph(
                street("Approach", 0, -100, 0, 120, 120, 120),
                street("Exit", 120, 120, 120, -100));
        float v = 8f;
        float[] route = {0, -100, 0, 120, 120, 120, 120, -100};
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setIntent(1, 340f);
        float dt = 1f / 60f;
        float[] pt = new float[2], ahead = new float[2];
        float prevH = Float.NaN, prevMoveB = Float.NaN, prevKappa = 0f, maxStepDeg = 0f, maxLatJerk = 0f, maxCrab = 0f;
        double prevX = Double.NaN, prevY = Double.NaN;
        int frames = (int) (62f * 60f);
        for (int f = 0; f < frames; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            float h = track.headingDeg();
            if (t > 3f && !Float.isNaN(prevH)) {
                maxStepDeg = Math.max(maxStepDeg, Math.abs(RoadGraph.angleDiff(prevH, h)));
            }
            if (t > 3f && !Double.isNaN(prevX)) {
                double step = Math.hypot(x - prevX, y - prevY);
                if (step > 0.02) {
                    float moveB = RoadGraph.bearing((float) (x - prevX), (float) (y - prevY));
                    maxCrab = Math.max(maxCrab, Math.abs(RoadGraph.angleDiff(moveB, h)));
                    if (!Float.isNaN(prevMoveB)) {
                        float dRad = (float) Math.toRadians(RoadGraph.angleDiff(prevMoveB, moveB));
                        float kappa = dRad / (float) step;
                        float latJerk = Math.abs(kappa - prevKappa) * v * v / dt;
                        maxLatJerk = Math.max(maxLatJerk, latJerk);
                        prevKappa = kappa;
                    }
                    prevMoveB = moveB;
                }
            }
            prevH = h;
            prevX = x;
            prevY = y;
        }
        assertTrue("sudden heading jump: " + maxStepDeg + " deg/frame", maxStepDeg < 4.5f);
        assertTrue("lateral jerk too high: " + maxLatJerk + " m/s3", maxLatJerk < 150f);
        assertTrue("excessive crabbing: " + maxCrab + " deg", maxCrab < 15f);
        assertEquals("arrived cleanly on Exit x=120", 120.0, track.xm() - ORIGIN, 0.8);
        assertTrue("drove south on Exit: y=" + (track.ym() - ORIGIN), track.ym() - ORIGIN < 0.0);
        assertEquals("heading south along Exit", 180f, track.headingDeg(), 4f);
    }

    @Test public void sharp135DegreeHairpinAt60FpsHasSmoothHeadingAndCurvature() {
        // 135° hairpin right turn: North (0°) -> SE (135°), at 60 fps
        float dirX = (float) Math.sin(Math.toRadians(135.0));
        float dirY = (float) Math.cos(Math.toRadians(135.0));
        RoadGraph g = graph(
                street("Main", 0, -100, 0, 200),
                street("Main", 0, 200, 0, 500),
                street("Hairpin", 0, 200, 220 * dirX, 200 + 220 * dirY));
        RoadGraph.Edge hairpinEdge = findEdge(g, "Hairpin", 0f, 200f, Float.NaN);
        assertNotNull(hairpinEdge);

        float v = 5.5f;
        float[] route = {0, -100, 0, 200, 220 * dirX, 200 + 220 * dirY};
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setPredictedExit(hairpinEdge);
        float dt = 1f / 60f;
        float[] pt = new float[2], ahead = new float[2];
        float prevH = Float.NaN, prevMoveB = Float.NaN, prevKappa = 0f, maxStepDeg = 0f, maxLatJerk = 0f;
        double prevX = Double.NaN, prevY = Double.NaN;
        int frames = (int) (75f * 60f);
        for (int f = 0; f < frames; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            float h = track.headingDeg();
            if (t > 3f && !Float.isNaN(prevH)) {
                maxStepDeg = Math.max(maxStepDeg, Math.abs(RoadGraph.angleDiff(prevH, h)));
            }
            if (t > 3f && !Double.isNaN(prevX)) {
                double step = Math.hypot(x - prevX, y - prevY);
                if (step > 0.02) {
                    float moveB = RoadGraph.bearing((float) (x - prevX), (float) (y - prevY));
                    if (!Float.isNaN(prevMoveB)) {
                        float dRad = (float) Math.toRadians(RoadGraph.angleDiff(prevMoveB, moveB));
                        float kappa = dRad / (float) step;
                        float latJerk = Math.abs(kappa - prevKappa) * v * v / dt;
                        maxLatJerk = Math.max(maxLatJerk, latJerk);
                        prevKappa = kappa;
                    }
                    prevMoveB = moveB;
                }
            }
            prevH = h;
            prevX = x;
            prevY = y;
        }
        assertTrue("sudden heading jump in 135° hairpin: " + maxStepDeg + " deg/frame", maxStepDeg < 4.5f);
        assertTrue("lateral jerk too high in 135° hairpin: " + maxLatJerk + " m/s3", maxLatJerk < 850f);
        assertEquals("arrived cleanly on Hairpin edge", hairpinEdge, track.edge());
        assertEquals("heading along 135° exit", 135f, track.headingDeg(), 5f);
    }

    @Test public void tJunctionTurnConfirmedLateByGpsStaysSmoothWithoutHeadingWhip() {
        // Free-driving (no nav): T-junction at y=200 where GPS confirms the right turn 1s after junction
        RoadGraph g = graph(
                street("Stem", 0, -50, 0, 200),
                street("West", 0, 200, -250, 200),
                street("East", 0, 200, 250, 200));
        RoadGraph.Edge eastEdge = findEdge(g, "East", 0f, 200f, Float.NaN);
        assertNotNull(eastEdge);

        float v = 9f;
        float[] route = {0, -50, 0, 200, 250, 200};
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float dt = 1f / 60f;
        float[] pt = new float[2], ahead = new float[2];
        float prevH = Float.NaN, maxStepDeg = 0f;
        double prevX = Double.NaN, prevY = Double.NaN, maxStepM = 0;
        int frames = (int) (38f * 60f);
        for (int f = 0; f < frames; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            if (!track.hasPosition()) continue;
            double x = track.xm() - ORIGIN, y = track.ym() - ORIGIN;
            float h = track.headingDeg();
            if (t > 2f && !Float.isNaN(prevH)) {
                maxStepDeg = Math.max(maxStepDeg, Math.abs(RoadGraph.angleDiff(prevH, h)));
            }
            if (t > 2f && !Double.isNaN(prevX)) {
                maxStepM = Math.max(maxStepM, Math.hypot(x - prevX, y - prevY));
            }
            prevH = h;
            prevX = x;
            prevY = y;
        }
        assertTrue("heading jumped at T-junction: " + maxStepDeg + " deg/frame", maxStepDeg < 4.5f);
        assertTrue("position jumped at T-junction: " + maxStepM + " m/frame", maxStepM < v * dt * 1.8);
        assertEquals("ended on East", eastEdge, track.edge());
        assertEquals("on East y=200", 200.0, track.ym() - ORIGIN, 0.8);
        assertEquals("heading east", 90f, track.headingDeg(), 4f);
    }

    @Test public void dividedCarriagewayUturnRecoversQuicklyWithAndWithoutIntent() {
        // Topology matching route-07's Sörnäisten rantatie U-turn: divided carriageway + short crossover
        // + angled cross street (Kuja) + return carriageway split across two short edges.
        RoadGraph g = graph(
                new RoadGraph.Line(new float[]{0, 0, 40, 40}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Rantatie", ""),
                new RoadGraph.Line(new float[]{40, 40, 120, 120}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Rantatie", ""),
                new RoadGraph.Line(new float[]{40, 40, 33, 56}, MvtDecoder.CLS_MINOR, true, false, false, false, "", ""),
                new RoadGraph.Line(new float[]{33, 56, 10, 74}, MvtDecoder.CLS_MINOR, true, false, false, false, "Kuja", ""),
                new RoadGraph.Line(new float[]{33, 56, 26, 49}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Rantatie", ""),
                new RoadGraph.Line(new float[]{26, 49, -30, -7}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Rantatie", ""));
        RoadGraph.Edge finalReturn = null;
        for (RoadGraph.Edge e : g.edges) {
            if ("Rantatie".equals(e.name) && e.lengthM > 70f && Math.abs(RoadGraph.angleDiff(e.startBearingDeg, 225f)) < 5f) {
                finalReturn = e;
            }
        }
        assertNotNull(finalReturn);

        float[] route = new float[]{0, 0, 40, 40, 33, 56, 26, 49, -30, -7};
        float routeLen = RoadGraph.length(route);
        float v = 8f, dt = 1f / 60f;
        int frames = Math.round(16f / dt);

        for (int pass = 0; pass < 2; pass++) {
            boolean sendIntent = pass == 1;
            CarTrack track = new CarTrack();
            track.setGraph(g, ORIGIN, ORIGIN, 1.0);
            double maxErr = 0;
            float maxDh = 0;
            float prevH = Float.NaN;
            float[] pt = new float[2];
            for (int f = 0; f < frames; f++) {
                float d = Math.min(routeLen, f * v * dt);
                long now = 10_000L + Math.round(f * dt * 1000f);
                RoadGraph.pointAt(route, d, pt);
                if (f % 60 == 0) {
                    float dAhead = Math.min(routeLen, d + 0.5f);
                    float[] pt2 = new float[2];
                    RoadGraph.pointAt(route, dAhead, pt2);
                    float b = RoadGraph.bearing(pt2[0] - pt[0], pt2[1] - pt[1]);
                    track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], b, true, 3f, v, now - 150);
                    if (sendIntent) {
                        track.setIntent(d < 62f ? -1 : 0, Math.max(0f, 56.6f - d));
                    }
                }
                track.step(now, dt, d < routeLen ? v : 0f);
                if (f > 180) {
                    double err = Math.hypot((track.xm() - ORIGIN) - pt[0], (track.ym() - ORIGIN) - pt[1]);
                    maxErr = Math.max(maxErr, err);
                }
                if (!Float.isNaN(prevH)) {
                    maxDh = Math.max(maxDh, Math.abs(RoadGraph.angleDiff(prevH, track.headingDeg())));
                }
                prevH = track.headingDeg();
            }
            assertTrue("pass=" + pass + " max truth error too high: " + maxErr, maxErr < 10.5);
            assertTrue("pass=" + pass + " heading jumped: " + maxDh, maxDh < 4.5f);
            assertEquals("pass=" + pass + " ended on return carriageway", finalReturn, track.edge());
            assertEquals("pass=" + pass + " heading SW", 225f, track.headingDeg(), 5f);
        }
    }

    @Test public void twoWayDirectUturnWithNavRouteTurnsSmoothlyWithoutReverseTrap() {
        RoadGraph g = graph(street("Ave", 0, 0, 60, 0));
        RoadGraph.Edge east = null, west = null;
        for (RoadGraph.Edge e : g.edges) {
            if (Math.abs(RoadGraph.angleDiff(e.startBearingDeg, 90f)) < 5f) east = e;
            else if (Math.abs(RoadGraph.angleDiff(e.startBearingDeg, 270f)) < 5f) west = e;
        }
        assertNotNull(east);
        assertNotNull(west);
        assertEquals(east.reverse, west);

        // 1. Dead-end two-way edge WITHOUT navRoute must NOT auto-U-turn back on itself at a boundary.
        CarTrack noNav = new CarTrack();
        noNav.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float dt = 1f / 60f, v = 8f;
        for (int f = 0; f < 60 * 5; f++) {
            float x = 30f + Math.min(28f, f * v * dt);
            long now = 20_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) {
                noNav.onFix(ORIGIN + x, ORIGIN, 90f, true, 3f, v, now - 150);
            }
            noNav.step(now, dt, v);
        }
        assertEquals("without navRoute, dead-end must not auto-reverse", 90f, noNav.headingDeg(), 5f);

        // 2. WITH explicit navRoute e -> e.reverse, car makes the 180-deg U-turn cleanly without stall or sign whip.
        CarTrack withNav = new CarTrack();
        withNav.setGraph(g, ORIGIN, ORIGIN, 1.0);
        java.util.List<RoadGraph.Edge> navRoute = new ArrayList<>();
        navRoute.add(east);
        navRoute.add(west);
        withNav.setNavRoute(navRoute);

        float[] uturnRoute = new float[]{10, 0, 60, 0, 10, 0};
        float len = RoadGraph.length(uturnRoute);
        float vTurn = 5f;
        int frames = Math.round((len / vTurn) / dt);
        float prevH = Float.NaN, maxDh = 0f;
        float[] pt = new float[2];
        for (int f = 0; f < frames; f++) {
            float d = Math.min(len, f * vTurn * dt);
            long now = 30_000L + Math.round(f * dt * 1000f);
            RoadGraph.pointAt(uturnRoute, d, pt);
            if (f % 60 == 0) {
                float b = d < 50f ? 90f : 270f;
                withNav.onFix(ORIGIN + pt[0], ORIGIN, b, true, 3f, vTurn, now - 150);
            }
            withNav.step(now, dt, vTurn);
            if (!Float.isNaN(prevH)) {
                maxDh = Math.max(maxDh, Math.abs(RoadGraph.angleDiff(prevH, withNav.headingDeg())));
            }
            prevH = withNav.headingDeg();
        }
        assertTrue("180-deg U-turn heading jump too high: " + maxDh, maxDh < 4.5f);
        assertEquals("ended on reverse edge", west, withNav.edge());
        assertEquals("heading west after U-turn", 270f, withNav.headingDeg(), 5f);
    }

    @Test public void snapshotRebuildOnSameRoadDoesNotTriggerUncertainCorrection() {
        RoadGraph g1 = graph(street("Main", 0, -200, 0, 400));
        RoadGraph g2 = graph(street("Main", 0, -300, 0, 300)); // shifted origin +100 m north
        CarTrack track = new CarTrack();
        track.setGraph(g1, ORIGIN, ORIGIN, 1.0);
        float v = 10f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 6; f++) {
            long now = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) {
                track.onFix(ORIGIN, ORIGIN + f * v * dt, 0f, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
        }
        assertTrue(!track.uncertain());
        assertTrue(track.secondsSinceCorrection() > 5f);

        track.setGraph(g2, ORIGIN, ORIGIN + 100.0, 1.0);
        assertTrue("snapshot rebuild on same road must stay certain", !track.uncertain());
        assertTrue("must not reset secondsSinceCorrection, was " + track.secondsSinceCorrection(),
                track.secondsSinceCorrection() > 5f);
    }

    @Test public void singleNoisyCandidateFixDoesNotBlinkOpenWallGate() {
        RoadGraph g = parallel(); // road A at x=0, road B at x=14
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        WallGate gate = new WallGate();
        float v = 10f, dt = 1f / 60f;
        long tMs = 10_000L;
        for (int f = 0; f < 60 * 3; f++) {
            tMs = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) track.onFix(ORIGIN, ORIGIN + f * v * dt, 0f, true, 4f, v, tMs - 100);
            track.step(tMs, dt, v);
            gate.step(dt, WallGate.trackHardCertainForWall(track, null), WallGate.trackLagOk(track), 2f);
        }
        assertTrue("gate should be open after 3 s on A", gate.step(dt, true, true, 2f));

        // 1 noisy fix near road B (candidateCount == 1): gate must stay open for 0.9 s
        tMs += 1000L;
        track.onFix(ORIGIN + 14.0, ORIGIN + 40.0, 0f, true, 4f, v, tMs - 100);
        track.step(tMs, dt, v);
        assertEquals(2, track.uncertainBits() & (2 | 64));
        for (int f = 0; f < 54; f++) { // 0.90 s
            boolean open = gate.step(dt,
                    !track.hardUncertain(),
                    WallGate.trackLagOk(track),
                    2f);
            assertTrue("1-fix candidate wobble must not blink open gate at step " + f, open);
        }

        // 2nd confirming divergent fix on road B -> candidateCount >= 2 -> closes immediately
        tMs += 1000L;
        track.onFix(ORIGIN + 14.0, ORIGIN + 50.0, 0f, true, 4f, v, tMs - 100);
        track.step(tMs, dt, v);
        boolean openAfterConfirm = gate.step(dt, !track.hardUncertain(), WallGate.trackLagOk(track), 2f);
        assertTrue("2nd confirming divergent fix must close gate immediately", !openAfterConfirm);
    }

    @Test public void stationaryNoisyFixesDoNotCreepOrJumpToParallelRoad() {
        RoadGraph g = graph(
                new RoadGraph.Line(new float[]{0, -100, 0, 500}, MvtDecoder.CLS_PRIMARY, false, false, false, false, "Highway", ""),
                new RoadGraph.Line(new float[]{10, -100, 10, 500}, MvtDecoder.CLS_SERVICE, false, false, false, false, "Frontage", ""));
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float dt = 1f / 60f;
        for (int f = 0; f < 60 * 4; f++) {
            long now = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) track.onFix(ORIGIN, ORIGIN + f * 10f * dt, 0f, true, 4f, 10f, now - 100);
            track.step(now, dt, 10f);
        }
        // Come to a full stop
        for (int f = 0; f < 60 * 3; f++) {
            track.step(20_000L + Math.round(f * dt * 1000f), dt, 0f);
        }
        RoadGraph.Edge stoppedEdge = track.edge();
        double stoppedX = track.xm(), stoppedY = track.ym();
        // Feed 10 seconds of noisy stationary GPS fixes drifting toward frontage road with 1.2 m/s raw speed noise
        for (int sec = 0; sec < 10; sec++) {
            long now = 30_000L + sec * 1000L;
            track.onFix(ORIGIN + 7.5, stoppedY + (sec % 2 == 0 ? 4.0 : -3.0), 15f, false, 8f, 1.2f, now - 100);
            for (int f = 0; f < 60; f++) track.step(now + Math.round(f * dt * 1000f), dt, 0f);
        }
        assertEquals("must remain on Highway while stopped", stoppedEdge, track.edge());
        assertEquals("must not jump laterally while stopped", stoppedX, track.xm(), 0.05);
        assertEquals("must not creep longitudinally while stopped", stoppedY, track.ym(), 0.05);
    }

    @Test public void freeDriveStaysOnMainRoadDespiteCorrelatedDriftTowardParallelRoad() {
        // Primary road at x=0, parallel minor street at x=10 m (10 m separation)
        RoadGraph g = graph(
                new RoadGraph.Line(new float[]{0, -100, 0, 800}, MvtDecoder.CLS_PRIMARY, false, false, false, false, "Main", ""),
                new RoadGraph.Line(new float[]{10, -100, 10, 800}, MvtDecoder.CLS_MINOR, false, false, false, false, "Parallel", ""));
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float v = 12f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 14; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                // 3 s correlated 7 m drift east (closer to Parallel at x=10 than Main at x=0) with 8 m GPS accuracy
                double biasX = (t >= 5f && t <= 8f) ? 7.0 : 1.0;
                track.onFix(ORIGIN + biasX, ORIGIN + 20.0 + v * t, 0f, true, 8f, v, now - 100);
            }
            track.step(now, dt, v);
            if (t > 2f) {
                assertEquals("free-drive must not jump onto parallel street at t=" + t, "Main", track.edge().name);
            }
        }
        assertEquals("remains on Main x=0", 0.0, track.xm() - ORIGIN, 0.8);
    }

    @Test public void snapshotRebuildWithSplitEdgeKeepsCarOnMainRoadInsteadOfParallelRoad() {
        RoadGraph g1 = graph(
                street("Main", 0, -200, 0, 400),
                street("Parallel", 8, -200, 8, 400));
        // Second snapshot shifted +100 m north AND Main is split at a newly loaded T-junction (changes midpoint & length!)
        RoadGraph g2 = graph(
                street("Main", 0, -300, 0, 20),
                street("Main", 0, 20, 0, 300),
                street("Side", 0, 20, -150, 20),
                street("Parallel", 8, -300, 8, 300));
        CarTrack track = new CarTrack();
        track.setGraph(g1, ORIGIN, ORIGIN, 1.0);
        float v = 10f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 6; f++) {
            long now = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) track.onFix(ORIGIN, ORIGIN + f * v * dt, 0f, true, 4f, v, now - 100);
            track.step(now, dt, v);
        }
        assertEquals("Main", track.edge().name);
        track.setGraph(g2, ORIGIN, ORIGIN + 100.0, 1.0);
        assertNotNull(track.edge());
        assertEquals("must stay on split Main edge across rebuild", "Main", track.edge().name);
        assertTrue("must not trigger uncertain correction on split Main edge", !track.uncertain());
    }

    @Test public void doesNotTakeEarlierSideStreetWhenPredictedExitIsFurtherAhead() {
        // Main north: right side street at y=200, left street at y=215, real predicted right turn at y=250 (2 hops away)
        RoadGraph g = graph(
                street("Main", 0, 0, 0, 200),
                street("Main", 0, 200, 0, 215),
                street("Main", 0, 215, 0, 250),
                street("Main", 0, 250, 0, 500),
                street("EarlySide", 0, 200, 200, 200),
                street("MidLeft", 0, 215, -200, 215),
                street("RealTurn", 0, 250, 250, 250));
        RoadGraph.Edge earlySide = findEdge(g, "EarlySide", 0f, 200f, Float.NaN);
        RoadGraph.Edge realTurn = findEdge(g, "RealTurn", 0f, 250f, Float.NaN);
        assertNotNull(earlySide);
        assertNotNull(realTurn);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setPredictedExit(realTurn);
        // Even if raw intentDist is off by 30 m (inside +-22 m of EarlySide at y=200), predictedExitEdge must win!
        track.setIntent(1, 65f); // from y=150 -> aims near y=215 (15 m from EarlySide!)

        float v = 10f, dt = 1f / 60f;
        float[] route = {0, 150, 0, 250, 250, 250};
        float[] pt = new float[2], ahead = new float[2];
        for (int f = 0; f < 60 * 18; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            assertTrue("must never take earlier side street at t=" + t, track.edge() != earlySide);
        }
        assertEquals("ended on RealTurn", realTurn, track.edge());
        assertTrue("moved east on RealTurn: x=" + (track.xm() - ORIGIN), track.xm() - ORIGIN > 50.0);
    }

    @Test public void multiHopDeferPreventsPrematureRawIntentTurnAtEarlierSideStreet() {
        // Right side street at y=200, intermediate left T-junction at y=212, actual right turn at y=220
        RoadGraph g = graph(
                street("Main", 0, 0, 0, 200),
                street("Main", 0, 200, 0, 212),
                street("Main", 0, 212, 0, 220),
                street("Main", 0, 220, 0, 500),
                street("EarlySide", 0, 200, 200, 200),
                street("MidLeft", 0, 212, -200, 212),
                street("RealTurn", 0, 220, 250, 220));
        RoadGraph.Edge earlySide = findEdge(g, "EarlySide", 0f, 200f, Float.NaN);
        RoadGraph.Edge realTurn = findEdge(g, "RealTurn", 0f, 220f, Float.NaN);
        assertNotNull(earlySide);
        assertNotNull(realTurn);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setIntent(1, 70f); // starts at y=150 -> real turn at y=220 (EarlySide at y=200 is 20 m short, inside 22 m!)

        float v = 10f, dt = 1f / 60f;
        float[] route = {0, 150, 0, 220, 250, 220};
        float[] pt = new float[2], ahead = new float[2];
        for (int f = 0; f < 60 * 14; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            float d = v * t;
            RoadGraph.pointAt(route, d, pt);
            RoadGraph.pointAt(route, d + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            assertTrue("must defer past EarlySide across intermediate node at t=" + t, track.edge() != earlySide);
        }
        assertEquals("ended on RealTurn", realTurn, track.edge());
    }

    @Test public void singleNoisyFixBeforeForkDoesNotSnapOntoTurningBranchWhileHeadingStraight() {
        // Straight north Main with a 35-deg right branch leaving at y=200
        float bx = (float) (200 * Math.sin(Math.toRadians(35)));
        float by = 200f + (float) (200 * Math.cos(Math.toRadians(35)));
        RoadGraph g = graph(
                street("Main", 0, 0, 0, 200),
                street("Main", 0, 200, 0, 500),
                street("Branch", 0, 200, bx, by));
        RoadGraph.Edge branch = findEdge(g, "Branch", 0f, 200f, Float.NaN);
        assertNotNull(branch);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float v = 10f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 5; f++) {
            long now = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0) track.onFix(ORIGIN, ORIGIN + 130.0 + f * v * dt, 0f, true, 4f, v, now - 100);
            track.step(now, dt, v);
        }
        // Car is ~15-20 m before fork at y=200; single noisy fix drifts east near branch mouth while heading straight
        track.onFix(ORIGIN + 5.5, ORIGIN + 202.0, 5f, true, 5f, v, 15_500L);
        track.step(15_600L, dt, v);
        assertTrue("single noisy fix while heading straight must not snap onto turning branch", track.edge() != branch);
    }

    @Test public void parallelFrontageSharingUpstreamJunctionDoesNotSnapOnDriftFarPastNode() {
        // Main road and parallel frontage road both leave node (0, 0) and run parallel 9 m apart for 400 m
        RoadGraph g = graph(
                new RoadGraph.Line(new float[]{0, -100, 0, 0}, MvtDecoder.CLS_PRIMARY, false, false, false, false, "Main", ""),
                new RoadGraph.Line(new float[]{0, 0, 0, 400}, MvtDecoder.CLS_PRIMARY, false, false, false, false, "Main", ""),
                new RoadGraph.Line(new float[]{0, 0, 9, 15, 9, 400}, MvtDecoder.CLS_MINOR, false, false, false, false, "Frontage", ""));
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float v = 12f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 14; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                // Past y=100 (well past node (0,0)), 2 s drift toward parallel Frontage road
                double biasX = (t >= 9f && t <= 11f) ? 6.5 : 0.0;
                track.onFix(ORIGIN + biasX, ORIGIN - 30.0 + v * t, 0f, true, 7f, v, now - 100);
            }
            track.step(now, dt, v);
            if (t > 4f) {
                assertEquals("shared-node parallel frontage must not steal car at t=" + t, "Main", track.edge().name);
            }
        }
    }

    @Test public void curvedMainRoadAtAmbiguousRampForkStaysOnMainRoad() {
        // Main curves 18 deg left while an off-ramp goes straight (0 deg): continuation is AMBIGUOUS,
        // so CarTrack must prefer the same-name main road over the ramp.
        float mx = (float) (250 * Math.sin(Math.toRadians(-18)));
        float my = 100f + (float) (250 * Math.cos(Math.toRadians(-18)));
        RoadGraph g = graph(
                new RoadGraph.Line(new float[]{0, -100, 0, 100}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Highway", ""),
                new RoadGraph.Line(new float[]{0, 100, mx, my}, MvtDecoder.CLS_PRIMARY, true, false, false, false, "Highway", ""),
                new RoadGraph.Line(new float[]{0, 100, 0, 350}, MvtDecoder.CLS_PRIMARY, true, true, false, false, "ExitRamp", ""));
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float v = 15f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 8; f++) {
            long now = 10_000L + Math.round(f * dt * 1000f);
            if (f % 60 == 0 && f < 60 * 6) {
                track.onFix(ORIGIN, ORIGIN + 10.0 + f * v * dt, 0f, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
        }
        assertEquals("must stay on Highway instead of straight off-ramp", "Highway", track.edge().name);
    }

    @Test public void freeDriveStaysOnSameClassParallelRoadUnderSteadyLateralBias() {
        // Two same-class CLS_MINOR parallel roads 12 m apart; steady 8 m lateral GPS bias with 8 m accuracy
        RoadGraph g = graph(
                street("Main", 0, -100, 0, 800),
                street("SideParallel", 12, -100, 12, 800));
        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        float v = 12f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 14; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                double biasX = (t >= 3f && t <= 12f) ? 8.0 : 0.0;
                track.onFix(ORIGIN + biasX, ORIGIN + 20.0 + v * t, 0f, true, 8f, v, now - 100);
            }
            track.step(now, dt, v);
            if (t > 2f) {
                assertEquals("must stay on Main under 8 m bias with 8 m accuracy at t=" + t, "Main", track.edge().name);
            }
        }
    }

    @Test public void unverifiedIntentDoesNotTurnIntoEarlyUnnamedServiceDriveway() {
        RoadGraph g = graph(
                street("Main", 0, 0, 0, 190),
                street("Main", 0, 190, 0, 210),
                street("Main", 0, 210, 0, 500),
                new RoadGraph.Line(new float[]{0, 190, 120, 190}, MvtDecoder.CLS_SERVICE, false, false, false, false, "", ""),
                street("RealTurn", 0, 210, 250, 210));
        RoadGraph.Edge realTurn = findEdge(g, "RealTurn", 0f, 210f, Float.NaN);
        assertNotNull(realTurn);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setIntent(1, 60f); // starts at y=150 -> RealTurn at y=210 (unnamed service driveway at y=190)
        float v = 10f, dt = 1f / 60f;
        float[] route = {0, 150, 0, 210, 250, 210};
        float[] pt = new float[2], ahead = new float[2];
        for (int f = 0; f < 60 * 12; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            RoadGraph.pointAt(route, v * t, pt);
            RoadGraph.pointAt(route, v * t + 3f, ahead);
            if (f % 60 == 0) {
                float hdg = RoadGraph.bearing(ahead[0] - pt[0], ahead[1] - pt[1]);
                track.onFix(ORIGIN + pt[0], ORIGIN + pt[1], hdg, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
            if (track.edge() != null) {
                assertTrue("must not turn into unnamed service driveway at t=" + t,
                        track.edge().roadClass != MvtDecoder.CLS_SERVICE);
            }
        }
        assertEquals("ended on RealTurn", realTurn, track.edge());
    }

    @Test public void shallowForkMissedTurnRecoversOntoStraightRoad() {
        // 18-deg right fork at y=100; driver misses fork and drives straight north
        float fx = (float) (300 * Math.sin(Math.toRadians(18)));
        float fy = 100f + (float) (300 * Math.cos(Math.toRadians(18)));
        RoadGraph g = graph(
                street("Main", 0, 0, 0, 100),
                street("Main", 0, 100, 0, 500),
                street("Fork", 0, 100, fx, fy));
        RoadGraph.Edge fork = findEdge(g, "Fork", 0f, 100f, Float.NaN);
        RoadGraph.Edge straight = findEdge(g, "Main", 0f, 100f, 500f);
        assertNotNull(fork);
        assertNotNull(straight);

        CarTrack track = new CarTrack();
        track.setGraph(g, ORIGIN, ORIGIN, 1.0);
        track.setPredictedExit(fork);
        float v = 12f, dt = 1f / 60f;
        for (int f = 0; f < 60 * 14; f++) {
            float t = f * dt;
            long now = 10_000L + Math.round(t * 1000f);
            if (f % 60 == 0) {
                track.onFix(ORIGIN, ORIGIN + 50.0 + v * t, 0f, true, 4f, v, now - 100);
            }
            track.step(now, dt, v);
        }
        assertEquals("must recover onto Main straight after driving >20 m off shallow 18-deg fork", straight, track.edge());
    }
}
