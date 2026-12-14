package dev.hizpo.launcher;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AaIntegrationTest {

    @Test
    public void screenEnumIncludesAa() {
        assertEquals(Screen.AA, Screen.valueOf("AA"));
    }

    @Test
    public void railLayoutNeverOverlapsSeparatorEvenWithFiveCenterTabsAndAux() {
        int[] m = new int[3];
        for (int count = 1; count <= 5; count++) {
            RailView.computeCenterLayout(count, m);
            int top = m[0], step = m[1], h = m[2];
            assertTrue("count=" + count + " must clear Status height 76", top >= 76);
            assertTrue("count=" + count + " must leave vertical gap between buttons", step > h);
            int lastBottom = top + (count - 1) * step + h;
            int auxTop = top + count * step;
            int auxBottom = auxTop + RailView.AUX_HEIGHT;
            assertTrue("count=" + count + " AUX must sit below last center tab", auxTop > lastBottom);
            assertTrue("count=" + count + " AUX bottom " + auxBottom + " must clear SEPARATOR " + RailView.SEPARATOR,
                    auxBottom < RailView.SEPARATOR);
        }
    }

    @Test
    public void androidAutoVideoDimensionsMatchServiceDiscovery() {
        assertEquals(800, AndroidAuto.videoWidth(1));
        assertEquals(480, AndroidAuto.videoHeight(1));
        assertEquals(1280, AndroidAuto.videoWidth(2));
        assertEquals(720, AndroidAuto.videoHeight(2));
        assertEquals(1920, AndroidAuto.videoWidth(3));
        assertEquals(1080, AndroidAuto.videoHeight(3));
        // Out-of-range defaults to 720p
        assertEquals(1280, AndroidAuto.videoWidth(0));
        assertEquals(720, AndroidAuto.videoHeight(99));
    }

    @Test
    public void fitAaVideoRectPreservesAspectRatioWithoutStretching() {
        int stageW = 936, stageH = 600;
        int[] out = new int[4];

        for (int res = 1; res <= 3; res++) {
            int srcW = AndroidAuto.videoWidth(res);
            int srcH = AndroidAuto.videoHeight(res);
            HomeActivity.fitAaVideoRect(stageW, stageH, srcW, srcH, out);
            int x = out[0], y = out[1], w = out[2], h = out[3];

            float srcAspect = (float) srcW / srcH;
            float dstAspect = (float) w / h;
            assertEquals("res=" + res + " aspect ratio must match without stretching", srcAspect, dstAspect, 0.005f);

            // Centered inside stage with symmetric outer card + bezel margin
            assertTrue("res=" + res + " left margin", x >= 22);
            assertTrue("res=" + res + " top margin", y >= 20);
            assertTrue("res=" + res + " right margin", stageW - (x + w) >= 22);
            assertTrue("res=" + res + " bottom margin", stageH - (y + h) >= 20);
            assertTrue("res=" + res + " horizontally centered", Math.abs((stageW - (x + w)) - x) <= 1);
            assertTrue("res=" + res + " vertically centered", Math.abs((stageH - (y + h)) - y) <= 1);
        }
    }

    @Test
    public void autoConnectTimeoutDefersWhileActivelyConnecting() {
        assertTrue(HomeActivity.isAutoActivelyConnecting(AndroidAuto.CONNECTING, "idle"));
        assertTrue(HomeActivity.isAutoActivelyConnecting("", "bt_waking"));
        assertTrue(HomeActivity.isAutoActivelyConnecting(AndroidAuto.CONNECTING, "softap"));
        assertTrue(HomeActivity.isAutoActivelyConnecting(AndroidAuto.CONNECTING, "tcp_wait"));
        assertTrue(HomeActivity.isAutoActivelyConnecting(AndroidAuto.CONNECTING, "tls"));
        assertFalse(HomeActivity.isAutoActivelyConnecting("", "idle"));
        assertFalse(HomeActivity.isAutoActivelyConnecting("auto_wireless", "ready"));

        // At 20s (former premature toast point), active handshake defers timeout
        assertTrue(HomeActivity.shouldDeferAutoTimeout(
                AndroidAuto.CONNECTING, "tcp_wait", 20_000L, HomeActivity.AUTO_MAX_CONNECT_MS));
        assertTrue(HomeActivity.shouldDeferAutoTimeout(
                AndroidAuto.CONNECTING, "tls", 45_000L, HomeActivity.AUTO_MAX_CONNECT_MS));
        // Idle does NOT defer timeout
        assertFalse(HomeActivity.shouldDeferAutoTimeout(
                "", "idle", 20_000L, HomeActivity.AUTO_MAX_CONNECT_MS));
        // Past safety cap stops deferring
        assertFalse(HomeActivity.shouldDeferAutoTimeout(
                AndroidAuto.CONNECTING, "tcp_wait", HomeActivity.AUTO_MAX_CONNECT_MS, HomeActivity.AUTO_MAX_CONNECT_MS));
    }
}
