package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SpeedHudTest {
    private static final float EPS = 1e-4f;

    @Test public void geometryAndConcentricInvariantsHold() {
        assertEquals(104, SpeedHudView.X);
        assertEquals(468, SpeedHudView.Y);
        assertEquals(256, SpeedHudView.WIDTH);
        assertEquals(116, SpeedHudView.HEIGHT);
        assertEquals(584, SpeedHudView.Y + SpeedHudView.HEIGHT);

        assertEquals(SpeedHudView.POD_H * 0.5f, SpeedHudView.POD_R, EPS);
        assertEquals(SpeedHudView.POD_TOP + SpeedHudView.POD_R, SpeedHudView.POD_CY, EPS);
        assertEquals(SpeedHudView.HEIGHT, SpeedHudView.POD_BOTTOM);

        // Concentric sign inset matches pod outer radius
        assertEquals(SpeedHudView.POD_R, SpeedHudView.SIGN_OUTER_R + SpeedHudView.SIGN_INSET, EPS);
        assertEquals(SpeedHudView.SIGN_CX,
                SpeedHudView.POD_W_LIMIT - SpeedHudView.SIGN_INSET - (int) SpeedHudView.SIGN_OUTER_R);
        assertEquals(SpeedHudView.POD_W_SOLO,
                SpeedHudView.SIGN_CX - (int) SpeedHudView.SIGN_OUTER_R);
        assertEquals(SpeedHudView.POD_W_SOLO / 2, SpeedHudView.SPEED_CX);

        // Overhead fine capsule sits 8 px above main pod with matching full-capsule geometry
        assertEquals(8, SpeedHudView.POD_TOP - SpeedHudView.FINE_BOTTOM);
        assertEquals(SpeedHudView.FINE_H * 0.5f, SpeedHudView.FINE_R, EPS);
        assertTrue(SpeedHudView.FINE_MAX_W <= SpeedHudView.WIDTH - 8f);
    }

    @Test public void fineLeftCentersOverPodAndClampsAtZero() {
        assertEquals(27f, SpeedHudView.fineLeft(SpeedHudView.POD_W_LIMIT, 92f), EPS);
        assertEquals(13f, SpeedHudView.fineLeft(SpeedHudView.POD_W_LIMIT, 120f), EPS);
        assertEquals(0f, SpeedHudView.fineLeft(SpeedHudView.POD_W_LIMIT, 146f), EPS);
        assertEquals(0f, SpeedHudView.fineLeft(SpeedHudView.POD_W_LIMIT, SpeedHudView.FINE_MAX_W), EPS);
        assertEquals(0f, SpeedHudView.fineLeft(SpeedHudView.POD_W_SOLO, 92f), EPS);
    }

    @Test public void overspeedTierHysteresisMatchesSpec() {
        int n = SpeedHudView.TIER_NORMAL;
        int a = SpeedHudView.TIER_AMBER;
        int r = SpeedHudView.TIER_RED;

        assertEquals(n, SpeedHudView.nextTier(r, 0, 120));
        assertEquals(n, SpeedHudView.nextTier(r, 50, -1));

        // Normal transitions
        assertEquals(n, SpeedHudView.nextTier(n, 50, 54));
        assertEquals(a, SpeedHudView.nextTier(n, 50, 55));
        assertEquals(r, SpeedHudView.nextTier(n, 50, 60));

        // Amber hysteresis
        assertEquals(a, SpeedHudView.nextTier(a, 50, 54));
        assertEquals(n, SpeedHudView.nextTier(a, 50, 53));
        assertEquals(r, SpeedHudView.nextTier(a, 50, 60));

        // Red hysteresis
        assertEquals(r, SpeedHudView.nextTier(r, 50, 59));
        assertEquals(a, SpeedHudView.nextTier(r, 50, 58));
        assertEquals(n, SpeedHudView.nextTier(r, 50, 53));
    }

    @Test public void easingAndApproachBehaveCleanly() {
        assertEquals(0f, SpeedHudView.easeOutCubic(-0.5f), EPS);
        assertEquals(1f, SpeedHudView.easeOutCubic(1.5f), EPS);
        assertTrue(SpeedHudView.easeOutCubic(0.5f) > 0.5f);

        assertEquals(0f, SpeedHudView.easeInCubic(-0.5f), EPS);
        assertEquals(1f, SpeedHudView.easeInCubic(1.5f), EPS);
        assertTrue(SpeedHudView.easeInCubic(0.5f) < 0.5f);

        float v = 92f;
        for (int i = 0; i < 60; i++) {
            float next = SpeedHudView.approach(v, 200f, 1f / 60f, 0.075f);
            assertTrue(next >= v && next <= 200f);
            v = next;
        }
        assertEquals(200f, v, 0.01f);
    }

    @Test public void podSpringExpandsAndCollapsesWithoutNegativeUndershoot() {
        SpeedHudView.PodSpring spring = new SpeedHudView.PodSpring();
        float maxExpand = 0f;
        for (int f = 0; f < 90 && !spring.isSettled(1f); f++) {
            spring.step(1f, 1f / 60f);
            assertFalse(Float.isNaN(spring.value) || Float.isInfinite(spring.value));
            maxExpand = Math.max(maxExpand, spring.value);
        }
        assertTrue("pod spring should settle within 1.5 s", spring.isSettled(1f));
        assertEquals(1f, spring.value, 1e-4f);
        assertTrue("overshoot stays subtle (<5%)", maxExpand < 1.05f);

        for (int f = 0; f < 90 && !spring.isSettled(0f); f++) {
            spring.step(0f, 1f / 60f);
            assertTrue("pod width never shrinks below solo width", spring.value >= 0f);
        }
        assertTrue("pod spring should settle back to 0 within 1.5 s", spring.isSettled(0f));
        assertEquals(0f, spring.value, 1e-4f);
    }
}
