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
                msg(1, concat(varint(1, NavFeed.TURN_TURN), varint(2, 1), varint(3, 90))),
                msg(2, str(1, "Kungsgatan"))
        );
        byte[] step1 = msg(2, str(1, "Vasagatan"));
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
        assertEquals("150 m", info.distance);
        assertEquals(150, info.distanceMeters);
        assertEquals(18, info.secondsToTurn);
        assertEquals(90, info.turnAngle);
        assertEquals("Drottninggatan", info.currentRoad);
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
