package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;

import org.junit.Test;

/** Unit tests for {@link PlateRenderer} text formatting, glyph metrics, layout, stars, and emboss passes. */
public class PlateRendererTest {

    @Test public void formatPreservesEmptyDefaultAndMatchesPlateText() {
        assertEquals("206 CC", PlateRenderer.format(null));
        assertEquals("206 CC", PlateRenderer.format(""));
        assertEquals("206 CC", PlateRenderer.format("   \t\n "));
        assertEquals("206 CC", PlateRenderer.format("!@#$%^&*()"));

        assertEquals("ABC 123", PlateRenderer.format("abc123"));
        assertEquals("ABC 12A", PlateRenderer.format("abc12a"));
        assertEquals("ÅÄÖ 123", PlateRenderer.format("åäö123"));
        assertEquals("ÅÄÖ 12A", PlateRenderer.format("åäö12a"));
        assertEquals("ABC12Ä", PlateRenderer.format("abc12ä")); // 6th char must be [0-9A-Z]

        assertEquals("ABC 123", PlateRenderer.format("  abc   123  "));
        assertEquals("206 CC", PlateRenderer.format("206   cc"));
        assertEquals("PEUGEOT", PlateRenderer.format("peugeot"));
        assertEquals("A-1", PlateRenderer.format("a-1"));
        assertEquals("A  B", PlateRenderer.format("a ! b"));
        assertEquals("AB", PlateRenderer.format("a!@#b"));

        // Filter and trim happen before 8-char slice, matching plate.js
        assertEquals("ABCDEFGH", PlateRenderer.format("! abcdefgh"));
        assertEquals("ABCDEFGH", PlateRenderer.format("abcdefghij"));
        assertEquals("ABCDEFG ", PlateRenderer.format("abcdefg h"));
    }

    @Test public void allSupportedGlyphsHaveExactWidthsAndMarks() {
        String chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-";
        int[] expectedWidths = {
                44, 28, 46, 45, 47, 45, 46, 45, 45, 46,
                49, 45, 45, 46, 40, 39, 46, 44, 11, 38,
                45, 34, 52, 45, 47, 43, 47, 45, 45, 42,
                45, 46, 58, 45, 46, 42, 26
        };
        assertEquals(chars.length(), expectedWidths.length);
        for (int i = 0; i < chars.length(); i++) {
            char c = chars.charAt(i);
            assertTrue("Should support " + c, PlateRenderer.isSupportedChar(c));
            assertEquals("Width for " + c, expectedWidths[i], PlateRenderer.glyphWidth(c));
            assertEquals(c, PlateRenderer.baseGlyph(c));
            assertEquals(PlateRenderer.MARK_NONE, PlateRenderer.markType(c));
        }

        assertTrue(PlateRenderer.isSupportedChar('Å'));
        assertEquals(49, PlateRenderer.glyphWidth('Å'));
        assertEquals('A', PlateRenderer.baseGlyph('Å'));
        assertEquals(PlateRenderer.MARK_RING, PlateRenderer.markType('Å'));

        assertTrue(PlateRenderer.isSupportedChar('Ä'));
        assertEquals(49, PlateRenderer.glyphWidth('Ä'));
        assertEquals('A', PlateRenderer.baseGlyph('Ä'));
        assertEquals(PlateRenderer.MARK_DOTS, PlateRenderer.markType('Ä'));

        assertTrue(PlateRenderer.isSupportedChar('Ö'));
        assertEquals(47, PlateRenderer.glyphWidth('Ö'));
        assertEquals('O', PlateRenderer.baseGlyph('Ö'));
        assertEquals(PlateRenderer.MARK_DOTS, PlateRenderer.markType('Ö'));

        assertFalse(PlateRenderer.isSupportedChar('!'));
        assertFalse(PlateRenderer.isSupportedChar('Ü'));
        assertEquals(-1, PlateRenderer.glyphWidth('!'));
    }

    @Test public void layoutComputesExactSpacingCenteringAndSqueeze() {
        PlateRenderer.Layout abc = PlateRenderer.Layout.compute("abc123");
        assertEquals("ABC 123", abc.text);
        assertEquals(7, abc.count);
        assertArrayEquals(new float[]{0f, 65f, 126f, 171f, 251f, 295f, 357f}, abc.xOffsets, 1e-4f);
        assertEquals(402f, abc.totalWidth, 1e-4f);
        assertEquals(1f, abc.squeeze, 1e-5f);
        assertEquals(82f, abc.originX, 1e-4f);
        assertEquals(16.5f, abc.originY, 1e-4f);

        PlateRenderer.Layout def = PlateRenderer.Layout.compute(null);
        assertEquals("206 CC", def.text);
        assertEquals(354f, def.totalWidth, 1e-4f);
        assertEquals(1f, def.squeeze, 1e-5f);
        assertEquals(106f, def.originX, 1e-4f);

        PlateRenderer.Layout marked = PlateRenderer.Layout.compute("åäö123");
        assertEquals("ÅÄÖ 123", marked.text);
        assertEquals(PlateRenderer.MARK_RING, marked.marks[0]);
        assertEquals(PlateRenderer.MARK_DOTS, marked.marks[1]);
        assertEquals(PlateRenderer.MARK_DOTS, marked.marks[2]);
        assertEquals('A', marked.baseChars[0]);
        assertEquals('A', marked.baseChars[1]);
        assertEquals('O', marked.baseChars[2]);
        assertEquals(408f, marked.totalWidth, 1e-4f);
        assertEquals(1f, marked.squeeze, 1e-5f);

        PlateRenderer.Layout wide = PlateRenderer.Layout.compute("WWWWWWWW");
        assertEquals(576f, wide.totalWidth, 1e-4f);
        assertEquals(443f / 576f, wide.squeeze, 1e-6f);
        assertEquals(61.5f, wide.originX, 1e-4f);
    }

    @Test public void starsAndEmbossedRimMatchPlateJsGeometryAndColors() {
        float[] tip = new float[2];
        float[] valley = new float[2];

        // Star 0 sits at top of the 13.5mm ring centered at (26, 33) -> (26, 19.5)
        PlateRenderer.starVertex(0, 0, tip);
        assertEquals(26f, tip[0], 1e-4f);
        assertEquals(19.5f - PlateRenderer.STAR_R_OUTER, tip[1], 1e-4f);

        PlateRenderer.starVertex(0, 1, valley);
        double distValley = Math.hypot(valley[0] - 26f, valley[1] - 19.5f);
        assertEquals(PlateRenderer.STAR_R_INNER, distValley, 1e-4);

        // Star 3 sits at 3 o'clock (39.5, 33)
        PlateRenderer.starVertex(3, 0, tip);
        assertEquals(39.5f, tip[0], 1e-4f);
        assertEquals(33f - PlateRenderer.STAR_R_OUTER, tip[1], 1e-4f);

        // 25 emboss/text passes: 8 shade (+0.9), 8 highlight (-0.7), 8 face (0), 1 black paint
        assertEquals(25, PlateRenderer.RIM_PASSES.length);
        for (int i = 0; i < 8; i++) {
            assertEquals(PlateRenderer.COLOR_RIM_SHADE, PlateRenderer.RIM_PASSES[i].color);
            assertEquals(PlateRenderer.COLOR_RIM_LIGHT, PlateRenderer.RIM_PASSES[8 + i].color);
            assertEquals(PlateRenderer.COLOR_RIM_FACE, PlateRenderer.RIM_PASSES[16 + i].color);
            assertEquals(0.9f, Math.hypot(PlateRenderer.RIM_PASSES[i].dx, PlateRenderer.RIM_PASSES[i].dy - 0.9f), 1e-4f);
            assertEquals(0.9f, Math.hypot(PlateRenderer.RIM_PASSES[8 + i].dx, PlateRenderer.RIM_PASSES[8 + i].dy + 0.7f), 1e-4f);
            assertEquals(0.9f, Math.hypot(PlateRenderer.RIM_PASSES[16 + i].dx, PlateRenderer.RIM_PASSES[16 + i].dy), 1e-4f);
        }
        PlateRenderer.RimPass textPass = PlateRenderer.RIM_PASSES[24];
        assertEquals(PlateRenderer.COLOR_TEXT, textPass.color);
        assertEquals(0f, textPass.dx, 0f);
        assertEquals(0f, textPass.dy, 0f);

        assertEquals(0xff0d0d0f, PlateRenderer.COLOR_SURROUND);
        assertEquals(0xffeceeee, PlateRenderer.COLOR_PLATE);
        assertEquals(0xff0a4fb4, PlateRenderer.COLOR_EU_BLUE);
        assertEquals(0xffffd21a, PlateRenderer.COLOR_STAR);

        // Safe against stub Canvas under unitTests.returnDefaultValues = true
        PlateRenderer.drawPlate(new Canvas(), "ABC 123");
    }
}
