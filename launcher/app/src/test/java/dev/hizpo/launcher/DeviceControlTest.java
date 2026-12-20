package dev.hizpo.launcher;

import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiManager;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class DeviceControlTest {

    @Test
    public void wifiStatusNeverReportsConnectedBeforeIpOrCmConnected() {
        // Supplicant COMPLETED without CM connected or IP must NOT lie and say "Connected"
        assertEquals("Connecting\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.IDLE, SupplicantState.COMPLETED,
                "PixelHotspot", 3, 0, false));

        // Getting IP stays in transition state
        assertEquals("Getting IP\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.OBTAINING_IPADDR, SupplicantState.COMPLETED,
                "PixelHotspot", 3, 0, false));

        // Only connected when CM confirms connected and IP/CONNECTED state is present
        assertEquals("Connected \u00b7 PixelHotspot", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, true,
                NetworkInfo.DetailedState.CONNECTED, SupplicantState.COMPLETED,
                "PixelHotspot", 3, 0x0101A8C0, false));
    }

    @Test
    public void wifiStatusNeverFlickersScanningWhenIdleDisconnected() {
        assertEquals("Not connected", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.SCANNING, SupplicantState.SCANNING,
                "", -1, 0, false));
        assertEquals("Not connected", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.DISCONNECTED, SupplicantState.DISCONNECTED,
                "", -1, 0, false));
        // Active reconnect attempt keeps Connecting… during brief scan/disconnect gap
        assertEquals("Connecting\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.DISCONNECTED, SupplicantState.DISCONNECTED,
                "", -1, 0, true));
    }

    @Test
    public void wifiStatusRespectsRadioPowerStates() {
        assertEquals("Wi-Fi off", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_DISABLED, false, false,
                null, null, "", -1, 0, true));
        assertEquals("Turning on\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLING, false, false,
                null, null, "", -1, 0, false));
        assertEquals("Turning off\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_DISABLING, true, true,
                NetworkInfo.DetailedState.CONNECTED, SupplicantState.COMPLETED, "Home", 1, 0x0100007F, false));
    }

    @Test
    public void adbStrictlyRequiresAdbEnabledSettingAndUsbConfig() {
        // TCP port property alone when ADB_ENABLED != 1 MUST report Off
        assertFalse(DeviceControl.isAdbActuallyEnabled(false, "mtp,adb", "mtp,adb", "running"));
        assertEquals("Off", DeviceControl.resolveAdbStatus(false, "5555"));

        // ADB_ENABLED == 1 but USB config lacks "adb" MUST report false / Off
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "mtp", "mtp", "running"));
        assertEquals("Off", DeviceControl.resolveAdbStatus(
                DeviceControl.isAdbActuallyEnabled(true, "mtp", "mtp", "running"), "5555"));

        // ADB_ENABLED == 1 but adbd stopped or stopping MUST report false / Off
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "mtp,adb", "mtp,adb", "stopped"));
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "mtp,adb", "mtp,adb", "stopping"));
        // USB config "none" without adb MUST report false
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "none", "none", "running"));

        // A stale saved config must never overrule the live USB functions.
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "mtp", "mtp,adb", "running"));
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "none", "mtp,adb", "running"));
        assertFalse(DeviceControl.isAdbActuallyEnabled(true, "mtp,adb", "mtp,adb", "restarting"));
        assertTrue(DeviceControl.isAdbActuallyEnabled(true, "", "mtp,adb", "running"));
        assertTrue(DeviceControl.isAdbActuallyEnabled(true, "mtp,adb", "mtp", "running"));
        assertEquals("On \u00b7 :5555", DeviceControl.resolveAdbStatus(true, "5555"));

        // Genuinely enabled via USB only
        assertEquals("On (USB)", DeviceControl.resolveAdbStatus(true, ""));
        assertEquals("On (USB)", DeviceControl.resolveAdbStatus(true, "-1"));
        assertEquals("On (USB)", DeviceControl.resolveAdbStatus(true, "65536"));
        assertEquals("On (USB)", DeviceControl.resolveAdbStatus(true, "disabled"));
    }

    @Test public void failedNetworkOverridesStaleSupplicantCompletion() {
        assertEquals("Not connected", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.FAILED, SupplicantState.COMPLETED,
                "Old network", 3, 0x0101A8C0, false));
        assertEquals("Connecting\u2026", DeviceControl.resolveWifiStatus(
                WifiManager.WIFI_STATE_ENABLED, true, false,
                NetworkInfo.DetailedState.DISCONNECTED, SupplicantState.COMPLETED,
                "Old network", 3, 0, true));
    }

    @Test public void formatLogcatSinceMatchesThreadtimeTimestamp() {
        String formatted = DeviceControl.formatLogcatSince(1700000000123L);
        assertTrue("Expected MM-dd HH:mm:ss.SSS format, got: " + formatted,
                formatted.matches("\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}"));
    }

    @Test public void vendorMcuRebootConstantsUseNormalRebootAndExactAction() {
        assertEquals("com.nwd.setting.service", DeviceControl.VENDOR_SETTING_PACKAGE);
        assertEquals("com.nwd.action.ACTION_REQUEST_MCU_REBOOT", DeviceControl.ACTION_REQUEST_MCU_REBOOT);
        assertEquals("extra_aciton_type", DeviceControl.EXTRA_MCU_REBOOT_TYPE);
        assertEquals(2, DeviceControl.MCU_REBOOT_TYPE_NORMAL);
        assertNotEquals("MCU reboot type 1 is factory reset and must never be used",
                1, DeviceControl.MCU_REBOOT_TYPE_NORMAL);
        assertNotNull(DeviceControl.buildMcuRebootIntent());
        assertFalse(DeviceControl.isVendorSettingServiceInstalled(null));
    }
}
