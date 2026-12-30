package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for synchronized Day<->Night theme blending ({@link Theme#blend}, {@link Theme#ease}),
 * zero-pop RGB/alpha continuity across the 0.5 midpoint, and {@link CarStageView.NightTransition}
 * master-clock interpolation & mid-flight reversal.
 */
public class ThemeTransitionTest {

    private static final float EPS = 1e-5f;

    @Test public void themeEaseIsSmoothSymmetricAndMonotonic() {
        assertEquals(0f, Theme.ease(-0.5f), EPS);
        assertEquals(0f, Theme.ease(0f), EPS);
        assertEquals(0f, Theme.ease(Float.NaN), EPS);
        assertEquals(0.5f, Theme.ease(0.5f), EPS);
        assertEquals(1f, Theme.ease(1f), EPS);
        assertEquals(1f, Theme.ease(2.0f), EPS);

        // Cubic ease-in-out accelerates from 0 and decelerates into 1
        assertTrue(Theme.ease(0.25f) < 0.25f);
        assertTrue(Theme.ease(0.75f) > 0.75f);

        float prev = -1f;
        for (int i = 0; i <= 100; i++) {
            float u = i / 100f;
            float e = Theme.ease(u);
            assertTrue("ease must be monotonic at u=" + u, e >= prev);
            assertEquals("ease must be symmetric around 0.5", 1f - Theme.ease(1f - u), e, 1e-4f);
            prev = e;
        }
    }

    @Test public void themeBlendReturnsSingletonsAtEndpoints() {
        assertSame(Theme.DAY, Theme.blend(0f));
        assertSame(Theme.DAY, Theme.blend(-0.25f));
        assertSame(Theme.DAY, Theme.blend(Float.NaN));
        assertSame(Theme.NIGHT, Theme.blend(1f));
        assertSame(Theme.NIGHT, Theme.blend(1.5f));

        assertEquals(0f, Theme.DAY.nightAmount, EPS);
        assertEquals(1f, Theme.NIGHT.nightAmount, EPS);
        assertEquals(0.35f, Theme.blend(0.35f).nightAmount, EPS);
    }

    private static void assertChannelMonotonic(String name, int day, int night, int prev, int curr) {
        for (int shift = 0; shift <= 24; shift += 8) {
            int d = (day >>> shift) & 0xFF;
            int n = (night >>> shift) & 0xFF;
            int p = (prev >>> shift) & 0xFF;
            int c = (curr >>> shift) & 0xFF;
            if (n >= d) {
                assertTrue(name + " ch@" + shift + " regressed: " + p + " -> " + c, c >= p && c >= d && c <= n);
            } else {
                assertTrue(name + " ch@" + shift + " regressed: " + p + " -> " + c, c <= p && c <= d && c >= n);
            }
        }
    }

    private static int maxChannelDelta(int a, int b) {
        int max = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int da = (a >>> shift) & 0xFF;
            int db = (b >>> shift) & 0xFF;
            max = Math.max(max, Math.abs(db - da));
        }
        return max;
    }

    @Test public void themeBlendIsMonotonicAcrossAllTokensWithNoMidpointPop() {
        Theme prev = Theme.DAY;
        final int steps = 50;
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            Theme curr = Theme.blend(f);

            assertChannelMonotonic("bg", Theme.DAY.bg, Theme.NIGHT.bg, prev.bg, curr.bg);
            assertChannelMonotonic("rail", Theme.DAY.rail, Theme.NIGHT.rail, prev.rail, curr.rail);
            assertChannelMonotonic("surface", Theme.DAY.surface, Theme.NIGHT.surface, prev.surface, curr.surface);
            assertChannelMonotonic("surface2", Theme.DAY.surface2, Theme.NIGHT.surface2, prev.surface2, curr.surface2);
            assertChannelMonotonic("ink", Theme.DAY.ink, Theme.NIGHT.ink, prev.ink, curr.ink);
            assertChannelMonotonic("ink2", Theme.DAY.ink2, Theme.NIGHT.ink2, prev.ink2, curr.ink2);
            assertChannelMonotonic("ink3", Theme.DAY.ink3, Theme.NIGHT.ink3, prev.ink3, curr.ink3);
            assertChannelMonotonic("fill", Theme.DAY.fill, Theme.NIGHT.fill, prev.fill, curr.fill);
            assertChannelMonotonic("fillActive", Theme.DAY.fillActive, Theme.NIGHT.fillActive, prev.fillActive, curr.fillActive);
            assertChannelMonotonic("hairline", Theme.DAY.hairline, Theme.NIGHT.hairline, prev.hairline, curr.hairline);
            assertChannelMonotonic("specular", Theme.DAY.specular, Theme.NIGHT.specular, prev.specular, curr.specular);
            assertChannelMonotonic("shadow", Theme.DAY.shadow, Theme.NIGHT.shadow, prev.shadow, curr.shadow);
            assertChannelMonotonic("accent", Theme.DAY.accent, Theme.NIGHT.accent, prev.accent, curr.accent);
            assertChannelMonotonic("accentSoft", Theme.DAY.accentSoft, Theme.NIGHT.accentSoft, prev.accentSoft, curr.accentSoft);
            assertChannelMonotonic("green", Theme.DAY.green, Theme.NIGHT.green, prev.green, curr.green);
            assertChannelMonotonic("greenSoft", Theme.DAY.greenSoft, Theme.NIGHT.greenSoft, prev.greenSoft, curr.greenSoft);
            assertChannelMonotonic("greenCard", Theme.DAY.greenCard, Theme.NIGHT.greenCard, prev.greenCard, curr.greenCard);
            assertChannelMonotonic("red", Theme.DAY.red, Theme.NIGHT.red, prev.red, curr.red);
            assertChannelMonotonic("amber", Theme.DAY.amber, Theme.NIGHT.amber, prev.amber, curr.amber);
            assertChannelMonotonic("ghost", Theme.DAY.ghost, Theme.NIGHT.ghost, prev.ghost, curr.ghost);
            assertChannelMonotonic("amberInk", Theme.DAY.amberInk, Theme.NIGHT.amberInk, prev.amberInk, curr.amberInk);
            assertChannelMonotonic("greenInk", Theme.DAY.greenInk, Theme.NIGHT.greenInk, prev.greenInk, curr.greenInk);
            assertChannelMonotonic("redInk", Theme.DAY.redInk, Theme.NIGHT.redInk, prev.redInk, curr.redInk);
            assertChannelMonotonic("scrim", Theme.DAY.scrim, Theme.NIGHT.scrim, prev.scrim, curr.scrim);

            assertTrue(curr.shadowAlpha >= prev.shadowAlpha);
            assertTrue(curr.shadowReach >= prev.shadowReach);
            assertTrue(curr.shadowDy >= prev.shadowDy);

            // Verify Filament clearColor formula matches Theme.blend(f).bg byte-for-byte (+/- 1 rounding)
            int filR = Math.round(((0xF2 / 255f) + ((0x0A - 0xF2) / 255f) * f) * 255f);
            int filG = Math.round(((0xF2 / 255f) + ((0x0B - 0xF2) / 255f) * f) * 255f);
            int filB = Math.round(((0xF7 / 255f) + ((0x0E - 0xF7) / 255f) * f) * 255f);
            assertTrue(Math.abs(((curr.bg >> 16) & 0xFF) - filR) <= 1);
            assertTrue(Math.abs(((curr.bg >> 8) & 0xFF) - filG) <= 1);
            assertTrue(Math.abs((curr.bg & 0xFF) - filB) <= 1);

            prev = curr;
        }

        // Explicitly verify zero midpoint pop across the boolean t.night flip (0.49 -> 0.51)
        Theme below = Theme.blend(0.49f);
        Theme above = Theme.blend(0.51f);
        assertFalse(below.night);
        assertTrue(above.night);
        assertTrue("bg must not pop at 0.5", maxChannelDelta(below.bg, above.bg) <= 8);
        assertTrue("amberInk must not pop at 0.5", maxChannelDelta(below.amberInk, above.amberInk) <= 6);
        assertTrue("greenInk must not pop at 0.5", maxChannelDelta(below.greenInk, above.greenInk) <= 6);
        assertTrue("redInk must not pop at 0.5", maxChannelDelta(below.redInk, above.redInk) <= 6);
        assertTrue("scrim must not pop at 0.5", maxChannelDelta(below.scrim, above.scrim) <= 4);
        assertTrue("BentoView amber cost pill fill must not pop at 0.5",
                maxChannelDelta(BentoView.costPillFill(below, true), BentoView.costPillFill(above, true)) <= 8);
        assertTrue("BentoView amber cost pill border must not pop at 0.5",
                maxChannelDelta(BentoView.costPillBorder(below), BentoView.costPillBorder(above)) <= 4);
        assertTrue("BentoView amber status ink must not pop at 0.5",
                maxChannelDelta(BentoView.amberStatusInk(below), BentoView.amberStatusInk(above)) <= 6);
        assertTrue("BentoView green card ink must not pop at 0.5",
                maxChannelDelta(BentoView.greenCardInk(below), BentoView.greenCardInk(above)) <= 6);
        assertTrue("BentoView avatar initials ink must not pop at 0.5",
                maxChannelDelta(BentoView.avatarInitialsInk(below), BentoView.avatarInitialsInk(above)) <= 6);
        assertTrue("StageGhostView alpha must not pop at 0.5",
                Math.abs(StageGhostView.viewAlpha(above) - StageGhostView.viewAlpha(below)) < 0.003f);
    }

    @Test public void carStageNightTransitionMatchesMasterClockAndReversesSmoothlyMidFlight() {
        CarStageView.NightTransition tr = new CarStageView.NightTransition();
        long dur = HomeActivity.THEME_TRANSITION_NS;
        long t0 = 1_000_000_000L;

        // Forward: Day (0) -> Night (1)
        tr.start(0f, 1f, t0, dur);
        assertTrue(tr.active);
        assertTrue(tr.step(t0));
        assertEquals(0f, tr.value, EPS);

        // Before startNs clamps to from
        assertTrue(tr.step(t0 - 10_000_000L));
        assertEquals(0f, tr.value, EPS);

        // Quarter & midpoint match Theme.ease exactly
        assertTrue(tr.step(t0 + dur / 4));
        assertEquals(Theme.ease(0.25f), tr.value, EPS);
        assertTrue(tr.step(t0 + dur / 2));
        assertEquals(0.5f, tr.value, EPS);

        // Mid-flight reversal at 50% (t1 = t0 + dur / 2): back toward Day (0)
        long t1 = t0 + dur / 2;
        float mid = tr.sampleAt(t1);
        assertEquals(0.5f, mid, EPS);
        tr.start(mid, 0f, t1, dur);
        assertTrue(tr.active);

        // At t1, value stays continuous (no jump)
        assertTrue(tr.step(t1));
        assertEquals(0.5f, tr.value, EPS);

        // Progresses monotonically from 0.5 down to 0.0 over dur
        float prev = tr.value;
        for (int i = 1; i <= 20; i++) {
            long now = t1 + (dur * i) / 20;
            boolean stillRunning = tr.step(now);
            float expected = 0.5f + (0f - 0.5f) * Theme.ease(i / 20f);
            assertEquals(expected, tr.value, 1e-4f);
            assertTrue("reversal must move monotonically toward 0", tr.value <= prev + 1e-6f);
            prev = tr.value;
            if (i < 20) assertTrue(stillRunning);
            else assertFalse(stillRunning);
        }
        assertFalse(tr.active);
        assertEquals(0f, tr.value, EPS);

        // Immediate snap (duration <= 0) settles immediately with active == false
        tr.start(0f, 1f, t1 + dur, 0L);
        assertFalse(tr.active);
        assertEquals(1f, tr.value, EPS);
    }
}
