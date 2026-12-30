package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Map matching on made-up roads (x east, y north, metres). The point of most of these is what must NOT be drawn:
 * an arrow in the wrong place is worse than no arrow.
 */
public class NavMatcherTest {
    private static final double ORIGIN = 1_000_000.0; // web-mercator metres, arbitrary; cosLat 1 keeps the sums plain

    // ------------------------------------------------------------------ builders

    private static RoadGraph.Line road(String name, int cls, boolean oneway, float... xy) {
        return new RoadGraph.Line(xy, cls, oneway, false, false, false, name, "");
    }

    private static RoadGraph.Line street(String name, float... xy) {
        return road(name, MvtDecoder.CLS_MINOR, false, xy);
    }

    private static RoadGraph graph(RoadGraph.Line... lines) {
        List<RoadGraph.Line> l = new ArrayList<>();
        for (RoadGraph.Line x : lines) l.add(x);
        return RoadGraph.build(l);
    }

    /** A car on the road at (x, y) heading north at 14 m/s (50 km/h), GPS fine, navigation fresh. */
    private static NavMatcher.Input input(RoadGraph g, float x, float y, float heading, NavFeed.NavInfo nav) {
        NavMatcher.Input in = new NavMatcher.Input();
        in.graph = g;
        in.originXm = ORIGIN;
        in.originYm = ORIGIN;
        in.cosLat = 1.0;
        in.carXm = ORIGIN + x;
        in.carYm = ORIGIN + y;
        in.headingDeg = heading;
        in.accuracyM = 4f;
        in.speedMps = 14f;
        in.nowMs = 100_000L;
        in.fixMs = in.nowMs - 200L;
        in.headingMs = in.fixMs;
        in.navMs = in.nowMs - 200L;
        in.nav = nav;
        return in;
    }

    private static NavFeed.NavInfo turn(int event, int side, int meters, String road, int number) {
        return new NavFeed.NavInfo(true, road, meters + " m", meters, side, event, number, 0, null);
    }

    /** A crossing at (0,100): Main Street runs north, Side Street east-west. Real tiles share a vertex there. */
    private static RoadGraph crossing() {
        return graph(
                street("Main Street", 0, -300, 0, 100),
                street("Main Street", 0, 100, 0, 400),
                street("Left Road", -300, 100, 0, 100),
                street("Right Road", 0, 100, 300, 100));
    }

    // ------------------------------------------------------------------ the graph

    @Test public void sharedVertexIsAJunction() {
        RoadGraph g = crossing();
        RoadGraph.Node centre = null;
        for (RoadGraph.Node n : g.nodes) if (Math.abs(n.x) < 1f && Math.abs(n.y - 100f) < 1f) centre = n;
        assertNotNull(centre);
        assertEquals(4, centre.out.size());
    }

    @Test public void sideRoadEndingOnAThroughRoadWithoutAVertexIsJoined() {
        // The tile's simplification dropped the through road's vertex at the junction
        RoadGraph g = graph(street("Main", 0, -300, 0, 400), street("Side", 0.4f, 100, 250, 100));
        RoadGraph.Node junction = null;
        for (RoadGraph.Node n : g.nodes) if (Math.abs(n.y - 100f) < 2f && Math.abs(n.x) < 2f) junction = n;
        assertNotNull("T-junction found", junction);
        assertEquals(3, junction.out.size());
    }

    @Test public void crossingSegmentsAreSplitIntoAJunction() {
        RoadGraph g = graph(street("North", 0, -100, 0, 100), street("East", -100, 0, 100, 0));
        RoadGraph.Node intersection = null;
        for (RoadGraph.Node n : g.nodes) if (Math.hypot(n.x, n.y) < 1f) intersection = n;
        assertNotNull(intersection);
        assertEquals(4, intersection.out.size());
    }

    @Test public void sharedEndpointStillSplitsTheCrossingRoad() {
        RoadGraph g = graph(street("North", 0, -100, 0, 0), street("North", 0, 0, 0, 100),
                street("East", -100, 0, 100, 0));
        RoadGraph.Node intersection = null;
        for (RoadGraph.Node n : g.nodes) if (Math.hypot(n.x, n.y) < 1f) intersection = n;
        assertNotNull(intersection);
        assertEquals(4, intersection.out.size());
    }

    @Test public void roadsOnDifferentLevelsDoNotJoin() {
        RoadGraph.Line bridge = new RoadGraph.Line(new float[]{-100, 100, 0, 100, 100, 100}, MvtDecoder.CLS_PRIMARY, false, false, true, false, "Bridge", "");
        RoadGraph g = graph(street("Under", 0, -100, 0, 100, 0, 300), bridge);
        for (RoadGraph.Node n : g.nodes) assertFalse("no junction under a bridge", Math.abs(n.x) < 2f && Math.abs(n.y - 100f) < 2f && n.out.size() > 2);
    }

    @Test public void oneWayLoopRoundABlockIsNotARoundabout() {
        RoadGraph g = graph(road("Loop", MvtDecoder.CLS_MINOR, true, 0, 0, 60, 0, 60, 60, 0, 60, 0, 0));
        for (RoadGraph.Edge e : g.edges) assertFalse(e.roundabout);
    }

    // ------------------------------------------------------------------ turns

    @Test public void rightTurnAtTheRightDistance() {
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0)));
        assertNotNull(m.reason, w);
        float endX = w.xy[w.xy.length - 2];
        assertTrue("path leaves to the east, ends at " + endX, endX > 15f);
        // a right turn: the wall stands on the outside, the left of the path as it approaches (x < 0 beside the car's road)
        assertTrue("wall on the outside of the turn", w.xy[0] < -1.5f);
    }

    @Test public void leftTurnGoesWest() {
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 100, "Left Road", 0)));
        assertNotNull(m.reason, w);
        assertTrue(w.xy[w.xy.length - 2] < -15f);
        assertTrue("wall on the right, the outside of a left turn", w.xy[0] > 1.5f);
    }

    @Test public void wrongDistanceGetsNoWall() {
        NavMatcher m = new NavMatcher();
        // the crossing is 100 m away; "turn in 250 m" is not this one
        assertNull(m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 250, "Right Road", 0))));
        assertNull(m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 20, "Right Road", 0))));
    }

    @Test public void staleDistanceIsCorrectedForSpeed() {
        NavMatcher m = new NavMatcher();
        // Android Auto said 130 m 2 s ago, and at 14 m/s the car has gone 28 m since: the crossing is 100 m away
        NavMatcher.Input in = input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 130, "Right Road", 0));
        in.navMs = in.nowMs - 2200L;
        assertNotNull(m.reason, m.match(in));
    }

    @Test public void roadNameThatFitsAnotherBranchRejectsThisOne() {
        NavMatcher m = new NavMatcher();
        // the instruction is "turn right onto Left Road": the road to the right is not called that, the one to the left is
        assertNull(m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Left Road", 0))));
    }

    @Test public void contradictoryNamedExitIsRefusedEvenWithoutMatchingAlternative() {
        NavMatcher m = new NavMatcher();
        assertNull(m.match(input(crossing(), 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Different Road", 0))));
    }

    @Test public void unknownNamesDoNotBlock() {
        NavMatcher m = new NavMatcher();
        RoadGraph g = graph(street("", 0, -300, 0, 100), street("", 0, 100, 0, 400), street("", 0, 100, 300, 100));
        assertNotNull(m.reason, m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Somewhere", 0))));
    }

    @Test public void turnTowardsAMissingSideIsRefused() {
        NavMatcher m = new NavMatcher();
        // a left turn where there is only a right-hand road
        RoadGraph g = graph(street("Main", 0, -300, 0, 100), street("Main", 0, 100, 0, 400), street("East", 0, 100, 300, 100));
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 100, "East", 0))));
    }

    @Test public void twoEqualJunctionsInTheWindowAreAmbiguous() {
        NavMatcher m = new NavMatcher();
        // right turns 100 m and 112 m ahead: at 50 km/h the distance is not that exact, so which is meant is unknown
        RoadGraph g = graph(
                street("Main", 0, -300, 0, 100), street("Main", 0, 100, 0, 112), street("Main", 0, 112, 0, 400),
                street("A", 0, 100, 200, 100), street("B", 0, 112, 200, 112));
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 106, "", 0))));
    }

    @Test public void unnamedCompetingJunctionCannotBeRuledOutByANameBonus() {
        RoadGraph g = graph(street("Main", 0, -300, 0, 100), street("Main", 0, 100, 0, 126),
                street("Main", 0, 126, 0, 400), street("", 0, 100, 200, 100),
                street("Target", 0, 126, 200, 126));
        NavMatcher m = new NavMatcher();
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 110, "Target", 0))));
    }

    @Test public void twoJunctionsFarApartAreTold() {
        NavMatcher m = new NavMatcher();
        RoadGraph g = graph(
                street("Main", 0, -300, 0, 100), street("Main", 0, 100, 0, 300), street("Main", 0, 300, 0, 500),
                street("A", 0, 100, 200, 100), street("B", 0, 300, 200, 300));
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "", 0)));
        assertNotNull(m.reason, w);
        // the second junction, not the first
        float maxY = -1e9f;
        for (int i = 1; i < w.xy.length; i += 2) maxY = Math.max(maxY, w.xy[i]);
        assertTrue(maxY > 295f && maxY < 320f);
    }

    // ------------------------------------------------------------------ input quality

    @Test public void refusesPoorOrOldInput() {
        NavMatcher m = new NavMatcher();
        NavFeed.NavInfo nav = turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0);
        RoadGraph g = crossing();
        assertNotNull(m.match(input(g, 0, 0, 0f, nav)));

        NavMatcher.Input in = input(g, 0, 0, 0f, nav);
        in.accuracyM = 30f;
        assertNull("poor accuracy", m.match(in));

        in = input(g, 0, 0, 0f, nav);
        in.fixMs = in.nowMs - 5000L;
        assertNull("old fix", m.match(in));

        in = input(g, 0, 0, Float.NaN, nav);
        assertNull("no heading", m.match(in));

        in = input(g, 0, 0, 0f, nav);
        in.navMs = in.nowMs - 9000L;
        assertNull("navigation stopped talking while moving", m.match(in));

        in = input(g, 0, 0, 0f, nav);
        in.navMs = in.nowMs - 9000L;
        in.speedMps = 0f;
        assertNotNull("standing at a light, nothing new to say", m.match(in));

        in = input(g, 0, 0, 180f, nav);
        assertNull("heading away from the road's direction", m.match(in));

        in = input(g, 40, 0, 0f, nav);
        assertNull("not on a road", m.match(in));
    }

    @Test public void maneuverAlreadyPassedGetsNoWall() {
        NavMatcher m = new NavMatcher();
        NavFeed.NavInfo nav = turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 5, "Right Road", 0);
        assertNull(m.match(input(crossing(), 0, 140, 0f, nav)));
    }

    @Test public void eventsWithNothingToDecideGetNoWall() {
        NavMatcher m = new NavMatcher();
        RoadGraph g = crossing();
        for (int ev : new int[]{NavFeed.TURN_STRAIGHT, NavFeed.TURN_NAME_CHANGE, NavFeed.TURN_MERGE, NavFeed.TURN_DESTINATION,
                NavFeed.TURN_U_TURN, NavFeed.TURN_DEPART, NavFeed.TURN_UNKNOWN}) {
            assertNull("event " + ev, m.match(input(g, 0, 0, 0f, turn(ev, NavFeed.SIDE_RIGHT, 100, "", 0))));
        }
    }

    @Test public void ambiguousRoadUnderTheCarIsRefused() {
        NavMatcher m = new NavMatcher();
        // two roads side by side, same direction, 2 m apart: the car is on one of them
        RoadGraph g = graph(street("A", 0, -300, 0, 400), street("B", 2, -300, 2, 400), street("C", 0, 100, 300, 100));
        assertNull(m.match(input(g, 1, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "", 0))));
    }

    // ------------------------------------------------------------------ roundabouts

    /** A roundabout of radius 22 m centred (0,150), one-way anticlockwise, with roads out to the south, east, north and west. */
    private static RoadGraph roundabout() {
        return roundabout(false, true);
    }

    /** The ring as the tiles deliver it: closed, either direction, often not marked one-way. */
    private static RoadGraph roundabout(boolean clockwiseLine, boolean markedOneWay) {
        float cx = 0f, cy = 150f, r = 22f;
        List<Float> ring = new ArrayList<>();
        // start at the south point, anticlockwise (east side first): angle measured from south
        for (int k = 0; k <= 32; k++) {
            double a = Math.toRadians((clockwiseLine ? -k : k) * 360.0 / 32);
            ring.add((float) (cx + r * Math.sin(a)));
            ring.add((float) (cy - r * Math.cos(a)));
        }
        float[] ringXy = new float[ring.size()];
        for (int i = 0; i < ringXy.length; i++) ringXy[i] = ring.get(i);
        // the ring's own vertices at the four arms are the arms' ends
        return graph(
                road("Ring", MvtDecoder.CLS_TERTIARY, markedOneWay, ringXy),
                street("South Road", 0, -300, 0, 128),
                street("East Road", 22, 150, 300, 150),
                street("North Road", 0, 172, 0, 450),
                street("West Road", -22, 150, -300, 150));
    }

    @Test public void roundaboutDrawnClockwiseAndNotMarkedOneWayIsStillRoundTheRightWay() {
        // what OpenMapTiles really gives: a closed two-way line, here running clockwise. Traffic on the right goes
        // anticlockwise, so the 1st exit from the south is still the east one.
        RoadGraph g = roundabout(true, false);
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall e1 = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "East Road", 1)));
        assertNotNull(m.reason, e1);
        assertTrue(e1.xy[e1.xy.length - 2] > 30f);
        NavMatcher.GuidanceWall e3 = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "West Road", 3)));
        assertNotNull(m.reason, e3);
        assertTrue(e3.xy[e3.xy.length - 2] < -30f);
    }

    @Test public void aTurningCircleWithOneRoadOnItIsNotARoundabout() {
        float r = 10f;
        float[] loop = new float[2 * 25];
        for (int k = 0; k <= 24; k++) {
            double a = Math.toRadians(k * 360.0 / 24);
            loop[k * 2] = (float) (r * Math.sin(a));
            loop[k * 2 + 1] = (float) (100 - r * Math.cos(a));
        }
        RoadGraph g = graph(street("Cul-de-sac", loop), street("Access", 0, -200, 0, 90));
        for (RoadGraph.Edge e : g.edges) assertFalse(e.roundabout);
    }

    @Test public void roundaboutIsRecognisedFromItsShape() {
        RoadGraph g = roundabout();
        int ring = 0;
        for (RoadGraph.Edge e : g.edges) if (e.roundabout) ring++;
        assertTrue("ring edges flagged: " + ring, ring >= 4);
        for (RoadGraph.Edge e : g.edges) if (e.name.endsWith("Road")) assertFalse(e.roundabout);
    }

    @Test public void roundaboutExitNumberPicksTheExit() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        // entering from the south, anticlockwise: 1st exit east, 2nd north, 3rd west
        NavMatcher.GuidanceWall e1 = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "East Road", 1)));
        assertNotNull(m.reason, e1);
        assertTrue("1st exit leaves east", e1.xy[e1.xy.length - 2] > 30f);

        NavMatcher.GuidanceWall e2 = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "North Road", 2)));
        assertNotNull(m.reason, e2);
        assertTrue("2nd exit leaves north", e2.xy[e2.xy.length - 1] > 190f);

        NavMatcher.GuidanceWall e3 = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "West Road", 3)));
        assertNotNull(m.reason, e3);
        assertTrue("3rd exit leaves west", e3.xy[e3.xy.length - 2] < -30f);
    }

    @Test public void roundaboutExitContradictedByNameIsRefused() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        // "2nd exit onto West Road": the 2nd exit here is North Road and West Road is the 3rd: the map and the
        // instruction disagree, so nothing is shown
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "West Road", 2))));
    }

    @Test public void roundaboutWithoutAnExitNumberOrWithTooHighAnOneGetsNoWall() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER, NavFeed.SIDE_RIGHT, 128, "", 0))));
        assertNull(m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "", 9))));
    }

    // ------------------------------------------------------------------ forks and slight turns

    @Test public void forkPicksTheOutermostBranchOnTheSideAsked() {
        // the road forks at (0,100) into a left branch (about -30 degrees) and a right branch (about +30 degrees)
        RoadGraph g = graph(street("Main", 0, -300, 0, 100), street("L", 0, 100, -100, 270), street("R", 0, 100, 100, 270));
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall right = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_FORK, NavFeed.SIDE_RIGHT, 100, "", 0)));
        assertNotNull(m.reason, right);
        assertTrue(right.xy[right.xy.length - 2] > 5f);
        NavMatcher.GuidanceWall left = m.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_FORK, NavFeed.SIDE_LEFT, 100, "", 0)));
        assertNotNull(m.reason, left);
        assertTrue(left.xy[left.xy.length - 2] < -5f);
    }

    @Test public void slightTurnDoesNotMatchARightAngle() {
        NavMatcher m = new NavMatcher();
        assertNull(m.match(input(crossing(), 0, 0, 0f, turn(NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_RIGHT, 100, "", 0))));
    }

    // ------------------------------------------------------------------ "stay on this road" barriers

    private static double distToLine(float[] line, float x, float y) {
        double best = 1e9;
        for (int i = 0; i + 3 < line.length; i += 2) {
            double ax = line[i], ay = line[i + 1], vx = line[i + 2] - ax, vy = line[i + 3] - ay, l2 = vx * vx + vy * vy;
            double t = l2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ((x - ax) * vx + (y - ay) * vy) / l2));
            best = Math.min(best, Math.hypot(x - ax - t * vx, y - ay - t * vy));
        }
        return best;
    }

    private static double distToBlocker(float[] k, float[] line) {
        double mid = distToLine(line, (k[0] + k[2]) / 2f, (k[1] + k[3]) / 2f);
        return mid;
    }

    /** North on Main with exits at y=60 (a side street east, a ramp east, a side street west) and a right turn at y=300. */
    private static RoadGraph exits() {
        float[] ramp = {0, 60, 40, 150};
        RoadGraph.Line rampLine = new RoadGraph.Line(ramp, MvtDecoder.CLS_MINOR, true, true, false, false, "Ramp", "");
        return graph(street("Main", 0, -300, 0, 60), street("Main", 0, 60, 0, 300), rampLine, street("Side", 0, 60, 200, 60),
                street("West", -200, 60, 0, 60), street("Main", 0, 300, 0, 600), street("Cross", 0, 300, 300, 300), street("Cross", -300, 300, 0, 300));
    }

    private static List<float[]> blockersFor(RoadGraph g, float y, NavFeed.NavInfo nav, boolean withWall) {
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, y, 0f, nav);
        NavMatcher.GuidanceWall w = withWall ? m.match(in) : null;
        return m.blockers(in, w);
    }

    @Test public void exitsPastWhichTheRouteGoesStraightAreBlockedEvenWithoutAWall() {
        // the right turn is 300 m away: no wall yet (beyond 350 would not matter, the barriers need only the distance)
        List<float[]> b = blockersFor(exits(), 0, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 320, "Cross", 0), false);
        assertEquals("ramp, side street east and west", 3, b.size());
        double[] on = {0, 0, 0};
        float[][] lines = {{0, 60, 40, 150}, {0, 60, 200, 60}, {-200, 60, 0, 60}};
        for (float[] k : b) {
            for (int i = 0; i < 3; i++) if (distToLine(lines[i], (k[0] + k[2]) / 2, (k[1] + k[3]) / 2) < 0.6) on[i]++;
            assertTrue("never across Main", distToLine(new float[]{0, -300, 0, 600}, (k[0] + k[2]) / 2, (k[1] + k[3]) / 2) > 4.5);
            assertTrue("junction recorded", Math.abs(k[4]) < 1f && Math.abs(k[5] - 60f) < 1f);
            assertTrue("chevrons point along the northbound route", k[3] > k[1]);
        }
        assertTrue(on[0] == 1 && on[1] == 1 && on[2] == 1);
    }

    @Test public void matchedTurnCanGuardOtherExitsWithoutCoveringItsRoute() {
        RoadGraph g = crossing(); NavMatcher matcher = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0));
        NavMatcher.GuidanceWall wall = matcher.match(in);
        assertNotNull(matcher.reason, wall);
        assertTrue("active turn junction gets no redundant guards", matcher.guards(in, wall).isEmpty());

        RoadGraph upstream = graph(
                street("Main Street", 0, -300, 0, 40),
                street("Main Street", 0, 40, 0, 140),
                street("Main Street", 0, 140, 0, 400),
                street("Side Street", 0, 40, 200, 40),
                street("Left Road", -300, 140, 0, 140),
                street("Right Road", 0, 140, 300, 140));
        NavMatcher m2 = new NavMatcher();
        NavMatcher.Input in2 = input(upstream, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 140, "Right Road", 0));
        NavMatcher.GuidanceWall wall2 = m2.match(in2);
        assertNotNull(m2.reason, wall2);
        List<float[]> guards = m2.guards(in2, wall2);
        assertFalse("upstream straight-through junction gets guarded", guards.isEmpty());
        float[] approach = {0, -300, 0, 140}, exit = {0, 140, 300, 140};
        for (float[] guard : guards) {
            assertFalse("turn node itself is not guarded", Math.hypot(guard[4], guard[5] - 140f) < 5f);
            for (int i=0;i<=10;i++) {
                float t=i/10f, x=guard[0]+t*(guard[2]-guard[0]), y=guard[1]+t*(guard[3]-guard[1]);
                assertTrue(distToLine(approach,x,y)>4 && distToLine(exit,x,y)>4);
            }
        }
    }

    @Test public void noBarriersAtTheManeuversOwnJunctionOrNearTheWall() {
        RoadGraph g = crossing();
        // the crossing is the maneuver's junction: nothing there, with or without a wall
        assertTrue(blockersFor(g, 0, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0), true).isEmpty());
        assertTrue(blockersFor(g, 0, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0), false).isEmpty());
        // the exits at y=60 are inside the window of a maneuver 80 m away (60 m is within +-tolerance)
        assertTrue(blockersFor(exits(), 0, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 80, "Cross", 0), false).isEmpty());
        // and clearly before a maneuver at 200 m they are blocked
        assertFalse(blockersFor(exits(), 0, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 200, "Cross", 0), false).isEmpty());
    }

    @Test public void barriersNeedActiveFreshNavigationAndCanBeSwitchedOff() {
        RoadGraph g = exits();
        NavFeed.NavInfo nav = turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 320, "Cross", 0);
        assertTrue(new NavMatcher().blockers(input(g, 0, 0, 0f, new NavFeed.NavInfo(false, "", "", -1, 0, 0, 0, 0, null)), null).isEmpty());
        NavMatcher.Input stale = input(g, 0, 0, 0f, nav);
        stale.navMs = stale.nowMs - 20_000L;
        assertTrue(new NavMatcher().blockers(stale, null).isEmpty());
        NavMatcher.Input bad = input(g, 0, 0, 0f, nav);
        bad.accuracyM = 30f;
        assertTrue(new NavMatcher().blockers(bad, null).isEmpty());
        NavMatcher.BLOCKERS = false;
        try {
            assertTrue(new NavMatcher().blockers(input(g, 0, 0, 0f, nav), null).isEmpty());
        } finally {
            NavMatcher.BLOCKERS = true;
        }
    }

    @Test public void atMostThreeAndNothingPastAnUncertainJunction() {
        // five side streets, then a fork the matcher cannot call (two near-straight roads): the walk stops there
        RoadGraph.Line[] ls = new RoadGraph.Line[14];
        int k = 0;
        for (int i = 0; i < 5; i++) {
            ls[k++] = street("Main", 0, -300 + i * 100 + (i == 0 ? 0 : 0), 0, -200 + i * 100);
            ls[k++] = street("S" + i, 0, -200 + i * 100, 150, -200 + i * 100);
        }
        ls[k++] = street("Main", 0, 200, -5, 400);
        ls[k++] = street("Main", 0, 200, 5, 400);
        RoadGraph.Line[] used = java.util.Arrays.copyOf(ls, k);
        List<float[]> b = blockersFor(graph(used), -290, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 700, "Elsewhere", 0), false);
        assertTrue("at most three: " + b.size(), b.size() <= NavMatcher.MAX_BLOCKERS);
        assertTrue(b.size() >= 1);
        for (float[] bl : b) assertTrue("within 150 m", bl[5] <= -290 + 150 + 1);
    }

    @Test public void roundaboutsAndForksAheadAreNotBlockedOnGuesswork() {
        RoadGraph g = roundabout();
        assertTrue(blockersFor(g, 0, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "", 2), true).isEmpty());
    }

    // ------------------------------------------------------------------ the wall through the turn

    /** Drives (0,-60) -> (0,100) -> (100,100) and applies the matcher plus the hold, as MapTileStore does; returns frames without a wall. */
    private static int hiddenFramesDriving(boolean turnRight, int[] total) {
        RoadGraph g = crossing();
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall shown = null;
        int hidden = 0;
        for (float d = 0f; d <= 160f + 50f; d += 1f) {
            float x, y, heading;
            if (d <= 160f) { x = 0; y = -60 + d; heading = 0f; }
            else if (turnRight) { x = d - 160f; y = 100f; heading = 90f; }
            else { x = 0; y = 100f + (d - 160f); heading = 0f; }
            float toJunction = 100f - y;
            NavFeed.NavInfo nav = d < 160f ? turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, Math.max(0, Math.round(toJunction / 10f) * 10), "Right Road", 0)
                    : turn(NavFeed.TURN_STRAIGHT, 0, 400, "Main Street", 0); // the phone has moved on to the next maneuver
            NavMatcher.Input in = input(g, x, y, heading, nav);
            NavMatcher.GuidanceWall w = m.match(in);
            if (w == null && WallHold.reasonAllowsHold(m.reason) && WallHold.holds(shown, in.carXm, in.carYm, heading, in.accuracyM, 200L)) w = shown;
            shown = w;
            if (d >= 80f && d <= 160f + (turnRight ? 22f : 3f)) { // the last 80 m before the junction, and the turn itself
                total[0]++;
                if (w == null) hidden++;
            }
        }
        return hidden;
    }

    @Test public void theWallStaysUpThroughTheTurn() {
        int[] total = {0};
        int hidden = hiddenFramesDriving(true, total);
        System.out.println("TURN wall hidden " + hidden + " of " + total[0] + " frames");
        assertEquals("no frame without arrows while the car is on the planned path", 0, hidden);
    }

    @Test public void theWallGoesWhenTheCarDrivesPastTheTurn() {
        // straight on instead of turning: the wall must be gone within a few metres after the junction, not kept to the end
        int[] total = {0};
        RoadGraph g = crossing();
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall shown = null;
        int lastShownAfter = -1;
        for (float y = 40f; y <= 150f; y += 1f) {
            NavFeed.NavInfo nav = y < 100f ? turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, Math.max(0, Math.round((100f - y) / 10f) * 10), "Right Road", 0)
                    : turn(NavFeed.TURN_STRAIGHT, 0, 400, "Main Street", 0);
            NavMatcher.Input in = input(g, 0, y, 0f, nav);
            NavMatcher.GuidanceWall w = m.match(in);
            if (w == null && WallHold.reasonAllowsHold(m.reason) && WallHold.holds(shown, in.carXm, in.carYm, 0f, in.accuracyM, 200L)) w = shown;
            shown = w;
            if (w != null && y >= 100f) lastShownAfter = (int) (y - 100f);
        }
        assertTrue("the wall hung on " + lastShownAfter + " m past the junction", lastShownAfter < 12);
    }

    @Test public void guardsWorkAfterAdvancingAlongMatchedChain() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, -40),
                street("Main", 0, -40, 0, 30),
                street("Main", 0, 30, 0, 100),
                street("Main", 0, 100, 0, 400),
                street("Side", 0, -40, 200, -40),
                street("Side2", 0, 30, 200, 30),
                street("Left Road", -300, 100, 0, 100),
                street("Right Road", 0, 100, 300, 100));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in1 = input(g, 0, -100, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 200, "Right Road", 0));
        NavMatcher.GuidanceWall w1 = m.match(in1);
        assertNotNull(m.reason, w1);

        // Advance onto the second edge of the matched chain: upstream straight-through junction on the chain is guarded
        NavMatcher.Input in2 = input(g, 0, -10, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 110, "Right Road", 0));
        in2.nowMs = in1.nowMs + 6_000L;
        in2.fixMs = in2.nowMs - 200L;
        in2.headingMs = in2.fixMs;
        in2.navMs = in2.nowMs - 200L;
        NavMatcher.GuidanceWall w2 = m.match(in2);
        assertNotNull(m.reason, w2);
        List<float[]> guards = m.guards(in2, w2);
        assertFalse("upstream straight-through junction stays guarded after advancing along chain", guards.isEmpty());
        float[] approach = {0, -40, 0, 100}, exit = {0, 100, 300, 100};
        for (float[] k : guards) {
            assertFalse("turn node itself gets no redundant guard", Math.hypot(k[4], k[5] - 100f) < 5f);
            for (int i = 0; i <= 10; i++) {
                float t = i / 10f, x = k[0] + t * (k[2] - k[0]), y = k[1] + t * (k[3] - k[1]);
                assertTrue(distToLine(approach, x, y) > 4 && distToLine(exit, x, y) > 4);
            }
        }

        // Advance onto the final approach edge inside the near-0m lock hold window: active turn node itself gets no guard
        NavMatcher.Input in3 = input(g, 0, 92, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 10, "Right Road", 0));
        in3.nowMs = in2.nowMs + 7_000L;
        in3.fixMs = in3.nowMs - 200L;
        in3.headingMs = in3.fixMs;
        in3.navMs = in3.nowMs - 200L;
        NavMatcher.GuidanceWall w3 = m.match(in3);
        assertNotNull(m.reason, w3);
        assertTrue("active turn node gets no redundant guard at the turn", m.guards(in3, w3).isEmpty());
    }

    @Test public void guardsCoverRoundaboutExitsWithoutTouchingRingOrExit() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "West Road", 3));
        NavMatcher.GuidanceWall w = m.match(in);
        assertNotNull(m.reason, w);
        List<float[]> guards = m.guards(in, w);
        assertFalse("roundabout skipped exits get guarded", guards.isEmpty());
        float[] exitWest = {-22, 150, -300, 150};
        float[] approach = {0, -300, 0, 128};
        for (float[] k : guards) {
            for (int i = 0; i <= 10; i++) {
                float t = i / 10f, x = k[0] + t * (k[2] - k[0]), y = k[1] + t * (k[3] - k[1]);
                assertTrue(distToLine(approach, x, y) > 4 && distToLine(exitWest, x, y) > 4);
            }
        }
    }

    @Test public void midTurnHeadingAtSharpCornerKeepsWallAlive() {
        RoadGraph g = crossing();
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in1 = input(g, 0, 60, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 40, "Right Road", 0));
        NavMatcher.GuidanceWall w1 = m.match(in1);
        assertNotNull(m.reason, w1);

        // Inside the corner vertex, heading 45 deg between approach (0 deg) and exit (90 deg)
        NavMatcher.Input in2 = input(g, 1, 99, 45f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 0, "Right Road", 0));
        in2.nowMs = in1.nowMs + 3000L;
        in2.fixMs = in2.nowMs - 200L;
        in2.headingMs = in2.fixMs;
        in2.navMs = in2.nowMs - 200L;
        NavMatcher.GuidanceWall w2 = m.match(in2);
        assertNotNull("mid-turn 45 deg heading stays on road: " + m.reason, w2);
    }

    @Test public void blockersDoNotGuardRoundaboutExitsWhenOnRing() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        // Car is already on the south-east arc of the roundabout ring heading ~45 deg;
        // distant maneuver ahead must not make blockers() guess and block roundabout exits.
        float r = 22f;
        double a = Math.toRadians(22.5);
        float x = (float) (r * Math.sin(a)), y = (float) (150f - r * Math.cos(a));
        NavMatcher.Input in = input(g, x, y, 67.5f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Elsewhere", 0));
        assertTrue("roundabout exits must not be blocked on guesswork", m.blockers(in, null).isEmpty());
    }

    @Test public void blockersDoNotHopAcrossDualCarriagewayCrossoverStub() {
        // Two parallel one-way carriageways 6 m apart linked by a 6 m crossover stub, plus a side road off the far carriageway
        RoadGraph g = graph(
                road("Main", MvtDecoder.CLS_TERTIARY, true, 0, -200, 0, 60),
                road("Main", MvtDecoder.CLS_TERTIARY, true, 0, 60, 0, 300),
                road("Main", MvtDecoder.CLS_TERTIARY, true, -6, 300, -6, 60),
                road("Main", MvtDecoder.CLS_TERTIARY, true, -6, 60, -6, -200),
                road("Link", MvtDecoder.CLS_SECONDARY, false, 0, 60, -6, 60),
                street("Side", -6, 60, -100, 60));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 250, "Elsewhere", 0));
        float[] parallelCarriageway = {-6, -200, -6, 300};
        for (float[] b : m.blockers(in, null)) {
            for (int i = 0; i <= 10; i++) {
                float t = i / 10f;
                assertTrue("blocker must stay clear of parallel carriageway",
                        distToLine(parallelCarriageway, b[0] + t * (b[2] - b[0]), b[1] + t * (b[3] - b[1])) > 4.0);
            }
        }
    }

    @Test public void blockersSkipHigherClassArterialAcrossNameDropAndShortAhead() {
        // Driving north on major arterial (cls 5) that continues as lower-class street (cls 4) with a different name,
        // while a higher-class arterial (cls 5) crosses east-west at y = 60.
        RoadGraph g = graph(
                road("ArterialA", MvtDecoder.CLS_TRUNK, true, 0, -200, 0, 60),
                road("NarrowSide", MvtDecoder.CLS_PRIMARY, true, 0, 60, 0, 300),
                road("ArterialB", MvtDecoder.CLS_TRUNK, true, 0, 60, 200, 60));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 250, "Elsewhere", 0));
        assertTrue("higher-class arterial across name/class drop is not blocked", m.blockers(in, null).isEmpty());

        // Also verify blockers() does not freshly emit guards < 15 m ahead of a junction
        List<float[]> close = blockersFor(exits(), 50f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 250, "Cross", 0), false);
        assertTrue("no fresh blockers within 15 m of junction at y=60", close.isEmpty());
    }

    @Test public void angledSideStreetGuardSitsOnMainRoadEdge() {
        // 60-deg angled side street off Main at (0, 60); the guard should hug the kerb rather than sitting 10+ m down the side road
        float sideX = (float) (200.0 * Math.sin(Math.toRadians(60.0)));
        float sideY = 60f + (float) (200.0 * Math.cos(Math.toRadians(60.0)));
        RoadGraph g = graph(
                street("Main", 0, -300, 0, 60),
                street("Main", 0, 60, 0, 300),
                street("Main", 0, 300, 0, 600),
                street("AngledSide", 0, 60, sideX, sideY),
                street("Cross", 0, 300, 300, 300));
        List<float[]> b = blockersFor(g, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0), false);
        assertEquals(1, b.size());
        float[] k = b.get(0);
        float midX = (k[0] + k[2]) / 2f, midY = (k[1] + k[3]) / 2f;
        double distFromJunction = Math.hypot(midX, midY - 60f);
        assertTrue("60-deg side street guard must sit near main road edge, was " + distFromJunction + " m",
                distFromJunction <= 6.5);
        float[] main = {0, -300, 0, 600};
        for (int i = 0; i <= 10; i++) {
            float t = i / 10f, x = k[0] + t * (k[2] - k[0]), y = k[1] + t * (k[3] - k[1]);
            assertTrue("guard stays clear of main road", distToLine(main, x, y) > 4.5);
        }
        assertTrue("chevrons point along the northbound route", k[3] > k[1]);
    }

    @Test public void narrowOneWaySideStreetGetsWideGuardWithoutEncroachingOnRoute() {
        // 1) Narrow one-way minor side street peeling off at 45 deg: >= 7.5 m wide and >= 4.6 m from Main.
        float sideX = (float) (60.0 * Math.sin(Math.toRadians(45.0)));
        float sideY = 60f + (float) (60.0 * Math.cos(Math.toRadians(45.0)));
        RoadGraph g = graph(
                street("Main", 0, -300, 0, 60),
                street("Main", 0, 60, 0, 300),
                street("Main", 0, 300, 0, 600),
                road("NarrowOneWay", MvtDecoder.CLS_MINOR, true, 0, 60, sideX, sideY),
                street("Cross", 0, 300, 300, 300));
        List<float[]> b = blockersFor(g, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0), false);
        assertEquals(1, b.size());
        float[] k = b.get(0);
        double width = Math.hypot(k[2] - k[0], k[3] - k[1]);
        assertTrue("narrow one-way guard must be >= 7.5 m wide, was " + width, width >= 7.5);
        float[] main = {0, -300, 0, 600};
        for (int i = 0; i <= 10; i++) {
            float t = i / 10f, x = k[0] + t * (k[2] - k[0]), y = k[1] + t * (k[3] - k[1]);
            assertTrue("guard stays >= 4.6 m clear of main road", distToLine(main, x, y) >= 4.59);
        }

        // 2) Pinched 35 deg ramp (16 m long) where symmetric fullHalf cannot fit: asymmetric extension reaches >= 8.0 m.
        float rX = (float) (16.0 * Math.sin(Math.toRadians(35.0)));
        float rY = 60f + (float) (16.0 * Math.cos(Math.toRadians(35.0)));
        RoadGraph.Line shortRamp = new RoadGraph.Line(new float[]{0, 60, rX, rY}, MvtDecoder.CLS_MINOR, true, true, false, false, "Ramp", "");
        RoadGraph g2 = graph(
                street("Main", 0, -300, 0, 60),
                street("Main", 0, 60, 0, 300),
                street("Main", 0, 300, 0, 600),
                shortRamp,
                street("Cross", 0, 300, 300, 300));
        List<float[]> b2 = blockersFor(g2, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0), false);
        assertEquals(1, b2.size());
        float[] k2 = b2.get(0);
        double width2 = Math.hypot(k2[2] - k2[0], k2[3] - k2[1]);
        assertTrue("asymmetric guard on pinched ramp must be >= 8.0 m wide, was " + width2, width2 >= 8.0);
        for (int i = 0; i <= 10; i++) {
            float t = i / 10f, x = k2[0] + t * (k2[2] - k2[0]), y = k2[1] + t * (k2[3] - k2[1]);
            assertTrue("asymmetric guard stays >= 4.6 m clear of main road", distToLine(main, x, y) >= 4.59);
        }
    }

    // ------------------------------------------------------------------ Issue 1: wrong-way / 5m-too-early fixes

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        long u = v;
        while ((u & ~0x7FL) != 0L) {
            out.write((int) ((u & 0x7FL) | 0x80L));
            u >>>= 7;
        }
        out.write((int) u);
    }

    private static byte[] strVal(String s) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] sb = s.getBytes(StandardCharsets.UTF_8);
        writeVarint(b, (1 << 3) | 2);
        writeVarint(b, sb.length);
        b.write(sb);
        return b.toByteArray();
    }

    private static byte[] lineGeom(int x0, int y0, int x1, int y1) throws IOException {
        ByteArrayOutputStream gb = new ByteArrayOutputStream();
        int[] cmds = {(1 << 3) | 1, (x0 << 1) ^ (x0 >> 31), (y0 << 1) ^ (y0 >> 31),
                (1 << 3) | 2, ((x1 - x0) << 1) ^ ((x1 - x0) >> 31), ((y1 - y0) << 1) ^ ((y1 - y0) >> 31)};
        for (int c : cmds) writeVarint(gb, c);
        return gb.toByteArray();
    }

    private static byte[] mvtFeat(int[] tags, byte[] geom) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        ByteArrayOutputStream tb = new ByteArrayOutputStream();
        for (int t : tags) writeVarint(tb, t);
        writeVarint(f, (2 << 3) | 2); writeVarint(f, tb.size()); tb.writeTo(f);
        writeVarint(f, (3 << 3) | 0); writeVarint(f, 2);
        writeVarint(f, (4 << 3) | 2); writeVarint(f, geom.length); f.write(geom);
        return f.toByteArray();
    }

    @Test public void accessNoWayIsIgnoredByMvtDecoder() throws Exception {
        ByteArrayOutputStream layer = new ByteArrayOutputStream();
        writeVarint(layer, (15 << 3) | 0); writeVarint(layer, 2);
        byte[] nameBytes = "transportation".getBytes(StandardCharsets.UTF_8);
        writeVarint(layer, (1 << 3) | 2); writeVarint(layer, nameBytes.length); layer.write(nameBytes);
        byte[] fNo = mvtFeat(new int[]{0, 0, 1, 1}, lineGeom(1000, 1000, 2000, 1000));
        byte[] fOk = mvtFeat(new int[]{0, 2, 1, 3}, lineGeom(1000, 2000, 2000, 2000));
        writeVarint(layer, (2 << 3) | 2); writeVarint(layer, fNo.length); layer.write(fNo);
        writeVarint(layer, (2 << 3) | 2); writeVarint(layer, fOk.length); layer.write(fOk);
        for (String k : Arrays.asList("class", "access")) {
            byte[] kb = k.getBytes(StandardCharsets.UTF_8);
            writeVarint(layer, (3 << 3) | 2); writeVarint(layer, kb.length); layer.write(kb);
        }
        for (byte[] v : Arrays.asList(strVal("minor"), strVal("no"), strVal("primary"), strVal("yes"))) {
            writeVarint(layer, (4 << 3) | 2); writeVarint(layer, v.length); layer.write(v);
        }
        ByteArrayOutputStream tile = new ByteArrayOutputStream();
        byte[] lb = layer.toByteArray();
        writeVarint(tile, (3 << 3) | 2); writeVarint(tile, lb.length); tile.write(lb);
        byte[] raw = tile.toByteArray();

        MvtDecoder.DecodedTile dec = MvtDecoder.decode(raw, 14, 9326, 4742);
        assertEquals(1, dec.roads.size());
        assertEquals(MvtDecoder.CLS_PRIMARY, dec.roads.get(0).roadClass);

        MvtDecoder.DecodedTile comp = CompactTile.decode(CompactTile.compactMvt(raw, false), 14, 9326, 4742);
        assertEquals(1, comp.roads.size());
        assertEquals(MvtDecoder.CLS_PRIMARY, comp.roads.get(0).roadClass);
    }

    @Test public void leftTurnOntoDividedRoadSkipsUntaggedNearCarriagewayForFarOneway() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 95),
                street("Main", 0, 95, 0, 101),
                street("Main", 0, 101, 0, 300),
                road("Boulevard", MvtDecoder.CLS_TERTIARY, false, -200, 95, 0, 95, 200, 95),
                road("Boulevard", MvtDecoder.CLS_TERTIARY, true, 200, 101, 0, 101, -200, 101));
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 100, "Boulevard", 0)));
        assertNotNull(m.reason, w);
        assertNotNull(w.turnNode);
        assertEquals("must choose far one-way carriageway at y=101, not near y=95", 101f, w.turnNode.y, 0.5f);
        assertTrue("wall exit runs at y~101", w.xy[w.xy.length - 1] > 97f);
    }

    @Test public void ambiguousSplitAtNearNodeStillDiscoversRealTurnFiveMetersFurther() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 95),
                street("Main", 0, 95, 0, 100),
                street("Main", 0, 100, 0, 300),
                street("Main", 0, 95, 3, 120),
                street("", 0, 95, -150, 95),
                street("", 0, 100, -150, 100));
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 98, "", 0)));
        // Ambiguous split at y=95 must not hide y=100; if both compete equally, matcher fails safe (null)
        // rather than letting y=95 win unopposed!
        if (w != null && w.turnNode != null) {
            assertEquals("if resolved via RHT far carriageway rule, must pick far y=100", 100f, w.turnNode.y, 0.5f);
        }
    }

    @Test public void shortStubIntoIncomingOnewayStreetIsRejected() {
        // Short 8 m stub at y=95 terminating at an incoming-only oneway street at (-8, 95) -> zero onward exits
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 95),
                street("Main", 0, 95, 0, 100),
                street("Main", 0, 100, 0, 300),
                street("Stub", 0, 95, -8, 95),
                road("OneWay", MvtDecoder.CLS_MINOR, true, -8, 200, -8, 95),
                street("Target", 0, 100, -200, 100));
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 98, "", 0)));
        assertNotNull(m.reason, w);
        assertEquals("short stub into incoming oneway rejected in favor of y=100", 100f, w.turnNode.y, 0.5f);
    }

    @Test public void wallCornerDoesNotCutFiveMetersEarlyAcrossNearCarriageway() {
        RoadGraph g = graph(
                street("Approach", 0, 0, 0, 106),
                street("Approach", 0, 106, 0, 300),
                street("Exit", 0, 106, -60, 106));
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 6, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 100, "Exit", 0)));
        assertNotNull(m.reason, w);
        for (int i = 0; i + 1 < w.xy.length; i += 2) {
            float wx = w.xy[i], wy = w.xy[i + 1];
            if (Math.abs(wx) > 4.0f) {
                assertTrue("wall corner cut early at (" + wx + ", " + wy + ")", wy >= 101.5f);
            }
        }
    }

    // ------------------------------------------------------------------ Issue 2: distant arrow stability

    @Test public void distantManeuverDoesNotDropBetweenFiftyMeterAaQuantizationSteps() {
        RoadGraph g = graph(
                street("Main", 0, -100, 0, 60),
                street("Main", 0, 60, 0, 250),
                street("Main", 0, 250, 0, 450),
                street("Side", 0, 60, 150, 60),
                street("Target", 0, 250, 200, 250));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 250, "Target", 0));
        in.speedMps = 7f;
        in.navMs = in.nowMs - 8_000L;
        NavMatcher.GuidanceWall w = m.match(in);
        assertNotNull("250m step at 7 m/s for 8 s must stay alive: " + m.reason, w);
        assertFalse("blockers must stay alive too", m.blockers(in, w).isEmpty());

        NavMatcher.Input nearStale = input(g, 0, 150, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Target", 0));
        nearStale.speedMps = 14f;
        nearStale.navMs = nearStale.nowMs - 9_000L;
        assertNull("100m step stale at 9 s must still refuse", new NavMatcher().match(nearStale));
    }

    @Test public void lockedWallHysteresisSurvivesTransientPosteriorAndAccuracyDip() {
        RoadGraph g = crossing();
        NavFeed.NavInfo nav = turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0);

        NavMatcher cold = new NavMatcher();
        NavMatcher.Input coldBad = input(g, 0, 0, 0f, nav);
        coldBad.accuracyM = 18f;
        assertNull("cold start at 18 m accuracy must refuse", cold.match(coldBad));

        NavMatcher m = new NavMatcher();
        assertNotNull(m.match(input(g, 0, 0, 0f, nav)));
        NavMatcher.Input spike = input(g, 0, 10, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 90, "Right Road", 0));
        spike.nowMs += 1000L;
        spike.fixMs = spike.nowMs - 200L;
        spike.headingMs = spike.fixMs;
        spike.navMs = spike.nowMs - 200L;
        spike.accuracyM = 18f;
        assertNotNull("locked wall must survive 1-fix accuracy spike to 18 m: " + m.reason, m.match(spike));
    }

    // ------------------------------------------------------------------ Issue 3: complexJunction criteria

    @Test public void complexJunctionFlagsHairpinFiveWayDualYAndStaggeredButNotSimpleCrossing() {
        // 1. Simple 4-way 90-deg crossing -> NOT complex
        NavMatcher m1 = new NavMatcher();
        NavMatcher.GuidanceWall simple = m1.match(input(crossing(), 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0)));
        assertNotNull(simple);
        assertFalse(simple.complexJunction);

        // 2. 120-deg sharp hairpin -> complex
        float hx = (float) (120 * Math.sin(Math.toRadians(120))), hy = 100f + (float) (120 * Math.cos(Math.toRadians(120)));
        RoadGraph gHairpin = graph(street("Main", 0, -200, 0, 100), street("Main", 0, 100, 0, 300), street("Hairpin", 0, 100, hx, hy));
        NavMatcher.GuidanceWall hairpin = new NavMatcher().match(input(gHairpin, 0, 0, 0f,
                turn(NavFeed.TURN_SHARP_TURN, NavFeed.SIDE_RIGHT, 100, "Hairpin", 0)));
        assertNotNull(hairpin);
        assertTrue(hairpin.complexJunction);

        // 3. 5-way junction (outArms >= 4) -> complex
        RoadGraph gFive = graph(
                street("Main", 0, -200, 0, 100), street("Main", 0, 100, 0, 300),
                street("Right", 0, 100, 200, 100), street("Left", 0, 100, -200, 100),
                street("Diag", 0, 100, 120, 220));
        NavMatcher.GuidanceWall fiveWay = new NavMatcher().match(input(gFive, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right", 0)));
        assertNotNull(fiveWay);
        assertTrue(fiveWay.complexJunction);

        // 4. Dual-exit same-side Y-split (sameSideArms >= 2) -> complex
        RoadGraph gY = graph(
                street("Main", 0, -200, 0, 100), street("Main", 0, 100, 0, 300),
                street("RightA", 0, 100, 120, 180), street("RightB", 0, 100, 180, 100));
        NavMatcher.GuidanceWall ySplit = new NavMatcher().match(input(gY, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "RightB", 0)));
        assertNotNull(ySplit);
        assertTrue(ySplit.complexJunction);

        // 5. Short <= 35 m exit with > 45 deg follow-on bend -> complex
        RoadGraph gStag = graph(
                street("Main", 0, -200, 0, 100), street("Main", 0, 100, 0, 300),
                street("Jog", 0, 100, 20, 100), street("Next", 20, 100, 20, 250));
        NavMatcher.GuidanceWall stag = new NavMatcher().match(input(gStag, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Jog", 0)));
        assertNotNull(stag);
        assertTrue(stag.complexJunction);
    }

    // ------------------------------------------------------------------ 3D Road-Surface Route Highlight

    @Test public void routeHighlightCoversLockedTurnWithoutOvershootingSecondTurn() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 100),
                street("Main", 0, 100, 0, 300),
                street("FirstTurn", 0, 100, 28, 100),
                street("SecondTurn", 28, 100, 28, 220),
                street("WrongBranch", 28, 100, 120, 100));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "FirstTurn", 0));
        NavMatcher.GuidanceWall w = m.match(in);
        assertNotNull(w);
        NavMatcher.NavRoute route = m.route(in, w);
        assertNotNull(route);
        assertTrue(route.hasManeuver);
        assertTrue(route.carAlongM >= 13.5f && route.carAlongM <= 14.5f);
        for (int i = 0; i + 1 < route.xy.length; i += 2) {
            assertTrue("route must stop at FirstTurn end (x=28), saw x=" + route.xy[i], route.xy[i] <= 28.5f);
        }
    }

    @Test public void routeHighlightTracesRoundaboutRingToRequestedExitOnly() {
        RoadGraph g = roundabout();
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f,
                turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 128, "West Road", 3));
        NavMatcher.GuidanceWall w = m.match(in);
        assertNotNull(w);
        NavMatcher.NavRoute route = m.route(in, w);
        assertNotNull(route);
        assertTrue(route.hasManeuver);
        assertTrue("3rd exit ends west", route.xy[route.xy.length - 2] < -30f);
    }

    @Test public void routeHighlightUsesRegime2BeforeDistantManeuverAndStopsBeforeFork() {
        RoadGraph g = graph(
                street("Main", 0, -100, 0, 120),
                street("Main", 0, 120, -20, 240),
                street("Main", 0, 120, 20, 240));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 320, "Elsewhere", 0));
        NavMatcher.NavRoute route = m.route(in, null);
        assertNotNull(route);
        assertFalse(route.hasManeuver);
        float maxY = -Float.MAX_VALUE;
        for (int i = 1; i < route.xy.length; i += 2) maxY = Math.max(maxY, route.xy[i]);
        assertTrue("must stop ~4 m before ambiguous fork at y=120, saw maxY=" + maxY, maxY <= 116.5f);
    }

    @Test public void routeHighlightReturnsNullOnAmbiguousStalePoorAccuracyOrInactiveNav() {
        RoadGraph g = crossing();
        NavMatcher m = new NavMatcher();
        NavMatcher.Input badAcc = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0));
        badAcc.accuracyM = 20f;
        assertNull(m.route(badAcc, null));

        NavMatcher.Input inactive = input(g, 0, 0, 0f, new NavFeed.NavInfo(false, "", "", -1, 0, 0, 0, 0, null));
        assertNull(m.route(inactive, null));

        NavMatcher.Input stale = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0));
        stale.navMs = stale.nowMs - 9_000L;
        assertNull(m.route(stale, null));

        RoadGraph rb = roundabout();
        NavMatcher.Input onRing = input(rb, 22f, 150f, 0f, turn(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 300, "", 2));
        assertNull("on roundabout without locked exit must return null", new NavMatcher().route(onRing, null));
    }

    // ------------------------------------------------------------------ multi-step & currentRoad

    @Test public void backToBackTurnsWithUpcomingStepsProduceExtraWallAndExtendedRoute() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 100),
                street("Main", 0, 100, 0, 300),
                street("FirstTurn", 0, 100, 28, 100),
                street("SecondTurn", 28, 100, 28, 220),
                street("WrongBranch", 28, 100, 120, 100));
        NavMatcher m = new NavMatcher();
        List<NavFeed.Step> steps = Arrays.asList(
                new NavFeed.Step("SecondTurn", NavFeed.TURN_TURN, 0, -90));
        NavFeed.NavInfo nav = new NavFeed.NavInfo(
                true, "FirstTurn", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "Main", null, steps);
        NavMatcher.Input in = input(g, 0, 0, 0f, nav);
        NavMatcher.GuidanceWall w = m.match(in);
        assertNotNull(w);
        assertEquals(1, w.extraWalls.size());
        float[] ew = w.extraWalls.get(0);
        assertTrue(ew.length >= 8);
        // Second turn goes north from (28, 100) onto SecondTurn (y > 110)
        assertTrue("extraWall should extend onto SecondTurn, end y=" + ew[ew.length - 1],
                ew[ew.length - 1] > 110f);

        NavMatcher.NavRoute route = m.route(in, w);
        assertNotNull(route);
        assertTrue(route.hasManeuver);
        float maxY = -Float.MAX_VALUE;
        for (int i = 1; i < route.xy.length; i += 2) maxY = Math.max(maxY, route.xy[i]);
        assertTrue("extended route must curve onto SecondTurn (y > 120), saw maxY=" + maxY, maxY > 120f);
    }

    @Test public void ambiguousOrContradictoryUpcomingStepsFailClosed() {
        // Two unnamed left turns within 120m -> ambiguous, no extraWall
        RoadGraph gAmb = graph(
                street("Main", 0, -200, 0, 100),
                street("FirstTurn", 0, 100, 30, 100),
                street("", 30, 100, 80, 100),
                street("", 30, 100, 30, 200),
                street("", 80, 100, 80, 200));
        NavMatcher m1 = new NavMatcher();
        NavFeed.NavInfo navAmb = new NavFeed.NavInfo(
                true, "FirstTurn", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "Main", null,
                Arrays.asList(new NavFeed.Step("", NavFeed.TURN_TURN, 0, -90)));
        NavMatcher.GuidanceWall w1 = m1.match(input(gAmb, 0, 0, 0f, navAmb));
        assertNotNull(w1);
        assertTrue("ambiguous upcoming step must fail closed", w1.extraWalls.isEmpty());

        // Contradictory road name -> no extraWall
        RoadGraph gContra = graph(
                street("Main", 0, -200, 0, 100),
                street("FirstTurn", 0, 100, 28, 100),
                street("SecondTurn", 28, 100, 28, 220),
                street("WrongBranch", 28, 100, 120, 100));
        NavMatcher m2 = new NavMatcher();
        NavFeed.NavInfo navContra = new NavFeed.NavInfo(
                true, "FirstTurn", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "Main", null,
                Arrays.asList(new NavFeed.Step("CompletelyDifferent", NavFeed.TURN_TURN, 0, -90)));
        NavMatcher.GuidanceWall w2 = m2.match(input(gContra, 0, 0, 0f, navContra));
        assertNotNull(w2);
        assertTrue("contradictory upcoming step must fail closed", w2.extraWalls.isEmpty());
    }

    @Test public void currentRoadPriorDisambiguatesParallelRoads() {
        RoadGraph g = graph(
                street("Alpha Ave", -4, -100, -4, 300),
                street("Beta Ave", 4, -100, 4, 300),
                street("Cross St", 4, 100, 150, 100));
        // Equidistant (x = 0) between Alpha Ave (x = -4) and Beta Ave (x = +4): ambiguous without currentRoad
        NavFeed.NavInfo noRoad = new NavFeed.NavInfo(
                true, "Cross St", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "", null, null);
        assertNull(new NavMatcher().match(input(g, 0, 0, 0f, noRoad)));

        // With currentRoad = "Beta Ave", soft prior disambiguates onto Beta Ave and locks the turn onto Cross St
        NavFeed.NavInfo withRoad = new NavFeed.NavInfo(
                true, "Cross St", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "Beta Ave", null, null);
        NavMatcher.GuidanceWall w = new NavMatcher().match(input(g, 0, 0, 0f, withRoad));
        assertNotNull("currentRoad prior should disambiguate parallel roads", w);
        assertEquals("Cross St", w.exitEdge.name);
    }

    @Test public void upcomingStepUnsignedTurnAngle270MatchesLeftTurnAndAmbiguousAnglesFailClosed() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 100),
                street("Main", 0, 100, 0, 300),
                street("FirstTurn", 0, 100, 28, 100),
                street("SecondTurn", 28, 100, 28, 220),
                street("WrongBranch", 28, 100, 120, 100));
        // 270 deg in unsigned AAP protobuf encoding = -90 deg (left turn)
        NavFeed.NavInfo nav270 = new NavFeed.NavInfo(
                true, "FirstTurn", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                null, -1, null, "Main", null,
                Arrays.asList(new NavFeed.Step("SecondTurn", NavFeed.TURN_TURN, 0, 270)));
        NavMatcher.GuidanceWall w270 = new NavMatcher().match(input(g, 0, 0, 0f, nav270));
        assertNotNull(w270);
        assertEquals("unsigned 270 deg should match left turn", 1, w270.extraWalls.size());

        // 180 deg / 360 deg are ambiguous for regular turns -> must fail closed
        for (int badAngle : new int[]{0, 180, 360}) {
            NavFeed.NavInfo navBad = new NavFeed.NavInfo(
                    true, "FirstTurn", "100 m", 100, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90,
                    null, -1, null, "Main", null,
                    Arrays.asList(new NavFeed.Step("SecondTurn", NavFeed.TURN_TURN, 0, badAngle)));
            NavMatcher.GuidanceWall wBad = new NavMatcher().match(input(g, 0, 0, 0f, navBad));
            assertNotNull(wBad);
            assertTrue("angle " + badAngle + " must fail closed", wBad.extraWalls.isEmpty());
        }
    }

    @Test public void buildWallWithExtraWallPreservesUvFadeAndChevronScaleAcrossMismatchedLengths() {
        float period = MapStageLayer.CHEVRON_PERIOD_M;
        float[] primary = {0f, 0f, 0f, 20f, 0f, 40f};           // 40 m
        float[] longerExtra = {10f, 0f, 10f, 30f, 10f, 60f};    // 60 m
        NavMatcher.GuidanceWall wall = new NavMatcher.GuidanceWall(
                0.0, 0.0, 1.0, primary, 1f, "multi",
                java.util.Collections.emptyList(), null, null, 90f, 0f, false, null,
                java.util.Collections.singletonList(longerExtra));

        MapMesh mesh = MapMesh.buildWall(wall, MapStageLayer.WALL_HEIGHT_M, period);
        assertEquals("lengthM must cover longest wall so extra wall is not clipped", 60f, mesh.lengthM, 1e-4f);
        assertTrue(mesh.vertexCount > 0 && mesh.vertexCount <= 60_000);

        java.nio.ByteBuffer vb = mesh.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder());
        // Primary wall starts at u = 0 and reaches u = 60 / period at its end (smooth fade on both ends)
        float uPrimaryStart = vb.getFloat(12);
        assertEquals(0f, uPrimaryStart, 1e-4f);
        // Find end of primary wall (last vertex with x near 0) and start/end of extra wall (x near -10)
        float maxPrimaryU = -1f, minExtraU = Float.MAX_VALUE, maxExtraU = -1f;
        for (int i = 0; i < mesh.vertexCount; i++) {
            float x = vb.getFloat(i * MapMesh.STRIDE);
            float u = vb.getFloat(i * MapMesh.STRIDE + 12);
            if (Math.abs(x) < 1f) {
                if (u > maxPrimaryU) maxPrimaryU = u;
            } else if (Math.abs(x + 10f) < 1f) {
                if (u < minExtraU) minExtraU = u;
                if (u > maxExtraU) maxExtraU = u;
            }
        }
        assertEquals("primary wall far end must reach longest/period for smooth fade", 60f / period, maxPrimaryU, 1e-3f);
        assertEquals("extra wall start must begin at u = 0", 0f, minExtraU, 1e-4f);
        assertEquals("extra wall end must reach longest/period", 60f / period, maxExtraU, 1e-3f);
    }

    @Test public void stationaryGpsJitterAtRedLightDoesNotFlipToParallelRoadOrDropWall() {
        RoadGraph g = graph(
                street("Main Street", 0, -200, 0, 100),
                street("Main Street", 0, 100, 0, 400),
                street("Right Road", 0, 100, 300, 100),
                street("Parallel Service", 10, -200, 10, 400));
        NavMatcher m = new NavMatcher();
        NavFeed.NavInfo nav = turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 60, "Right Road", 0);

        // Driving cleanly on Main Street approaching the light at y=40
        NavMatcher.Input in = input(g, 0f, 40f, 0f, nav);
        in.speedMps = 8f;
        assertNotNull("locked wall while approaching", m.match(in));

        // Stopped at the red light (speedMps = 0): GPS jitters up to 6 m toward Parallel Service over 5 fixes
        float[] jitterX = {3.5f, 5.2f, 6.0f, 4.8f, 5.5f};
        float[] jitterY = {41.0f, 38.5f, 42.0f, 39.0f, 40.5f};
        for (int i = 0; i < jitterX.length; i++) {
            NavMatcher.Input stopIn = input(g, jitterX[i], jitterY[i], (i % 2 == 0 ? 8f : 354f), nav);
            stopIn.speedMps = 0f;
            stopIn.accuracyM = 7f;
            stopIn.nowMs = 100_000L + (i + 1) * 1000L;
            stopIn.fixMs = stopIn.nowMs - 100L;
            stopIn.headingMs = stopIn.fixMs;
            stopIn.navMs = 99_800L;
            NavMatcher.GuidanceWall w = m.match(stopIn);
            assertNotNull("wall must stay steady while stopped at jitter tick " + i + ": " + m.reason, w);
        }
    }

    // ------------------------------------------------------------------ Turn classification, road names & side-road guards

    @Test public void nameConfirmedSlightTurnMatchesNinetyDegreeTurnWhileUnnamedStillRefuses() {
        RoadGraph g = crossing();
        // Unnamed slight turn at 90 deg must still refuse (fail-closed)
        assertNull(new NavMatcher().match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_RIGHT, 100, "", 0))));
        // Name-confirmed slight turn onto Right Road matches cleanly instead of missing the turn
        NavMatcher m = new NavMatcher();
        NavMatcher.GuidanceWall w = m.match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_RIGHT, 100, "Right Road", 0)));
        assertNotNull("name-confirmed slight turn at 90 deg should match: " + m.reason, w);
        assertEquals("Right Road", w.exitEdge.name);
    }

    @Test public void streetAbbreviationsMultiNamesAndDiacriticsMatchWithoutWeakeningContradictions() {
        RoadGraph g = graph(
                street("Main Street", 0, -200, 0, 100),
                street("Main Street", 0, 100, 0, 400),
                street("Oak Road", 0, 100, 250, 100),
                street("Lönnrotinkatu", 0, 100, -250, 100));

        // Abbreviation: "Oak Rd" matches "Oak Road"
        NavMatcher m1 = new NavMatcher();
        assertNotNull("Oak Rd should match Oak Road: " + m1.reason,
                m1.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "Oak Rd", 0))));

        // Multi-name with slash: "E75 / Oak Road" matches "Oak Road"
        NavMatcher m2 = new NavMatcher();
        assertNotNull("E75 / Oak Road should match Oak Road: " + m2.reason,
                m2.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "E75 / Oak Road", 0))));

        // Diacritic folding: "Lonnrotinkatu" matches "Lönnrotinkatu"
        NavMatcher m3 = new NavMatcher();
        assertNotNull("Lonnrotinkatu should match Lönnrotinkatu: " + m3.reason,
                m3.match(input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 100, "Lonnrotinkatu", 0))));

        // Contradictory name must still fail closed
        assertNull(new NavMatcher().match(input(g, 0, 0, 0f,
                turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 100, "E75 / Totally Different", 0))));

        // Highway ref with space ("E 75") must match "E75"
        assertEquals("e75", NavMatcher.normalize("E 75"));
        assertEquals("e75", NavMatcher.normalize("E75"));
    }

    @Test public void publicServiceSideRoadsAreGuardedSafelyWithoutTouchingRoute() {
        RoadGraph g = graph(
                street("Main", 0, -200, 0, 60),
                street("Main", 0, 60, 0, 300),
                street("Main", 0, 300, 0, 500),
                road("Alley", MvtDecoder.CLS_SERVICE, false, 0, 60, 80, 60),
                road("ParkingAccess", MvtDecoder.CLS_SERVICE, false, 0, 60, -80, 60),
                street("Cross", 0, 300, 250, 300));
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0));
        List<float[]> b = m.blockers(in, null);
        assertEquals("both public service side roads should be guarded", 2, b.size());
        float[] main = {0, -200, 0, 500};
        for (float[] k : b) {
            for (int i = 0; i <= 10; i++) {
                float t = i / 10f;
                double d = distToLine(main, k[0] + t * (k[2] - k[0]), k[1] + t * (k[3] - k[1]));
                assertTrue("service guard must stay >= 5.0 m clear of Main, was " + d, d >= 5.0);
            }
        }

        // Shallow (< 40 deg) service frontage lane must NOT be guarded
        RoadGraph gShallow = graph(
                street("Main", 0, -200, 0, 60),
                street("Main", 0, 60, 0, 300),
                road("Frontage", MvtDecoder.CLS_SERVICE, false, 0, 60, 20, 140));
        assertTrue("shallow service road must fail closed",
                new NavMatcher().blockers(input(gShallow, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0)), null).isEmpty());
    }

    @Test public void navAliveHeartbeatKeepsBlockersAndRouteAliveAcrossQuantizationSteps() {
        RoadGraph g = exits();
        NavMatcher m = new NavMatcher();
        NavMatcher.Input in = input(g, 0, 0, 0f, turn(NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT, 300, "Cross", 0));
        in.speedMps = 10f;
        in.navMs = in.nowMs - 15_000L;      // distance value last changed 15 s ago (would be stale on navMs alone)
        in.navAliveMs = in.nowMs - 500L;    // AA heartbeat arrived 0.5 s ago
        assertFalse("live heartbeat keeps blockers active", m.blockers(in, null).isEmpty());
        assertNotNull("live heartbeat keeps route highlight active", m.route(in, null));
    }
}
