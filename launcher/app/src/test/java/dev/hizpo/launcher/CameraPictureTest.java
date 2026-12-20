package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Unit tests for {@link CameraPicture} full-viewport, zero-crop geometry. */
public class CameraPictureTest {

    @Test public void fullViewportPreservesAllPixelsWithoutCropOrBars() {
        int[] rect = new int[4];
        int[][] sources = {
                {1280, 720},  // 16:9 HD camera
                {720, 576},   // PAL CVBS
                {720, 480},   // NTSC CVBS
                {640, 480},   // 4:3 VGA
                {1920, 1080}, // 1080p
                {0, 0}        // unknown source size before preview opens
        };
        for (int[] src : sources) {
            CameraPicture.computeViewportRect(src[0], src[1], 1024, 600, rect);
            assertArrayEquals(
                    "Source " + src[0] + "x" + src[1] + " must fill entire 1024x600 GL viewport",
                    new int[]{0, 0, 1024, 600}, rect);
        }

        CameraPicture.computeViewportRect(720, 576, 800, 480, rect);
        assertArrayEquals(new int[]{0, 0, 800, 480}, rect);
    }

    @Test public void fullQuadNdcCoversEntireTextureWithoutCrop() {
        float[] quad = CameraPicture.FULL_QUAD_NDC;
        assertEquals(8, quad.length);
        float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
        float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < quad.length; i += 2) {
            minX = Math.min(minX, quad[i]);
            maxX = Math.max(maxX, quad[i]);
            minY = Math.min(minY, quad[i + 1]);
            maxY = Math.max(maxY, quad[i + 1]);
        }
        assertEquals(-1f, minX, 0f);
        assertEquals(1f, maxX, 0f);
        assertEquals(-1f, minY, 0f);
        assertEquals(1f, maxY, 0f);
    }

    @Test public void invalidDestinationProducesEmptyViewport() {
        int[] rect = {1, 2, 3, 4};
        CameraPicture.computeViewportRect(1280, 720, 0, 600, rect);
        assertArrayEquals(new int[]{0, 0, 0, 0}, rect);

        CameraPicture.computeViewportRect(1280, 720, 1024, -1, rect);
        assertArrayEquals(new int[]{0, 0, 0, 0}, rect);
    }
}
