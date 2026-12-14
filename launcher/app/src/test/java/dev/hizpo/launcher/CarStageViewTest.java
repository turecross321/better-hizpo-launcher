package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for CarStageView.CameraLogic parked-vs-driving transitions (no native Filament needed). */
public class CarStageViewTest {

    private static final float PI = (float) Math.PI;
    private static final float PARKED = CarStageView.CameraLogic.PARKED_YAW;

    @Test public void drivingAt60KmhAlwaysTargetsChaseCamera() {
        boolean driving = CarStageView.CameraLogic.followDriving(false, 60f, false, false, false);
        assertTrue("60 km/h must enter driving mode", driving);
        assertFalse("60 km/h must not schedule stopTask", CarStageView.CameraLogic.shouldScheduleStop(driving, 60f));
        boolean showing = CarStageView.CameraLogic.isShowingDoors(true, false, driving, false);
        assertFalse(showing);
        assertEquals(PI, CarStageView.CameraLogic.homeYaw(false, driving, showing, 1.2f, true, false, Float.NaN), 1e-5f);
        assertEquals(0f, CarStageView.CameraLogic.homeLift(false), 1e-5f);
    }

    @Test public void doorAjarSensorNeverHijacksDrivingCamera() {
        // Parked with door open: camera orbits to show open door
        boolean parkedDriving = CarStageView.CameraLogic.followDriving(false, 0f, false, false, true);
        assertFalse(parkedDriving);
        boolean parkedShowing = CarStageView.CameraLogic.isShowingDoors(true, false, parkedDriving, true);
        assertTrue(parkedShowing);
        assertEquals(1.2f, CarStageView.CameraLogic.homeYaw(false, parkedDriving, parkedShowing, 1.2f, true, false, Float.NaN), 1e-5f);

        // Driving 60 km/h with faulty door/boot sensor bit stuck high: must still enter driving chase view
        boolean driving = CarStageView.CameraLogic.followDriving(false, 60f, false, false, true);
        assertTrue("60 km/h with door sensor stuck high must enter driving", driving);
        boolean drivingShowing = CarStageView.CameraLogic.isShowingDoors(true, false, driving, true);
        assertFalse("showingDoors must be false while driving", drivingShowing);
        assertEquals(PI, CarStageView.CameraLogic.homeYaw(false, driving, drivingShowing, 1.2f, true, false, Float.NaN), 1e-5f);
    }

    @Test public void reverseExitAndAccelerationTransitionCleanly() {
        // Reverse engaged -> driving off, top-down reverse camera
        boolean revDriving = CarStageView.CameraLogic.followDriving(true, 0f, true, false, false);
        assertFalse(revDriving);
        assertEquals(PI, CarStageView.CameraLogic.homeYaw(true, revDriving, false, 1.2f, true, false, Float.NaN), 1e-5f);
        assertEquals(1.05f, CarStageView.CameraLogic.homeLift(true), 1e-5f);

        // Reverse disengaged at 0 km/h -> enters driving with 10 s stop timer
        boolean postRevDriving = CarStageView.CameraLogic.followDriving(false, 0f, false, true, false);
        assertTrue(postRevDriving);
        assertTrue(CarStageView.CameraLogic.shouldScheduleStop(postRevDriving, 0f));

        // Accelerating to 60 km/h -> stays driving, cancels stop timer
        boolean cruiseDriving = CarStageView.CameraLogic.followDriving(postRevDriving, 60f, false, false, false);
        assertTrue(cruiseDriving);
        assertFalse(CarStageView.CameraLogic.shouldScheduleStop(cruiseDriving, 60f));
    }

    @Test public void replayArrivalBlockedWhileDriving() {
        assertTrue(CarStageView.CameraLogic.shouldReplayArrival(true, false, false, 0f));
        assertFalse(CarStageView.CameraLogic.shouldReplayArrival(true, false, true, 0f));
        assertFalse(CarStageView.CameraLogic.shouldReplayArrival(true, false, false, 60f));
        assertFalse(CarStageView.CameraLogic.shouldReplayArrival(true, true, false, 0f));
        assertFalse(CarStageView.CameraLogic.shouldReplayArrival(false, false, false, 0f));
    }

    @Test public void selfHealCameraRespectsManualOrbitAndRecoversWhenIdle() {
        assertTrue("idle camera without move/look/drag/spin must self-heal to homeYaw",
                CarStageView.CameraLogic.shouldSelfHealCamera(false, false, false, 0f, 0f, 0f));
        assertFalse("active arrival/stunt move must not self-heal",
                CarStageView.CameraLogic.shouldSelfHealCamera(true, false, false, 0f, 0f, 0f));
        assertFalse("manual look override must not self-heal",
                CarStageView.CameraLogic.shouldSelfHealCamera(false, true, false, 0f, 0f, 0f));
        assertFalse("active finger drag must not self-heal",
                CarStageView.CameraLogic.shouldSelfHealCamera(false, false, true, 0f, 0f, 0f));
        assertFalse("active inertial spin must not self-heal",
                CarStageView.CameraLogic.shouldSelfHealCamera(false, false, false, 0.005f, 0f, 0f));
        assertEquals(PARKED, CarStageView.CameraLogic.homeYaw(false, false, false, 1.2f, true, false, Float.NaN), 1e-5f);
    }

    @Test public void continuousSpeedPreservesZeroFpsIdleWhileParkedAndWakesWhenMoving() {
        // Parked at 0 km/h repeating every second: must NOT wake GPU renderer
        assertFalse(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(false, false, false, false, false, 0f));
        assertFalse(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(false, false, false, false, true, 0f));
        // Starting to drive or already driving: MUST wake
        assertTrue(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(true, false, true, false, true, 60f));
        assertTrue(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(false, true, true, true, false, 60f));
        assertTrue(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(false, false, true, true, false, 60f));
        assertTrue(CarStageView.CameraLogic.shouldWakeForContinuousSpeed(false, false, false, true, true, 0f));
    }

    @Test public void driveModeNeverInitiatedWhenDisallowed() {
        // High speed, reverse exit, or already driving -> all blocked when driveModeAllowed is false
        assertFalse(CarStageView.CameraLogic.followDriving(false, 60f, false, false, false, false));
        assertFalse(CarStageView.CameraLogic.followDriving(false, 0f, false, true, false, false));
        assertFalse(CarStageView.CameraLogic.followDriving(true, 80f, false, false, false, false));
        // When allowed, speed >= 3 km/h enters driving mode
        assertTrue(CarStageView.CameraLogic.followDriving(false, 60f, false, false, false, true));
    }

    @Test public void ghostViewAlphaMatchesFilamentExactlyDayAndNight() {
        assertEquals("Day 2D ghost alpha must match Filament ALPHA for seamless handover",
                StageGhostView.ALPHA, StageGhostView.viewAlpha(Theme.DAY), 1e-6f);
        assertEquals("Night 2D ghost alpha must match Filament ALPHA * 1.35 for seamless handover",
                StageGhostView.ALPHA * 1.35f, StageGhostView.viewAlpha(Theme.NIGHT), 1e-6f);
    }

    @Test public void scrollCullMarginsExceedMaxRubberBandOverscroll() {
        assertTrue(SettingsSheetView.CULL_MARGIN_PX > BounceScrollView.MAX_OVERSCROLL_PX);
        assertTrue(AppsGridView.CULL_MARGIN_PX > BounceScrollView.MAX_OVERSCROLL_PX);
        assertTrue(RadioPanelView.ROW_CULL_MARGIN_PX > BounceScrollView.MAX_OVERSCROLL_PX);
    }
}
