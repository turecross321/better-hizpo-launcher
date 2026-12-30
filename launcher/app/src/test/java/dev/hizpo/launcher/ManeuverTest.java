package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ManeuverTest {
    @Test public void roundaboutExitsGoRoundTheRightWayWhenDrivingOnTheRight() {
        // anticlockwise ring seen from above: first exit right, second straight on, third left, fourth back
        assertEquals(90f, Maneuver.exitAngle(1, true), 0.1f);
        assertEquals(0f, Maneuver.exitAngle(2, true), 0.1f);
        assertEquals(-90f, Maneuver.exitAngle(3, true), 0.1f);
        assertEquals(180f, Math.abs(Maneuver.exitAngle(4, true)), 0.1f);
    }

    @Test public void drivingOnTheLeftMirrorsTheRoundabout() {
        assertEquals(-90f, Maneuver.exitAngle(1, false), 0.1f);
        assertEquals(0f, Maneuver.exitAngle(2, false), 0.1f);
        assertEquals(90f, Maneuver.exitAngle(3, false), 0.1f);
    }

    @Test public void roundaboutFromTheEventUsesTheSideAndNumber() {
        Maneuver m = Maneuver.of(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT, 2, false);
        assertEquals(Maneuver.Kind.ROUNDABOUT, m.kind);
        assertTrue(m.anticlockwise);
        assertEquals(0f, m.exitAngleDeg, 0.1f);
        assertEquals("Roundabout, 2nd exit", m.caption);
        Maneuver left = Maneuver.of(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_LEFT, 1, true);
        assertTrue(!left.anticlockwise);
        assertEquals(-90f, left.exitAngleDeg, 0.1f);
        assertEquals("Roundabout, 1st exit", left.caption);
        assertEquals("Roundabout", Maneuver.of(NavFeed.TURN_ROUNDABOUT_ENTER, 0, 0, true).caption); // no number: no claim
    }

    @Test public void turnVariantsAreDistinguished() {
        assertEquals(Maneuver.Kind.TURN, Maneuver.of(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 0, true).kind);
        assertEquals(-1, Maneuver.of(NavFeed.TURN_TURN, NavFeed.SIDE_LEFT, 0, true).dir);
        assertEquals("Slight right", Maneuver.of(NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_RIGHT, 0, true).caption);
        assertEquals("Sharp left", Maneuver.of(NavFeed.TURN_SHARP_TURN, NavFeed.SIDE_LEFT, 0, true).caption);
        assertEquals("Keep left at the fork", Maneuver.of(NavFeed.TURN_FORK, NavFeed.SIDE_LEFT, 0, true).caption);
        assertEquals("Take the exit on the right", Maneuver.of(NavFeed.TURN_OFF_RAMP, NavFeed.SIDE_RIGHT, 0, true).caption);
        assertEquals(Maneuver.Kind.ON_RAMP, Maneuver.of(NavFeed.TURN_ON_RAMP, NavFeed.SIDE_RIGHT, 0, true).kind);
        assertEquals(Maneuver.Kind.MERGE, Maneuver.of(NavFeed.TURN_MERGE, NavFeed.SIDE_LEFT, 0, true).kind);
        assertEquals(Maneuver.Kind.DESTINATION, Maneuver.of(NavFeed.TURN_DESTINATION, 0, 0, true).kind);
    }

    @Test public void uTurnWithoutASideIsMadeOnTheInside() {
        assertEquals(-1, Maneuver.of(NavFeed.TURN_U_TURN, 0, 0, true).dir);
        assertEquals(1, Maneuver.of(NavFeed.TURN_U_TURN, 0, 0, false).dir);
        assertEquals(1, Maneuver.of(NavFeed.TURN_U_TURN, NavFeed.SIDE_RIGHT, 0, true).dir);
    }

    @Test public void ordinalsAndDistanceSplit() {
        assertEquals("11th", Maneuver.ordinal(11));
        assertEquals("22nd", Maneuver.ordinal(22));
        assertEquals("3rd", Maneuver.ordinal(3));
        assertArrayEquals(new String[]{"140", "m"}, Maneuver.splitDistance("140 m"));
        assertArrayEquals(new String[]{"1.2", "km"}, Maneuver.splitDistance("1.2 km"));
        assertArrayEquals(new String[]{"", ""}, Maneuver.splitDistance(null));
    }

    @Test public void navInfoNinetyDegreeSlightTurnRefinesToNormalTurn() {
        NavFeed.NavInfo slight90 = new NavFeed.NavInfo(true, "Main St", "100 m", 100,
                NavFeed.SIDE_RIGHT, NavFeed.TURN_SLIGHT_TURN, 0, 90, null);
        Maneuver m = Maneuver.of(slight90);
        assertEquals(Maneuver.Kind.TURN, m.kind);
        assertEquals(1, m.dir);
        assertEquals("Turn right", m.caption);

        NavFeed.NavInfo slight30 = new NavFeed.NavInfo(true, "Main St", "100 m", 100,
                NavFeed.SIDE_RIGHT, NavFeed.TURN_SLIGHT_TURN, 0, 30, null);
        assertEquals(Maneuver.Kind.SLIGHT, Maneuver.of(slight30).kind);
    }
}
