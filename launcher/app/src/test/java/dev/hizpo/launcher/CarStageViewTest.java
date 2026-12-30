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

    @Test public void stuntCanStartWithOpenDoorsWhenParked() {
        // Parked and arrived at 0 km/h: stunt starts regardless of open doors/bonnet/boot
        assertTrue(CarStageView.CameraLogic.canStartStunt(true, true, false, false, false, 0f));

        // Still blocked when model missing, entrance still running, stunt/move active, driving, reversing, or rolling
        assertFalse(CarStageView.CameraLogic.canStartStunt(false, true, false, false, false, 0f));
        assertFalse(CarStageView.CameraLogic.canStartStunt(true, false, false, false, false, 0f));
        assertFalse(CarStageView.CameraLogic.canStartStunt(true, true, true, false, false, 0f));
        assertFalse(CarStageView.CameraLogic.canStartStunt(true, true, false, true, false, 0f));
        assertFalse(CarStageView.CameraLogic.canStartStunt(true, true, false, false, true, 0f));
        assertFalse(CarStageView.CameraLogic.canStartStunt(true, true, false, false, false, 5f));
    }

    @Test public void stuntWithOpenDoorsKeepsDoorsOpenWithoutFightingStuntCameraAndRestoresAfter() {
        float openYawBoot = CarStageView.CameraLogic.openYaw(false, false, false, true);
        float openYawBoth = CarStageView.CameraLogic.openYaw(true, true, false, false);
        assertTrue("boot openYaw faces rear quarter away from PARKED_YAW", Math.abs(openYawBoot - PARKED) > 1.0f);

        // 1. Before stunt: parked with both doors + boot open -> showing doors & high-angle bothTarget active
        assertFalse(CarStageView.CameraLogic.followDriving(false, 0f, false, false, true));
        assertTrue(CarStageView.CameraLogic.isShowingDoors(true, false, false, false, true));
        assertTrue(CarStageView.CameraLogic.isShowingBothDoors(true, false, false, false, true, true));
        assertEquals(openYawBoth,
                CarStageView.CameraLogic.homeYaw(false, false, true, openYawBoth, true, false, Float.NaN), 1e-5f);

        // 2. Stunt starts (arrived stays true, facing=false, stunt=true, hasMove=true):
        //    Open doors remain visually open from frame 0, while door-inspection camera yields to stunt framing
        assertTrue("open doors must stay open during stunt because arrived remains true",
                CarStageView.CameraLogic.isOpeningAllowed(true, true, 0f, 6000f));
        assertFalse("cold entrance waits until final 1500 ms before opening doors",
                CarStageView.CameraLogic.isOpeningAllowed(false, true, 200f, 3000f));
        assertTrue("cold entrance allows opening doors in final 1500 ms",
                CarStageView.CameraLogic.isOpeningAllowed(false, true, 1600f, 3000f));

        boolean showingStart = CarStageView.CameraLogic.isShowingDoors(false, true, false, false, true);
        assertFalse(showingStart);
        assertFalse(CarStageView.CameraLogic.isShowingBothDoors(false, true, false, false, true, true));
        assertEquals(PARKED,
                CarStageView.CameraLogic.homeYaw(false, false, showingStart, openYawBoot, false, true, Float.NaN), 1e-5f);

        // 3. Final 1500 ms of stunt (facing flips true to ease zoom back, stunt still true):
        //    Door-inspection yaw & high-angle climb must NOT hijack the stunt camera mid-slide/reverse
        boolean showingLateStunt = CarStageView.CameraLogic.isShowingDoors(true, true, false, false, true);
        assertFalse("door camera must not hijack active stunt in final 1500 ms", showingLateStunt);
        assertFalse("both-doors high camera must not hijack active stunt in final 1500 ms",
                CarStageView.CameraLogic.isShowingBothDoors(true, true, false, false, true, true));
        assertEquals(PARKED,
                CarStageView.CameraLogic.homeYaw(false, false, showingLateStunt, openYawBoot, true, true, Float.NaN), 1e-5f);

        // 4. Stunt finishes (stunt=false, hasMove=false, settle() sets arrived=facing=true):
        //    Camera smoothly returns to framing the still-open doors (and high-angle view if both doors open)
        boolean showingAfter = CarStageView.CameraLogic.isShowingDoors(true, false, false, false, true);
        assertTrue(showingAfter);
        assertTrue(CarStageView.CameraLogic.isShowingBothDoors(true, false, false, false, true, true));
        assertEquals(openYawBoot,
                CarStageView.CameraLogic.homeYaw(false, false, showingAfter, openYawBoot, true, false, Float.NaN), 1e-5f);

        // If doors were shut before stunt ended, camera settles cleanly at PARKED_YAW
        boolean showingClosedAfter = CarStageView.CameraLogic.isShowingDoors(true, false, false, false, false);
        assertFalse(showingClosedAfter);
        assertEquals(PARKED,
                CarStageView.CameraLogic.homeYaw(false, false, showingClosedAfter, PARKED, true, false, Float.NaN), 1e-5f);
    }
}
