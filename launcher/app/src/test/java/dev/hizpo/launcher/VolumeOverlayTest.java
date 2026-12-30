package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VolumeOverlayTest {
    private static final int SCREEN_W = 1024, SCREEN_H = 600, RAIL_W = 88;
    private static final int WIN = VolumeOverlay.WINDOW_SIZE;
    private static final int PAD = VolumeOverlay.DISC_INSET;
    private static final int DISC = VolumeOverlay.DISC_SIZE;

    private static void assertInsideScreen(int x, int y) {
        assertTrue("window left >= 0", x >= 0);
        assertTrue("window top >= 0", y >= 0);
        assertTrue("window right <= 1024", x + WIN <= SCREEN_W);
        assertTrue("window bottom <= 600", y + WIN <= SCREEN_H);
    }

    private static void assertDisjoint(String label,
                                       int l1, int t1, int w1, int h1,
                                       int l2, int t2, int w2, int h2) {
        int r1 = l1 + w1, b1 = t1 + h1;
        int r2 = l2 + w2, b2 = t2 + h2;
        boolean separated = r1 <= l2 || r2 <= l1 || b1 <= t2 || b2 <= t1;
        assertTrue(label + ": [" + l1 + "," + t1 + ".." + r1 + "," + b1 + ") overlapped ["
                + l2 + "," + t2 + ".." + r2 + "," + b2 + ")", separated);
    }

    private static void assertDialClears(String label, int winX, int winY,
                                         int obsX, int obsY, int obsW, int obsH) {
        assertDisjoint(label + " (window)", winX, winY, WIN, WIN, obsX, obsY, obsW, obsH);
        assertDisjoint(label + " (disc)", winX + PAD, winY + PAD, DISC, DISC, obsX, obsY, obsW, obsH);
    }

    @Test public void outsideHomePlacesDialInTopLeftCorner() {
        assertEquals(14, VolumeOverlay.X_OUTSIDE);
        assertEquals(14, VolumeOverlay.Y_TOP);
        int x = VolumeOverlay.targetX(false);
        int y = VolumeOverlay.targetY(false, false, false);
        assertEquals(VolumeOverlay.X_OUTSIDE, x);
        assertEquals(VolumeOverlay.Y_TOP, y);
        assertEquals(VolumeOverlay.Y_TOP, VolumeOverlay.targetY(false));
        assertInsideScreen(x, y);
        // Clears folded CallOverlay top bar (480x116 centered -> x=272..752, y=0..116)
        assertDialClears("CallOverlay BAR", x, y, 272, 0, 480, 116);
        // Clears ReversePill at bottom-left (x=72..212, y=540..580)
        assertDialClears("ReversePill", x, y, 72, 540, 140, ReversePill.HEIGHT);
    }

    @Test public void onHomeParkedPlacesDialInBottomLeftClearOfRailAndQuickBar() {
        assertEquals(104, VolumeOverlay.X_HOME);
        assertEquals(434, VolumeOverlay.Y_HOME_BOTTOM);
        int x = VolumeOverlay.targetX(true);
        int yWithQuickBar = VolumeOverlay.targetY(true, false, true);
        int yWithoutQuickBar = VolumeOverlay.targetY(true, false, false);
        assertEquals(VolumeOverlay.X_HOME, x);
        assertEquals(VolumeOverlay.Y_HOME_BOTTOM, yWithQuickBar);
        assertEquals(VolumeOverlay.Y_HOME_BOTTOM, yWithoutQuickBar);
        assertEquals(VolumeOverlay.Y_HOME_BOTTOM, VolumeOverlay.targetY(true));
        assertInsideScreen(x, yWithQuickBar);
        assertEquals(VolumeOverlay.Y_TOP, SCREEN_H - (yWithQuickBar + WIN));

        assertDialClears("RailView", x, yWithQuickBar, 0, 0, RAIL_W, SCREEN_H);
        assertDialClears("StageQuickBar + ripple", x, yWithQuickBar, 96, 8, 336, 72);
        assertDialClears("ThermalPillView max", x, yWithQuickBar,
                ThermalPillView.RIGHT_X - 240, ThermalPillView.TOP_Y, 240, ThermalPillView.HEIGHT);
        assertDialClears("Reset camera pill", x, yWithQuickBar, 514, 544, 134, 40);
        assertDialClears("BentoView / SettingsSheetView", x, yWithQuickBar, 664, 0, 360, SCREEN_H);
    }

    @Test public void drivingOrNavigatingNeverOverlapsSpeedHudOrQuickBarOrNavCard() {
        // Driving / navigating on Home with StageQuickBar visible (AA voice mic + up to 4 apps)
        int x = VolumeOverlay.targetX(true);
        int yWithQuickBar = VolumeOverlay.targetY(true, true, true);
        assertEquals(104, x);
        assertEquals(VolumeOverlay.Y_BELOW_TOP_BAR, yWithQuickBar);
        assertEquals(84, yWithQuickBar);
        assertInsideScreen(x, yWithQuickBar);

        assertDialClears("RailView", x, yWithQuickBar, 0, 0, RAIL_W, SCREEN_H);
        assertDialClears("SpeedHudView", x, yWithQuickBar,
                SpeedHudView.X, SpeedHudView.Y, SpeedHudView.WIDTH, SpeedHudView.HEIGHT);
        assertDialClears("StageQuickBar + ripple", x, yWithQuickBar, 96, 8, 336, 72);
        assertDialClears("RouteTestUi.HudBar", x, yWithQuickBar,
                RouteTestUi.HudBar.X, RouteTestUi.HudBar.Y, RouteTestUi.HudBar.W, RouteTestUi.HudBar.H);
        assertDialClears("ThermalPillView max", x, yWithQuickBar,
                ThermalPillView.RIGHT_X - 240, ThermalPillView.TOP_Y, 240, ThermalPillView.HEIGHT);
        assertDialClears("BentoView / NavCardView", x, yWithQuickBar, 664, 0, 360, SCREEN_H);
        assertDialClears("AI CarBridge pill", x, yWithQuickBar, 104, 544, 128, 40);
        assertDialClears("Reset camera pill", x, yWithQuickBar, 514, 544, 134, 40);
        assertDialClears("CallOverlay BAR", x, yWithQuickBar, 272, 0, 480, 116);

        // Driving / navigating on Home or Settings without StageQuickBar / RouteHud
        int yNoTopBar = VolumeOverlay.targetY(true, true, false);
        assertEquals(VolumeOverlay.Y_TOP, yNoTopBar);
        assertInsideScreen(x, yNoTopBar);
        assertDialClears("RailView", x, yNoTopBar, 0, 0, RAIL_W, SCREEN_H);
        assertDialClears("SpeedHudView", x, yNoTopBar,
                SpeedHudView.X, SpeedHudView.Y, SpeedHudView.WIDTH, SpeedHudView.HEIGHT);
        assertDialClears("ThermalPillView max", x, yNoTopBar,
                ThermalPillView.RIGHT_X - 240, ThermalPillView.TOP_Y, 240, ThermalPillView.HEIGHT);
        assertDialClears("BentoView / NavCardView", x, yNoTopBar, 664, 0, 360, SCREEN_H);
        assertDialClears("CallOverlay BAR", x, yNoTopBar, 272, 0, 480, 116);
    }

    @Test public void nonHomeLauncherTabsRespectLeftRailAndPanelHeaders() {
        // Radio, Music, Video library, Apps: Rail is visible (x=0..88), panel is x=88..1024
        int x = VolumeOverlay.targetX(true);
        int y = VolumeOverlay.targetY(false, false, false);
        assertEquals(104, x);
        assertEquals(14, y);
        assertInsideScreen(x, y);
        assertDialClears("RailView", x, y, 0, 0, RAIL_W, SCREEN_H);
        assertDialClears("CallOverlay BAR", x, y, 272, 0, 480, 116);
        // Clears RadioPanelView right buttons (savedBtn at 88+252=340) and transport row (y=434..526)
        assertDialClears("Radio header action buttons", x, y, 88 + 252, 28, 192, 56);
        assertDialClears("Radio transport buttons", x, y, 88 + 88, 434, 308, 92);

        // Aux / CD panel: Rail is visible (0..88) and "AUX | CD / Disc" segment sits at (88+32, 28, 256x52)
        int auxY = VolumeOverlay.targetY(false, false, true);
        assertEquals(84, auxY);
        assertInsideScreen(x, auxY);
        assertDialClears("RailView", x, auxY, 0, 0, RAIL_W, SCREEN_H);
        assertDialClears("AuxCd segmented tab bar", x, auxY, 88 + 32, 28, 256, 52);
        assertDialClears("AuxCd bottom controls", x, auxY, 88 + 40, 374, 404, 168);
    }

    @Test public void fullscreenModalsWithTopBackHeaderStayClearOfBackAndBottomDock() {
        // OfflineMapView, AaPreviewOverlayView, CinemaView: rail covered/hidden, top bar at y=14..77
        int x = VolumeOverlay.targetX(false);
        int y = VolumeOverlay.targetY(false, false, true);
        assertEquals(14, x);
        assertEquals(84, y);
        assertInsideScreen(x, y);
        assertDialClears("OfflineMap top bar", x, y, 14, 14, 996, 48);
        assertDialClears("OfflineMap bottom dock", x, y, 14, 488, 996, 98);
        assertDialClears("Cinema top back button", x, y, 20, 14, 136, 60);
        assertDialClears("Cinema bottom transport", x, y, 172, 404, 680, 178);
        assertDialClears("AaPreview back button", x, y, 40, 35, 42, 42);
    }

    @Test public void touchFractionMapsArcAndPreventsBottomGapTeleport() {
        // Standard 270-degree arc points: 135 deg -> 0, 270 deg (up) -> 0.5, 45 deg -> 1.0
        assertEquals(0f, VolumeView.touchFraction(-34f, 34f, true, 0.5f), 0.001f);
        assertEquals(0.5f, VolumeView.touchFraction(0f, -48f, true, 0.5f), 0.001f);
        assertEquals(1f, VolumeView.touchFraction(34f, 34f, true, 0.5f), 0.001f);

        // Center dead-spot (< 10 px) is ignored
        assertEquals(-1f, VolumeView.touchFraction(4f, 5f, false, 0.5f), 0.001f);

        // Initial accidental tap straight below the speaker icon (deg ~ 86) must NEVER jump to max!
        assertEquals(-1f, VolumeView.touchFraction(2f, 34f, true, 0.2f), 0.001f);
        assertEquals(-1f, VolumeView.touchFraction(-3f, 34f, true, 0.8f), 0.001f);

        // Continuous clockwise drag past max (45 deg) into bottom gap (e.g. 96 deg) clamps at 1.0 (no wrap to 0)
        assertEquals(1f, VolumeView.touchFraction(-5f, 48f, false, 0.95f), 0.001f);

        // Continuous counter-clockwise drag past 0 (135 deg) into bottom gap (e.g. 82 deg) clamps at 0.0 (no wrap to max)
        assertEquals(0f, VolumeView.touchFraction(7f, 48f, false, 0.05f), 0.001f);
    }
}
