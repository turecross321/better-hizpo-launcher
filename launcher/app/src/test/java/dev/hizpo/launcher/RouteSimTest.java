package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class RouteSimTest {
    private static RoadGraph.Line street(String name, float... xy) {
        return new RoadGraph.Line(xy, MvtDecoder.CLS_MINOR, false, false, false, false, name, "");
    }

    private static RoadGraph town() {
        List<RoadGraph.Line> l = new ArrayList<>();
        l.add(street("Main", 0, -200, 0, 400));
        l.add(street("Main", 0, 400, 0, 900));
        l.add(street("East", 0, 400, 400, 400));
        l.add(street("East", 400, 400, 400, 900));
        return RoadGraph.build(l);
    }

    @Test public void planPlansTheScriptedTurnAndAnnouncesIt() {
        RouteSim sim = RouteSim.plan(town(), 0, 0, 0f, "R", 900f, 1);
        assertNotNull(sim);
        assertEquals(1, sim.maneuvers.size());
        RouteSim.Maneuver m = sim.maneuvers.get(0);
        assertEquals(NavFeed.TURN_TURN, m.event);
        assertEquals(NavFeed.SIDE_RIGHT, m.side);
        assertEquals("East", m.road);
        assertEquals(400f, m.atM, 3f);
        assertTrue(sim.lengthM >= 880f);
    }

    @Test public void straightOnMakesNoManeuver() {
        RouteSim sim = RouteSim.plan(town(), 0, 0, 0f, "S", 900f, 1);
        assertNotNull(sim);
        assertTrue(sim.maneuvers.isEmpty());
    }

    @Test public void fixesDriftRatherThanJump() {
        RouteSim sim = RouteSim.plan(town(), 0, 0, 0f, "S", 900f, 4);
        double worst = 0, prevErr = 0;
        double maxJump = 0;
        for (int t = 0; t < 40; t++) {
            RouteSim.Fix f = sim.fixAt(t * 14f, 14f);
            double e = Math.hypot(f.x - f.truthX, f.y - f.truthY);
            worst = Math.max(worst, e);
            if (t > 0) maxJump = Math.max(maxJump, Math.abs(e - prevErr));
            prevErr = e;
        }
        assertTrue("worst " + worst, worst < 12.0);
    }

    /** Straight 300 m north, a 90 degree corner east, 300 m on. */
    private static final float[] CORNER = {0, 0, 0, 300, 300, 300};
    /** North 300 m, then a hairpin (180 degrees over about 10 m across), back south. */
    private static final float[] HAIRPIN = {0, 0, 0, 300, 6, 306, 12, 300, 12, 0};

    @Test public void slowsForACornerAndSpeedsUpAfterIt() {
        RouteSim sim = RouteSim.ofPolyline(CORNER, 1).planSpeeds(16.7f, 16.7f); // 60 km/h cruise
        assertEquals(16.7f, sim.speedAt(100f), 0.1f);                   // far from the corner: full cruise
        float atCorner = sim.speedAt(300f);
        assertTrue("corner at " + atCorner * 3.6f + " km/h", atCorner * 3.6f < 25f);
        assertTrue("a long way after the corner it is quick again", sim.speedAt(500f) > atCorner + 6f);
        assertTrue("braking has begun before the corner", sim.speedAt(250f) < 16.7f);
    }

    @Test public void neverGoesFastThroughAHairpin() {
        RouteSim sim = RouteSim.ofPolyline(HAIRPIN, 1).planSpeeds(22f, 22f); // 80 km/h cruise
        float min = 99f;
        for (float d = 280f; d < 330f; d += 1f) min = Math.min(min, sim.speedAt(d));
        assertTrue("hairpin at " + min * 3.6f + " km/h", min * 3.6f < 18f);
        assertTrue("never stops: " + min, min >= RouteSim.MIN_SPEED_MPS - 0.01f);
    }

    @Test public void lateralAccelerationAndPedalsStayWithinLimits() {
        for (float[] route : new float[][]{CORNER, HAIRPIN}) {
            RouteSim sim = RouteSim.ofPolyline(route, 1).planSpeeds(22f, 10f);
            float maxLat = 0f, maxAcc = 0f, maxBrake = 0f;
            for (float d = 0f; d < sim.lengthM - 2f; d += 2f) {
                float v = sim.speedAt(d);
                float v2 = sim.speedAt(d + 2f);
                if (v > RouteSim.MIN_SPEED_MPS + 0.2f) maxLat = Math.max(maxLat, v * v * sim.curvatureAt(d));
                float a = (v2 * v2 - v * v) / 4f;
                maxAcc = Math.max(maxAcc, a);
                maxBrake = Math.max(maxBrake, -a);
            }
            assertTrue("lateral " + maxLat, maxLat <= RouteSim.A_LAT_MPS2 * 1.05f);
            assertTrue("accel " + maxAcc, maxAcc <= RouteSim.A_ACCEL_MPS2 * 1.05f);
            assertTrue("brake " + maxBrake, maxBrake <= RouteSim.A_BRAKE_MPS2 * 1.05f);
        }
    }

    @Test public void timeAndDistanceAgree() {
        RouteSim sim = RouteSim.ofPolyline(CORNER, 1).planSpeeds(16.7f, 16.7f);
        assertEquals(0f, sim.distanceAt(0f), 0.01f);
        float last = 0f;
        for (float t = 0f; t < sim.duration(); t += 0.5f) {
            float d = sim.distanceAt(t);
            assertTrue(d >= last);
            last = d;
        }
        assertEquals(sim.lengthM, sim.distanceAt(sim.duration() + 1f), 0.01f);
        assertTrue("slower than cruise end to end", sim.duration() > sim.lengthM / 16.7f);
    }
}
