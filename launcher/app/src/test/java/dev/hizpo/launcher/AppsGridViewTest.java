package dev.hizpo.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AppsGridViewTest {
    @Test public void stockNwdMediaAndSourceAppsAreRedundant() {
        assertTrue(AppsGridView.isRedundantApp("com.nwd.radio", "Radio"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.android.music.ui", "Music"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.android.video.ui", "Video"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.auxin", "AUX IN"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.dvd", "DVD"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.can.cd", "CD"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.bt", "Bluetooth"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.bt.phone", "BT Phone"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "Car CD"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "car cd"));
    }

    @Test public void legacyPhoneProjectionAndAaReceiverAreRedundant() {
        assertTrue(AppsGridView.isRedundantApp("com.zjinnova.zlink", "ZLINK"));
        assertTrue(AppsGridView.isRedundantApp("com.carletter.car", "CarLetter"));
        assertTrue(AppsGridView.isRedundantApp("com.example.other", "ZLINK"));
        assertTrue(AppsGridView.isRedundantApp("com.example.other", "Z-Link"));
        assertTrue(AppsGridView.isRedundantApp("dev.hizpo.aa", "AA Receiver"));
    }

    @Test public void builtInHeadUnitSoftwareAppsAreRedundant() {
        assertTrue(AppsGridView.isRedundantApp("com.android.launcher", "SW Learning"));
        assertTrue(AppsGridView.isRedundantApp("com.android.launcher", "Tool box"));
        assertTrue(AppsGridView.isRedundantApp("com.android.launcher", "Wallpaper"));
        assertTrue(AppsGridView.isRedundantApp("com.android.launchertheme", "UI style"));
        assertTrue(AppsGridView.isRedundantApp("com.android.launchertheme", "Wallpaper"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.mycar", "My Car"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.audioset", "EQ"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.android.phone", "Phone"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.bt.music", "BT Music"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.guidebookskin", "Instruction"));
        assertTrue(AppsGridView.isRedundantApp("com.nwd.can.setting", "Car Info"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "SW Learning"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "Tool box"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "UI style"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "Wallpaper"));
        assertTrue(AppsGridView.isRedundantApp("com.example.unknown", "My Car"));
    }

    @Test public void nonRedundantAppsAreNotFlagged() {
        assertFalse(AppsGridView.isRedundantApp("com.spotify.music", "Spotify"));
        assertFalse(AppsGridView.isRedundantApp("com.google.android.apps.maps", "Maps"));
        assertFalse(AppsGridView.isRedundantApp("com.android.settings", "Settings"));
        assertFalse(AppsGridView.isRedundantApp("com.nwd.setting", "Car Settings"));
        assertFalse(AppsGridView.isRedundantApp(null, null));
        assertFalse(AppsGridView.isRedundantApp("", ""));
    }
}
