package dev.hizpo.aa;

import android.content.Intent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ZlinkKillerTest {

    @Test
    public void detectsZlinkPackagesWithoutMatchingHizpo() {
        assertTrue(ZlinkKiller.isZlinkPackageName("com.zjinnova.zlink"));
        assertTrue(ZlinkKiller.isZlinkPackageName("com.zjinnova"));
        assertTrue(ZlinkKiller.isZlinkPackageName("com.zjinnova.zlink.daemon"));
        assertTrue(ZlinkKiller.isZlinkPackageName("com.vendor.zlink5"));
        assertFalse(ZlinkKiller.isZlinkPackageName("dev.hizpo.aa"));
        assertFalse(ZlinkKiller.isZlinkPackageName("dev.hizpo.launcher"));
        assertFalse(ZlinkKiller.isZlinkPackageName("DEV.HIZPO.zlink"));
        assertFalse(ZlinkKiller.isZlinkPackageName("com.example.buzzlink"));
        assertFalse(ZlinkKiller.isZlinkPackageName("com.example.zjinnovahelper"));
        assertTrue(ZlinkKiller.isZlinkPackageName("com.vendor.ZLINK5.service"));
        assertFalse(ZlinkKiller.isZlinkPackageName(""));
        assertFalse(ZlinkKiller.isZlinkPackageName(null));
    }

    @Test
    public void bootReceiverReadsByteAndIntMcuExtrasSafely() {
        Intent nullIntent = null;
        assertEquals(-1, BootReceiver.readNumericExtra(nullIntent, "extra_mcu_state", -1));
    }
}
