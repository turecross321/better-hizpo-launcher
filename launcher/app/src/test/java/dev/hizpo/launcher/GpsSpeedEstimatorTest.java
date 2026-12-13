package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

/** The ten scenarios of docs/gps-speed-and-limit.md §1.5, plus the CAN standstill rule. 1 Hz fixes unless noted. */
public class GpsSpeedEstimatorTest {
    private static final long T0 = 1_000_000L;
    private static final double LAT0 = 60.17, LON0 = 24.94, M_PER_DEG = 111_195.0;

    /** Drives north from LAT0; everything else about a fix is a parameter of the scenario. */
    private static final class Drive {
        final GpsSpeedEstimator est = new GpsSpeedEstimator();
        final GpsSpeedEstimator.Fix fix = new GpsSpeedEstimator.Fix();
        double metres;
        // what the next fix says; scenarios change these between fixes
        boolean hasAlt = true, hasHAcc = true, hasVAcc = true, hasSpeed = true, hasSAcc = true;
        double alt = 50;
        float hAcc = 4f, vAcc = 3f, sAcc = 0.4f;

        /** A fix at second t whose speed reading is mps; position advances by trueMps over dt. */
        GpsSpeedEstimator.Estimate fix(double t, float readingMps) {
            fix.set(T0 + Math.round(t * 1000), LAT0 + metres / M_PER_DEG, LON0, hasAlt, alt, hasHAcc, hAcc,
                    hasVAcc, vAcc, hasSpeed, readingMps, hasSAcc, sAcc);
            return est.onFix(fix);
        }

        void advance(double mps, double dt) {
            metres += mps * dt;
        }
    }

    private static float mps(double kmh) {
        return (float) (kmh / 3.6);
    }

    @Test public void flatCruise() {
        for (long seed = 1; seed <= 25; seed++) {
            Random rnd = new Random(seed);
            Drive d = new Drive();
            double sum = 0;
            int n = 0;
            for (int i = 0; i < 20; i++) {
                if (i > 0) d.advance(mps(80), 1);
                GpsSpeedEstimator.Estimate e = d.fix(i, mps(80) + (float) rnd.nextGaussian() * 0.3f);
                if (i >= 5) {
                    assertTrue("seed " + seed + " t=" + i + " " + e.speedKmh, Math.abs(e.speedKmh - 80f) < 2.5f);
                    assertTrue(Math.abs(e.gradePercent) < 0.5f);
                    sum += e.speedKmh;
                    n++;
                }
            }
            assertTrue("seed " + seed + " mean " + (sum / n), Math.abs(sum / n - 80.0) < 1.2);
        }
    }

    @Test public void hardBraking() {
        Drive d = new Drive();
        double truth = mps(90);
        GpsSpeedEstimator.Estimate e = null;
        double maxLagKmh = 0;
        for (int t = 0; t <= 18; t++) {
            double v = t < 10 ? truth : Math.max(0, truth - 8.0 * (t - 10));
            if (t > 0) d.advance(v, 1);
            e = d.fix(t, (float) v);
            if (t >= 10 && v > 0) maxLagKmh = Math.max(maxLagKmh, Math.abs(e.speedKmh - v * 3.6));
            if (t == 14) assertTrue("1 s after the stop: " + e.speedKmh, e.speedKmh < 3f); // stopped at 13.125 s
            if (t >= 15) assertEquals("t=" + t, 0, e.displayKmh);
        }
        assertTrue("lag " + maxLagKmh, maxLagKmh < 4.0);
        assertEquals(0f, e.speedKmh, 0f);
    }

    @Test public void hillClimbWithCleanAltitude() {
        Drive d = new Drive();
        d.vAcc = 2f;
        GpsSpeedEstimator.Estimate e = null;
        for (int t = 0; t < 20; t++) {
            d.alt = 100 + 2.0 * t;
            if (t > 0) d.advance(20.0, 1);
            e = d.fix(t, 20f);
            if (t == 12) assertTrue("grade at 12 s " + e.gradePercent, e.gradePercent > 7f);
        }
        assertTrue("grade " + e.gradePercent, e.gradePercent >= 8.5f && e.gradePercent <= 10.5f);
        // true 3D speed: 20 m/s * sqrt(1.01) = 72.36 km/h, from 72.0 horizontal
        assertTrue("speed " + e.speedKmh, e.speedKmh > 72.25f && e.speedKmh < 72.50f);
    }

    @Test public void flatRoadWithNoisyAltitudeNeverSpikes() {
        for (int variant = 0; variant < 4; variant++) {
            boolean alternating = variant % 2 == 0;
            Drive d = new Drive();
            d.vAcc = variant < 2 ? 18f : 3f; // honest, then a HAL that lies about it
            Random rnd = new Random(7 + variant);
            double worst = 0;
            for (int t = 0; t < 30; t++) {
                double jitter = alternating ? (t % 2 == 0 ? 15 : -15) : (rnd.nextDouble() * 2 - 1) * 15;
                d.alt = 50 + jitter;
                if (t > 0) d.advance(20.0, 1);
                GpsSpeedEstimator.Estimate e = d.fix(t, 20f);
                worst = Math.max(worst, Math.abs(e.speedKmh - 72f));
                assertEquals("variant " + variant + " t=" + t, 72, e.displayKmh);
            }
            assertTrue("variant " + variant + " off by " + worst, worst < 0.3);
        }
    }

    @Test public void stationaryDriftNeverUnclamps() {
        Random rnd = new Random(3);
        Drive d = new Drive();
        d.hasAlt = false;
        for (int t = 0; t < 30; t++) {
            boolean spike = t % 3 == 1; // single fixes, never two in a row
            float kmh = spike ? 3.6f + rnd.nextFloat() * 2.9f : rnd.nextFloat() * 1.5f; // up to 6.5 km/h
            // A 6 km/h reading is only believed at once from standstill when the fix is good (<= 12 m, §1.3)
            d.hAcc = spike && kmh >= 6f ? 13f + rnd.nextFloat() * 17f : 8f + rnd.nextFloat() * 22f;
            GpsSpeedEstimator.Estimate e = d.fix(t, mps(kmh));
            assertEquals("t=" + t + " kmh=" + kmh + " acc=" + d.hAcc, 0, e.displayKmh);
            assertEquals(0f, e.speedKmh, 0f);
        }
    }

    @Test public void poorAccuracyFixIsRejectedFromStandstill() {
        Drive d = new Drive();
        assertEquals(0, d.fix(0, 0f).displayKmh);
        d.hAcc = 35f;
        for (int t = 1; t <= 4; t++) {
            GpsSpeedEstimator.Estimate e = d.fix(t, mps(40));
            assertEquals(0, e.displayKmh);
            assertTrue(e.valid);
        }
    }

    @Test public void tunnelDropoutGoesStaleAfterThreePointFiveSeconds() {
        Drive d = new Drive();
        GpsSpeedEstimator.Estimate e = null;
        for (int t = 0; t < 10; t++) {
            if (t > 0) d.advance(mps(60), 1);
            e = d.fix(t, mps(60));
        }
        assertEquals(60, e.displayKmh);
        long last = T0 + 9000;
        for (int s = 1; s <= 3; s++) {
            e = d.est.estimateAt(last + s * 1000L);
            assertTrue("+" + s + " s", e.valid);
            assertEquals("+" + s + " s", 60, e.displayKmh);
        }
        e = d.est.estimateAt(last + 4000);
        assertFalse(e.valid);
        assertEquals(-1, e.displayKmh);
        assertEquals(GpsSpeedEstimator.Source.NONE, e.source);
        // and a fix after the tunnel is taken at face value, not blended with the stale state
        e = d.fix(14, mps(50));
        assertTrue(e.valid);
        assertEquals(50, e.displayKmh);
    }

    @Test public void displayDoesNotFlickerAtHalfKmh() {
        Drive d = new Drive();
        int first = Integer.MIN_VALUE;
        for (int t = 0; t < 20; t++) {
            if (t > 0) d.advance(mps(49.5), 1);
            GpsSpeedEstimator.Estimate e = d.fix(t, mps(t % 2 == 0 ? 49.45 : 49.55));
            if (first == Integer.MIN_VALUE) first = e.displayKmh;
            assertEquals("t=" + t, first, e.displayKmh);
        }
    }

    @Test public void positionDeltaFallbackWithoutDopplerSpeed() {
        Drive d = new Drive();
        d.hasSpeed = false;
        d.hasSAcc = false;
        d.hasAlt = false;
        d.hAcc = 3f;
        GpsSpeedEstimator.Estimate e = null;
        for (int t = 0; t < 10; t++) {
            if (t > 0) d.advance(mps(50), 1);
            e = d.fix(t, 0f);
        }
        assertEquals(50f, e.speedKmh, 3f);
        assertEquals(GpsSpeedEstimator.Source.GPS_POS_DELTA, e.source);
    }

    @Test public void canCalibratesAndBridgesTunnel() {
        Drive d = new Drive();
        GpsSpeedEstimator.Estimate e = null;
        for (int t = 0; t < 30; t++) {
            if (t > 0) d.advance(mps(80), 1);
            e = d.fix(t, mps(80));
            d.est.onCanSpeed(mps(85), T0 + t * 1000L + 500); // the speedometer reads 6.25 % high
        }
        assertEquals("learned scale", 0.941f, d.est.canScale(), 0.01f);
        assertEquals(GpsSpeedEstimator.Source.GPS_DOPPLER, e.source);
        assertEquals(80f, e.speedKmh, 0.5f); // GPS stays the authority while it is there
        long last = T0 + 29_000;
        for (int s = 1; s <= 6; s++) {
            d.est.onCanSpeed(mps(85), last + s * 1000L - 500);
            d.est.onCanSpeed(mps(85), last + s * 1000L);
            e = d.est.estimateAt(last + s * 1000L);
            assertTrue(e.valid);
            if (s >= 4) {
                assertEquals(GpsSpeedEstimator.Source.CAN_BRIDGE, e.source);
                assertEquals("+" + s + " s", 80f, e.speedKmh, 1.5f); // not 85, and not "--"
            }
        }
    }

    @Test public void canZeroConfirmsStandstillAhead_ofTheNextFix() {
        Drive d = new Drive();
        for (int t = 0; t < 10; t++) {
            if (t > 0) d.advance(mps(30), 1);
            d.fix(t, mps(30));
        }
        // slowing to a stop between two fixes: GPS still says 3 km/h, the wheels say 0
        d.advance(mps(3), 1);
        GpsSpeedEstimator.Estimate e = d.fix(10, mps(3));
        assertTrue(e.speedKmh > 1.5f);
        long now = T0 + 10_500;
        d.est.onCanSpeed(0f, now);
        d.est.onCanSpeed(0f, now + 100);
        e = d.est.estimateAt(now + 100);
        assertEquals(0, e.displayKmh);
        assertEquals(0f, e.speedKmh, 0f);
    }

    @Test public void resetForgetsEverything() {
        Drive d = new Drive();
        d.fix(0, mps(50));
        d.est.reset();
        GpsSpeedEstimator.Estimate e = d.est.estimateAt(T0 + 1000);
        assertFalse(e.valid);
        assertEquals(-1, e.displayKmh);
    }
}
