package dev.hizpo.aa.protocol;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class VideoDecoderTest {

    @Test
    public void containsIdrFindsIdrPastFirst128Bytes() {
        // 200-byte SEI NAL (type 6) followed by 4-byte start code + IDR NAL (type 5)
        byte[] buf = new byte[220];
        buf[0] = 0; buf[1] = 0; buf[2] = 0; buf[3] = 1;
        buf[4] = 0x06; // SEI
        for (int i = 5; i < 200; i++) buf[i] = 0x22;
        buf[200] = 0; buf[201] = 0; buf[202] = 0; buf[203] = 1;
        buf[204] = 0x65; // IDR slice (nal_unit_type = 5)
        buf[205] = (byte) 0x88;

        assertTrue(VideoDecoder.containsIdr(buf, 0, buf.length));
    }

    @Test
    public void containsIdrHandles3ByteStartCodeAndOffset() {
        byte[] buf = new byte[20];
        buf[8] = 0; buf[9] = 0; buf[10] = 1;
        buf[11] = 0x25; // nal_unit_type = 5
        assertTrue(VideoDecoder.containsIdr(buf, 8, 12));
    }

    @Test
    public void containsIdrReturnsFalseForNonIdrSlice() {
        byte[] buf = new byte[]{
                0, 0, 0, 1, 0x41, (byte) 0x9a, 0x11, 0x22, 0x33, 0x44
        };
        assertFalse(VideoDecoder.containsIdr(buf, 0, buf.length));
    }

    @Test
    public void extractNalUnitSplitsSpsAndPpsFromCombinedCsd() {
        byte[] combined = new byte[]{
                0, 0, 0, 1, 0x67, 0x42, (byte) 0xc0, 0x1f, (byte) 0xd9,
                0, 0, 0, 1, 0x68, (byte) 0xce, 0x3c, (byte) 0x80
        };
        byte[] sps = VideoDecoder.extractNalUnit(combined, 0, combined.length, 7);
        byte[] pps = VideoDecoder.extractNalUnit(combined, 0, combined.length, 8);
        assertNotNull(sps);
        assertNotNull(pps);
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x67, 0x42, (byte) 0xc0, 0x1f, (byte) 0xd9}, sps);
        assertArrayEquals(new byte[]{0, 0, 0, 1, 0x68, (byte) 0xce, 0x3c, (byte) 0x80}, pps);
        assertNull(VideoDecoder.extractNalUnit(combined, 0, combined.length, 5));
    }

    @Test
    public void extractNalUnitFindsInlineSpsPpsBeforeIdr() {
        byte[] frame = new byte[]{
                0, 0, 1, 0x67, 0x64, 0x00, 0x28,
                0, 0, 1, 0x68, (byte) 0xeb, (byte) 0xe3,
                0, 0, 0, 1, 0x65, (byte) 0x88, 0x10
        };
        assertArrayEquals(new byte[]{0, 0, 1, 0x67, 0x64, 0x00, 0x28},
                VideoDecoder.extractNalUnit(frame, 0, frame.length, 7));
        assertArrayEquals(new byte[]{0, 0, 1, 0x68, (byte) 0xeb, (byte) 0xe3},
                VideoDecoder.extractNalUnit(frame, 0, frame.length, 8));
        assertTrue(VideoDecoder.containsIdr(frame, 0, frame.length));
    }
}
