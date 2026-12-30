package dev.hizpo.aa.protocol;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class PcmRingBufferTest {

    @Test
    public void writeReadAndWrapAroundPreserveBytes() {
        PcmRingBuffer ring = new PcmRingBuffer(16, 4);
        assertEquals(16, ring.capacity());

        byte[] first = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        ring.write(first, 0, first.length);
        assertEquals(12, ring.available());

        byte[] out = new byte[8];
        assertEquals(8, ring.readAligned(out, 0, 8));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, out);
        assertEquals(4, ring.available());

        // Write 12 more bytes so writePos wraps past end of backing array
        byte[] second = new byte[]{13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24};
        ring.write(second, 0, second.length);
        assertEquals(16, ring.available());
        assertEquals(0L, ring.droppedBytes());

        byte[] all = new byte[16];
        assertEquals(16, ring.readAligned(all, 0, 16));
        assertArrayEquals(new byte[]{
                9, 10, 11, 12,
                13, 14, 15, 16,
                17, 18, 19, 20,
                21, 22, 23, 24
        }, all);
        assertEquals(0, ring.available());
    }

    @Test
    public void overflowDropsOldestFrameAlignedBytes() {
        PcmRingBuffer ring = new PcmRingBuffer(16, 4);
        byte[] a = new byte[]{
                1, 1, 1, 1,
                2, 2, 2, 2,
                3, 3, 3, 3,
                4, 4, 4, 4
        };
        ring.write(a, 0, a.length);

        // Overflow by 6 bytes -> must drop 8 bytes (next multiple of 4) so stereo frame phase stays aligned
        byte[] b = new byte[]{5, 5, 5, 5, 6, 6};
        ring.write(b, 0, b.length);
        assertEquals(8L, ring.droppedBytes());
        assertEquals(14, ring.available());
        assertEquals(12, ring.availableFramesBytes());

        // Complete the trailing 2 bytes of frame 6
        ring.write(new byte[]{6, 6}, 0, 2);
        assertEquals(16, ring.available());

        byte[] out = new byte[16];
        assertEquals(16, ring.readAligned(out, 0, 16));
        assertArrayEquals(new byte[]{
                3, 3, 3, 3,
                4, 4, 4, 4,
                5, 5, 5, 5,
                6, 6, 6, 6
        }, out);
    }

    @Test
    public void oversizedWriteKeepsNewestFrameAlignedTail() {
        PcmRingBuffer ring = new PcmRingBuffer(12, 4);
        ring.write(new byte[]{9, 9, 9, 9}, 0, 4);

        byte[] big = new byte[]{
                1, 1, 1, 1,
                2, 2, 2, 2,
                3, 3, 3, 3,
                4, 4, 4, 4,
                5, 5, 5, 5
        };
        ring.write(big, 0, big.length);
        assertEquals(12, ring.available());
        assertEquals(12L, ring.droppedBytes()); // 4 old + 8 from big

        byte[] out = new byte[12];
        assertEquals(12, ring.readAligned(out, 0, 12));
        assertArrayEquals(new byte[]{
                3, 3, 3, 3,
                4, 4, 4, 4,
                5, 5, 5, 5
        }, out);
    }
}
