package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DspEqControllerTest {
    @Test public void clampDbStaysWithinRange() {
        assertEquals(-10, DspEqController.clampDb(Integer.MIN_VALUE));
        assertEquals(-10, DspEqController.clampDb(-15));
        assertEquals(-10, DspEqController.clampDb(-10));
        assertEquals(-4, DspEqController.clampDb(-4));
        assertEquals(0, DspEqController.clampDb(0));
        assertEquals(5, DspEqController.clampDb(5));
        assertEquals(10, DspEqController.clampDb(10));
        assertEquals(10, DspEqController.clampDb(11));
        assertEquals(10, DspEqController.clampDb(Integer.MAX_VALUE));
    }

    @Test public void clampProfileStaysWithinZeroToThree() {
        assertEquals(DspEqController.PROFILE_FLAT, DspEqController.clampProfile(Integer.MIN_VALUE));
        assertEquals(DspEqController.PROFILE_FLAT, DspEqController.clampProfile(-1));
        assertEquals(DspEqController.PROFILE_FLAT, DspEqController.clampProfile(0));
        assertEquals(DspEqController.PROFILE_CALIBRATED, DspEqController.clampProfile(1));
        assertEquals(DspEqController.PROFILE_BASS, DspEqController.clampProfile(2));
        assertEquals(DspEqController.PROFILE_CUSTOM, DspEqController.clampProfile(3));
        assertEquals(DspEqController.PROFILE_CUSTOM, DspEqController.clampProfile(4));
        assertEquals(DspEqController.PROFILE_CUSTOM, DspEqController.clampProfile(Integer.MAX_VALUE));
    }

    @Test public void dspEnableMatchesProfiles() {
        assertFalse(DspEqController.isDspEnabledForProfile(DspEqController.PROFILE_FLAT));
        assertTrue(DspEqController.isDspEnabledForProfile(DspEqController.PROFILE_CALIBRATED));
        assertTrue(DspEqController.isDspEnabledForProfile(DspEqController.PROFILE_BASS));
        assertTrue(DspEqController.isDspEnabledForProfile(DspEqController.PROFILE_CUSTOM));
        assertFalse(DspEqController.isDspEnabledForProfile(-5));
        assertTrue(DspEqController.isDspEnabledForProfile(99));
    }

    @Test public void profileBandsReturnsExpectedCopies() {
        int[] custom = {-12, -5, 0, 2, 4, 6, 8, 12, 1, -2};
        assertArrayEquals(new int[10], DspEqController.profileBands(DspEqController.PROFILE_FLAT, custom));

        int[] calib = DspEqController.profileBands(DspEqController.PROFILE_CALIBRATED, custom);
        assertArrayEquals(new int[]{2, 5, 0, 1, -5, -3, -2, 3, 2, -3}, calib);
        assertNotSame(DspEqController.CALIBRATED_GAINS, calib);
        calib[0] = 9;
        assertEquals(2, DspEqController.CALIBRATED_GAINS[0]);

        int[] bass = DspEqController.profileBands(DspEqController.PROFILE_BASS, custom);
        assertArrayEquals(new int[]{4, 5, 3, 1, 0, 0, 1, 2, 1, 0}, bass);
        assertNotSame(DspEqController.BASS_GAINS, bass);
        bass[0] = -4;
        assertEquals(4, DspEqController.BASS_GAINS[0]);

        int[] customOut = DspEqController.profileBands(DspEqController.PROFILE_CUSTOM, custom);
        assertArrayEquals(new int[]{-10, -5, 0, 2, 4, 6, 8, 10, 1, -2}, customOut);
        assertNotSame(custom, customOut);

        assertArrayEquals(
                DspEqController.CALIBRATED_GAINS,
                DspEqController.profileBands(DspEqController.PROFILE_CUSTOM, null));
        assertArrayEquals(
                DspEqController.CALIBRATED_GAINS,
                DspEqController.profileBands(DspEqController.PROFILE_CUSTOM, new int[]{1, 2, 3}));
    }

    @Test public void formatDbFormatsSignedValuesAndClamps() {
        assertEquals("+4", DspEqController.formatDb(4));
        assertEquals("0", DspEqController.formatDb(0));
        assertEquals("-4", DspEqController.formatDb(-4));
        assertEquals("+10", DspEqController.formatDb(10));
        assertEquals("-10", DspEqController.formatDb(-10));
        assertEquals("+10", DspEqController.formatDb(42));
        assertEquals("-10", DspEqController.formatDb(-42));
    }

    @Test public void encodeAndDecodeBandsRoundTripAndFallback() {
        int[] raw = {1, 4, 3, 1, -4, 0, 3, 5, 3, 1};
        String encoded = DspEqController.encodeBands(raw);
        assertEquals("1,4,3,1,-4,0,3,5,3,1", encoded);
        assertArrayEquals(raw, DspEqController.decodeBands(encoded, new int[10]));

        int[] unclamped = {-20, -10, -1, 0, 1, 2, 3, 4, 10, 99};
        assertEquals("-10,-10,-1,0,1,2,3,4,10,10", DspEqController.encodeBands(unclamped));
        assertArrayEquals(
                new int[]{-10, -10, -1, 0, 1, 2, 3, 4, 10, 10},
                DspEqController.decodeBands(" -20, -10 , -1,0,1,2,3,4,10,99 ", new int[10]));

        int[] fallback = {2, 2, 2, 2, 2, 2, 2, 2, 2, 2};
        int[] fromNull = DspEqController.decodeBands(null, fallback);
        assertArrayEquals(fallback, fromNull);
        assertNotSame(fallback, fromNull);

        assertArrayEquals(fallback, DspEqController.decodeBands("", fallback));
        assertArrayEquals(fallback, DspEqController.decodeBands("1,2,3", fallback));
        assertArrayEquals(fallback, DspEqController.decodeBands("1,2,3,4,5,6,7,8,9,bad", fallback));
        assertArrayEquals(DspEqController.CALIBRATED_GAINS, DspEqController.decodeBands("bad", null));
    }

    @Test public void calibratedCurveAndBandTablesAreSane() {
        assertEquals(10, DspEqController.BAND_COUNT);
        assertEquals(10, DspEqController.BAND_LABELS.length);
        assertEquals(10, DspEqController.BAND_CUTOFF_HZ.length);
        assertEquals(10, DspEqController.CALIBRATED_GAINS.length);
        assertEquals(10, DspEqController.BASS_GAINS.length);
        assertArrayEquals(new String[]{"Flat", "Car", "Bass", "Custom"}, DspEqController.PROFILE_LABELS);
        assertArrayEquals(new String[]{"Flat", "Car", "Bass", "Custom"}, DspEqController.PROFILE_NAMES);

        float prevHz = 0f;
        for (int i = 0; i < DspEqController.BAND_COUNT; i++) {
            assertTrue(DspEqController.BAND_CUTOFF_HZ[i] > prevHz);
            prevHz = DspEqController.BAND_CUTOFF_HZ[i];
            int g = DspEqController.CALIBRATED_GAINS[i];
            assertTrue(g >= DspEqController.MIN_DB && g <= DspEqController.MAX_DB);
            int bg = DspEqController.BASS_GAINS[i];
            assertTrue(bg >= DspEqController.MIN_DB && bg <= DspEqController.MAX_DB);
        }
        assertEquals(20000f, prevHz, 0.01f);
        assertArrayEquals(new int[]{2, 5, 0, 1, -5, -3, -2, 3, 2, -3}, DspEqController.CALIBRATED_GAINS);
        assertArrayEquals(new int[]{4, 5, 3, 1, 0, 0, 1, 2, 1, 0}, DspEqController.BASS_GAINS);
    }
}
