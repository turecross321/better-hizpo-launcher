package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class SpeedVolumeTest {
    private static final int OFF = SpeedVolume.OFF, LOW = SpeedVolume.LOW, MEDIUM = SpeedVolume.MEDIUM, HIGH = SpeedVolume.HIGH;

    /** A car and its volume knob: feeds the engine the way the app does, and applies what it asks for. */
    private static final class Drive {
        final SpeedVolume engine = new SpeedVolume();
        final List<Long> stepTimes = new ArrayList<>();
        final List<Integer> stepDirs = new ArrayList<>();
        long now = 100_000;
        int level, max = 40;
        boolean suppressed;

        Drive(int level, int mode) {
            this.level = level;
            engine.setEngineMode(mode);
        }

        int tick(float kmh, long dtMs) {
            now += dtMs;
            int r = engine.step(now, kmh, level, max, suppressed);
            if (r >= 0) {
                assertEquals("one step at a time", 1, Math.abs(r - level));
                stepDirs.add(Integer.signum(r - level));
                stepTimes.add(now);
                level = r;
            }
            return r;
        }

        /** Holds a speed for some seconds, a GPS fix every second. */
        void hold(float kmh, int seconds) {
            for (int i = 0; i < seconds; i++) tick(kmh, 1000);
        }

        /** Accelerates (or brakes) in a straight line, a fix every second. */
        void ramp(float from, float to, int seconds) {
            for (int i = 1; i <= seconds; i++) tick(from + (to - from) * i / seconds, 1000);
        }

        void assertPaced() {
            for (int i = 1; i < stepTimes.size(); i++) {
                assertTrue("steps at least 1.4 s apart", stepTimes.get(i) - stepTimes.get(i - 1) >= SpeedVolume.MIN_STEP_MS);
            }
        }

        boolean allSteps(int dir) {
            for (int d : stepDirs) if (d != dir) return false;
            return true;
        }
    }

    // ---- the curve --------------------------------------------------------------------------------

    @Test public void silentBelowThirtyInEveryMode() {
        for (int mode = OFF; mode <= HIGH; mode++) {
            for (float kmh : new float[]{0f, 5f, 25f, 30f}) assertEquals(0f, SpeedVolume.targetBoost(kmh, mode), 0f);
        }
    }

    @Test public void curveAtKnownSpeeds() {
        int[] max = {0, 3, 6, 9};
        // (kmh - 30) / 90, to the power 1.35
        float[] shape = {0.2270f, 0.5785f, 1f};
        float[] kmh = {60f, 90f, 120f};
        for (int mode = OFF; mode <= HIGH; mode++) {
            for (int i = 0; i < kmh.length; i++) {
                assertEquals("mode " + mode + " at " + kmh[i], shape[i] * max[mode], SpeedVolume.targetBoost(kmh[i], mode), 0.01f);
            }
            assertEquals("capped past 120 (mode " + mode + ")", max[mode], SpeedVolume.targetBoost(160f, mode), 1e-4f);
            assertEquals(max[mode], SpeedVolume.maxBoost(mode));
        }
        assertEquals(1.362f, SpeedVolume.targetBoost(60f, MEDIUM), 0.01f);
        assertEquals(3.471f, SpeedVolume.targetBoost(90f, MEDIUM), 0.01f);
    }

    @Test public void curveRisesWithSpeedAndWithStrength() {
        for (int mode = LOW; mode <= HIGH; mode++) {
            float last = 0f;
            for (float kmh = 0f; kmh <= 160f; kmh += 1f) {
                float b = SpeedVolume.targetBoost(kmh, mode);
                assertTrue(b >= last);
                if (mode > LOW) assertTrue(b >= SpeedVolume.targetBoost(kmh, mode - 1));
                last = b;
            }
        }
    }

    // ---- smooth ramps -----------------------------------------------------------------------------

    @Test public void highwayAccelerationRampsUpOneStepAtATime() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(0f, 5);
        d.ramp(0f, 30f, 15);
        assertEquals("never fidgets up to 30 km/h", 12, d.level);
        d.ramp(30f, 120f, 45);
        d.hold(120f, 60);
        assertEquals(12 + 6, d.level);
        assertEquals(6, d.engine.appliedBoost());
        assertEquals(12, d.engine.baseLevel());
        assertEquals(6, d.stepTimes.size());
        assertTrue(d.allSteps(1));
        d.assertPaced();
    }

    @Test public void brakingToAStopGivesTheVolumeBack() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(120f, 90);
        assertEquals(18, d.level);
        d.stepTimes.clear();
        d.stepDirs.clear();
        d.ramp(120f, 0f, 20);
        d.hold(0f, 60);
        assertEquals(12, d.level);
        assertEquals(0, d.engine.appliedBoost());
        assertEquals(6, d.stepTimes.size());
        assertTrue(d.allSteps(-1));
        d.assertPaced();
    }

    @Test public void fastTicksStillKeepTheStepRate() {
        Drive d = new Drive(10, HIGH);
        for (int i = 0; i < 600; i++) d.tick(120f, 200); // two minutes at five looks a second
        assertEquals(19, d.level);
        d.assertPaced();
    }

    @Test public void townSpeedsNeverMoveTheVolume() {
        Drive d = new Drive(12, HIGH);
        for (int i = 0; i < 300; i++) d.tick(i % 20 < 10 ? 0f : 28f, 1000); // stop and go
        assertEquals(12, d.level);
        assertTrue(d.stepTimes.isEmpty());
    }

    // ---- no hunting -------------------------------------------------------------------------------

    @Test public void noisyGpsAtCruiseDoesNotStepTheVolume() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(100f, 90);
        int settled = d.level;
        int steps = d.stepTimes.size();
        for (int i = 0; i < 120; i++) d.tick(100f + (i % 2 == 0 ? 5f : -5f), 1000);
        assertEquals(settled, d.level);
        assertEquals(steps, d.stepTimes.size());
    }

    @Test public void hysteresisStopsFlippingOnAStepBoundary() {
        // 44 km/h is worth 0.49 steps, 52 km/h 0.89: plain rounding would flip 0 <-> 1 on every fix
        Drive d = new Drive(12, MEDIUM);
        d.tick(44f, 10_000);
        for (int i = 0; i < 20; i++) d.tick(i % 2 == 0 ? 52f : 44f, 10_000);
        assertEquals("one step up and no flipping back", 1, d.stepTimes.size());
        assertEquals(13, d.level);
    }

    // ---- the driver always wins -------------------------------------------------------------------

    @Test public void manualChangeBecomesTheNewBaseAndIsNeverFought() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(120f, 60);
        assertEquals(18, d.level);
        d.level = 20; // the driver turns it up two
        d.engine.userSet(20);
        assertEquals(14, d.engine.baseLevel());
        d.stepTimes.clear();
        d.hold(120f, 60);
        assertEquals(20, d.level);
        assertTrue("nothing was pushed back", d.stepTimes.isEmpty());
        d.hold(0f, 90);
        assertEquals("what they added stays when the boost is given back", 14, d.level);
    }

    @Test public void aVolumeChangedBehindOurBackIsTakenAsTheDriver() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(120f, 60);
        d.level = 15; // changed by the stalk, with no call to onUserVolumeChanged
        assertEquals(-1, d.tick(120f, 1000));
        assertEquals(15, d.level);
        assertEquals(9, d.engine.baseLevel());
        d.hold(120f, 30);
        assertEquals(15, d.level);
    }

    @Test public void turningDownBelowTheBoostKeepsOurHandsOffUntilTheCarSlows() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(120f, 60);
        d.level = 4;
        d.engine.userSet(4);
        d.stepTimes.clear();
        d.hold(120f, 60);
        assertEquals(4, d.level);
        assertTrue(d.stepTimes.isEmpty());
        d.hold(0f, 60); // a stop: from here on it is theirs to compensate again
        d.hold(120f, 90);
        assertEquals(4 + 6, d.level);
    }

    // ---- etiquette --------------------------------------------------------------------------------

    @Test public void mutedNeverComesBack() {
        Drive d = new Drive(0, HIGH);
        d.hold(130f, 120);
        assertEquals(0, d.level);
        assertTrue(d.stepTimes.isEmpty());
        assertEquals(-1, d.engine.step(d.now + 1000, 130f, 0, 40, false));
    }

    @Test public void unmutingOnTheRoadKeepsTheLevelChosen() {
        Drive d = new Drive(12, MEDIUM);
        d.hold(120f, 60);
        d.level = 0;
        d.engine.userSet(0);
        d.hold(120f, 30);
        assertEquals(0, d.level);
        d.level = 12; // unmuted
        d.engine.userSet(12);
        d.stepTimes.clear();
        d.hold(120f, 60);
        assertEquals(12, d.level);
        assertTrue(d.stepTimes.isEmpty());
    }

    @Test public void callsAndReverseDoNotBoostOrGiveBack() {
        Drive d = new Drive(12, MEDIUM);
        d.suppressed = true;
        d.hold(120f, 60);
        assertEquals(12, d.level);
        assertTrue(d.stepTimes.isEmpty());
        d.suppressed = false;
        d.hold(120f, 60);
        assertEquals(18, d.level);
        d.suppressed = true; // a call at the lights: the boost is left as it is
        d.hold(0f, 60);
        assertEquals(18, d.level);
        d.suppressed = false;
        d.hold(0f, 60);
        assertEquals(12, d.level);
    }

    @Test public void staysInsideTheUnitsRange() {
        Drive d = new Drive(38, HIGH);
        d.hold(150f, 120);
        assertEquals(40, d.level);
        d.hold(0f, 120);
        assertEquals(38, d.level);
        Drive quiet = new Drive(1, LOW);
        quiet.hold(150f, 60);
        quiet.hold(0f, 60);
        assertEquals(1, quiet.level);
        assertTrue(quiet.level >= 1);
    }

    // ---- strength ---------------------------------------------------------------------------------

    @Test public void offNeverBoosts() {
        Drive d = new Drive(12, OFF);
        d.hold(140f, 120);
        assertEquals(12, d.level);
        assertTrue(d.stepTimes.isEmpty());
    }

    @Test public void switchingToOffGivesTheBaseBackSmoothly() {
        Drive d = new Drive(12, HIGH);
        d.hold(120f, 120);
        assertEquals(21, d.level);
        d.stepTimes.clear();
        d.stepDirs.clear();
        d.engine.setEngineMode(OFF);
        d.hold(120f, 60);
        assertEquals(12, d.level);
        assertEquals(0, d.engine.appliedBoost());
        assertEquals(9, d.stepTimes.size());
        assertTrue(d.allSteps(-1));
        d.assertPaced();
    }

    @Test public void strongerModesBoostMore() {
        int[] top = new int[4];
        for (int mode = OFF; mode <= HIGH; mode++) {
            Drive d = new Drive(10, mode);
            d.hold(120f, 120);
            top[mode] = d.level;
        }
        assertEquals(10, top[OFF]);
        assertEquals(13, top[LOW]);
        assertEquals(16, top[MEDIUM]);
        assertEquals(19, top[HIGH]);
    }
}
