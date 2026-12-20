package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

import dev.hizpo.launcher.RadioController.ConnectionTracker;
import dev.hizpo.launcher.RadioController.ConnectionTracker.ActionKind;
import dev.hizpo.launcher.RadioController.ConnectionTracker.PendingAction;
import dev.hizpo.launcher.RadioController.ConnectionTracker.Phase;

public class RadioControllerTest {

    @Test public void bindConnectDisconnectAndBackoffLifecycle() {
        ConnectionTracker t = new ConnectionTracker();
        assertFalse(t.isStarted());
        assertFalse(t.shouldBindNow());

        t.start();
        assertTrue(t.isStarted());
        assertTrue(t.shouldBindNow());
        assertEquals(Phase.DISCONNECTED, t.phase());

        // Initial bind failure backs off exponentially and caps at 5000ms
        t.onBindAttemptResult(false, 100L);
        assertEquals(Phase.DISCONNECTED, t.phase());
        assertFalse(t.hasBoundHandle());
        assertEquals(500L, t.nextRetryDelayMs());
        assertEquals(1000L, t.nextRetryDelayMs());
        assertEquals(2000L, t.nextRetryDelayMs());
        assertEquals(4000L, t.nextRetryDelayMs());
        assertEquals(5000L, t.nextRetryDelayMs());
        assertEquals(5000L, t.nextRetryDelayMs());

        // Successful bind enters BINDING and holds a bound handle
        t.onBindAttemptResult(true, 1000L);
        assertEquals(Phase.BINDING, t.phase());
        assertTrue(t.hasBoundHandle());
        assertFalse(t.shouldBindNow());

        // Connecting transitions to CONNECTED and resets backoff
        assertTrue(t.onConnected());
        assertEquals(Phase.CONNECTED, t.phase());
        assertTrue(t.isConnected());
        assertEquals(500L, t.nextRetryDelayMs());

        // Unexpected disconnect / binding death returns to DISCONNECTED while started
        assertTrue(t.onDisconnected());
        assertEquals(Phase.DISCONNECTED, t.phase());
        assertFalse(t.isConnected());
        assertTrue(t.hasBoundHandle()); // caller knows to unbindService before rebinding

        t.onUnbound();
        assertFalse(t.hasBoundHandle());
    }

    @Test public void bindWatchdogDetectsStuckBind() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();
        t.onBindAttemptResult(true, 10_000L);

        assertFalse(t.isBindTimedOut(10_000L + RadioController.BIND_TIMEOUT_MS - 1));
        assertFalse(t.onBindTimeout(10_000L + RadioController.BIND_TIMEOUT_MS - 1));
        assertEquals(Phase.BINDING, t.phase());

        assertTrue(t.isBindTimedOut(10_000L + RadioController.BIND_TIMEOUT_MS));
        assertTrue(t.onBindTimeout(10_000L + RadioController.BIND_TIMEOUT_MS));
        assertEquals(Phase.DISCONNECTED, t.phase());
        assertTrue(t.hasBoundHandle());
    }

    @Test public void resetBackoffAllowsImmediateReconnect() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();
        assertEquals(500L, t.nextRetryDelayMs());
        assertEquals(1000L, t.nextRetryDelayMs());
        assertEquals(2000L, t.nextRetryDelayMs());

        t.resetBackoff();
        assertEquals(500L, t.nextRetryDelayMs());
    }

    @Test public void pendingActionsCoalesceNavigationAndPreserveSettings() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();

        t.enqueue(PendingAction.tune(9850, 0, -1, 1000L));
        t.enqueue(PendingAction.flagAction(ActionKind.SET_LOC, true, 1050L));
        t.enqueue(PendingAction.flagAction(ActionKind.SEEK, true, 1100L));
        t.enqueue(PendingAction.tune(10110, 0, 2, 1200L));
        t.enqueue(PendingAction.flagAction(ActionKind.SET_LOC, false, 1250L));
        t.enqueue(PendingAction.flagAction(ActionKind.SET_RDS, true, 1300L));

        // Only the latest navigation action + latest value for each setting kind remain
        assertEquals(3, t.pendingSize());
        List<PendingAction> drained = t.drainValidPending(2000L);
        assertEquals(0, t.pendingSize());
        assertEquals(3, drained.size());

        assertEquals(ActionKind.TUNE, drained.get(0).kind);
        assertEquals(10110, drained.get(0).arg1);
        assertEquals(0, drained.get(0).arg2);
        assertEquals(2, drained.get(0).arg3);

        assertEquals(ActionKind.SET_LOC, drained.get(1).kind);
        assertFalse(drained.get(1).flag);

        assertEquals(ActionKind.SET_RDS, drained.get(2).kind);
        assertTrue(drained.get(2).flag);
    }

    @Test public void pendingActionsExpireAfterTtl() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();

        t.enqueue(PendingAction.tune(9850, 0, -1, 1000L));
        t.enqueue(PendingAction.flagAction(ActionKind.SET_STEREO, true, 8000L));

        List<PendingAction> drained = t.drainValidPending(1000L + RadioController.PENDING_ACTION_TTL_MS + 1L);
        assertEquals(1, drained.size());
        assertEquals(ActionKind.SET_STEREO, drained.get(0).kind);
    }

    @Test public void stopClearsPendingAndRejectsLateConnect() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();
        t.enqueue(PendingAction.tune(9850, 0, -1, 1000L));
        long genBeforeStop = t.tuneGeneration();

        t.stop();
        assertFalse(t.isStarted());
        assertEquals(0, t.pendingSize());
        assertFalse(t.onConnected());
        assertFalse(t.onDisconnected());
        assertTrue(t.tuneGeneration() > genBeforeStop);

        // Enqueue while stopped is ignored
        t.enqueue(PendingAction.tune(10110, 0, -1, 2000L));
        assertEquals(0, t.pendingSize());
    }

    @Test public void postActivateTuneVerifyGuard() {
        ConnectionTracker t = new ConnectionTracker();
        t.start();
        long gen = t.nextTuneGeneration();

        // InitFM overwrote station with 8750 -> should replay 9850
        assertTrue(t.shouldReplayPostActivateTune(gen, 9850, 0, 8750, 0, false));
        // Band mismatch -> should replay
        assertTrue(t.shouldReplayPostActivateTune(gen, 9850, 1, 9850, 0, false));
        // Already on target station -> no replay needed
        assertFalse(t.shouldReplayPostActivateTune(gen, 9850, 0, 9850, 0, false));
        // User paused radio -> never replay
        assertFalse(t.shouldReplayPostActivateTune(gen, 9850, 0, 8750, 0, true));

        // Newer user action invalidates stale replay
        t.nextTuneGeneration();
        assertFalse(t.shouldReplayPostActivateTune(gen, 9850, 0, 8750, 0, false));
    }

    @Test public void stateTracksConnectedFlagWithBackwardCompatibleConstructors() {
        assertFalse(RadioController.State.EMPTY.connected);

        RadioController.State legacy = new RadioController.State(
                9850, 0, "FM1", "NRJ", "", false, false, true, true, Collections.emptyList());
        assertTrue(legacy.connected);

        RadioController.State disconnected = new RadioController.State(
                9850, 0, "FM1", "NRJ", "", false, false, true, true, Collections.emptyList(), true, "", false);
        RadioController.State connected = new RadioController.State(
                9850, 0, "FM1", "NRJ", "", false, false, true, true, Collections.emptyList(), true, "", true);

        assertFalse(disconnected.connected);
        assertTrue(connected.connected);
        assertEquals(legacy, connected);
        assertNotEquals(disconnected, connected);
    }

    @Test public void normalizePresetIndexAvoidsNegativeBandCorruption() {
        // Non-preset tune on same band sends 0 so AWFMFeature keeps current band index intact
        assertEquals(0, RadioController.normalizePresetIndex(-1, 0, 0));
        // Non-preset tune across bands sends 1 so AWFMFeature updates mCurBand safely without OOB
        assertEquals(1, RadioController.normalizePresetIndex(-1, 3, 0));
        assertEquals(1, RadioController.normalizePresetIndex(-1, 0, 3));
        // 0-based preset indices convert to 1-based (1..6) and clamp at 6
        assertEquals(1, RadioController.normalizePresetIndex(0, 0, 0));
        assertEquals(3, RadioController.normalizePresetIndex(2, 0, 0));
        assertEquals(6, RadioController.normalizePresetIndex(5, 0, 0));
        assertEquals(6, RadioController.normalizePresetIndex(9, 0, 0));
    }

    @Test public void autoActivateOnPageOpenIsDisabledSoRadioRequiresPlayPress() {
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, false, 9850, true));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, false, 0, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, true, 9850, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, true, 0, true));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(true, false, 9850, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(true, true, 9850, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(true, false, 0, false));
    }

    @Test public void focusLossGraceWindowIgnoresStaleCallbacks() {
        final int LOSS = -1; // AudioManager.AUDIOFOCUS_LOSS
        final int LOSS_TRANSIENT = -2;
        final long actAt = 5000L;

        // Inside grace window immediately after activateAudio() -> ignore stale loss
        assertFalse(RadioController.shouldPauseOnFocusLoss(LOSS, true, false, actAt, actAt));
        assertFalse(RadioController.shouldPauseOnFocusLoss(
                LOSS, true, false, actAt, actAt + RadioController.FOCUS_LOSS_GRACE_MS - 1L));

        // Past grace window with focus held -> pause cleanly
        assertTrue(RadioController.shouldPauseOnFocusLoss(
                LOSS, true, false, actAt, actAt + RadioController.FOCUS_LOSS_GRACE_MS));

        // No focus held, already paused, or transient focus loss -> do not pause
        assertFalse(RadioController.shouldPauseOnFocusLoss(LOSS, false, false, actAt, actAt + 1000L));
        assertFalse(RadioController.shouldPauseOnFocusLoss(LOSS, true, true, actAt, actAt + 1000L));
        assertFalse(RadioController.shouldPauseOnFocusLoss(LOSS_TRANSIENT, true, false, actAt, actAt + 1000L));
    }

    @Test public void activationRetryChecksSourceAndFrequencyWithGenerationGuard() {
        // Early check: retries only if MCU source still != 4
        assertTrue(RadioController.needsActivationRetry(false, 2L, 2L, false, 0, false));
        assertFalse(RadioController.needsActivationRetry(false, 2L, 2L, true, 0, false));
        // Late check: retries if MCU source != 4 OR frequency still unloaded
        assertTrue(RadioController.needsActivationRetry(false, 2L, 2L, true, 0, true));
        assertFalse(RadioController.needsActivationRetry(false, 2L, 2L, true, 9850, true));
        // Cancelled by pause or superseded activation generation
        assertFalse(RadioController.needsActivationRetry(true, 2L, 2L, false, 0, true));
        assertFalse(RadioController.needsActivationRetry(false, 3L, 2L, false, 0, true));
    }

    @Test public void readNumericExtraHandlesByteAndIntExtras() {
        assertEquals(1, RadioController.readNumericExtra((byte) 1, -1));
        assertEquals(4, RadioController.readNumericExtra((byte) 4, -1));
        assertEquals(1, RadioController.readNumericExtra(1, -1));
        assertEquals(-1, RadioController.readNumericExtra(null, -1));
        assertEquals(-1, RadioController.readNumericExtra("1", -1));
    }

    @Test public void psLearnerRejectsAllwinnerPartialBufferBeforeRealBrand() {
        RadioController.PsLearner learner = new RadioController.PsLearner();

        // Tune 8800 at t=0
        RadioController.PsLearner.Result tuned = learner.onFreqAndPs(0, 8800, "", 0L);
        assertTrue(tuned.tuned);
        assertEquals("", learner.ps());

        // Partial buffer "   SJ   " arrives at +1900 ms -> must NOT confirm on 1 read
        RadioController.PsLearner.Result sj = learner.onFreqAndPs(0, 8800, "   SJ   ", 1900L);
        assertFalse(sj.psChanged);
        assertEquals("", sj.learnedName);
        assertEquals("", learner.ps());
        assertEquals("SJ", learner.pendingPs());
        assertEquals(RadioController.PsLearner.CANDIDATE_HOLD_MS, learner.pendingDelayMs(1900L));

        // 630 ms later, real brand "  NRJ   " arrives -> replaces "SJ" and confirms cleanly
        RadioController.PsLearner.Result nrj = learner.onFreqAndPs(0, 8800, "  NRJ   ", 2530L);
        assertFalse(nrj.psChanged);
        assertEquals("", nrj.learnedName);
        assertEquals("NRJ", learner.pendingPs());
        assertEquals(RadioController.PsLearner.BRAND_HOLD_MS, learner.pendingDelayMs(2530L));

        assertFalse(learner.tick(2530L + RadioController.PsLearner.BRAND_HOLD_MS - 1L).psChanged);
        RadioController.PsLearner.Result settled = learner.tick(2530L + RadioController.PsLearner.BRAND_HOLD_MS);
        assertTrue(settled.psChanged);
        assertEquals("NRJ", settled.learnedName);
        assertEquals("NRJ", learner.ps());
        assertTrue(learner.isDynamicPsLocked());
    }

    @Test public void psLearnerDynamicPsRescueLocksKnownBrand() {
        RadioController.PsLearner learner = new RadioController.PsLearner();
        learner.onFreqAndPs(0, 10430, "", 0L);

        // Scrolling fragments: "DU LYSSN" -> "LYSSNAR" -> "Mer" -> "Bästa" locks out non-brand fragments
        assertFalse(learner.onFreqAndPs(0, 10430, "DU LYSSN", 200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10430, "LYSSNAR", 500L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10430, "Mer", 800L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10430, "Bästa", 1100L).psChanged);
        assertTrue(learner.isDynamicPsLocked());
        assertEquals("", learner.ps());

        // Known brand "MIX MEGA" arrives -> rescues even while dynamicPsLocked is true!
        RadioController.PsLearner.Result rescue = learner.onFreqAndPs(0, 10430, "MIX MEGA", 1400L);
        assertFalse(rescue.psChanged);
        assertEquals("MIX MEGA", learner.pendingPs());

        // Subsequent non-brand and noisy fragments do not clobber the pending known brand
        assertFalse(learner.onFreqAndPs(0, 10430, "Mer", 1700L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10430, "Mer.", 1850L).psChanged);
        assertEquals("MIX MEGA", learner.pendingPs());

        RadioController.PsLearner.Result locked = learner.tick(1400L + RadioController.PsLearner.BRAND_HOLD_MS);
        assertTrue(locked.psChanged);
        assertEquals("MIX MEGA", locked.learnedName);
        assertEquals("MIX MEGA", learner.ps());
        assertTrue(learner.isDynamicPsLocked());

        // Subsequent scrolling fragments are ignored permanently
        assertFalse(learner.onFreqAndPs(0, 10430, "Mer", 3000L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10430, "Bästa", 3300L).psChanged);
        assertEquals("MIX MEGA", learner.ps());
    }

    @Test public void psLearnerAllowsKnownBrandRefinementButBlocksUnrelated() {
        RadioController.PsLearner learner = new RadioController.PsLearner();
        learner.init(0, 9980, "P4", 0L);
        assertEquals("P4", learner.ps());

        // Regional refinement of the same known brand ("P4" -> "P4 Väst") is allowed
        assertFalse(learner.onFreqAndPs(0, 9980, "P4 Väst", 500L).psChanged);
        assertEquals("P4 Väst", learner.pendingPs());
        RadioController.PsLearner.Result refined = learner.tick(500L + RadioController.PsLearner.BRAND_HOLD_MS);
        assertTrue(refined.psChanged);
        assertEquals("P4 Väst", refined.learnedName);
        assertEquals("P4 Väst", learner.ps());

        // Unrelated or shorter brand after locking is ignored
        assertFalse(learner.onFreqAndPs(0, 9980, "P4", 2000L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 9980, "NRJ", 2300L).psChanged);
        assertEquals("P4 Väst", learner.ps());
    }

    @Test public void psLearnerInitHoldsUnconfirmedNameAndAcceptsKnownBrand() {
        RadioController.PsLearner unknown = new RadioController.PsLearner();
        unknown.init(0, 8800, "SJ", 1000L);
        assertEquals("", unknown.ps());
        assertEquals("SJ", unknown.pendingPs());
        assertEquals(RadioController.PsLearner.CANDIDATE_HOLD_MS, unknown.pendingDelayMs(1000L));
        assertFalse(unknown.tick(1000L + RadioController.PsLearner.CANDIDATE_HOLD_MS - 1L).psChanged);
        RadioController.PsLearner.Result promoted = unknown.tick(1000L + RadioController.PsLearner.CANDIDATE_HOLD_MS);
        assertTrue(promoted.psChanged);
        assertEquals("SJ", promoted.learnedName);
        assertEquals("SJ", unknown.ps());

        RadioController.PsLearner known = new RadioController.PsLearner();
        known.init(0, 9850, "NRJ", 1000L);
        assertEquals("NRJ", known.ps());
        assertEquals("", known.pendingPs());
        assertEquals(0L, known.pendingDelayMs(1000L));
    }

    @Test public void psLearnerConfirmsInternationalStaticStationsWithoutCatalog() {
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("BBC R1"));
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("R.SH"));

        RadioController.PsLearner learner = new RadioController.PsLearner();
        assertTrue(learner.onFreqAndPs(0, 9770, "", 0L).tuned);

        // Partial buffer arrives, then real non-catalog static station replaces and settles via dwell
        assertFalse(learner.onFreqAndPs(0, 9770, "BB", 200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 9770, "BBC R1", 500L).psChanged);
        assertEquals("BBC R1", learner.pendingPs());
        assertFalse(learner.tick(500L + RadioController.PsLearner.CANDIDATE_HOLD_MS).psChanged);
        RadioController.PsLearner.Result settled =
                learner.tick(500L + RadioController.PsLearner.CANDIDATE_HOLD_MS + 700L);
        assertTrue(settled.psChanged);
        assertEquals("BBC R1", settled.learnedName);
        assertEquals("BBC R1", learner.ps());

        // Tune to R.SH and confirm via repeated identical reads without catalog entry
        assertTrue(learner.onFreqAndPs(0, 10240, "", 5000L).tuned);
        assertFalse(learner.onFreqAndPs(0, 10240, "R.SH", 5200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10240, "R.SH", 5400L).psChanged);
        RadioController.PsLearner.Result confirmed = learner.onFreqAndPs(0, 10240, "R.SH", 5600L);
        assertTrue(confirmed.psChanged);
        assertEquals("R.SH", confirmed.learnedName);
        assertEquals("R.SH", learner.ps());
    }

    @Test public void psLearnerUniversalAnchorRescueLocksInternationalDynamicPs() {
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("HITRADIO"));

        RadioController.PsLearner learner = new RadioController.PsLearner();
        assertTrue(learner.onFreqAndPs(0, 10050, "", 0L).tuned);

        assertFalse(learner.onFreqAndPs(0, 10050, "HITRADIO", 200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "THE BEST", 500L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "MUSIC", 800L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "ALL DAY", 1100L).psChanged);
        assertTrue(learner.isDynamicPsLocked());
        assertEquals("", learner.ps());

        // Second cycle appearance of anchor does not lock yet (count = 2 < 3)
        assertFalse(learner.onFreqAndPs(0, 10050, "HITRADIO", 1400L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "ARTIST", 1700L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "SONG", 2000L).psChanged);
        assertEquals("", learner.ps());

        // Third cycle appearance beats every transient fragment (3 >= 1 + 2) and locks immediately
        RadioController.PsLearner.Result rescued = learner.onFreqAndPs(0, 10050, "HITRADIO", 2300L);
        assertTrue(rescued.psChanged);
        assertEquals("HITRADIO", rescued.learnedName);
        assertEquals("HITRADIO", learner.ps());

        // Subsequent scrolling fragments are ignored permanently
        assertFalse(learner.onFreqAndPs(0, 10050, "ANOTHER", 2600L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "FRAGMENT", 2900L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10050, "HITRADIO", 3200L).psChanged);
        assertEquals("HITRADIO", learner.ps());
    }

    @Test public void psLearnerDoesNotFalseLockAlternatingSloganOrConsecutiveRepeats() {
        RadioController.PsLearner learner = new RadioController.PsLearner();
        assertTrue(learner.onFreqAndPs(0, 10150, "", 0L).tuned);

        // 1:1 alternating 2-word slogan locks out dynamic PS and never achieves a 2-cycle lead
        assertFalse(learner.onFreqAndPs(0, 10150, "THE BEST", 200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "MUSIC", 500L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "THE BEST", 800L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "MUSIC", 1100L).psChanged);
        assertTrue(learner.isDynamicPsLocked());
        assertEquals("", learner.ps());

        assertFalse(learner.onFreqAndPs(0, 10150, "THE BEST", 1400L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "MUSIC", 1700L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "THE BEST", 2000L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "MUSIC", 2300L).psChanged);
        assertEquals("", learner.ps());

        // Consecutive callbacks of a single word while dynamicPsLocked must not inflate cycle counts
        assertFalse(learner.onFreqAndPs(0, 10150, "Mer", 2600L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "Mer", 2900L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "Mer", 3200L).psChanged);
        assertFalse(learner.onFreqAndPs(0, 10150, "Mer", 3500L).psChanged);
        assertEquals("", learner.ps());
    }
}
