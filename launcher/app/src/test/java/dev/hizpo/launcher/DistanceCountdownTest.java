package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DistanceCountdownTest {
    @Test public void countsDownSmoothlyBetweenCoarseMessages() {
        DistanceCountdown c = new DistanceCountdown();
        float v = 14f;                       // m/s
        float truth = 400f;
        long t = 0;
        c.update(1, 400, v, t);
        float prev = c.step(t, v), maxStep = 0f;
        int changes = 0;
        String shown = "";
        for (int i = 1; i <= 270; i++) {     // 27 s in 100 ms frames; AA speaks once a second, rounded to 10 m
            t += 100;
            truth -= v * 0.1f;
            if (i % 10 == 0) c.update(1, Math.max(0, Math.round(truth / 10f) * 10), v, t);
            float m = c.step(t, v);
            assertTrue("never counts up: " + prev + " -> " + m, m <= prev + 1e-3f);
            maxStep = Math.max(maxStep, prev - m);
            prev = m;
            assertTrue("stays close to the truth: " + m + " vs " + truth, Math.abs(m - truth) < 9f);
            String s = DistanceCountdown.format(m)[0];
            if (!s.equals(shown)) { changes++; shown = s; }
        }
        assertTrue("moves in small steps: " + maxStep, maxStep < 3.5f);   // 1.4 m per frame plus an eased correction
        assertTrue("the text changes often enough to look alive: " + changes, changes > 40);
    }

    @Test public void aNewManeuverOrABigJumpSnaps() {
        DistanceCountdown c = new DistanceCountdown();
        c.update(1, 60, 10f, 0);
        c.step(0, 10f);
        c.update(2, 800, 10f, 100);
        assertEquals(800f, c.step(100, 10f), 1f);
        c.update(2, 830, 10f, 200);          // a little above: ignored
        assertTrue(c.step(200, 0f) < 805f);
        c.update(2, 1500, 10f, 300);         // far above: a re-route, snaps
        assertEquals(1496f, c.step(300, 0f), 5f);
    }

    @Test public void stoppedMeansNoCountdownAndNoNegative() {
        DistanceCountdown c = new DistanceCountdown();
        c.update(1, 30, 0f, 0);
        assertEquals(30f, c.step(5000, 0f), 0.01f);
        c.update(1, 0, 10f, 5000);
        assertTrue(c.step(8000, 10f) >= 0f);
    }

    @Test public void formatSteps() {
        assertEquals("Now", DistanceCountdown.format(6f)[0]);
        assertEquals("45", DistanceCountdown.format(46f)[0]);
        assertEquals("m", DistanceCountdown.format(46f)[1]);
        assertEquals("120", DistanceCountdown.format(123f)[0]);
        assertEquals("1.2", DistanceCountdown.format(1290f)[0]);
        assertEquals("km", DistanceCountdown.format(1290f)[1]);
        assertEquals("12", DistanceCountdown.format(12100f)[0]);
    }
}
