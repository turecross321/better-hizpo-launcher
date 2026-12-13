package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AuxCdControllerTest {

    @Test
    public void factoryFeature4616_auxSupportedTrue_cdSupportedFalse() {
        AuxCdController.State state = AuxCdController.parseHardwareState(4616, 0, 0, 0);
        assertTrue(state.auxSupported);
        assertFalse(state.cdSupported);
        assertFalse(state.auxSignal);
        assertFalse(state.discInserted);
    }

    @Test
    public void factoryFeatureBit4_cdSupportedTrue() {
        AuxCdController.State cdOnly = AuxCdController.parseHardwareState(AuxCdController.FEATURE_DVD, 0, 0, 0);
        assertFalse(cdOnly.auxSupported);
        assertTrue(cdOnly.cdSupported);

        AuxCdController.State both = AuxCdController.parseHardwareState(4616 | 4, 0, 0, 0);
        assertTrue(both.auxSupported);
        assertTrue(both.cdSupported);

        AuxCdController.State none = AuxCdController.parseHardwareState(0, 0, 0, 0);
        assertFalse(none.auxSupported);
        assertFalse(none.cdSupported);
    }

    @Test
    public void deviceStateBit128_discInsertedTrue() {
        AuxCdController.State inserted = AuxCdController.parseHardwareState(4, 0, 0, 128);
        assertTrue(inserted.cdSupported);
        assertTrue(inserted.discInserted);

        AuxCdController.State insertedWithUsbSd = AuxCdController.parseHardwareState(4, 0, 0, 128 | 32 | 64);
        assertTrue(insertedWithUsbSd.discInserted);

        AuxCdController.State usbSdOnly = AuxCdController.parseHardwareState(4, 0, 0, 32 | 64);
        assertFalse(usbSdOnly.discInserted);
    }

    @Test
    public void auxStateAndVideoSignal_detection() {
        AuxCdController.State fromAuxState = AuxCdController.parseHardwareState(4096, 1, 0, 0);
        assertTrue(fromAuxState.auxSupported);
        assertTrue(fromAuxState.auxSignal);

        AuxCdController.State fromAuxStateByte = AuxCdController.parseHardwareState(4096, 2, 0, 0);
        assertTrue(fromAuxStateByte.auxSignal);

        AuxCdController.State fromVideoSignal = AuxCdController.parseHardwareState(4096, 0, 1, 0);
        assertTrue(fromVideoSignal.auxSignal);

        AuxCdController.State fromVideoSignalCombined = AuxCdController.parseHardwareState(4096, 0, 1 | 4, 0);
        assertTrue(fromVideoSignalCombined.auxSignal);

        AuxCdController.State otherVideoChannelOnly = AuxCdController.parseHardwareState(4096, 0, 4, 0);
        assertFalse(otherVideoChannelOnly.auxSignal);

        AuxCdController.State noSignal = AuxCdController.parseHardwareState(4096, 0, 0, 0);
        assertFalse(noSignal.auxSignal);
    }

    @Test
    public void stateHelpersAndConstants() {
        assertEquals(7, AuxCdController.SOURCE_ID_AUX);
        assertEquals(9, AuxCdController.APP_ID_AUX);
        assertEquals("com.nwd.auxin", AuxCdController.PKG_AUX);
        assertEquals(1, AuxCdController.SOURCE_ID_DVD);
        assertEquals(5, AuxCdController.APP_ID_DVD);
        assertEquals("com.nwd.dvd", AuxCdController.PKG_DVD);

        AuxCdController.State base = AuxCdController.parseHardwareState(4616, 1, 1, 0)
                .withDetails(true, false, AuxCdController.SOURCE_ID_AUX);
        assertTrue(base.auxAppInstalled);
        assertFalse(base.cdAppInstalled);
        assertTrue(base.isAuxActive());
        assertFalse(base.isCdActive());

        AuxCdController.State cdActive = base.withActiveSource(AuxCdController.SOURCE_ID_DVD);
        assertFalse(cdActive.isAuxActive());
        assertTrue(cdActive.isCdActive());
        assertNotEquals(base, cdActive);
        assertEquals(base, base.withActiveSource(AuxCdController.SOURCE_ID_AUX));
    }
}
