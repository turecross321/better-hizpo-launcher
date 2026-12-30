package dev.hizpo.aa.protocol;

import org.junit.Test;

import dev.hizpo.aa.ProtoWire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class AaSessionNightModeTest {

    private static final class DecodedNightMode {
        boolean hasNightMode;
        long rawValue = -1L;
    }

    private static DecodedNightMode decodeNightModeEvent(byte[] wire) {
        DecodedNightMode out = new DecodedNightMode();
        ProtoWire.Reader root = new ProtoWire.Reader(wire);
        while (root.hasRemaining()) {
            int tag = root.readTag();
            int field = tag >>> 3;
            int wireType = tag & 7;
            if (field == 10 && wireType == ProtoWire.WIRE_LEN) {
                ProtoWire.Reader nightMsg = new ProtoWire.Reader(root.readBytes());
                while (nightMsg.hasRemaining()) {
                    int nt = nightMsg.readTag();
                    int nf = nt >>> 3;
                    int nw = nt & 7;
                    if (nf == 1 && nw == ProtoWire.WIRE_VARINT) {
                        out.hasNightMode = true;
                        out.rawValue = nightMsg.readVarint();
                    } else if (!nightMsg.skip(nw)) {
                        break;
                    }
                }
            } else if (!root.skip(wireType)) {
                break;
            }
        }
        return out;
    }

    @Test
    public void shouldEmitNightModeDeduplicatesOnlyIdenticalNonForcedUpdates() {
        // Initial non-forced send emits
        assertTrue(AaSession.shouldEmitNightMode(false, false, false, false));
        assertTrue(AaSession.shouldEmitNightMode(false, false, false, true));
        // Duplicate non-forced sends are skipped
        assertFalse(AaSession.shouldEmitNightMode(false, true, false, false));
        assertFalse(AaSession.shouldEmitNightMode(false, true, true, true));
        // Flipped value emits
        assertTrue(AaSession.shouldEmitNightMode(false, true, false, true));
        assertTrue(AaSession.shouldEmitNightMode(false, true, true, false));
        // Forced send always emits even if identical
        assertTrue(AaSession.shouldEmitNightMode(true, false, false, false));
        assertTrue(AaSession.shouldEmitNightMode(true, true, false, false));
        assertTrue(AaSession.shouldEmitNightMode(true, true, true, true));
    }

    @Test
    public void buildNightModeSensorEventEncodesField10NestedField1() {
        byte[] nightBytes = AaSession.buildNightModeSensorEvent(true);
        byte[] dayBytes = AaSession.buildNightModeSensorEvent(false);
        assertNotNull(nightBytes);
        assertNotNull(dayBytes);

        DecodedNightMode nightDecoded = decodeNightModeEvent(nightBytes);
        assertTrue(nightDecoded.hasNightMode);
        assertEquals(1L, nightDecoded.rawValue);

        DecodedNightMode dayDecoded = decodeNightModeEvent(dayBytes);
        assertTrue(dayDecoded.hasNightMode);
        assertEquals(0L, dayDecoded.rawValue);
    }
}
