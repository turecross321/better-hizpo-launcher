package dev.hizpo.launcher;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for {@link WeatherState} and {@link WeatherStageLayer}:
 * WMO mapping, debug spec parsing, driving/nav/reverse suppression, smooth fade lifecycle,
 * particle/vertex buffer sizing, splash footprint clearance, and Day/Night contrast.
 */
public final class WeatherStageLayerTest {

    @Test
    public void wmoCodeMappingCoversAllWeatherCategories() {
        assertEquals(WeatherState.Kind.CLEAR, WeatherState.fromWmoCode(0));
        assertEquals(WeatherState.Kind.PARTLY_CLOUDY, WeatherState.fromWmoCode(1));
        assertEquals(WeatherState.Kind.PARTLY_CLOUDY, WeatherState.fromWmoCode(2));
        assertEquals(WeatherState.Kind.CLOUDY, WeatherState.fromWmoCode(3));
        assertEquals(WeatherState.Kind.FOG, WeatherState.fromWmoCode(45));
        assertEquals(WeatherState.Kind.FOG, WeatherState.fromWmoCode(48));

        for (int c : new int[]{51, 53, 55, 56, 57}) {
            assertEquals("code " + c, WeatherState.Kind.DRIZZLE, WeatherState.fromWmoCode(c));
        }
        for (int c : new int[]{61, 63, 80, 81}) {
            assertEquals("code " + c, WeatherState.Kind.RAIN, WeatherState.fromWmoCode(c));
        }
        for (int c : new int[]{65, 66, 67, 82}) {
            assertEquals("code " + c, WeatherState.Kind.HEAVY_RAIN, WeatherState.fromWmoCode(c));
        }
        for (int c : new int[]{71, 73, 77, 85}) {
            assertEquals("code " + c, WeatherState.Kind.SNOW, WeatherState.fromWmoCode(c));
        }
        for (int c : new int[]{75, 86}) {
            assertEquals("code " + c, WeatherState.Kind.HEAVY_SNOW, WeatherState.fromWmoCode(c));
        }
        for (int c : new int[]{95, 96, 99}) {
            assertEquals("code " + c, WeatherState.Kind.STORM, WeatherState.fromWmoCode(c));
        }

        assertEquals(WeatherState.Kind.NONE, WeatherState.fromWmoCode(-1));
        assertEquals(WeatherState.Kind.NONE, WeatherState.fromWmoCode(100));
    }

    @Test
    public void parseDebugHandlesKeywordsNumericCodesAndOff() {
        WeatherState rain = WeatherState.parseDebug("rain");
        assertNotNull(rain);
        assertTrue(rain.active);
        assertTrue(rain.isRainy());
        assertFalse(rain.isSnowy());
        assertTrue(rain.precipitationIntensity() > 0.5f);
        assertEquals("Rain", rain.label());

        WeatherState drizzle = WeatherState.parseDebug("DRIZZLE");
        assertNotNull(drizzle);
        assertEquals(WeatherState.Kind.DRIZZLE, drizzle.kind);
        assertTrue(drizzle.precipitationIntensity() < rain.precipitationIntensity());

        WeatherState heavyRain = WeatherState.parseDebug("heavy_rain");
        assertNotNull(heavyRain);
        assertEquals(WeatherState.Kind.HEAVY_RAIN, heavyRain.kind);
        assertTrue(heavyRain.precipitationIntensity() > rain.precipitationIntensity());

        WeatherState storm = WeatherState.parseDebug("storm");
        assertNotNull(storm);
        assertEquals(WeatherState.Kind.STORM, storm.kind);
        assertTrue(storm.isStormy());
        assertTrue(storm.isRainy());
        assertEquals(1.0f, storm.precipitationIntensity(), 0.001f);

        WeatherState snow = WeatherState.parseDebug("snow");
        assertNotNull(snow);
        assertTrue(snow.isSnowy());
        assertFalse(snow.isRainy());
        assertEquals("Snow", snow.label());

        WeatherState heavySnow = WeatherState.parseDebug("heavy_snow");
        assertNotNull(heavySnow);
        assertEquals(WeatherState.Kind.HEAVY_SNOW, heavySnow.kind);
        assertTrue(heavySnow.isSnowy());

        WeatherState fog = WeatherState.parseDebug("fog");
        assertNotNull(fog);
        assertTrue(fog.isFoggy());
        assertTrue(fog.hasStageEffect());
        assertEquals(0f, fog.precipitationIntensity(), 0.0001f);

        WeatherState clear = WeatherState.parseDebug("clear");
        assertNotNull(clear);
        assertTrue(clear.active);
        assertFalse(clear.hasStageEffect());
        assertEquals("Clear", clear.label());

        WeatherState cloudy = WeatherState.parseDebug("cloudy");
        assertNotNull(cloudy);
        assertTrue(cloudy.active);
        assertFalse(cloudy.hasStageEffect());

        WeatherState off = WeatherState.parseDebug("off");
        assertNotNull(off);
        assertFalse(off.active);
        assertEquals(WeatherState.Kind.NONE, off.kind);

        WeatherState wmo = WeatherState.parseDebug("95");
        assertNotNull(wmo);
        assertEquals(WeatherState.Kind.STORM, wmo.kind);

        assertNull(WeatherState.parseDebug("nonsense_weather"));
        assertNull(WeatherState.parseDebug(""));
        assertNull(WeatherState.parseDebug(null));
    }

    @Test
    public void targetOpacitySuppressesInDrivingNavAndReverseMode() {
        // Active precipitation/fog shows when parked (road <= 0.05, not driving, not reversing).
        for (WeatherState.Kind k : new WeatherState.Kind[]{
                WeatherState.Kind.DRIZZLE, WeatherState.Kind.RAIN, WeatherState.Kind.HEAVY_RAIN,
                WeatherState.Kind.STORM, WeatherState.Kind.SNOW, WeatherState.Kind.HEAVY_SNOW,
                WeatherState.Kind.FOG}) {
            assertEquals(1f, WeatherStageLayer.targetOpacity(k, true, 0f, false, false), 1e-5f);
            assertEquals(1f, WeatherStageLayer.targetOpacity(k, true, 0.05f, false, false), 1e-5f);
            // Suppressed in nav/road mode, driving mode, or reverse mode:
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, true, 0.06f, false, false), 1e-5f);
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, true, 1.0f, false, false), 1e-5f);
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, true, 0f, true, false), 1e-5f);
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, true, 0f, false, true), 1e-5f);
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, false, 0f, false, false), 1e-5f);
        }

        // Non-effect weather never renders 3D particles even while parked.
        for (WeatherState.Kind k : new WeatherState.Kind[]{
                WeatherState.Kind.NONE, WeatherState.Kind.CLEAR,
                WeatherState.Kind.PARTLY_CLOUDY, WeatherState.Kind.CLOUDY}) {
            assertEquals(0f, WeatherStageLayer.targetOpacity(k, true, 0f, false, false), 1e-5f);
        }
    }

    @Test
    public void smoothFadeInAndNavModeFadeOutReachesIdleZero() {
        WeatherStageLayer layer = new WeatherStageLayer(null, null, null);
        assertFalse(layer.needsAnimation());
        assertEquals(0f, layer.stagePresence(), 1e-5f);

        // Turn on rain while parked: smoothly fades in over ~400 ms (no instant pop on frame 1).
        layer.setWeather(WeatherState.parseDebug("rain"));
        assertTrue(layer.needsAnimation());
        layer.update(16f, 0f, 0f, false, false, 0.8f, 16_000_000L);
        assertTrue("Expected smooth partial fade on first frame",
                layer.stagePresence() > 0f && layer.stagePresence() < 0.25f);

        for (int i = 0; i < 35; i++) {
            layer.update(16f, 0f, 0f, false, false, 0.8f, (i + 2) * 16_000_000L);
        }
        assertEquals(1f, layer.stagePresence(), 1e-4f);
        assertTrue(layer.needsAnimation());

        // Enter driving/nav mode: smoothly fades out to 0 and stops requesting animation frames.
        for (int i = 0; i < 35; i++) {
            layer.update(16f, 0f, 0.6f, true, false, 3.14f, (40 + i) * 16_000_000L);
        }
        assertEquals(0f, layer.stagePresence(), 1e-4f);
        assertFalse("Must stop animating once fully hidden in nav/driving mode", layer.needsAnimation());
        assertFalse(layer.isAnyEntityInScene());
    }

    @Test
    public void stormSnowAndFogModesRunZeroOverflowAndCleanlySwitch() {
        WeatherStageLayer layer = new WeatherStageLayer(null, null, null);
        String[] specs = {"drizzle", "rain", "heavy_rain", "storm", "snow", "heavy_snow", "fog", "clear", "off"};
        long tNs = 0L;
        for (String spec : specs) {
            layer.setWeather(WeatherState.parseDebug(spec));
            for (int f = 0; f < 60; f++) {
                tNs += 16_666_667L;
                layer.update(16.67f, (f % 20) / 20f, 0f, false, false, 0.8f + f * 0.02f, tNs);
            }
        }
        assertEquals(0f, layer.stagePresence(), 1e-4f);
        assertFalse(layer.needsAnimation());
    }

    @Test
    public void vertexAndIndexBufferBoundsNeverOverflow() {
        int precipFloats = WeatherStageLayer.precipVertexBufferFloatCount();
        int splashFloats = WeatherStageLayer.splashVertexBufferFloatCount();
        int fogFloats = WeatherStageLayer.fogVertexBufferFloatCount();

        assertEquals(WeatherStageLayer.MAX_PRECIP * 4 * 5, precipFloats);
        assertEquals(WeatherStageLayer.MAX_SPLASHES * 4 * 5, splashFloats);
        assertEquals(WeatherStageLayer.MAX_FOG * 4 * 5, fogFloats);

        // USHORT index range check (< 65535 vertices).
        assertTrue(WeatherStageLayer.MAX_PRECIP * WeatherStageLayer.VERTS_PER_QUAD < 65535);
        assertTrue(WeatherStageLayer.MAX_SPLASHES * WeatherStageLayer.VERTS_PER_QUAD < 65535);
        assertTrue(WeatherStageLayer.MAX_FOG * WeatherStageLayer.VERTS_PER_QUAD < 65535);

        for (WeatherState.Kind k : WeatherState.Kind.values()) {
            int pCount = WeatherStageLayer.activePrecipCount(k);
            int sCount = WeatherStageLayer.activeSplashCount(k);
            assertTrue("precip count within bounds for " + k, pCount >= 0 && pCount <= WeatherStageLayer.MAX_PRECIP);
            assertTrue("splash count within bounds for " + k, sCount >= 0 && sCount <= WeatherStageLayer.MAX_SPLASHES);
        }

        float[] buf = new float[precipFloats];
        int offset = 0;
        for (int i = 0; i < WeatherStageLayer.MAX_PRECIP; i++) {
            offset = WeatherStageLayer.writeQuad(buf, offset,
                    0f, 0f, 0f, 0f, 0f,
                    1f, 0f, 0f, 1f, 0f,
                    1f, 1f, 0f, 1f, 1f,
                    0f, 1f, 0f, 0f, 1f);
        }
        assertEquals(precipFloats, offset);
        assertEquals(precipFloats, WeatherStageLayer.collapseRemainingQuads(buf, 100, WeatherStageLayer.MAX_PRECIP));
        assertEquals(0f, buf[100 * 20], 0f);
    }

    @Test
    public void dayAndNightParticleColorsHaveStrongContrastAgainstSky() {
        float[] dayRain = new float[4];
        float[] nightRain = new float[4];
        WeatherStageLayer.computeParticleColor(WeatherState.Kind.RAIN, 0f, 0f, dayRain);
        WeatherStageLayer.computeParticleColor(WeatherState.Kind.RAIN, 1f, 0f, nightRain);

        // Day sky is #F2F2F7 (~0.95 luminance): day rain must be noticeably darker slate-blue to read cleanly.
        float dayRainLum = 0.2126f * dayRain[0] + 0.7152f * dayRain[1] + 0.0722f * dayRain[2];
        float nightRainLum = 0.2126f * nightRain[0] + 0.7152f * nightRain[1] + 0.0722f * nightRain[2];
        assertTrue("Day rain should be darker slate-blue for #F2F2F7 contrast, got lum=" + dayRainLum,
                dayRainLum < 0.55f);
        assertTrue("Night rain should be bright cool ice-blue for #0A0B0E contrast, got lum=" + nightRainLum,
                nightRainLum > 0.72f);
        assertTrue("Rain should be cool-tinted (B > R)", dayRain[2] > dayRain[0] && nightRain[2] > nightRain[0]);
        assertTrue(dayRain[3] > 0.4f && nightRain[3] > 0.4f);

        // Snow contrast: Day snow is visible glacial blue-grey-white (not invisible pure white on #F2F2F7),
        // Night snow is bright snow-white.
        float[] daySnow = new float[4];
        float[] nightSnow = new float[4];
        WeatherStageLayer.computeParticleColor(WeatherState.Kind.SNOW, 0f, 0f, daySnow);
        WeatherStageLayer.computeParticleColor(WeatherState.Kind.SNOW, 1f, 0f, nightSnow);
        float daySnowLum = 0.2126f * daySnow[0] + 0.7152f * daySnow[1] + 0.0722f * daySnow[2];
        float nightSnowLum = 0.2126f * nightSnow[0] + 0.7152f * nightSnow[1] + 0.0722f * nightSnow[2];
        assertTrue("Day snow should contrast against #F2F2F7, got lum=" + daySnowLum, daySnowLum < 0.72f);
        assertTrue("Night snow should be bright white, got lum=" + nightSnowLum, nightSnowLum > 0.90f);

        // Lightning envelope stays bounded in [0, 1] and lifts storm rain brightness.
        assertEquals(0f, WeatherStageLayer.evaluateLightningEnvelope(-0.1f), 1e-5f);
        assertTrue(WeatherStageLayer.evaluateLightningEnvelope(0.045f) > 0.9f);
        assertEquals(0f, WeatherStageLayer.evaluateLightningEnvelope(0.5f), 1e-5f);
        float[] flashRain = new float[4];
        WeatherStageLayer.computeParticleColor(WeatherState.Kind.STORM, 1f, 1f, flashRain);
        assertTrue(flashRain[0] > nightRain[0]);
    }

    @Test
    public void splashFootprintCheckExcludesCarBody() {
        assertFalse(WeatherStageLayer.isOutsideCarFootprint(0f, 0f));
        assertFalse(WeatherStageLayer.isOutsideCarFootprint(0.8f, 1.5f));
        assertTrue(WeatherStageLayer.isOutsideCarFootprint(1.5f, 0f));
        assertTrue(WeatherStageLayer.isOutsideCarFootprint(0f, 2.6f));
    }
}
