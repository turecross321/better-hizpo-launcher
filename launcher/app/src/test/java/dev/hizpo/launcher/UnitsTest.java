package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UnitsTest {
    private static final float EPS = 1e-3f;

    @Test public void speedConversionsAndUnits() {
        assertEquals(100, Units.speed(100, false));
        assertEquals(62, Units.speed(100, true));
        assertEquals(31, Units.speed(50, true));
        assertEquals(0, Units.speed(0, true));

        assertEquals(100f, Units.speedF(100f, false), EPS);
        assertEquals(62.1371f, Units.speedF(100f, true), EPS);

        assertEquals("km/h", Units.speedUnit(false));
        assertEquals("mph", Units.speedUnit(true));
    }

    @Test public void distanceConversionsAndUnits() {
        assertEquals(100, Units.distanceKm(100, false));
        assertEquals(62, Units.distanceKm(100, true));
        assertEquals(0, Units.distanceKm(0, true));

        assertEquals(100f, Units.distanceKmF(100f, false), EPS);
        assertEquals(62.1371f, Units.distanceKmF(100f, true), EPS);

        assertEquals("km", Units.distanceKmUnit(false));
        assertEquals("mi", Units.distanceKmUnit(true));
    }

    @Test public void navDistanceFormattingMetricAndImperial() {
        assertEquals("", Units.formatNavDistance(-1, false));
        assertEquals("", Units.formatNavDistance(-1, true));

        assertEquals("250 m", Units.formatNavDistance(250, false));
        assertEquals("1.4 km", Units.formatNavDistance(1400, false));
        assertEquals("1.5 km", Units.formatNavDistance(1500, false));
        assertEquals("12 km", Units.formatNavDistance(12300, false));

        assertEquals("500 ft", Units.formatNavDistance(150, true));
        assertEquals("800 ft", Units.formatNavDistance(244, true));
        assertEquals("0.4 mi", Units.formatNavDistance(644, true));
        assertEquals("1.0 mi", Units.formatNavDistance(1609, true));
        assertEquals("1.2 mi", Units.formatNavDistance(1931, true));
        assertEquals("12 mi", Units.formatNavDistance(19312, true));
    }

    @Test public void temperatureConversionsAndUnits() {
        assertEquals(0, Units.tempC(0, false));
        assertEquals(32, Units.tempC(0, true));
        assertEquals(68, Units.tempC(20, true));
        assertEquals(14, Units.tempC(-10, true));

        assertEquals("\u00b0C", Units.tempUnit(false));
        assertEquals("\u00b0F", Units.tempUnit(true));
    }

    @Test public void fuelConsumptionConversionsAndUnits() {
        assertEquals(6.5f, Units.fuelConsumption(6.5f, false), EPS);
        assertEquals(36.187f, Units.fuelConsumption(6.5f, true), 0.01f);
        assertEquals(0f, Units.fuelConsumption(0f, true), 0f);
        assertEquals(0f, Units.fuelConsumption(-3f, true), 0f);
        assertEquals(0f, Units.fuelConsumption(Float.NaN, true), 0f);

        assertEquals("L/100km", Units.fuelUnit(false));
        assertEquals("mpg", Units.fuelUnit(true));
    }

    @Test public void staticCacheReflectsSetImperialWithoutContext() {
        boolean prev = Units.isImperial();
        try {
            Units.setImperial(null, true);
            assertTrue(Units.isImperial());
            Units.setImperial(null, false);
            assertFalse(Units.isImperial());
        } finally {
            Units.setImperial(null, prev);
        }
    }
}
