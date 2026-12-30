package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for {@link SliderView.TouchGate} and {@link SoundSettingsCard.PadTouchGate}
 * disambiguating horizontal drags, vertical scroll swipes, genuine taps, and {@code ACTION_CANCEL}.
 */
public class SliderTouchTest {
    private static final int SLOP = 8;

    @Test public void sliderHorizontalDragLocksAndIgnoresSmallVerticalJitter() {
        SliderView.TouchGate gate = new SliderView.TouchGate();
        gate.onDown(120f, 24f);
        assertTrue(gate.active);
        assertFalse(gate.dragging);

        // Within slop: remains pending without locking or yielding
        assertEquals(SliderView.MoveResult.PENDING, gate.onMove(125f, 26f, SLOP));
        assertFalse(gate.dragging);

        // Clearly horizontal (|dx|=14 > 8 and 14 > 4 * 1.15): locks horizontal drag
        assertEquals(SliderView.MoveResult.LOCK_HORIZONTAL, gate.onMove(134f, 28f, SLOP));
        assertTrue(gate.dragging);
        assertEquals(SliderView.MoveResult.DRAGGING, gate.onMove(160f, 45f, SLOP));

        // While dragging, ACTION_UP finishes drag rather than tap
        assertFalse(gate.shouldTapOnUp(160f, 45f, SLOP));
        gate.reset();
        assertFalse(gate.active);
        assertFalse(gate.dragging);
    }

    @Test public void sliderVerticalScrollYieldsCleanlyWithoutTap() {
        SliderView.TouchGate gate = new SliderView.TouchGate();
        gate.onDown(120f, 24f);

        // Vertical swipe past slop yields to parent BounceScrollView
        assertEquals(SliderView.MoveResult.YIELD_VERTICAL, gate.onMove(122f, 36f, SLOP));
        assertFalse(gate.active);
        assertFalse(gate.dragging);
        assertFalse(gate.shouldTapOnUp(122f, 36f, SLOP));

        // Diagonal 45-degree swipe (|dx|=12 == |dy|=12) fails 1.15x horizontal bias and yields
        gate.onDown(120f, 24f);
        assertEquals(SliderView.MoveResult.YIELD_VERTICAL, gate.onMove(132f, 36f, SLOP));
        assertFalse(gate.active);
        assertFalse(gate.shouldTapOnUp(132f, 36f, SLOP));
    }

    @Test public void sliderTapWithinSlopCommitsOnUpAndCancelAbortsCleanly() {
        SliderView.TouchGate gate = new SliderView.TouchGate();
        gate.onDown(200f, 24f);
        assertEquals(SliderView.MoveResult.PENDING, gate.onMove(203f, 26f, SLOP));
        assertTrue(gate.shouldTapOnUp(204f, 26f, SLOP));
        gate.reset();

        // Cancel aborts with zero tap/drag
        gate.onDown(200f, 24f);
        assertEquals(SliderView.MoveResult.LOCK_HORIZONTAL, gate.onMove(215f, 24f, SLOP));
        gate.reset();
        assertFalse(gate.active);
        assertFalse(gate.dragging);
        assertFalse(gate.shouldTapOnUp(215f, 24f, SLOP));
    }

    @Test public void padTouchGateYieldsVerticalSwipeHoldCapturesKnobAndHandlesHorizontalScrub() {
        SoundSettingsCard.PadTouchGate pad = new SoundSettingsCard.PadTouchGate(SLOP);

        // Outside plot bounds: ignored
        assertFalse(pad.onDown(5f, 5f, false));

        // Casual vertical scroll swipe starting inside pad yields immediately
        assertTrue(pad.onDown(150f, 70f, true));
        assertEquals(SoundSettingsCard.PadMove.YIELD_VERTICAL, pad.onMove(151f, 82f));
        assertFalse(pad.touchActive);
        assertEquals(SoundSettingsCard.PadUp.IGNORED, pad.onUp(151f, 82f));

        // Hold capture allows vertical drag (e.g., adjusting EQ dB or sound stage fader)
        assertTrue(pad.onDown(150f, 70f, true));
        assertTrue(pad.triggerHoldCapture());
        assertTrue(pad.dragging);
        assertTrue(pad.holdCaptured);
        assertEquals(SoundSettingsCard.PadMove.DRAGGING, pad.onMove(150f, 40f));
        assertEquals(SoundSettingsCard.PadUp.END_DRAG, pad.onUp(150f, 40f));

        // Horizontal scrub locks immediately without waiting for hold
        assertTrue(pad.onDown(100f, 70f, true));
        assertEquals(SoundSettingsCard.PadMove.LOCK_HORIZONTAL, pad.onMove(118f, 72f));
        assertTrue(pad.dragging);
        assertFalse(pad.holdCaptured);
        assertEquals(SoundSettingsCard.PadUp.END_DRAG, pad.onUp(140f, 72f));

        // Tap within slop commits on ACTION_UP
        assertTrue(pad.onDown(100f, 70f, true));
        assertEquals(SoundSettingsCard.PadMove.PENDING, pad.onMove(103f, 72f));
        assertEquals(SoundSettingsCard.PadUp.TAP, pad.onUp(104f, 73f));

        // Cancel aborts cleanly
        assertTrue(pad.onDown(100f, 70f, true));
        pad.reset();
        assertFalse(pad.touchActive);
        assertFalse(pad.dragging);
        assertEquals(SoundSettingsCard.PadUp.IGNORED, pad.onUp(100f, 70f));
    }
}
