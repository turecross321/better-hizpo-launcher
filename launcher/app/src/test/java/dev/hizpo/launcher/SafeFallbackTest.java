package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SafeFallbackTest {
    private static final long NOW = 1_000_000_000L;

    @Test public void noCrashesNoRecovery() {
        assertFalse(SafeFallback.shouldEnterRecovery(new long[0], 0, NOW));
        assertFalse(SafeFallback.shouldEnterRecovery(null, 0, NOW));
    }

    @Test public void oneCrashNoRecovery() {
        assertFalse(SafeFallback.shouldEnterRecovery(new long[]{NOW - 1_000}, 1, NOW));
    }

    @Test public void twoCrashesInsideWindowTrigger() {
        assertTrue(SafeFallback.shouldEnterRecovery(new long[]{NOW - 30_000, NOW - 2_000}, 2, NOW));
        // exactly on the edge of the window still counts
        assertTrue(SafeFallback.shouldEnterRecovery(new long[]{NOW - SafeFallback.WINDOW_MS, NOW}, 2, NOW));
    }

    @Test public void twoCrashesFarApartDoNotTrigger() {
        assertFalse(SafeFallback.shouldEnterRecovery(new long[]{NOW - 120_000, NOW - 1_000}, 2, NOW));
        assertFalse(SafeFallback.shouldEnterRecovery(new long[]{NOW - 61_000, NOW - 1_000}, 2, NOW));
    }

    @Test public void threeRapidCrashesTrigger() {
        assertTrue(SafeFallback.shouldEnterRecovery(new long[]{NOW - 9_000, NOW - 5_000, NOW - 1_000}, 3, NOW));
    }

    @Test public void oldCrashesPlusOneRecentDoNotTrigger() {
        assertFalse(SafeFallback.shouldEnterRecovery(new long[]{NOW - 500_000, NOW - 400_000, NOW - 1_000}, 3, NOW));
    }

    @Test public void countLimitsHowManyEntriesAreRead() {
        long[] times = {NOW - 1_000, NOW - 2_000, NOW - 3_000};
        assertFalse(SafeFallback.shouldEnterRecovery(times, 1, NOW));
        assertTrue(SafeFallback.shouldEnterRecovery(times, 99, NOW)); // clamped to the array
        assertFalse(SafeFallback.shouldEnterRecovery(times, -5, NOW));
    }

    @Test public void clockSetBackDoesNotHideALoop() {
        assertTrue(SafeFallback.shouldEnterRecovery(new long[]{NOW + 10_000, NOW + 12_000}, 2, NOW));
    }

    @Test public void unhealthyBootsThresholdTriggers() {
        long[] none = new long[0];
        assertFalse(SafeFallback.shouldEnterRecovery(none, 0, NOW, 0));
        assertFalse(SafeFallback.shouldEnterRecovery(none, 0, NOW, 2));
        assertTrue(SafeFallback.shouldEnterRecovery(none, 0, NOW, 3));
        assertTrue(SafeFallback.shouldEnterRecovery(none, 0, NOW, 7));
        assertTrue(SafeFallback.shouldEnterRecovery(null, 0, NOW, 3));
    }

    @Test public void staleUnhealthyBootsAreForgotten() {
        assertEquals(2, SafeFallback.liveUnhealthyBoots(2, NOW - 30_000, NOW));
        assertEquals(0, SafeFallback.liveUnhealthyBoots(2, NOW - SafeFallback.BOOT_STALE_MS - 1, NOW));
        assertEquals(0, SafeFallback.liveUnhealthyBoots(0, NOW, NOW));
    }

    @Test public void formatCrashHandlesNullMessage() {
        String s = SafeFallback.formatCrash(new NullPointerException());
        assertTrue(s, s.startsWith("java.lang.NullPointerException\n"));
        assertFalse(s.split("\n")[0].contains("null"));
        assertTrue(s.contains("SafeFallbackTest"));
    }

    @Test public void formatCrashIsConcise() {
        String s = SafeFallback.formatCrash(deep(40));
        assertTrue(s, s.startsWith("java.lang.IllegalStateException: boom\n"));
        int frames = s.split("\n  at ", -1).length - 1;
        assertEquals(6, frames);
        assertTrue(s.contains("… "));
        assertTrue(s.length() < 2500);
    }

    @Test public void formatCrashShowsRootCause() {
        Throwable t = new RuntimeException("outer", new IllegalArgumentException("inner"));
        String s = SafeFallback.formatCrash(t);
        assertTrue(s, s.startsWith("java.lang.RuntimeException: outer\n"));
        assertTrue(s, s.contains("Caused by: java.lang.IllegalArgumentException: inner\n"));
    }

    @Test public void formatCrashHandlesNullThrowable() {
        assertTrue(SafeFallback.formatCrash(null).length() > 0);
    }

    @Test public void timesRoundTripAndAreCapped() {
        assertArrayEquals(new long[]{1, 2, 3}, SafeFallback.parseTimes(SafeFallback.joinTimes(new long[]{1, 2, 3})));
        assertArrayEquals(new long[0], SafeFallback.parseTimes(""));
        assertArrayEquals(new long[]{5, 7}, SafeFallback.parseTimes("5,junk,7"));
        long[] t = new long[0];
        for (int i = 1; i <= SafeFallback.MAX_TIMES + 5; i++) t = SafeFallback.appendTime(t, i);
        assertEquals(SafeFallback.MAX_TIMES, t.length);
        assertEquals(SafeFallback.MAX_TIMES + 5, t[t.length - 1]);
        assertEquals(6, t[0]);
    }

    /** An exception created 40 calls deep, so its stack is long. */
    private static Throwable deep(int depth) {
        return depth == 0 ? new IllegalStateException("boom") : deep(depth - 1);
    }
}
