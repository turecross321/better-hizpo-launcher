package dev.hizpo.launcher;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DriveOptionsTest {

    @After
    public void restoreDefaultOff() {
        DriveOptions.setAaNavEnabled(false);
        NavMatcher.BLOCKERS = true;
    }

    @Test
    public void aaNavDefaultsOffAndBlocksDriveModeWhenOff() {
        NavFeed.NavInfo activeNav = new NavFeed.NavInfo(
                true, "Main St", "200 m", 200, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90, null);

        assertFalse("AA navigation integration must default OFF", DriveOptions.isAaNavEnabled());
        assertFalse(DriveOptions.shouldEnterDriveMode(true));
        assertFalse(DriveOptions.shouldEnterDriveMode(activeNav, true));
        assertFalse(DriveOptions.get(DriveOptions.MAP));
        assertFalse(DriveOptions.get(DriveOptions.WALLS));
        assertTrue("3D music visualizer remains enabled independently", DriveOptions.get(DriveOptions.VISUALIZER));
    }

    @Test
    public void masterTogglePreservesIndividualPreferencesAndPublishesBlockerChanges() {
        boolean saved = DriveOptions.raw(DriveOptions.BLOCKERS);
        try {
            DriveOptions.set(DriveOptions.BLOCKERS, true);
            DriveOptions.setAaNavEnabled(true);
            assertTrue(NavMatcher.BLOCKERS);
            DriveOptions.setAaNavEnabled(false);
            assertFalse(NavMatcher.BLOCKERS);
            assertTrue(DriveOptions.raw(DriveOptions.BLOCKERS));
            assertFalse(DriveOptions.get(DriveOptions.BLOCKERS));
            DriveOptions.set(DriveOptions.BLOCKERS, false);
            DriveOptions.setAaNavEnabled(true);
            assertFalse(NavMatcher.BLOCKERS);
            assertFalse(DriveOptions.shouldEnterDriveMode(null, true));
        } finally {
            DriveOptions.set(DriveOptions.BLOCKERS, saved);
        }
    }

    @Test
    public void whenOnDriveModeStillRequiresActivePhoneNavigationSession() {
        NavFeed.NavInfo activeNav = new NavFeed.NavInfo(
                true, "Main St", "200 m", 200, NavFeed.SIDE_RIGHT, NavFeed.TURN_TURN, 0, 90, null);

        DriveOptions.setAaNavEnabled(true);
        assertTrue(DriveOptions.isAaNavEnabled());

        // Phone not linked or nav inactive -> still NO drive mode
        assertFalse(DriveOptions.shouldEnterDriveMode(false));
        assertFalse(DriveOptions.shouldEnterDriveMode(NavFeed.NavInfo.INACTIVE, true));
        assertFalse(DriveOptions.shouldEnterDriveMode(activeNav, false));

        // Both toggle ON and live phone nav session -> allowed
        assertTrue(DriveOptions.shouldEnterDriveMode(true));
        assertTrue(DriveOptions.shouldEnterDriveMode(activeNav, true));
        assertTrue(DriveOptions.get(DriveOptions.MAP));
    }
}
