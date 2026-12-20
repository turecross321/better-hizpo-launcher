package dev.hizpo.aa.protocol;

import org.junit.Test;

import dev.hizpo.aa.ProtoWire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class AaSessionVoiceTest {

    private static final class DecodedKeyEvent {
        long timestampUs = -1L;
        int keyCode = -1;
        boolean hasDown;
        boolean down;
        int metaState = -1;
        boolean hasLongPress;
        boolean longPress;
    }

    private static DecodedKeyEvent decodeKeyEvent(byte[] wire) {
        DecodedKeyEvent out = new DecodedKeyEvent();
        ProtoWire.Reader root = new ProtoWire.Reader(wire);
        while (root.hasRemaining()) {
            int tag = root.readTag();
            int field = tag >>> 3;
            int wireType = tag & 7;
            if (field == 1 && wireType == ProtoWire.WIRE_VARINT) {
                out.timestampUs = root.readVarint();
            } else if (field == 4 && wireType == ProtoWire.WIRE_LEN) {
                ProtoWire.Reader keyWrap = new ProtoWire.Reader(root.readBytes());
                while (keyWrap.hasRemaining()) {
                    int wrapTag = keyWrap.readTag();
                    int wrapField = wrapTag >>> 3;
                    int wrapWire = wrapTag & 7;
                    if (wrapField == 1 && wrapWire == ProtoWire.WIRE_LEN) {
                        ProtoWire.Reader key = new ProtoWire.Reader(keyWrap.readBytes());
                        while (key.hasRemaining()) {
                            int kt = key.readTag();
                            int kf = kt >>> 3;
                            int kw = kt & 7;
                            if (kf == 1 && kw == ProtoWire.WIRE_VARINT) {
                                out.keyCode = (int) key.readVarint();
                            } else if (kf == 2 && kw == ProtoWire.WIRE_VARINT) {
                                out.hasDown = true;
                                out.down = key.readVarint() != 0;
                            } else if (kf == 3 && kw == ProtoWire.WIRE_VARINT) {
                                out.metaState = (int) key.readVarint();
                            } else if (kf == 4 && kw == ProtoWire.WIRE_VARINT) {
                                out.hasLongPress = true;
                                out.longPress = key.readVarint() != 0;
                            } else if (!key.skip(kw)) {
                                break;
                            }
                        }
                    } else if (!keyWrap.skip(wrapWire)) {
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
    public void buildKeyEventEncodesDownAndUpWithMonotonicTimestamps() {
        byte[] downBytes = AaSession.buildKeyEvent(84, true, 1000L);
        byte[] upBytes = AaSession.buildKeyEvent(84, false, 31000L);
        assertNotNull(downBytes);
        assertNotNull(upBytes);

        DecodedKeyEvent down = decodeKeyEvent(downBytes);
        assertEquals(1000L, down.timestampUs);
        assertEquals(84, down.keyCode);
        assertTrue(down.hasDown);
        assertTrue(down.down);
        assertEquals(0, down.metaState);
        assertTrue(down.hasLongPress);
        assertFalse(down.longPress);

        DecodedKeyEvent up = decodeKeyEvent(upBytes);
        assertEquals(31000L, up.timestampUs);
        assertEquals(84, up.keyCode);
        assertTrue(up.hasDown);
        assertFalse(up.down);
        assertEquals(0, up.metaState);
        assertTrue(up.hasLongPress);
        assertFalse(up.longPress);
        assertTrue(up.timestampUs > down.timestampUs);
    }

    @Test
    public void shouldGrantVideoFocusWhenProjectedOrVoiceLeaseActive() {
        assertFalse(AaSession.shouldGrantVideoFocus(false, false));
        assertTrue(AaSession.shouldGrantVideoFocus(false, true));
        assertTrue(AaSession.shouldGrantVideoFocus(true, false));
        assertTrue(AaSession.shouldGrantVideoFocus(true, true));
    }

    @Test
    public void shouldArmVoiceLeaseOnlyForSearchKeyWhileUnprojected() {
        assertTrue(AaSession.shouldArmVoiceLease(84, false));
        assertFalse(AaSession.shouldArmVoiceLease(84, true));
        assertFalse(AaSession.shouldArmVoiceLease(85, false));
        assertFalse(AaSession.shouldArmVoiceLease(87, false));
    }

    @Test
    public void shouldEmitVideoFocusDeduplicatesOnlyIdenticalUnsolicitedTransitions() {
        assertTrue(AaSession.shouldEmitVideoFocus(true, false, false, false));
        assertFalse(AaSession.shouldEmitVideoFocus(true, true, true, true));
        assertTrue(AaSession.shouldEmitVideoFocus(true, true, true, false));
        assertTrue(AaSession.shouldEmitVideoFocus(false, true, true, true));
        assertTrue(AaSession.shouldEmitVideoFocus(false, true, false, false));
    }
}
