package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class HeadUnitSettingsTest {
    @After public void tearDown() {
        HeadUnitSettings.stopLedCycle();
    }
    @Test public void dayBrightnessClampsToHardwareRange() {
        assertEquals(60, HeadUnitSettings.clampDayBrightness(Integer.MIN_VALUE));
        assertEquals(60, HeadUnitSettings.clampDayBrightness(-1));
        assertEquals(60, HeadUnitSettings.clampDayBrightness(0));
        assertEquals(60, HeadUnitSettings.clampDayBrightness(59));
        assertEquals(60, HeadUnitSettings.clampDayBrightness(60));
        assertEquals(157, HeadUnitSettings.clampDayBrightness(157));
        assertEquals(255, HeadUnitSettings.clampDayBrightness(255));
        assertEquals(255, HeadUnitSettings.clampDayBrightness(256));
        assertEquals(255, HeadUnitSettings.clampDayBrightness(Integer.MAX_VALUE));
    }

    @Test public void nightPercentClampsToSafeRange() {
        assertEquals(10, HeadUnitSettings.clampNightPercent(Integer.MIN_VALUE));
        assertEquals(10, HeadUnitSettings.clampNightPercent(0));
        assertEquals(10, HeadUnitSettings.clampNightPercent(9));
        assertEquals(10, HeadUnitSettings.clampNightPercent(10));
        assertEquals(25, HeadUnitSettings.clampNightPercent(25));
        assertEquals(100, HeadUnitSettings.clampNightPercent(100));
        assertEquals(100, HeadUnitSettings.clampNightPercent(101));
        assertEquals(100, HeadUnitSettings.clampNightPercent(Integer.MAX_VALUE));
    }

    @Test public void eqPresetStrictlyClampsToSixRowTable() {
        assertEquals(0, HeadUnitSettings.clampEqPreset(-5));
        assertEquals(0, HeadUnitSettings.clampEqPreset(0));
        for (int i = 0; i <= 5; i++) {
            assertEquals(i, HeadUnitSettings.clampEqPreset(i));
        }
        // Vendor enum defines 6..8 (Dance/Movie/Hall) which would index past ASP_EQ[0..5]
        assertEquals(5, HeadUnitSettings.clampEqPreset(6));
        assertEquals(5, HeadUnitSettings.clampEqPreset(7));
        assertEquals(5, HeadUnitSettings.clampEqPreset(8));
        assertEquals(5, HeadUnitSettings.clampEqPreset(100));
    }

    @Test public void eqPresetLabelsAndCycleCoverAllSixPresets() {
        assertEquals("User", HeadUnitSettings.eqPresetLabel(0));
        assertEquals("Flat", HeadUnitSettings.eqPresetLabel(1));
        assertEquals("Pop", HeadUnitSettings.eqPresetLabel(2));
        assertEquals("Rock", HeadUnitSettings.eqPresetLabel(3));
        assertEquals("Classic", HeadUnitSettings.eqPresetLabel(4));
        assertEquals("Jazz", HeadUnitSettings.eqPresetLabel(5));
        assertEquals("User", HeadUnitSettings.eqPresetLabel(-1));
        assertEquals("Jazz", HeadUnitSettings.eqPresetLabel(9));

        int cur = 1; // Flat
        String[] expectedCycle = {"Pop", "Rock", "Jazz", "Classic", "User", "Flat"};
        for (String expected : expectedCycle) {
            cur = HeadUnitSettings.nextEqPreset(cur);
            assertTrue(cur >= 0 && cur <= 5);
            assertEquals(expected, HeadUnitSettings.eqPresetLabel(cur));
        }
    }

    @Test public void toneClampsToZeroThroughFourteen() {
        assertEquals(0, HeadUnitSettings.clampTone(-10));
        assertEquals(0, HeadUnitSettings.clampTone(0));
        assertEquals(7, HeadUnitSettings.clampTone(7));
        assertEquals(14, HeadUnitSettings.clampTone(14));
        assertEquals(14, HeadUnitSettings.clampTone(15));
        assertEquals(14, HeadUnitSettings.clampTone(99));
    }

    @Test public void ledColorClampsToZeroThroughEight() {
        assertEquals(0, HeadUnitSettings.clampLedColor(-1));
        for (int i = 0; i <= 8; i++) {
            assertEquals(i, HeadUnitSettings.clampLedColor(i));
        }
        assertEquals(8, HeadUnitSettings.clampLedColor(9));
        assertEquals(8, HeadUnitSettings.clampLedColor(Integer.MAX_VALUE));

        assertEquals("Off", HeadUnitSettings.ledColorLabel(0));
        assertEquals("Red", HeadUnitSettings.ledColorLabel(1));
        assertEquals("Green", HeadUnitSettings.ledColorLabel(2));
        assertEquals("Blue", HeadUnitSettings.ledColorLabel(3));
        assertEquals("Yellow", HeadUnitSettings.ledColorLabel(4));
        assertEquals("Purple", HeadUnitSettings.ledColorLabel(5));
        assertEquals("Cyan", HeadUnitSettings.ledColorLabel(6));
        assertEquals("White", HeadUnitSettings.ledColorLabel(7));
        assertEquals("Cycle", HeadUnitSettings.ledColorLabel(8));
        assertEquals("Cycle", HeadUnitSettings.ledColorLabel(42));
    }

    @Test public void volumeCapClampsToZeroThroughForty() {
        assertEquals(0, HeadUnitSettings.clampVolumeCap(-1));
        assertEquals(0, HeadUnitSettings.clampVolumeCap(0));
        assertEquals(10, HeadUnitSettings.clampVolumeCap(10));
        assertEquals(40, HeadUnitSettings.clampVolumeCap(40));
        assertEquals(40, HeadUnitSettings.clampVolumeCap(41));
    }

    @Test public void brightnessPercentMappingMatchesOsRange() {
        assertEquals(0, HeadUnitSettings.brightnessToPercent(60));
        assertEquals(0, HeadUnitSettings.brightnessToPercent(0));
        assertEquals(100, HeadUnitSettings.brightnessToPercent(255));
        assertEquals(100, HeadUnitSettings.brightnessToPercent(300));
        assertEquals(31, HeadUnitSettings.brightnessToPercent(120));

        assertEquals(60, HeadUnitSettings.percentToBrightness(0));
        assertEquals(60, HeadUnitSettings.percentToBrightness(-20));
        assertEquals(255, HeadUnitSettings.percentToBrightness(100));
        assertEquals(255, HeadUnitSettings.percentToBrightness(150));
    }

    @Test public void reverseMuteFlagIsInverted() {
        assertEquals(0, HeadUnitSettings.reverseMuteFeatureValue(true));
        assertEquals(1, HeadUnitSettings.reverseMuteFeatureValue(false));
        assertTrue(HeadUnitSettings.isReverseMuteFromState(0x8000));
        // Unit snapshot mcu_System_setting_state=34880 (0x8840) has bit 0x0800 set => lower volume
        assertFalse(HeadUnitSettings.isReverseMuteFromState(34880));
    }

    @Test public void eqPresetBandsAndDbFormattingMatchTable() {
        assertArrayEquals(new int[]{7, 7, 7}, HeadUnitSettings.presetBands(0));  // User fallback
        assertArrayEquals(new int[]{7, 7, 7}, HeadUnitSettings.presetBands(1));  // Flat
        assertArrayEquals(new int[]{5, 11, 5}, HeadUnitSettings.presetBands(2)); // Pop
        assertArrayEquals(new int[]{11, 6, 11}, HeadUnitSettings.presetBands(3)); // Rock
        assertArrayEquals(new int[]{5, 6, 10}, HeadUnitSettings.presetBands(4)); // Classic
        assertArrayEquals(new int[]{8, 5, 9}, HeadUnitSettings.presetBands(5));  // Jazz
        assertArrayEquals(new int[]{7, 7, 7}, HeadUnitSettings.presetBands(-1));
        assertArrayEquals(new int[]{8, 5, 9}, HeadUnitSettings.presetBands(9));

        assertArrayEquals(new int[]{7, 7, 7}, HeadUnitSettings.getUserBands(null));
        assertArrayEquals(new int[]{11, 6, 11}, HeadUnitSettings.presetBands(null, 3));

        assertEquals("-7", HeadUnitSettings.formatBandDb(-3));
        assertEquals("-7", HeadUnitSettings.formatBandDb(0));
        assertEquals("-3", HeadUnitSettings.formatBandDb(4));
        assertEquals("0", HeadUnitSettings.formatBandDb(7));
        assertEquals("+4", HeadUnitSettings.formatBandDb(11));
        assertEquals("+7", HeadUnitSettings.formatBandDb(14));
        assertEquals("+7", HeadUnitSettings.formatBandDb(99));
    }

    @Test public void ledCycleSpeedClampsAndRoundsToHalfSecondSteps() {
        assertEquals(500, HeadUnitSettings.clampLedCycleMs(Integer.MIN_VALUE));
        assertEquals(500, HeadUnitSettings.clampLedCycleMs(0));
        assertEquals(500, HeadUnitSettings.clampLedCycleMs(499));
        assertEquals(500, HeadUnitSettings.clampLedCycleMs(500));
        assertEquals(500, HeadUnitSettings.clampLedCycleMs(749));
        assertEquals(1000, HeadUnitSettings.clampLedCycleMs(750));
        assertEquals(3000, HeadUnitSettings.clampLedCycleMs(3000));
        assertEquals(9500, HeadUnitSettings.clampLedCycleMs(9749));
        assertEquals(10000, HeadUnitSettings.clampLedCycleMs(9750));
        assertEquals(10000, HeadUnitSettings.clampLedCycleMs(10000));
        assertEquals(10000, HeadUnitSettings.clampLedCycleMs(15000));
        assertEquals(10000, HeadUnitSettings.clampLedCycleMs(Integer.MAX_VALUE));

        assertEquals("0.5 s", HeadUnitSettings.formatLedCycleSpeed(500));
        assertEquals("3.0 s", HeadUnitSettings.formatLedCycleSpeed(3000));
        assertEquals("10.0 s", HeadUnitSettings.formatLedCycleSpeed(10000));
        assertEquals("0.5 s", HeadUnitSettings.formatLedCycleSpeed(0));
        assertEquals("10.0 s", HeadUnitSettings.formatLedCycleSpeed(99999));
    }

    @Test public void ledCycleMaskSanitizesAndTogglesSafely() {
        assertEquals(0x7F, HeadUnitSettings.sanitizeLedCycleMask(0));
        assertEquals(0x7F, HeadUnitSettings.sanitizeLedCycleMask(0x80));
        assertEquals(0x7F, HeadUnitSettings.sanitizeLedCycleMask(0xFF));
        assertEquals(0b1000101, HeadUnitSettings.sanitizeLedCycleMask(0b1000101));
        assertEquals(1 << 3, HeadUnitSettings.sanitizeLedCycleMask(1 << 3));

        int mask = 0b1000101; // Red (1), Blue (3), White (7)
        assertFalse(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_OFF));
        assertTrue(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_RED));
        assertFalse(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_GREEN));
        assertTrue(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_BLUE));
        assertTrue(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_WHITE));
        assertFalse(HeadUnitSettings.isColorInCycleMask(mask, HeadUnitSettings.LED_CYCLE));
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.firstCycleColor(mask));

        int toggledOn = HeadUnitSettings.toggleColorInCycleMask(mask, HeadUnitSettings.LED_GREEN);
        assertTrue(HeadUnitSettings.isColorInCycleMask(toggledOn, HeadUnitSettings.LED_GREEN));

        int toggledOff = HeadUnitSettings.toggleColorInCycleMask(mask, HeadUnitSettings.LED_BLUE);
        assertEquals(0b1000001, toggledOff);

        int single = 1 << (HeadUnitSettings.LED_RED - 1);
        // Never allow removing the last remaining color from the cycle mask
        assertEquals(single, HeadUnitSettings.toggleColorInCycleMask(single, HeadUnitSettings.LED_RED));
        assertEquals(mask, HeadUnitSettings.toggleColorInCycleMask(mask, HeadUnitSettings.LED_OFF));
        assertEquals(mask, HeadUnitSettings.toggleColorInCycleMask(mask, HeadUnitSettings.LED_CYCLE));
    }

    @Test public void nextCycleColorSequentialWrapsAcrossSparseAndFullMasks() {
        int full = HeadUnitSettings.LED_CYCLE_DEFAULT_MASK;
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_OFF, full, false, 0));
        int cur = HeadUnitSettings.LED_RED;
        for (int expected = HeadUnitSettings.LED_GREEN; expected <= HeadUnitSettings.LED_WHITE; expected++) {
            cur = HeadUnitSettings.nextCycleColor(cur, full, false, 0);
            assertEquals(expected, cur);
        }
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.nextCycleColor(cur, full, false, 0));

        // Sparse mask: Red (1) + Blue (3) + White (7) = 0b1000101
        int sparse = 0b1000101;
        assertEquals(HeadUnitSettings.LED_BLUE, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_RED, sparse, false, 0));
        assertEquals(HeadUnitSettings.LED_WHITE, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_BLUE, sparse, false, 0));
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_WHITE, sparse, false, 0));
        assertEquals(HeadUnitSettings.LED_BLUE, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_GREEN, sparse, false, 0));
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_CYCLE, sparse, false, 0));

        // Single-bit mask stays on that color
        int single = 1 << (HeadUnitSettings.LED_CYAN - 1);
        assertEquals(HeadUnitSettings.LED_CYAN, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_CYAN, single, false, 0));
        assertEquals(HeadUnitSettings.LED_CYAN, HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_CYAN, single, true, 3));
    }

    @Test public void nextCycleColorRandomNeverRepeatsImmediatePrevious() {
        int sparse = 0b1000101; // Red (1), Blue (3), White (7)
        int[] sparseColors = {HeadUnitSettings.LED_RED, HeadUnitSettings.LED_BLUE, HeadUnitSettings.LED_WHITE};
        for (int cur : sparseColors) {
            Set<Integer> seen = new HashSet<>();
            for (int r = -5; r <= 12; r++) {
                int next = HeadUnitSettings.nextCycleColor(cur, sparse, true, r);
                assertTrue(HeadUnitSettings.isColorInCycleMask(sparse, next));
                assertNotEquals(cur, next);
                seen.add(next);
            }
            assertEquals(2, seen.size());
        }

        // Extreme int bounds (Math.floorMod safety)
        int minNext = HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_RED, 0x7F, true, Integer.MIN_VALUE);
        assertTrue(HeadUnitSettings.isColorInCycleMask(0x7F, minNext));
        assertNotEquals(HeadUnitSettings.LED_RED, minNext);

        int maxNext = HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_WHITE, 0x7F, true, Integer.MAX_VALUE);
        assertTrue(HeadUnitSettings.isColorInCycleMask(0x7F, maxNext));
        assertNotEquals(HeadUnitSettings.LED_WHITE, maxNext);

        // Current color outside mask still returns a valid color in mask
        int fromOff = HeadUnitSettings.nextCycleColor(HeadUnitSettings.LED_OFF, sparse, true, 1);
        assertTrue(HeadUnitSettings.isColorInCycleMask(sparse, fromOff));
    }

    @Test public void ledCycleSettingsPersistAndStopCleanly() {
        assertEquals(HeadUnitSettings.LED_CYCLE_DEFAULT_MS, HeadUnitSettings.ledCycleMs(null));
        assertEquals(HeadUnitSettings.LED_CYCLE_DEFAULT_MASK, HeadUnitSettings.ledCycleMask(null));
        assertFalse(HeadUnitSettings.ledCycleRandom(null));

        Context ctx = fakePrefsContext();
        assertEquals(HeadUnitSettings.LED_CYCLE_DEFAULT_MS, HeadUnitSettings.ledCycleMs(ctx));
        assertEquals(HeadUnitSettings.LED_CYCLE_DEFAULT_MASK, HeadUnitSettings.ledCycleMask(ctx));
        assertFalse(HeadUnitSettings.ledCycleRandom(ctx));

        HeadUnitSettings.setLedCycleMs(ctx, 1749);
        assertEquals(1500, HeadUnitSettings.ledCycleMs(ctx));
        HeadUnitSettings.setLedCycleMs(ctx, 25000);
        assertEquals(10000, HeadUnitSettings.ledCycleMs(ctx));

        HeadUnitSettings.setLedCycleMask(ctx, 0b10101);
        assertEquals(0b10101, HeadUnitSettings.ledCycleMask(ctx));
        HeadUnitSettings.setLedCycleMask(ctx, 0);
        assertEquals(HeadUnitSettings.LED_CYCLE_DEFAULT_MASK, HeadUnitSettings.ledCycleMask(ctx));

        HeadUnitSettings.setLedCycleRandom(ctx, true);
        assertTrue(HeadUnitSettings.ledCycleRandom(ctx));
        HeadUnitSettings.setLedCycleRandom(ctx, false);
        assertFalse(HeadUnitSettings.ledCycleRandom(ctx));

        HeadUnitSettings.setLedColor(ctx, HeadUnitSettings.LED_CYCLE);
        assertEquals(HeadUnitSettings.LED_CYCLE, HeadUnitSettings.ledColor(ctx));
        HeadUnitSettings.setLedCycleMs(ctx, 2000);
        HeadUnitSettings.setLedCycleMask(ctx, 0b1000101);
        HeadUnitSettings.setLedCycleRandom(ctx, true);
        HeadUnitSettings.stopLedCycle();
        HeadUnitSettings.setLedColor(ctx, HeadUnitSettings.LED_RED);
        assertEquals(HeadUnitSettings.LED_RED, HeadUnitSettings.ledColor(ctx));
    }

    @Test public void balanceAndFaderClampToHardwareRange() {
        assertEquals(0, HeadUnitSettings.clampBalance(Integer.MIN_VALUE));
        assertEquals(0, HeadUnitSettings.clampBalance(-1));
        assertEquals(0, HeadUnitSettings.clampBalance(0));
        assertEquals(7, HeadUnitSettings.clampBalance(7));
        assertEquals(14, HeadUnitSettings.clampBalance(14));
        assertEquals(14, HeadUnitSettings.clampBalance(15));
        assertEquals(14, HeadUnitSettings.clampBalance(Integer.MAX_VALUE));

        assertEquals(0, HeadUnitSettings.clampFader(Integer.MIN_VALUE));
        assertEquals(0, HeadUnitSettings.clampFader(-3));
        assertEquals(0, HeadUnitSettings.clampFader(0));
        assertEquals(7, HeadUnitSettings.clampFader(7));
        assertEquals(14, HeadUnitSettings.clampFader(14));
        assertEquals(14, HeadUnitSettings.clampFader(22));
        assertEquals(14, HeadUnitSettings.clampFader(Integer.MAX_VALUE));
    }

    @Test public void balanceFaderAndStageSummaryFormatCorrectly() {
        assertEquals("Left 7", HeadUnitSettings.formatBalance(-5));
        assertEquals("Left 7", HeadUnitSettings.formatBalance(0));
        assertEquals("Left 4", HeadUnitSettings.formatBalance(3));
        assertEquals("Center", HeadUnitSettings.formatBalance(7));
        assertEquals("Right 2", HeadUnitSettings.formatBalance(9));
        assertEquals("Right 7", HeadUnitSettings.formatBalance(14));
        assertEquals("Right 7", HeadUnitSettings.formatBalance(99));

        assertEquals("Front 7", HeadUnitSettings.formatFader(-5));
        assertEquals("Front 7", HeadUnitSettings.formatFader(0));
        assertEquals("Front 3", HeadUnitSettings.formatFader(4));
        assertEquals("Center", HeadUnitSettings.formatFader(7));
        assertEquals("Rear 2", HeadUnitSettings.formatFader(9));
        assertEquals("Rear 7", HeadUnitSettings.formatFader(14));
        assertEquals("Rear 7", HeadUnitSettings.formatFader(99));

        assertEquals("Center", HeadUnitSettings.formatStageSummary(7, 7));
        assertEquals("Front 3", HeadUnitSettings.formatStageSummary(7, 4));
        assertEquals("Rear 5", HeadUnitSettings.formatStageSummary(7, 12));
        assertEquals("Left 4", HeadUnitSettings.formatStageSummary(3, 7));
        assertEquals("Right 2", HeadUnitSettings.formatStageSummary(9, 7));
        assertEquals("Rear 2 · Left 4", HeadUnitSettings.formatStageSummary(3, 9));
        assertEquals("Front 7 · Right 7", HeadUnitSettings.formatStageSummary(20, -4));
    }

    @Test public void userEqBandsFallbackToLiveHardwareAndPreserveUntouchedSiblings() {
        Map<String, Integer> sys = new HashMap<>();
        sys.put("mcu_eq", HeadUnitSettings.EQ_USER);
        sys.put("mcu_bass", 12);
        sys.put("mcu_tenor", 8);
        sys.put("mcu_treble", 5);
        Context ctx = fakePrefsContext(sys);

        // Missing SharedPreferences keys fall back per-band to live hardware (not flat 7,7,7)
        assertArrayEquals(new int[]{12, 8, 5}, HeadUnitSettings.getUserBands(ctx));
        assertArrayEquals(new int[]{12, 8, 5}, HeadUnitSettings.presetBands(ctx, HeadUnitSettings.EQ_USER));

        // Adjusting one band persists untouched sibling bands from live hardware too
        HeadUnitSettings.setUserBand(ctx, HeadUnitSettings.BAND_TREBLE, 10);
        assertArrayEquals(new int[]{12, 8, 10}, HeadUnitSettings.getUserBands(ctx));

        // Cycling away to Pop (hardware mcu_eq=2, bands=5,11,5) and reading EQ_USER still keeps {12, 8, 10}
        sys.put("mcu_eq", 2);
        sys.put("mcu_bass", 5);
        sys.put("mcu_tenor", 11);
        sys.put("mcu_treble", 5);
        assertArrayEquals(new int[]{5, 11, 5}, HeadUnitSettings.presetBands(ctx, 2));
        assertArrayEquals(new int[]{12, 8, 10}, HeadUnitSettings.presetBands(ctx, HeadUnitSettings.EQ_USER));

        // While hardware is on EQ_USER, presetBands(ctx, EQ_USER) returns live hardware as ground truth
        sys.put("mcu_eq", HeadUnitSettings.EQ_USER);
        sys.put("mcu_bass", 14);
        sys.put("mcu_tenor", 6);
        sys.put("mcu_treble", 9);
        assertArrayEquals(new int[]{14, 6, 9}, HeadUnitSettings.presetBands(ctx, HeadUnitSettings.EQ_USER));
    }

    @Test public void getUserBandsSupportsPartialSavedPreferences() {
        Map<String, Integer> sys = new HashMap<>();
        sys.put("mcu_eq", 1); // Flat
        sys.put("mcu_bass", 4);
        sys.put("mcu_tenor", 9);
        sys.put("mcu_treble", 11);
        Context ctx = fakePrefsContext(sys);

        ctx.getSharedPreferences("home", Context.MODE_PRIVATE)
                .edit()
                .putInt("eq_user_bass", 13)
                .apply();
        assertArrayEquals(new int[]{13, 9, 11}, HeadUnitSettings.getUserBands(ctx));
    }

    @Test public void knobStabilizerDefaultsToTrueAndPersists() {
        assertTrue(HeadUnitSettings.knobStabilizer(null));
        Context ctx = fakePrefsContext();
        assertTrue(HeadUnitSettings.knobStabilizer(ctx));
        HeadUnitSettings.setKnobStabilizer(ctx, false);
        assertFalse(HeadUnitSettings.knobStabilizer(ctx));
        HeadUnitSettings.setKnobStabilizer(ctx, true);
        assertTrue(HeadUnitSettings.knobStabilizer(ctx));
    }

    private static Context fakePrefsContext() {
        return fakePrefsContext(null);
    }

    private static Context fakePrefsContext(Map<String, Integer> systemInts) {
        Map<String, Object> store = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "putInt":
                        case "putBoolean":
                        case "putString":
                        case "putLong":
                        case "putFloat":
                            store.put((String) args[0], args[1]);
                            return proxy;
                        case "remove":
                            store.remove((String) args[0]);
                            return proxy;
                        case "clear":
                            store.clear();
                            return proxy;
                        case "commit":
                            return true;
                        case "apply":
                            return null;
                        default:
                            return proxy;
                    }
                });
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getInt": {
                            Object v = store.get(args[0]);
                            return v instanceof Integer ? v : args[1];
                        }
                        case "getBoolean": {
                            Object v = store.get(args[0]);
                            return v instanceof Boolean ? v : args[1];
                        }
                        case "getString": {
                            Object v = store.get(args[0]);
                            return v instanceof String ? v : args[1];
                        }
                        case "contains":
                            return store.containsKey(args[0]);
                        case "edit":
                            return editor;
                        default:
                            return null;
                    }
                });
        class FakeContext extends ContextWrapper implements HeadUnitSettings.SystemIntOverride {
            FakeContext() {
                super(null);
            }

            @Override public Context getApplicationContext() {
                return this;
            }

            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return prefs;
            }

            @Override public int getSystemInt(String key, int fallback) {
                if (systemInts != null) {
                    Integer val = systemInts.get(key);
                    if (val != null) return val;
                }
                return fallback;
            }
        }
        return new FakeContext();
    }
}
