package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class VolumeKnobFilterTest {
    @Test public void muteWobbleReMutesOnceWithinWindow() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(15);

        filter.onHardwareMuteChanged(true, 1_000L, 15);

        // Single-tick +1 wobble within 450 ms triggers RE_MUTE at pre-mute level
        VolumeKnobFilter.Result r1 = filter.onHardwareVolume(16, 1_120L);
        assertEquals(VolumeKnobFilter.Action.RE_MUTE, r1.action);
        assertEquals(15, r1.targetLevel);

        // Also works for -1 wobble
        filter.onHardwareMuteChanged(true, 2_000L, 15);
        VolumeKnobFilter.Result r2 = filter.onHardwareVolume(14, 2_450L);
        assertEquals(VolumeKnobFilter.Action.RE_MUTE, r2.action);
        assertEquals(15, r2.targetLevel);
    }

    @Test public void unmuteAfterMuteWindowIsAccepted() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(15);

        filter.onHardwareMuteChanged(true, 1_000L, 15);
        VolumeKnobFilter.Result r = filter.onHardwareVolume(16, 1_451L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, r.action);
        assertEquals(16, r.targetLevel);
    }

    @Test public void unmuteOnSecondTickWithinWindowIsAccepted() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(15);

        filter.onHardwareMuteChanged(true, 1_000L, 15);

        // 1st tick within window is eaten as mute-wobble
        VolumeKnobFilter.Result first = filter.onHardwareVolume(16, 1_100L);
        assertEquals(VolumeKnobFilter.Action.RE_MUTE, first.action);
        assertEquals(15, first.targetLevel);

        // 2nd tick within window is a deliberate unmute turn
        VolumeKnobFilter.Result second = filter.onHardwareVolume(16, 1_220L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, second.action);
        assertEquals(16, second.targetLevel);
    }

    @Test public void unmuteOnMultiStepJumpWithinWindowIsAccepted() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(15);

        filter.onHardwareMuteChanged(true, 1_000L, 15);
        VolumeKnobFilter.Result r = filter.onHardwareVolume(17, 1_100L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, r.action);
        assertEquals(17, r.targetLevel);
    }

    @Test public void strayReverseGlitchMidTurnIsCorrectedAndStreakContinues() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(10);

        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(11, 100L).action);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(12, 350L).action);

        // Stray -1 glitch at +250 ms (> FAST_REVERSE_MS, but sameDirStreak == 2 within GESTURE_WINDOW_MS)
        VolumeKnobFilter.Result glitch = filter.onHardwareVolume(11, 600L);
        assertEquals(VolumeKnobFilter.Action.CORRECT, glitch.action);
        assertEquals(12, glitch.targetLevel);

        // Continuing upward resumes smoothly
        VolumeKnobFilter.Result next = filter.onHardwareVolume(13, 820L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, next.action);
        assertEquals(13, next.targetLevel);
    }

    @Test public void fastBounceAfterSingleStepIsRejected() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(10);

        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(11, 100L).action);

        // Bounce back within FAST_REVERSE_MS (180 ms)
        VolumeKnobFilter.Result bounce = filter.onHardwareVolume(10, 260L);
        assertEquals(VolumeKnobFilter.Action.CORRECT, bounce.action);
        assertEquals(11, bounce.targetLevel);
    }

    @Test public void slowSingleStepReversalAfterOneTickIsAccepted() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(10);

        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(11, 100L).action);

        // 250 ms later (> FAST_REVERSE_MS, sameDirStreak == 1)
        VolumeKnobFilter.Result rev = filter.onHardwareVolume(10, 350L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, rev.action);
        assertEquals(10, rev.targetLevel);
    }

    @Test public void genuineReversalAcceptedOnSecondTickOrAfterPause() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(10);

        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(11, 100L).action);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(12, 300L).action);

        // 1st reverse tick corrected back to 12
        VolumeKnobFilter.Result firstRev = filter.onHardwareVolume(11, 450L);
        assertEquals(VolumeKnobFilter.Action.CORRECT, firstRev.action);
        assertEquals(12, firstRev.targetLevel);

        // 2nd consecutive reverse tick accepted
        VolumeKnobFilter.Result secondRev = filter.onHardwareVolume(11, 580L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, secondRev.action);
        assertEquals(11, secondRev.targetLevel);

        // Build downward streak then pause past GESTURE_WINDOW_MS (450 ms)
        assertEquals(VolumeKnobFilter.Action.ACCEPT, filter.onHardwareVolume(10, 750L).action);
        VolumeKnobFilter.Result afterPause = filter.onHardwareVolume(11, 1_250L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, afterPause.action);
        assertEquals(11, afterPause.targetLevel);
    }

    @Test public void resetClearsStreakPendingReverseAndMuteWindow() {
        VolumeKnobFilter filter = new VolumeKnobFilter();
        filter.reset(10);
        filter.onHardwareVolume(11, 100L);
        filter.onHardwareVolume(12, 200L);
        filter.onHardwareMuteChanged(true, 250L, 12);

        filter.reset(20);

        // After reset to 20, a single step in either direction is immediately accepted
        VolumeKnobFilter.Result r = filter.onHardwareVolume(19, 300L);
        assertEquals(VolumeKnobFilter.Action.ACCEPT, r.action);
        assertEquals(19, r.targetLevel);
    }
}
