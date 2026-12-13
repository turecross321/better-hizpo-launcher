package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BounceScrollViewTest {
    private static final float DIM = BounceScrollView.MAX_OVERSCROLL_PX;

    @Test public void rubberBandIsOddSymmetricMonotonicSubLinearAndBounded() {
        assertEquals(0f, BounceScrollView.rubberBand(0f, DIM), 1e-6f);
        assertEquals(0f, BounceScrollView.rubberBand(50f, 0f), 1e-6f);
        assertEquals(0f, BounceScrollView.rubberBand(Float.NaN, DIM), 1e-6f);

        float prev = 0f;
        float[] samples = {1f, 10f, 25f, 50f, 100f, 200f, 500f, 2000f, 100_000f};
        for (float d : samples) {
            float pos = BounceScrollView.rubberBand(d, DIM);
            float neg = BounceScrollView.rubberBand(-d, DIM);

            // Odd symmetry
            assertEquals("odd symmetry for d=" + d, -pos, neg, 1e-5f);
            // Strictly monotonic
            assertTrue("monotonic for d=" + d + ": " + pos + " > " + prev, pos > prev);
            // Sub-linear / damped
            assertTrue("sub-linear for d=" + d + ": " + pos + " < " + d, pos < d);
            // Strictly bounded by maxDim
            assertTrue("bounded for d=" + d + ": " + pos + " < " + DIM, pos < DIM);
            assertFalse(Float.isNaN(pos) || Float.isInfinite(pos));

            prev = pos;
        }
    }

    @Test public void invRubberBandRoundTrips() {
        assertEquals(0f, BounceScrollView.invRubberBand(0f, DIM), 1e-6f);
        float[] raws = {-400f, -120f, -25f, -3f, 3f, 25f, 120f, 400f};
        for (float raw : raws) {
            float damped = BounceScrollView.rubberBand(raw, DIM);
            float recovered = BounceScrollView.invRubberBand(damped, DIM);
            assertEquals("round-trip for raw=" + raw, raw, recovered, 1e-3f);
        }
        // Extreme damped values near maxDim stay finite
        float extreme = BounceScrollView.invRubberBand(DIM, DIM);
        assertTrue(Float.isFinite(extreme) && extreme > 0f);
    }

    @Test public void springConvergesFromPositiveAndNegativeDisplacements() {
        for (float start : new float[]{120f, 40f, -40f, -120f}) {
            BounceScrollView.Spring spring = new BounceScrollView.Spring();
            spring.reset(start, 0f);
            boolean moving = true;
            int frames = 0;
            while (moving && frames < 180) {
                moving = spring.step(1f / 60f);
                assertFalse("no NaN at frame " + frames, Float.isNaN(spring.value) || Float.isNaN(spring.velocity));
                assertTrue("no divergence at frame " + frames, Math.abs(spring.value) <= Math.abs(start) + 1f);
                frames++;
            }
            assertFalse("settled within 3s for start=" + start, moving);
            assertEquals(0f, spring.value, 1e-6f);
            assertEquals(0f, spring.velocity, 1e-6f);
        }
    }

    @Test public void springConvergesFromFlingImpulseWithoutDivergence() {
        for (float impulse : new float[]{1800f, 750f, -750f, -1800f}) {
            BounceScrollView.Spring spring = new BounceScrollView.Spring();
            spring.reset(0f, impulse);
            float peak = 0f;
            boolean moving = true;
            int frames = 0;
            while (moving && frames < 180) {
                moving = spring.step(1f / 60f);
                assertFalse(Float.isNaN(spring.value) || Float.isNaN(spring.velocity));
                assertTrue(Float.isFinite(spring.value) && Float.isFinite(spring.velocity));
                if (impulse > 0f) peak = Math.max(peak, spring.value);
                else peak = Math.min(peak, spring.value);
                frames++;
            }
            assertFalse("fling impulse settled within 3s for impulse=" + impulse, moving);
            assertTrue("fling produced visible displacement: " + peak, Math.abs(peak) > 10f);
            assertEquals(0f, spring.value, 1e-6f);
            assertEquals(0f, spring.velocity, 1e-6f);
        }
    }

    @Test public void springHandlesLargeAndInvalidDtSafely() {
        BounceScrollView.Spring spring = new BounceScrollView.Spring();
        spring.reset(80f, 0f);
        assertTrue(spring.step(0f));
        assertTrue(spring.step(-0.1f));
        assertTrue(spring.step(Float.NaN));
        assertTrue(spring.step(Float.POSITIVE_INFINITY));
        assertEquals(80f, spring.value, 1e-6f);

        // Large dt is clamped and sub-stepped so it stays bounded and finite
        spring.step(2.0f);
        assertTrue(Float.isFinite(spring.value) && Math.abs(spring.value) <= 80f);
    }
}
