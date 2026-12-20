package dev.hizpo.aa.zbt;

import android.net.FakeConnectivityManager;
import android.net.wifi.FakeWifiManager;
import android.net.wifi.WifiManager;

import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SoftApControllerTest {

    private static final SoftApController.IfaceAddr TEST_ADDR =
            new SoftApController.IfaceAddr("wlan0", "192.168.43.1", "02:00:00:00:00:01");

    @Test(timeout = 8000)
    public void normalCloseRetainsReservationStrongly() {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        WeakReference<FakeWifiManager.FakeReservation> ref1 = startAndStopOnce(controller, wifi, "Hotspot1");
        System.gc();
        System.runFinalization();
        assertNotNull("Closed reservation must remain strongly reachable", ref1.get());
        assertEquals(1, ref1.get().closeCount);
        assertTrue(controller.isReservationRetained(ref1.get()));
        assertEquals(1, controller.closedReservationCount());

        WeakReference<FakeWifiManager.FakeReservation> ref2 = startAndStopOnce(controller, wifi, "Hotspot2");
        System.gc();
        System.runFinalization();
        assertNotNull(ref1.get());
        assertNotNull(ref2.get());
        assertEquals(1, ref2.get().closeCount);
        assertEquals(2, controller.closedReservationCount());
        assertFalse(controller.isActive());
    }

    private WeakReference<FakeWifiManager.FakeReservation> startAndStopOnce(
            SoftApController controller, FakeWifiManager wifi, String ssid) {
        FakeWifiManager.FakeReservation reservation =
                new FakeWifiManager.FakeReservation(wifi, ssid, "pass123456");
        wifi.localOnlyHandler = cb -> cb.onStarted(reservation);
        SoftApController.ApInfo ap = controller.startBlocking(1000L, () -> true);
        assertNotNull(ap);
        assertTrue(ap.dynamic);
        assertEquals(ssid, ap.ssid);
        assertTrue(controller.isActive());
        assertEquals(0, reservation.closeCount);

        controller.stop(false);
        assertFalse(controller.isActive());
        return new WeakReference<>(reservation);
    }

    @Test(timeout = 8000)
    public void lateCancelledCallbackReservationIsClosedAndRetainedStrongly() throws Exception {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        CountDownLatch hotspotRequested = new CountDownLatch(1);
        AtomicReference<WifiManager.LocalOnlyHotspotCallback> capturedCallback = new AtomicReference<>();
        wifi.localOnlyHandler = cb -> {
            capturedCallback.set(cb);
            hotspotRequested.countDown();
        };

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<SoftApController.ApInfo> future =
                    exec.submit(() -> controller.startBlocking(3000L, () -> true));
            assertTrue(hotspotRequested.await(3, TimeUnit.SECONDS));

            controller.cancelStart();
            assertNull(future.get(3, TimeUnit.SECONDS));

            FakeWifiManager.FakeReservation lateReservation =
                    new FakeWifiManager.FakeReservation(wifi, "LateAp", "latepass12");
            capturedCallback.get().onStarted(lateReservation);

            assertEquals(1, lateReservation.closeCount);
            assertTrue(controller.isReservationRetained(lateReservation));
            assertEquals(1, controller.closedReservationCount());
            assertFalse(controller.isActive());

            WeakReference<FakeWifiManager.FakeReservation> weakRef = new WeakReference<>(lateReservation);
            lateReservation = null;
            System.gc();
            System.runFinalization();
            assertNotNull("Late-cancelled reservation must remain strongly reachable", weakRef.get());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test(timeout = 8000)
    public void securityExceptionLatchesTetheringConfigDeniedAndSkipsTethering() {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;
        wifi.localOnlyHandler = cb -> cb.onStarted(
                new FakeWifiManager.FakeReservation(wifi, "LocalAp", "localpass12"));

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        assertFalse(controller.isTetheringConfigDenied());

        SoftApController.ApInfo first = controller.startBlocking(1000L, () -> true);
        assertNotNull(first);
        assertTrue(controller.isTetheringConfigDenied());
        // Band 1 latches tetheringConfigDenied; band 2 and stopTetheringAndWait retries are skipped.
        assertEquals(1, wifi.setApConfigCalls);
        assertEquals(1, wifi.getApConfigCalls);
        assertEquals(0, cm.stopTetheringCalls);
        assertEquals(1, wifi.startLocalOnlyCalls);

        controller.stop(false);
        wifi.setApConfigCalls = 0;
        wifi.getApConfigCalls = 0;
        wifi.startLocalOnlyCalls = 0;
        cm.stopTetheringCalls = 0;

        SoftApController.ApInfo second = controller.startBlocking(1000L, () -> true);
        assertNotNull(second);
        assertEquals(0, wifi.setApConfigCalls);
        assertEquals(0, wifi.getApConfigCalls);
        assertEquals(0, cm.stopTetheringCalls);
        assertEquals(1, wifi.startLocalOnlyCalls);
    }

    @Test(timeout = 8000)
    public void nonSecurityFailureDoesNotLatchTetheringConfigDenied() {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = false; // returns null without SecurityException
        wifi.localOnlyHandler = cb -> cb.onStarted(
                new FakeWifiManager.FakeReservation(wifi, "LocalAp", "localpass12"));

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        SoftApController.ApInfo ap = controller.startBlocking(1000L, () -> true);
        assertNotNull(ap);
        assertFalse(controller.isTetheringConfigDenied());
        assertEquals(2, wifi.setApConfigCalls);
        assertEquals(2, wifi.getApConfigCalls);
        assertEquals(2, cm.stopTetheringCalls);
        assertEquals(1, wifi.startLocalOnlyCalls);
    }

    @Test(timeout = 8000)
    public void lateCancelledCallbackDoesNotCloseNewerActiveReservation() throws Exception {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        CountDownLatch gen1Requested = new CountDownLatch(1);
        AtomicReference<WifiManager.LocalOnlyHotspotCallback> gen1Callback = new AtomicReference<>();
        wifi.localOnlyHandler = cb -> {
            gen1Callback.set(cb);
            gen1Requested.countDown();
        };

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<SoftApController.ApInfo> gen1Future =
                    exec.submit(() -> controller.startBlocking(3000L, () -> true));
            assertTrue(gen1Requested.await(3, TimeUnit.SECONDS));

            controller.cancelStart();
            assertNull(gen1Future.get(3, TimeUnit.SECONDS));

            FakeWifiManager.FakeReservation newReservation =
                    new FakeWifiManager.FakeReservation(wifi, "NewAp", "newpass12");
            wifi.localOnlyHandler = cb -> cb.onStarted(newReservation);
            SoftApController.ApInfo ap2 = controller.startBlocking(1000L, () -> true);
            assertNotNull(ap2);
            assertEquals("NewAp", ap2.ssid);
            assertEquals(0, newReservation.closeCount);
            assertTrue(controller.isActive());

            FakeWifiManager.FakeReservation lateReservation =
                    new FakeWifiManager.FakeReservation(wifi, "LateAp", "latepass12");
            gen1Callback.get().onStarted(lateReservation);

            // Late callback must retain without calling close() while a newer reservation is active.
            assertEquals(0, lateReservation.closeCount);
            assertTrue(controller.isReservationRetained(lateReservation));
            assertEquals(0, newReservation.closeCount);
            assertTrue(controller.isActive());

            controller.stop(false);
            assertEquals(1, newReservation.closeCount);
            assertFalse(controller.isActive());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test(timeout = 8000)
    public void cancelledGenerationDuringIpWaitDoesNotCloseNewerGenerationReservation() throws Exception {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        CountDownLatch gen1EnteredAddrWait = new CountDownLatch(1);
        CountDownLatch releaseGen1AddrWait = new CountDownLatch(1);
        AtomicInteger addrCalls = new AtomicInteger();

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> {
            if (addrCalls.getAndIncrement() == 0) {
                gen1EnteredAddrWait.countDown();
                try {
                    releaseGen1AddrWait.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }
            return TEST_ADDR;
        });

        FakeWifiManager.FakeReservation res1 =
                new FakeWifiManager.FakeReservation(wifi, "Gen1Ap", "gen1pass12");
        FakeWifiManager.FakeReservation res2 =
                new FakeWifiManager.FakeReservation(wifi, "Gen2Ap", "gen2pass12");
        wifi.localOnlyHandler = cb -> cb.onStarted(res1);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<SoftApController.ApInfo> gen1Future =
                    exec.submit(() -> controller.startBlocking(3000L, () -> true));
            assertTrue(gen1EnteredAddrWait.await(3, TimeUnit.SECONDS));

            wifi.localOnlyHandler = cb -> cb.onStarted(res2);
            SoftApController.ApInfo ap2 = controller.startBlocking(1000L, () -> true);
            assertNotNull(ap2);
            assertEquals("Gen2Ap", ap2.ssid);
            assertEquals(1, res1.closeCount);
            assertEquals(0, res2.closeCount);

            // Release gen1 so it exits its IPv4 wait loop with startGen != gen1 and owned[0] == res1.
            releaseGen1AddrWait.countDown();
            assertNull(gen1Future.get(3, TimeUnit.SECONDS));

            assertEquals("Cancelled gen1 must never close gen2's active reservation",
                    0, res2.closeCount);
            assertTrue(controller.isActive());

            controller.stop(false);
            assertEquals(1, res2.closeCount);
            assertFalse(controller.isActive());
        } finally {
            releaseGen1AddrWait.countDown();
            exec.shutdownNow();
        }
    }

    @Test(timeout = 8000)
    public void cancelledGenerationLatchExitDoesNotCloseNewerGenerationReservation() throws Exception {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        CountDownLatch gen1Requested = new CountDownLatch(1);
        AtomicReference<WifiManager.LocalOnlyHotspotCallback> gen1Callback = new AtomicReference<>();
        wifi.localOnlyHandler = cb -> {
            gen1Callback.set(cb);
            gen1Requested.countDown();
        };

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<SoftApController.ApInfo> gen1Future =
                    exec.submit(() -> controller.startBlocking(3000L, () -> true));
            assertTrue(gen1Requested.await(3, TimeUnit.SECONDS));

            FakeWifiManager.FakeReservation res2 =
                    new FakeWifiManager.FakeReservation(wifi, "Gen2Ap", "gen2pass12");
            wifi.localOnlyHandler = cb -> cb.onStarted(res2);
            SoftApController.ApInfo ap2 = controller.startBlocking(1000L, () -> true);
            assertNotNull(ap2);
            assertEquals("Gen2Ap", ap2.ssid);
            assertEquals(0, res2.closeCount);

            // Unblock gen1's latch via onFailed so it hits the (!ok || startGen != gen) exit path.
            gen1Callback.get().onFailed(1);
            assertNull(gen1Future.get(3, TimeUnit.SECONDS));

            assertEquals(0, res2.closeCount);
            assertTrue(controller.isActive());

            controller.stop(false);
            assertEquals(1, res2.closeCount);
            assertFalse(controller.isActive());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test(timeout = 8000)
    public void overwrittenAcceptedReservationIsRetainedWithoutCallingClose() {
        FakeWifiManager wifi = new FakeWifiManager();
        FakeConnectivityManager cm = new FakeConnectivityManager();
        wifi.throwSecurityOnSetApConfig = true;
        wifi.throwSecurityOnGetApConfig = true;

        FakeWifiManager.FakeReservation res1 =
                new FakeWifiManager.FakeReservation(wifi, "FirstAp", "firstpass1");
        FakeWifiManager.FakeReservation res2 =
                new FakeWifiManager.FakeReservation(wifi, "SecondAp", "secondpas1");
        wifi.localOnlyHandler = cb -> {
            cb.onStarted(res1);
            cb.onStarted(res2);
        };

        SoftApController controller = new SoftApController(
                wifi, cm, "206_AA_TEST", "testpass12", () -> TEST_ADDR);

        SoftApController.ApInfo ap = controller.startBlocking(1000L, () -> true);
        assertNotNull(ap);
        assertEquals("SecondAp", ap.ssid);
        assertEquals("Overwritten previous reservation must not call close()", 0, res1.closeCount);
        assertTrue(controller.isReservationRetained(res1));
        assertEquals(0, res2.closeCount);

        controller.stop(false);
        assertEquals(0, res1.closeCount);
        assertEquals(1, res2.closeCount);
        assertFalse(controller.isActive());
    }
}
