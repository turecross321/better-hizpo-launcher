package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

public class FuelFinderTest {
    private static final double METERS_PER_DEG_LAT = 111_320.0;

    private static FuelFinder.Station offsetStation(String name, double lat, double lon, double eastM, double northM) {
        double cosLat = Math.cos(Math.toRadians(lat));
        double dLat = northM / METERS_PER_DEG_LAT;
        double dLon = eastM / (METERS_PER_DEG_LAT * cosLat);
        return new FuelFinder.Station(name, lat + dLat, lon + dLon);
    }

    @Test public void evaluateReachHandlesUnknownAndPsaNone() {
        FuelFinder.Reach none = FuelFinder.evaluateReach(HomeState.NONE, 50_000);
        assertEquals(FuelFinder.FuelReach.UNKNOWN, none.status);
        assertEquals("", none.label);

        FuelFinder.Reach zero = FuelFinder.evaluateReach(0, 50_000);
        assertEquals(FuelFinder.FuelReach.UNKNOWN, zero.status);

        FuelFinder.Reach negative = FuelFinder.evaluateReach(-10, 50_000);
        assertEquals(FuelFinder.FuelReach.UNKNOWN, negative.status);

        FuelFinder.Reach noRemaining = FuelFinder.evaluateReach(200, -1);
        assertEquals(FuelFinder.FuelReach.UNKNOWN, noRemaining.status);
    }

    @Test public void evaluateReachCoversOkTightAndShortMargins() {
        FuelFinder.Reach okBoundary = FuelFinder.evaluateReach(200, 150_000);
        assertEquals(FuelFinder.FuelReach.OK, okBoundary.status);
        assertEquals(50, okBoundary.marginKm);
        assertEquals("Fuel OK", okBoundary.label);

        FuelFinder.Reach okWide = FuelFinder.evaluateReach(300, 120_000);
        assertEquals(FuelFinder.FuelReach.OK, okWide.status);
        assertEquals(180, okWide.marginKm);
        assertEquals("Fuel OK", okWide.label);

        FuelFinder.Reach tightUpper = FuelFinder.evaluateReach(149, 100_000);
        assertEquals(FuelFinder.FuelReach.TIGHT, tightUpper.status);
        assertEquals(49, tightUpper.marginKm);
        assertEquals("Tight fuel", tightUpper.label);

        FuelFinder.Reach tightZero = FuelFinder.evaluateReach(100, 100_000);
        assertEquals(FuelFinder.FuelReach.TIGHT, tightZero.status);
        assertEquals(0, tightZero.marginKm);
        assertEquals("Tight fuel", tightZero.label);

        FuelFinder.Reach shortSubKm = FuelFinder.evaluateReach(50, 50_400);
        assertEquals(FuelFinder.FuelReach.SHORT, shortSubKm.status);
        assertEquals(-1, shortSubKm.marginKm);
        assertEquals("Refuel \u00b7 -1 km", shortSubKm.label);

        FuelFinder.Reach shortFar = FuelFinder.evaluateReach(100, 124_000);
        assertEquals(FuelFinder.FuelReach.SHORT, shortFar.status);
        assertEquals(-24, shortFar.marginKm);
        assertEquals("Refuel \u00b7 -24 km", shortFar.label);
    }

    @Test public void findAheadFiltersConeAndSortsNearestFirst() {
        double carLat = 60.1699;
        double carLon = 24.9384;

        FuelFinder.Station aheadFar = offsetStation("Neste Far", carLat, carLon, 0.0, 1500.0);
        FuelFinder.Station aheadNear = offsetStation("St1 Near", carLat, carLon, 0.0, 400.0);
        FuelFinder.Station aheadAngleOk = offsetStation("ABC 45deg", carLat, carLon, 600.0, 600.0); // +45 deg, ~849 m
        FuelFinder.Station wideAngle = offsetStation("Teboil 75deg", carLat, carLon, 900.0, 240.0); // ~75 deg, outside +/-60
        FuelFinder.Station behind = offsetStation("Shell Behind", carLat, carLon, 0.0, -300.0);
        FuelFinder.Station tooFar = offsetStation("Neste TooFar", carLat, carLon, 0.0, 3500.0);

        List<FuelFinder.Station> hits = FuelFinder.findAhead(
                Arrays.asList(aheadFar, wideAngle, behind, aheadAngleOk, tooFar, aheadNear),
                carLat, carLon, 0f, 2000f);

        assertEquals(3, hits.size());
        assertEquals("St1 Near", hits.get(0).name);
        assertEquals("ABC 45deg", hits.get(1).name);
        assertEquals("Neste Far", hits.get(2).name);
        assertTrue(hits.get(0).distanceM < hits.get(1).distanceM);
        assertTrue(hits.get(1).distanceM < hits.get(2).distanceM);
        assertTrue(hits.get(0).aheadM > 0f);
        assertEquals(400f, hits.get(0).distanceM, 5f);
    }

    @Test public void findAheadHandlesHeadingWrapAroundAndEmptyInputs() {
        double carLat = 60.1699;
        double carLon = 24.9384;

        // Car heading 350 deg (NNW); bearing +20 deg is +30 deg offset (inside +/-60 deg)
        double bearRad = Math.toRadians(20.0);
        FuelFinder.Station wrapAhead = offsetStation("St1 Wrap", carLat, carLon,
                800.0 * Math.sin(bearRad), 800.0 * Math.cos(bearRad));
        FuelFinder.Station wrapBehind = offsetStation("St1 South", carLat, carLon, 0.0, -500.0);

        List<FuelFinder.Station> hits = FuelFinder.findAhead(
                Arrays.asList(wrapBehind, wrapAhead), carLat, carLon, 350f, 1500f);
        assertEquals(1, hits.size());
        assertEquals("St1 Wrap", hits.get(0).name);

        assertTrue(FuelFinder.findAhead(null, carLat, carLon, 0f, 1500f).isEmpty());
        assertTrue(FuelFinder.findAhead(Collections.emptyList(), carLat, carLon, 0f, 1500f).isEmpty());
        assertTrue(FuelFinder.findAhead(Collections.singletonList(wrapAhead), carLat, carLon, 0f, 0f).isEmpty());
    }

    @Test public void navInfoSecondsToTurnDefaultsToMinusOneAndDecodesField2() {
        assertEquals(-1, NavFeed.NavInfo.INACTIVE.secondsToTurn);
        assertNull(NavFeed.NavInfo.INACTIVE.tripProgress);

        NavFeed.NavInfo legacy = new NavFeed.NavInfo(true, "Mannerheimintie", "350 m", 350,
                NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 0, null);
        assertEquals(-1, legacy.secondsToTurn);
        assertNull(legacy.tripProgress);

        NavFeed.TripProgress tp = new NavFeed.TripProgress(18_000, 1440, "Kamppi", "Left on Simonkatu");
        NavFeed.NavInfo rich = new NavFeed.NavInfo(true, "Mannerheimintie", "350 m", 350,
                NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 0, null, 18, tp);
        assertEquals(18, rich.secondsToTurn);
        assertEquals(tp, rich.tripProgress);
        assertNotEquals(legacy, rich);

        AtomicReference<NavFeed.NavInfo> emitted = new AtomicReference<>();
        NavFeed feed = new NavFeed(emitted::set);

        byte[] roadBytes = "Fredrikinkatu".getBytes(StandardCharsets.UTF_8);
        byte[] turnPayload = new byte[roadBytes.length + 4];
        turnPayload[0] = 0x0A; // field 1 (road), wire 2
        turnPayload[1] = (byte) roadBytes.length;
        System.arraycopy(roadBytes, 0, turnPayload, 2, roadBytes.length);
        turnPayload[2 + roadBytes.length] = 0x18; // field 3 (turnEvent), wire 0
        turnPayload[3 + roadBytes.length] = NavFeed.TURN_TURN;
        feed.handlePacket(2, turnPayload);

        // field 1: meters=350 (0xDE, 0x02), field 2: time_to_turn_seconds=18 (0x12)
        byte[] distWithTime = new byte[]{0x08, (byte) 0xDE, 0x02, 0x10, 0x12};
        feed.handlePacket(3, distWithTime);

        NavFeed.NavInfo afterTime = emitted.get();
        assertEquals(350, afterTime.distanceMeters);
        assertEquals(18, afterTime.secondsToTurn);

        // Next distance packet omits field 2 -> secondsToTurn resets to -1
        byte[] distWithoutTime = new byte[]{0x08, (byte) 0x96, 0x01}; // meters=150
        feed.handlePacket(3, distWithoutTime);
        NavFeed.NavInfo afterOmit = emitted.get();
        assertEquals(150, afterOmit.distanceMeters);
        assertEquals(-1, afterOmit.secondsToTurn);
    }
}
