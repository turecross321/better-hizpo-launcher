package dev.hizpo.aa;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class AaServiceTest {
    @Test
    public void lateUnlockKeepsALowFrequencyProbe() {
        assertEquals(3000L, AaService.unlockProbeDelayMs(0));
        assertEquals(6000L, AaService.unlockProbeDelayMs(39));
        assertEquals(15000L, AaService.unlockProbeDelayMs(40));
        assertEquals(15000L, AaService.unlockProbeDelayMs(1000));
    }

    @Test(timeout = 8000)
    public void detachInvalidatesQueuedStartsButAllowsNewWakeWork() throws Exception {
        AaService service = new AaService();
        Method post = AaService.class.getDeclaredMethod("postSession", Runnable.class);
        Method detach = AaService.class.getDeclaredMethod("detachState", boolean.class);
        post.setAccessible(true);
        detach.setAccessible(true);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch fresh = new CountDownLatch(1);
        AtomicBoolean stale = new AtomicBoolean();
        try {
            post.invoke(service, (Runnable) () -> {
                started.countDown();
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            post.invoke(service, (Runnable) () -> stale.set(true));
            detach.invoke(service, true);
            post.invoke(service, (Runnable) fresh::countDown);
            release.countDown();
            assertTrue(fresh.await(3, TimeUnit.SECONDS));
            assertFalse(stale.get());
        } finally {
            release.countDown();
            service.onDestroy();
        }
    }

    @Test
    public void parseIllStateValueMatchesHeadlightOnValuesOnly() {
        assertFalse(AaService.readIllStateExtra(null));
        assertTrue(AaService.parseIllStateValue("1"));
        assertTrue(AaService.parseIllStateValue(1));
        assertTrue(AaService.parseIllStateValue(Boolean.TRUE));
        assertFalse(AaService.parseIllStateValue("0"));
        assertFalse(AaService.parseIllStateValue(0));
        assertFalse(AaService.parseIllStateValue(Boolean.FALSE));
        assertFalse(AaService.parseIllStateValue(""));
        assertFalse(AaService.parseIllStateValue(null));
    }
}
