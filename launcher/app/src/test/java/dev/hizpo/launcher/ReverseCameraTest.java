package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.view.View;

import org.junit.Test;

/** Unit tests for {@link ReverseCamera} state visibility and warning rules. */
public class ReverseCameraTest {

    @Test public void videoSurfaceHiddenWhenInactiveOrPausedExit() {
        assertEquals(View.GONE, ReverseCamera.videoVisibility(false));
        assertEquals(View.VISIBLE, ReverseCamera.videoVisibility(true));

        assertTrue(ReverseCamera.shouldHideImmediately(true, true));
        assertTrue(ReverseCamera.shouldHideImmediately(false, false));
        assertTrue(ReverseCamera.shouldHideImmediately(true, false));
        assertFalse(ReverseCamera.shouldHideImmediately(false, true));

        assertTrue(ReverseCamera.shouldHideOnLifecycle(false));
        assertFalse(ReverseCamera.shouldHideOnLifecycle(true));
    }

    @Test public void rearBubbleRemovedOutsideWarningStates() {
        assertNull(ReverseCamera.warningLabel(ReverseCamera.STATE_STARTING));
        assertNull(ReverseCamera.warningLabel(ReverseCamera.STATE_LIVE));
        assertNull(ReverseCamera.warningLabel(ReverseCamera.STATE_NO_SIGNAL));
    }

    @Test public void briefHoldIsSilentButLowVisibilityStillWarns() {
        assertNull(ReverseCamera.warningLabel(ReverseCamera.STATE_HELD));
        assertEquals("Low visibility", ReverseCamera.warningLabel(ReverseCamera.STATE_SIGNAL_LOST));
    }

    @Test public void spinnerActiveOnlyDuringLoading() {
        assertTrue(ReverseCamera.isSpinnerVisible(ReverseCamera.STATE_STARTING));
        assertFalse(ReverseCamera.isSpinnerVisible(ReverseCamera.STATE_LIVE));
        assertFalse(ReverseCamera.isSpinnerVisible(ReverseCamera.STATE_NO_SIGNAL));
        assertFalse(ReverseCamera.isSpinnerVisible(ReverseCamera.STATE_SIGNAL_LOST));
        assertFalse(ReverseCamera.isSpinnerVisible(ReverseCamera.STATE_HELD));
    }

    @Test public void noSignalDistinctAndCoverHiddenForVideoStates() {
        assertTrue(ReverseCamera.isNoSignalVisible(ReverseCamera.STATE_NO_SIGNAL));
        assertFalse(ReverseCamera.isNoSignalVisible(ReverseCamera.STATE_STARTING));
        assertFalse(ReverseCamera.isNoSignalVisible(ReverseCamera.STATE_LIVE));
        assertFalse(ReverseCamera.isNoSignalVisible(ReverseCamera.STATE_SIGNAL_LOST));
        assertFalse(ReverseCamera.isNoSignalVisible(ReverseCamera.STATE_HELD));

        assertTrue(ReverseCamera.isCoverVisible(ReverseCamera.STATE_STARTING));
        assertTrue(ReverseCamera.isCoverVisible(ReverseCamera.STATE_NO_SIGNAL));
        assertFalse(ReverseCamera.isCoverVisible(ReverseCamera.STATE_LIVE));
        assertFalse(ReverseCamera.isCoverVisible(ReverseCamera.STATE_HELD));
        assertFalse(ReverseCamera.isCoverVisible(ReverseCamera.STATE_SIGNAL_LOST));
    }
}
