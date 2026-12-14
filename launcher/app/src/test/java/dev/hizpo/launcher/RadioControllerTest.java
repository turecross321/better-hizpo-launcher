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

    @Test public void autoActivateOnPageOpenStartsRadioWhenIdleOrAfterFailedAa() {
        // Idle after failed AA (MCU switched away and radioFocusListener marked paused=true) -> must start
        assertTrue(RadioController.shouldAutoActivateOnPageOpen(false, false, 9850, true));
        // Cold start / idle, not paused -> must start
        assertTrue(RadioController.shouldAutoActivateOnPageOpen(false, false, 0, false));
        // Another Android media app (Spotify / LocalMedia) actively playing -> do not interrupt
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, true, 9850, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(false, true, 0, true));
        // Already playing radio normally -> no re-activate needed
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(true, false, 9850, false));
        assertFalse(RadioController.shouldAutoActivateOnPageOpen(true, true, 9850, false));
        // MCU stuck on radio source=4 but AWFMFeature has no loaded frequency (e.g. post-ExitFm) -> recover
        assertTrue(RadioController.shouldAutoActivateOnPageOpen(true, false, 0, false));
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
}
