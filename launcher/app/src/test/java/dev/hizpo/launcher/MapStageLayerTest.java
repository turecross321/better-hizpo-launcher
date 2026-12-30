package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MapStageLayerTest {
    private static final float EPS = 1e-5f;

    @Test
    public void icyFactorRampsFromFourDegreesToFreezing() {
        assertEquals(0f, MapStageLayer.icyFactor(Float.NaN), EPS);
        assertEquals(0f, MapStageLayer.icyFactor(20f), EPS);
        assertEquals(0f, MapStageLayer.icyFactor(4f), EPS);
        assertEquals(0.25f, MapStageLayer.icyFactor(3f), EPS);
        assertEquals(0.5f, MapStageLayer.icyFactor(2f), EPS);
        assertEquals(1f, MapStageLayer.icyFactor(0f), EPS);
        assertEquals(1f, MapStageLayer.icyFactor(-10f), EPS);
    }

    @Test
    public void icyFactorNeverDecreasesAsItGetsColder() {
        float last = 0f;
        for (float t = 8f; t >= -8f; t -= 0.25f) {
            float f = MapStageLayer.icyFactor(t);
            assertTrue(f >= last);
            assertTrue(f >= 0f && f <= 1f);
            last = f;
        }
    }

    /** A status frame (2E 01 len, 13 data bytes, checksum) as in docs/can-api.md, with the given temperature byte. */
    private static String frame(int tempByte) {
        int[] f = {0x2E, 0x01, 0x0D, 0x35, 0x01, 0x46, 0x03, 0x5E, 0xFF, 0xFF, 0x00, 0x49, tempByte, 0x40, 0x03, 0xFF};
        // data bytes are f[3..15]: index 9 of them is the temperature
        f[3 + 9] = tempByte;
        StringBuilder sb = new StringBuilder();
        int sum = 0;
        for (int i = 0; i < f.length; i++) sb.append(String.format("%02X", f[i]));
        for (int i = 1; i < f.length; i++) sum += f[i];
        sb.append(String.format("%02X", (sum & 0xFF) ^ 0xFF));
        return sb.toString();
    }

    @Test
    public void outsideTempMatchesHomeStateFrameFormula() {
        // docs/can-api.md: data byte 9 is the outside temperature in °C, signed (HomeState: d[9] > 127 ? d[9] - 256 : d[9])
        assertEquals(5f, MapStageLayer.outsideTempFromFrame(frame(5)), EPS);
        assertEquals(0f, MapStageLayer.outsideTempFromFrame(frame(0)), EPS);
        assertEquals(-3f, MapStageLayer.outsideTempFromFrame(frame(0xFD)), EPS);
        assertEquals(35f, MapStageLayer.outsideTempFromFrame(frame(35)), EPS);
        assertEquals(5f, MapStageLayer.outsideTempFromFrame(frame(5).toLowerCase()), EPS);
    }

    @Test
    public void outsideTempIgnoresOtherFrames() {
        assertTrue(Float.isNaN(MapStageLayer.outsideTempFromFrame(null)));
        assertTrue(Float.isNaN(MapStageLayer.outsideTempFromFrame("")));
        assertTrue(Float.isNaN(MapStageLayer.outsideTempFromFrame("2E01")));
        assertTrue(Float.isNaN(MapStageLayer.outsideTempFromFrame(frame(5).replaceFirst("^2E01", "2E02"))));
        assertTrue(Float.isNaN(MapStageLayer.outsideTempFromFrame("ZZ" + frame(5).substring(2))));
    }

    @Test
    public void approachHoldBridgesOneSecondGpsGlitchOnCurvedRoad() {
        // Wall 120 m ahead around a 70 deg curve (wall start ~ (80, 90), wall tangent heading 70 deg)
        NavMatcher.GuidanceWall wall = new NavMatcher.GuidanceWall(
                0.0, 0.0, 1.0,
                new float[]{80f, 90f, 99f, 97f, 118f, 104f},
                0.9f, "turn");
        assertTrue("wall 120 m ahead around 70-deg curve must hold",
                WallHold.holdsApproach(wall, 0.0, 0.0, 0f, 12f, 200L, 180f));
        // Once the car has passed well beyond the wall start (wall is behind the car at -100 m)
        assertTrue("wall behind the car must not hold",
                !WallHold.holdsApproach(wall, 80.0, 190.0, 0f, 12f, 200L, 180f));
    }

    @Test
    public void projectAlongRouteAdvancesMonotonicallyAroundHairpinAndRoundabout() {
        // 180-deg hairpin: North (0,0)->(0,50), U-bend (0,50)->(6,50), South (6,50)->(6,0)
        float[] xy = {0f, 0f, 0f, 50f, 6f, 50f, 6f, 0f};
        float[] cumS = {0f, 50f, 56f, 106f};
        float last = Float.NaN;
        for (float y = 5f; y <= 45f; y += 10f) {
            float s = MapStageLayer.projectAlongRoute(xy, cumS, 0.0, 0.0, 1.0, 1.0, y, last);
            assertTrue("entry leg must stay < 50 m even near return leg, got " + s, s < 50f);
            if (!Float.isNaN(last)) assertTrue(s >= last);
            last = s;
        }
        // Round the bend onto the return leg
        last = MapStageLayer.projectAlongRoute(xy, cumS, 0.0, 0.0, 1.0, 3.0, 50.0, last);
        assertTrue(last >= 50f && last <= 56f);
        for (float y = 45f; y >= 5f; y -= 10f) {
            float s = MapStageLayer.projectAlongRoute(xy, cumS, 0.0, 0.0, 1.0, 5.0, y, last);
            assertTrue("return leg must stay >= 56 m without jumping back to entry leg, got " + s, s >= 56f);
            assertTrue(s >= last);
            last = s;
        }
    }

    @Test
    public void structuralWallAtlasBandsAreDisjointFullVisibilityAndSeamless() {
        int size = MapStageLayer.CHEVRON_TEX_SIZE;
        assertEquals(256, size); // power of two for clean mipmaps

        // All structural UV bands sit strictly above 0.34 so nfs_wall.mat smoothstep(0.0, 0.34, up) == 1.0
        assertTrue(MapMesh.WALL_SIDE_V_TOP < MapMesh.WALL_SIDE_V_BOT);
        assertTrue(MapMesh.WALL_SIDE_V_BOT < MapMesh.WALL_FIN_V_TOP);
        assertTrue(MapMesh.WALL_FIN_V_TOP > 0.34f && MapMesh.WALL_FIN_V_TOP < MapMesh.WALL_FIN_V_BOT);
        assertTrue(MapMesh.WALL_FIN_V_BOT < MapMesh.WALL_TOP_CAP_V_LEFT);
        assertTrue(MapMesh.WALL_TOP_CAP_V_LEFT < MapMesh.WALL_TOP_CAP_V_RIGHT);
        assertTrue(MapMesh.WALL_TOP_CAP_V_RIGHT < MapMesh.WALL_APRON_V_LEFT);
        assertTrue(MapMesh.WALL_APRON_V_LEFT < MapMesh.WALL_APRON_V_RIGHT && MapMesh.WALL_APRON_V_RIGHT < 1.0f);

        // Zone B (cross-fins): never drops dark across u, brightens from top to foot
        int finTopRow = Math.round(MapMesh.WALL_FIN_V_TOP * size);
        int finBotRow = Math.round(MapMesh.WALL_FIN_V_BOT * size);
        for (int x = 0; x < size; x += 8) {
            int topArgb = MapStageLayer.wallStructuralBandArgb(x, finTopRow, size);
            int botArgb = MapStageLayer.wallStructuralBandArgb(x, finBotRow, size);
            int aTop = (topArgb >>> 24) & 0xFF;
            int aBot = (botArgb >>> 24) & 0xFF;
            assertTrue("fin top must stay translucent & visible, got " + aTop, aTop >= 50 && aTop <= 110);
            assertTrue("fin foot must be brighter than top: " + aBot + " vs " + aTop, aBot > aTop && aBot <= 165);
        }

        // Zone C (top crest rail): rich cobalt Day-contrast edges and bright cyan-white Night core spine
        int railEdgeRow = Math.round(MapMesh.WALL_TOP_CAP_V_LEFT * size);
        int railCenterRow = Math.round((MapMesh.WALL_TOP_CAP_V_LEFT + MapMesh.WALL_TOP_CAP_V_RIGHT) * 0.5f * size);
        int edgePx = MapStageLayer.wallStructuralBandArgb(165, railEdgeRow, size);
        int spinePx = MapStageLayer.wallStructuralBandArgb(165, railCenterRow, size);
        assertTrue("rail spine must be brighter than edge", ((spinePx >>> 24) & 0xFF) > ((edgePx >>> 24) & 0xFF));
        assertTrue("rail edge blue > red for Day contrast", (edgePx & 0xFF) > ((edgePx >>> 16) & 0xFF) + 150);
        assertTrue("rail spine must be bright cyan-white", ((spinePx >>> 16) & 0xFF) >= 120 && ((spinePx >>> 8) & 0xFF) >= 220);

        // Zone D (ground base apron): feathered to 0 alpha on outer rows, bright core in center, periodic across x=0/255
        int apronLeftPx = MapStageLayer.wallStructuralBandArgb(165, MapStageLayer.CHEVRON_APRON_START_Y, size);
        int apronRightPx = MapStageLayer.wallStructuralBandArgb(165, size - 1, size);
        int apronCoreRow = Math.round((MapMesh.WALL_APRON_V_LEFT + MapMesh.WALL_APRON_V_RIGHT) * 0.5f * size);
        int apronCorePx = MapStageLayer.wallStructuralBandArgb(165, apronCoreRow, size);
        assertEquals("apron outer left edge must feather to 0", 0, (apronLeftPx >>> 24) & 0xFF);
        assertEquals("apron outer right edge must feather to 0", 0, (apronRightPx >>> 24) & 0xFF);
        assertTrue("apron core must be bright", ((apronCorePx >>> 24) & 0xFF) >= 220);

        int wrap0 = MapStageLayer.wallStructuralBandArgb(0, railCenterRow, size);
        int wrapEnd = MapStageLayer.wallStructuralBandArgb(size - 1, railCenterRow, size);
        assertTrue("periodic horizontal wrap across tile seam",
                Math.abs(((wrap0 >>> 24) & 0xFF) - ((wrapEnd >>> 24) & 0xFF)) <= 2);
    }
}
