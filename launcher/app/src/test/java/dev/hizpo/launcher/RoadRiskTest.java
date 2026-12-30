package dev.hizpo.launcher;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

public class RoadRiskTest {

    @After
    public void restoreDriveOptions() {
        DriveOptions.setAaNavEnabled(false);
        DriveOptions.set(DriveOptions.ROAD_RISK, true);
        DriveOptions.set(DriveOptions.ROAD_RISK_VOICE, true);
    }

    @Test
    public void roadRiskStateInactiveClampingAndElevation() {
        RoadRiskState inact = RoadRiskState.INACTIVE;
        assertFalse(inact.active);
        assertEquals(0, inact.score);
        assertEquals(RoadRiskState.Severity.NONE, inact.severity);
        assertEquals(RoadRiskState.HazardKind.NONE, inact.hazard);
        assertFalse(inact.iceConfirmed);
        assertEquals("", inact.headline);
        assertEquals("", inact.detail);
        assertEquals(-1, inact.distanceM);
        assertNull(inact.spokenAlert);
        assertEquals("", inact.sourceName);
        assertFalse(inact.isElevated());

        RoadRiskState clampedHigh = new RoadRiskState(
                true, 42, RoadRiskState.Severity.DANGER, RoadRiskState.HazardKind.WEATHER,
                false, null, null, -5, "", null, 123L);
        assertEquals(10, clampedHigh.score);
        assertEquals("", clampedHigh.headline);
        assertEquals("", clampedHigh.detail);
        assertEquals(-1, clampedHigh.distanceM);
        assertNull(clampedHigh.spokenAlert);
        assertEquals("", clampedHigh.sourceName);
        assertTrue(clampedHigh.isElevated());

        RoadRiskState clampedLow = new RoadRiskState(
                true, -7, RoadRiskState.Severity.NONE, RoadRiskState.HazardKind.WEATHER,
                false, "Calm", "", 0, null, "test", 0L);
        assertEquals(0, clampedLow.score);
        assertFalse(clampedLow.isElevated());

        // Ice confirmed or INCIDENT elevates even if score < 4
        RoadRiskState iceLow = new RoadRiskState(
                true, 2, RoadRiskState.Severity.NONE, RoadRiskState.HazardKind.ICE,
                true, "Ice", "", -1, null, "test", 0L);
        assertTrue(iceLow.isElevated());

        RoadRiskState incLow = new RoadRiskState(
                true, 1, RoadRiskState.Severity.NONE, RoadRiskState.HazardKind.INCIDENT,
                false, "Incident", "", -1, null, "test", 0L);
        assertTrue(incLow.isElevated());

        // Inactive never elevates even with high score
        RoadRiskState inactiveHigh = new RoadRiskState(
                false, 9, RoadRiskState.Severity.DANGER, RoadRiskState.HazardKind.INCIDENT,
                true, "Ignored", "", 100, null, "test", 0L);
        assertFalse(inactiveHigh.isElevated());
    }

    @Test
    public void severityForScoreMatchesThresholds() {
        assertEquals(RoadRiskState.Severity.NONE, RoadRiskState.severityForScore(0));
        assertEquals(RoadRiskState.Severity.NONE, RoadRiskState.severityForScore(3));
        assertEquals(RoadRiskState.Severity.CAUTION, RoadRiskState.severityForScore(4));
        assertEquals(RoadRiskState.Severity.CAUTION, RoadRiskState.severityForScore(6));
        assertEquals(RoadRiskState.Severity.DANGER, RoadRiskState.severityForScore(7));
        assertEquals(RoadRiskState.Severity.DANGER, RoadRiskState.severityForScore(10));
    }

    @Test
    public void parseDebugCoversAllSupportedHazardModes() {
        assertSame(RoadRiskState.INACTIVE, RoadRiskState.parseDebug("off"));
        assertSame(RoadRiskState.INACTIVE, RoadRiskState.parseDebug("clear"));
        assertSame(RoadRiskState.INACTIVE, RoadRiskState.parseDebug("none"));

        RoadRiskState ice = RoadRiskState.parseDebug("ice");
        assertNotNull(ice);
        assertTrue(ice.active);
        assertEquals(8, ice.score);
        assertEquals(RoadRiskState.Severity.DANGER, ice.severity);
        assertEquals(RoadRiskState.HazardKind.ICE, ice.hazard);
        assertTrue(ice.iceConfirmed);
        assertEquals("Slippery road \u00b7 400 m", ice.headline);
        assertEquals("Ice measured on road\nBridge freezes first", ice.detail);
        assertEquals(400, ice.distanceM);
        assertEquals("Slippery road ahead in 400 meters", ice.spokenAlert);

        RoadRiskState frost = RoadRiskState.parseDebug("frost");
        assertNotNull(frost);
        assertTrue(frost.active);
        assertEquals(5, frost.score);
        assertEquals(RoadRiskState.Severity.CAUTION, frost.severity);
        assertEquals(RoadRiskState.HazardKind.ICE, frost.hazard);
        assertFalse(frost.iceConfirmed);
        assertEquals("Frost risk ahead", frost.headline);
        assertEquals("Road surface near 0\u00b0C\nWatch bridges and shade", frost.detail);
        assertEquals(-1, frost.distanceM);

        RoadRiskState wildlife = RoadRiskState.parseDebug("wildlife");
        assertNotNull(wildlife);
        assertTrue(wildlife.active);
        assertEquals(7, wildlife.score);
        assertEquals(RoadRiskState.Severity.DANGER, wildlife.severity);
        assertEquals(RoadRiskState.HazardKind.WILDLIFE, wildlife.hazard);
        assertEquals("Wildlife risk \u00b7 dusk", wildlife.headline);
        assertEquals("High wildlife activity here\nDusk: animals active", wildlife.detail);
        assertEquals(1200, wildlife.distanceM);

        RoadRiskState incident = RoadRiskState.parseDebug("incident");
        assertNotNull(incident);
        assertTrue(incident.active);
        assertEquals(8, incident.score);
        assertEquals(RoadRiskState.Severity.DANGER, incident.severity);
        assertEquals(RoadRiskState.HazardKind.INCIDENT, incident.hazard);
        assertEquals("Accident \u00b7 600 m", incident.headline);
        assertEquals("Traffic accident reported ahead", incident.detail);
        assertEquals(600, incident.distanceM);

        RoadRiskState weather = RoadRiskState.parseDebug("weather");
        assertNotNull(weather);
        assertTrue(weather.active);
        assertEquals(6, weather.score);
        assertEquals(RoadRiskState.Severity.CAUTION, weather.severity);
        assertEquals(RoadRiskState.HazardKind.WEATHER, weather.hazard);
        assertEquals("Weather warning", weather.headline);
        assertEquals("Heavy wind and snow alert", weather.detail);
        assertEquals(-1, weather.distanceM);

        assertNull(RoadRiskState.parseDebug("unknown"));
        assertNull(RoadRiskState.parseDebug(""));
        assertNull(RoadRiskState.parseDebug(null));
    }

    @Test
    public void providerNoOpAndDiscoveryMatchesClasspath() {
        RoadRiskProvider noop = RoadRiskProvider.NO_OP;
        assertFalse(noop.isAvailable());
        assertEquals("", noop.engineName());
        noop.start(null, s -> { });
        noop.onGpsFix(59.3, 18.0, 10f, 90f, 5f, 1000L);
        noop.setProxyBaseUrl("http://127.0.0.1:8766");
        noop.stop();

        boolean pluginCompiledIn;
        try {
            Class.forName(RoadRiskProvider.PLUGIN_CLASS);
            pluginCompiledIn = true;
        } catch (ClassNotFoundException e) {
            pluginCompiledIn = false;
        }

        RoadRiskProvider discovered = RoadRiskProvider.discover();
        assertNotNull(discovered);
        if (pluginCompiledIn) {
            assertNotSame(RoadRiskProvider.NO_OP, discovered);
            assertTrue(discovered.isAvailable());
            assertTrue(RoadRiskProvider.hasEngine());
            // Non-started / outside-region fix must never throw.
            discovered.onGpsFix(60.1699, 24.9384, 15f, 90f, 5f, 1000L);
            discovered.stop();
        } else {
            assertSame(RoadRiskProvider.NO_OP, discovered);
            assertFalse(RoadRiskProvider.hasEngine());
        }
    }

    @Test
    public void speakerDeduplicatesWithinThirtySeconds() {
        RoadRiskSpeaker speaker = new RoadRiskSpeaker(null);
        assertFalse(speaker.shouldSpeak(null, 1_000L));
        assertFalse(speaker.shouldSpeak("   ", 1_000L));

        assertTrue(speaker.shouldSpeak("Slippery road ahead", 1_000L));
        assertFalse(speaker.shouldSpeak("Slippery road ahead", 15_000L));
        assertFalse(speaker.shouldSpeak("Slippery road ahead", 30_999L));
        assertTrue(speaker.shouldSpeak("Accident ahead", 16_000L));
        assertFalse(speaker.shouldSpeak("Accident ahead", 45_999L));
        assertTrue(speaker.shouldSpeak("Accident ahead", 46_000L));
        speaker.shutdown();
    }

    @Test
    public void speedHudPriorityVisibilityHelper() {
        assertFalse(SpeedHudView.isPriorityVisible(null));
        assertFalse(SpeedHudView.isPriorityVisible(PriorityRoadTracker.State.NONE));
        assertTrue(SpeedHudView.isPriorityVisible(PriorityRoadTracker.State.PRIORITY));
        assertTrue(SpeedHudView.isPriorityVisible(PriorityRoadTracker.State.ENDED));
    }

    @Test
    public void driveOptionsRoadRiskIndependentOfAaNav() {
        DriveOptions.setAaNavEnabled(false);
        assertTrue(DriveOptions.raw(DriveOptions.ROAD_RISK));
        assertTrue(DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE));
        assertTrue(DriveOptions.get(DriveOptions.ROAD_RISK));
        assertTrue(DriveOptions.get(DriveOptions.ROAD_RISK_VOICE));

        DriveOptions.set(DriveOptions.ROAD_RISK_VOICE, false);
        assertFalse(DriveOptions.get(DriveOptions.ROAD_RISK_VOICE));
        assertTrue(DriveOptions.get(DriveOptions.ROAD_RISK));

        DriveOptions.set(DriveOptions.ROAD_RISK, false);
        assertFalse(DriveOptions.get(DriveOptions.ROAD_RISK));
    }
}
