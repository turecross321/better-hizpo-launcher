package dev.hizpo.launcher;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class NavFeedTest {
    @Test public void onlyRepeatedActiveNavigationPacketsRefreshLiveness() {
        int[] counts = new int[2];
        NavFeed feed = new NavFeed(new NavFeed.Listener() {
            @Override public void onNavChanged(NavFeed.NavInfo info) { counts[0]++; }
            @Override public void onNavHeartbeat(long packetMs) { counts[1]++; }
        });
        feed.handlePacket(32, varint(1, 1));
        feed.handlePacket(32, varint(1, 1));
        feed.handlePacket(4, varint(1, 1)); // media
        assertArrayEquals(new int[]{1, 1}, counts);
        feed.clear();
        feed.handlePacket(32, varint(1, 2));
        feed.handlePacket(3, varint(1, 80)); // late distance after disconnect
        assertArrayEquals(new int[]{2, 1}, counts);
        assertFalse(feed.isNavigationActive());
        assertEquals(0L, feed.lastNavPacketMs());
    }

    @Test public void decodesAapV2NotificationAndCurrentPosition() {
        AtomicReference<NavFeed.NavInfo> latest = new AtomicReference<>();
        NavFeed feed = new NavFeed(new NavFeed.Listener() {
            @Override public void onNavChanged(NavFeed.NavInfo info) { latest.set(info); }
            @Override public void onMediaChanged(NavFeed.AaMedia media) { }
        });

        // Type 33: NavigationNotification (steps[0]: Turn Left onto Kungsgatan, angle 90; steps[1]: Vasagatan; dest: Blåsut)
        byte[] step0 = concat(
                msg(1, concat(varint(1, NavFeed.V2_TURN_NORMAL_LEFT), varint(2, 1), varint(3, 90))),
                msg(2, str(1, "Kungsgatan"))
        );
        byte[] step1 = concat(
                msg(1, varint(1, NavFeed.V2_TURN_NORMAL_RIGHT)),
                msg(2, str(1, "Vasagatan"))
        );
        byte[] dest0 = str(1, "Blåsut, Vänersborg");
        byte[] notif = concat(msg(1, step0), msg(1, step1), msg(2, dest0));
        feed.handlePacket(33, notif);

        // Type 34: NavigationCurrentPosition (step_distance 150 m / 18s; dest_distance 3200 m / 240s; current_road Drottninggatan)
        byte[] stepDist = concat(msg(1, concat(varint(1, 150), str(2, "150"), varint(3, 1))), varint(2, 18));
        byte[] destDist = concat(msg(1, varint(1, 3200)), varint(3, 240));
        byte[] pos = concat(msg(1, stepDist), msg(2, destDist), str(3, "Drottninggatan"));
        feed.handlePacket(34, pos);

        NavFeed.NavInfo info = latest.get();
        assertNotNull(info);
        assertTrue(info.active);
        assertEquals("Kungsgatan", info.road);
        assertEquals(NavFeed.TURN_TURN, info.turnEvent);
        assertEquals(NavFeed.SIDE_LEFT, info.turnSide);
        assertEquals("150 m", info.distance);
        assertEquals(150, info.distanceMeters);
        assertEquals(18, info.secondsToTurn);
        assertEquals(90, info.turnAngle);
        assertEquals("Drottninggatan", info.currentRoad);
        assertEquals(1, info.upcomingSteps.size());
        assertEquals(NavFeed.TURN_TURN, info.upcomingSteps.get(0).turnEvent);
        assertEquals(90, info.upcomingSteps.get(0).turnAngle);
        assertNotNull(info.tripProgress);
        assertEquals(3200, info.tripProgress.remainingMeters);
        assertEquals(240, info.tripProgress.etaSeconds);
        assertEquals("Blåsut, Vänersborg", info.tripProgress.destination);
        assertEquals("Vasagatan", info.tripProgress.thenText);
        assertTrue(feed.isNavigationActive());
        assertTrue(NavFeed.hasActiveNavigationSession(info, true));
        assertFalse(NavFeed.hasActiveNavigationSession(info, false));

        // Ending navigation (status = 2 INACTIVE) clears active session immediately
        feed.handlePacket(32, varint(1, 2));
        assertFalse(feed.isNavigationActive());
        assertFalse(NavFeed.hasActiveNavigationSession(latest.get(), true));
    }

    @Test public void mapsAllAapV2ManeuverTypesAndPreservesNormalNinetyDegreeTurns() {
        AtomicReference<NavFeed.NavInfo> latest = new AtomicReference<>();
        NavFeed feed = new NavFeed(latest::set);

        // Legacy 0x8004 normal right turn followed immediately by AAP v2 0x8006 TURN_NORMAL_RIGHT (8):
        // must remain TURN_TURN + SIDE_RIGHT (not misread as TURN_OFF_RAMP / slight turn!).
        feed.handlePacket(2, concat(str(1, "Storgatan"), varint(2, NavFeed.SIDE_RIGHT), varint(3, NavFeed.TURN_TURN)));
        byte[] v2Right = msg(1, concat(msg(1, varint(1, NavFeed.V2_TURN_NORMAL_RIGHT)), msg(2, str(1, "Storgatan"))));
        feed.handlePacket(33, v2Right);
        assertEquals(NavFeed.TURN_TURN, latest.get().turnEvent);
        assertEquals(NavFeed.SIDE_RIGHT, latest.get().turnSide);
        assertEquals(Maneuver.Kind.TURN, Maneuver.of(latest.get()).kind);

        // AAP v2 slight, sharp, fork, off-ramp, on-ramp, roundabout CCW/CW, straight, destination
        int[][] cases = {
                {NavFeed.V2_KEEP_LEFT, NavFeed.TURN_FORK, NavFeed.SIDE_LEFT},
                {NavFeed.V2_KEEP_RIGHT, NavFeed.TURN_FORK, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_TURN_SLIGHT_LEFT, NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_LEFT},
                {NavFeed.V2_TURN_SLIGHT_RIGHT, NavFeed.TURN_SLIGHT_TURN, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_TURN_NORMAL_LEFT, NavFeed.TURN_TURN, NavFeed.SIDE_LEFT},
                {NavFeed.V2_TURN_NORMAL_RIGHT, NavFeed.TURN_TURN, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_TURN_SHARP_LEFT, NavFeed.TURN_SHARP_TURN, NavFeed.SIDE_LEFT},
                {NavFeed.V2_TURN_SHARP_RIGHT, NavFeed.TURN_SHARP_TURN, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_U_TURN_LEFT, NavFeed.TURN_U_TURN, NavFeed.SIDE_LEFT},
                {NavFeed.V2_ON_RAMP_NORMAL_RIGHT, NavFeed.TURN_ON_RAMP, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_OFF_RAMP_SLIGHT_RIGHT, NavFeed.TURN_OFF_RAMP, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_FORK_LEFT, NavFeed.TURN_FORK, NavFeed.SIDE_LEFT},
                {NavFeed.V2_MERGE_RIGHT, NavFeed.TURN_MERGE, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_ROUNDABOUT_ENTER_AND_EXIT_CCW, NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_ROUNDABOUT_ENTER_AND_EXIT_CW, NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, NavFeed.SIDE_LEFT},
                {NavFeed.V2_ROUNDABOUT_ENTER_CCW, NavFeed.TURN_ROUNDABOUT_ENTER, NavFeed.SIDE_RIGHT},
                {NavFeed.V2_ROUNDABOUT_EXIT_CW, NavFeed.TURN_ROUNDABOUT_EXIT, NavFeed.SIDE_LEFT},
                {NavFeed.V2_STRAIGHT, NavFeed.TURN_STRAIGHT, 0},
                {NavFeed.V2_DESTINATION_LEFT, NavFeed.TURN_DESTINATION, NavFeed.SIDE_LEFT},
        };
        for (int[] c : cases) {
            byte[] pkt = msg(1, concat(msg(1, concat(varint(1, c[0]), varint(2, 2))), msg(2, str(1, "Testvägen"))));
            feed.handlePacket(33, pkt);
            assertEquals("v2=" + c[0] + " event", c[1], latest.get().turnEvent);
            assertEquals("v2=" + c[0] + " side", c[2], latest.get().turnSide);
        }

        // New maneuver without road name clears stale road from previous step; stale turnNumber resets to 0
        byte[] unnamedLeft = msg(1, msg(1, varint(1, NavFeed.V2_TURN_NORMAL_LEFT)));
        feed.handlePacket(33, unnamedLeft);
        assertEquals(NavFeed.TURN_TURN, latest.get().turnEvent);
        assertEquals(NavFeed.SIDE_LEFT, latest.get().turnSide);
        assertEquals(0, latest.get().turnNumber);
        assertEquals("", latest.get().road);
    }

    @Test public void upgradesSlightTurnWithNinetyDegreeAngleAndMapsLegacyDestination() {
        AtomicReference<NavFeed.NavInfo> latest = new AtomicReference<>();
        NavFeed feed = new NavFeed(latest::set);

        // 0x8004 SLIGHT_TURN with explicit 90-degree angle upgrades to normal TURN
        feed.handlePacket(2, concat(
                str(1, "Main St"),
                varint(2, NavFeed.SIDE_RIGHT),
                varint(3, NavFeed.TURN_SLIGHT_TURN),
                varint(6, 90)));
        assertEquals(NavFeed.TURN_TURN, latest.get().turnEvent);
        assertEquals(NavFeed.SIDE_RIGHT, latest.get().turnSide);

        // 0x8004 SLIGHT_TURN with unsigned 270 deg (-90 deg) and unspecified side infers SIDE_LEFT + TURN_TURN
        feed.handlePacket(2, concat(
                str(1, "Oak Rd"),
                varint(2, 3),
                varint(3, NavFeed.TURN_SLIGHT_TURN),
                varint(6, 270)));
        assertEquals(NavFeed.TURN_TURN, latest.get().turnEvent);
        assertEquals(NavFeed.SIDE_LEFT, latest.get().turnSide);

        // 0x8004 wire destination value 19 maps to TURN_DESTINATION
        feed.handlePacket(2, concat(str(1, "Home"), varint(3, 19)));
        assertEquals(NavFeed.TURN_DESTINATION, latest.get().turnEvent);
    }

    private static byte[] varint(int field, int val) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, (field << 3));
        writeVarint(out, val);
        return out.toByteArray();
    }

    private static byte[] str(int field, String s) {
        return msg(field, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] msg(int field, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, body.length);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream out, int v) {
        int u = v;
        while ((u & ~0x7f) != 0) {
            out.write((u & 0x7f) | 0x80);
            u >>>= 7;
        }
        out.write(u);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
