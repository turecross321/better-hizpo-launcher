package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VolumeOverlayTest {
    @Test public void outsideHomePlacesDialInTopLeftCornerRegardlessOfQuickBar() {
        assertEquals(14, VolumeOverlay.X_OUTSIDE);
        assertEquals(14, VolumeOverlay.Y_TOP);
        assertEquals(VolumeOverlay.X_OUTSIDE, VolumeOverlay.targetX(false));
        assertEquals(VolumeOverlay.Y_TOP, VolumeOverlay.targetY(false, false));
        assertEquals(VolumeOverlay.Y_TOP, VolumeOverlay.targetY(false, true));
    }

    @Test public void onHomeWithoutQuickBarPlacesDialAtTopRightOfRail() {
        assertEquals(104, VolumeOverlay.X_HOME);
        assertEquals(VolumeOverlay.X_HOME, VolumeOverlay.targetX(true));
        assertEquals(VolumeOverlay.Y_TOP, VolumeOverlay.targetY(true, false));
    }

    @Test public void onHomeWithQuickBarPlacesDialBelowQuickBar() {
        assertEquals(74, VolumeOverlay.Y_BELOW_QUICKBAR);
        assertEquals(VolumeOverlay.X_HOME, VolumeOverlay.targetX(true));
        assertEquals(VolumeOverlay.Y_BELOW_QUICKBAR, VolumeOverlay.targetY(true, true));
    }

    @Test public void quickBarBelowGeometryClearsButtonsRippleAndSpeedHud() {
        int discPad = 12;
        int discSize = 128; // VolumeView: disc.setBounds(12, 12, 140, 140)
        int discTop = VolumeOverlay.targetY(true, true) + discPad;
        int discBottom = VolumeOverlay.targetY(true, true) + discPad + discSize;

        int quickBarVisualBottom = 16 + 56; // 72
        int quickBarRippleBottom = 8 + 72;  // 80

        assertEquals(86, discTop);
        assertEquals(214, discBottom);
        assertTrue(discTop > quickBarVisualBottom);
        assertTrue(discTop > quickBarRippleBottom);
        assertTrue(discBottom < SpeedHudView.Y);
    }
}
