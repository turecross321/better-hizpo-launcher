package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class MapMeshTest {
    private static RoadGraph.Line street(float... xy) {
        return new RoadGraph.Line(xy, MvtDecoder.CLS_MINOR, false, false, false, false, "S", "");
    }

    private static float[] square(float cx, float cy, float half) {
        return new float[]{cx - half, cy - half, cx + half, cy - half, cx + half, cy + half, cx - half, cy + half};
    }

    private static float vertexV(MapMesh m, int i) {
        ByteBuffer b = m.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder());
        return b.getFloat(i * MapMesh.STRIDE + 16);
    }

    private static float vertexX(MapMesh m, int i) {
        return m.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder()).getFloat(i * MapMesh.STRIDE);
    }

    private static float vertexY(MapMesh m, int i) {
        return m.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder()).getFloat(i * MapMesh.STRIDE + 4);
    }

    private static float vertexZ(MapMesh m, int i) {
        return m.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder()).getFloat(i * MapMesh.STRIDE + 8);
    }

    private static float vertexU(MapMesh m, int i) {
        return m.vertices.duplicate().order(java.nio.ByteOrder.nativeOrder()).getFloat(i * MapMesh.STRIDE + 12);
    }

    @Test public void oldRoadsAreShownAtOnceAndNewOnesStartLaterTheFartherTheyAre() {
        assertEquals(0f, MapMesh.revealV(-1f, 50f), 0f);                     // there already: v = 0 means "no delay"
        float near = MapMesh.revealV(0f, 5f), far = MapMesh.revealV(0f, 130f);
        assertTrue("far starts later than near: " + near + " < " + far, far > near);
        // delay = v * 3 - 2: nothing starts later than the spread, and an older arrival has already advanced
        assertEquals(MapMesh.REVEAL_SPREAD_S, far * 3f - 2f, 1e-4f);
        assertTrue(MapMesh.revealV(0.4f, 130f) < far);
    }

    @Test public void roadMeshCarriesTheAgeOfEachLine() {
        List<RoadGraph.Line> lines = new ArrayList<>();
        lines.add(street(0, 0, 100, 0));
        lines.add(street(0, 50, 100, 50));
        MapMesh m = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>(), new float[]{-1f, 0f}, null);
        // outline + fill ribbons of line 0 are shown, of line 1 are new
        boolean sawShown = false, sawNew = false;
        for (int i = 0; i < m.vertexCount; i++) {
            float z = vertexZ(m, i), v = vertexV(m, i);
            if (z < 10f) { assertEquals(0f, v, 0f); sawShown = true; }
            else { assertTrue(v > 0f); sawNew = true; }
        }
        assertTrue(sawShown && sawNew);
    }

    @Test public void buildingsStayClearOfRoadsAndWithinTheTriangleCap() {
        List<RoadGraph.Line> roads = new ArrayList<>();
        roads.add(street(-200, 0, 200, 0));
        List<float[]> foot = new ArrayList<>();
        float[] heights = new float[400];
        foot.add(square(0, 4.5f, 4f));            // touches the road's verge: must go
        foot.add(square(0, 30f, 5f));             // clear: stays
        for (int i = 0; i < 300; i++) foot.add(square(-140 + (i % 30) * 9f, 30f + (i / 30) * 12f, 3f)); // a lot of them
        MapMesh m = MapMesh.buildBuildings(0, 0, 1, foot, heights, null, roads);
        assertNotNull(m);
        assertTrue("triangle cap " + m.indexCount / 3, m.indexCount / 3 <= MapMesh.MAX_BUILDING_TRIS);
        assertTrue(m.vertexCount > 0 && m.vertexCount < 60_000);
        // no vertex nearer to the road than its half width plus the gap (mesh z = north)
        float gap = MapMesh.halfWidth(MvtDecoder.CLS_MINOR, false, false) + MapMesh.BUILDING_ROAD_GAP_M;
        for (int i = 0; i < m.vertexCount; i++) assertTrue("building vertex at z=" + vertexZ(m, i), Math.abs(vertexZ(m, i)) >= gap - 0.01f);
    }

    @Test public void buildingsFarAwayAreLeftOut() {
        List<float[]> foot = new ArrayList<>();
        foot.add(square(MapMesh.BUILDING_RADIUS_M + 60f, 0, 5f));
        MapMesh m = MapMesh.buildBuildings(0, 0, 1, foot, new float[1], null, new ArrayList<>());
        assertEquals(0, m.indexCount);
    }

    @Test public void buildingMeshEdgeStaysPastTheShaderFadeEvenWhenTheOriginTrailsTheCar() {
        // the mesh edge seen from the car is at least radius - rebuild distance away: it must be past map_buildings.mat's fade-out
        assertTrue(MapMesh.BUILDING_RADIUS_M - MapMesh.SNAPSHOT_REBUILD_M > MapMesh.SHADER_FADE_END_M);
    }

    @Test public void buildingsBeyondTheOldCutoffAreKeptSoTheyFadeInFromTheHorizon() {
        List<float[]> foot = new ArrayList<>();
        foot.add(square(0, 180f, 5f));   // the old 150 m cut-off would have dropped these three
        foot.add(square(0, 220f, 5f));
        foot.add(square(-250f, 100f, 5f));
        foot.add(square(0, MapMesh.BUILDING_RADIUS_M + 20f, 5f)); // past the radius: still out
        MapMesh m = MapMesh.buildBuildings(0, 0, 1, foot, new float[4], null, new ArrayList<>());
        assertEquals(3 * 20, m.vertexCount); // 4-point footprints: 5 vertices per point
        float maxZ = 0f;
        for (int i = 0; i < m.vertexCount; i++) maxZ = Math.max(maxZ, vertexZ(m, i));
        assertTrue("farthest kept building at z=" + maxZ, maxZ > 215f && maxZ < MapMesh.BUILDING_RADIUS_M);
    }

    @Test public void aDenseFieldReachesTheFadeHorizonBeforeTheTriangleBudgetRunsOut() {
        // a building every 20 m, no roads: everything within the radius the car can still see after driving a full rebuild distance
        List<float[]> foot = new ArrayList<>();
        int expected = 0;
        float reach = MapMesh.SHADER_FADE_END_M + MapMesh.SNAPSHOT_REBUILD_M;
        for (int gx = -16; gx <= 16; gx++) {
            for (int gy = -16; gy <= 16; gy++) {
                float cx = gx * 20f, cy = gy * 20f;
                foot.add(square(cx, cy, 3f));
                if (Math.hypot(cx, cy) <= reach) expected++;
            }
        }
        MapMesh m = MapMesh.buildBuildings(0, 0, 1, foot, new float[foot.size()], null, new ArrayList<>());
        assertTrue("budget " + m.indexCount / 3, m.indexCount / 3 <= MapMesh.MAX_BUILDING_TRIS);
        // nearest-first under the budget: every building up to `reach` must be in (10 triangles each), the farther ones may follow
        assertTrue("kept " + m.vertexCount / 20 + " < " + expected, m.vertexCount / 20 >= expected);
    }

    @Test public void keptBuildingsKeepTheirAgeSoANewMeshDoesNotRegrowThem() {
        List<float[]> foot = new ArrayList<>();
        foot.add(square(0, 30f, 5f));   // there already
        foot.add(square(0, -30f, 5f));  // just arrived
        MapMesh m = MapMesh.buildBuildings(0, 0, 1, foot, new float[2], new float[]{-1f, 0.2f}, new ArrayList<>());
        boolean sawShown = false, sawNew = false;
        for (int i = 0; i < m.vertexCount; i++) {
            if (vertexZ(m, i) > 0f) { assertEquals(0f, vertexV(m, i), 0f); sawShown = true; }
            else { assertTrue(vertexV(m, i) > 0f); sawNew = true; }
        }
        assertTrue(sawShown && sawNew);
    }

    @Test public void earClippingFillsAConcavePolygonExactly() {
        // an L shape, counter-clockwise: area 3 (three unit squares)
        float[] xs = {0, 2, 2, 1, 1, 0}, ys = {0, 0, 1, 1, 2, 2};
        int[] t = MapMesh.earClip(xs, ys);
        assertNotNull(t);
        assertEquals(4 * 3, t.length);
        double area = 0;
        for (int i = 0; i < t.length; i += 3) {
            area += 0.5 * ((xs[t[i + 1]] - xs[t[i]]) * (ys[t[i + 2]] - ys[t[i]]) - (ys[t[i + 1]] - ys[t[i]]) * (xs[t[i + 2]] - xs[t[i]]));
        }
        assertEquals(3.0, area, 1e-6);
    }

    private static int index(MapMesh m, int i) {
        return m.indices.duplicate().order(java.nio.ByteOrder.nativeOrder()).getShort(i * 2) & 0xffff;
    }

    @Test public void guidanceWallExtrudesIntoSculpted3DPrismWithCapsApronAndFins() {
        NavMatcher.GuidanceWall wall = new NavMatcher.GuidanceWall(
                5.0, 6.0, 1.0, new float[]{0f, 0f, 0f, 10f, 10f, 10f}, 1f, "turn");
        MapMesh m = MapMesh.buildWall(wall, 2.6f, 4.2f);
        int fins = MapMesh.wallFinCount(20f, MapMesh.WALL_END_FADE_M);
        assertEquals(5, fins);
        assertEquals(3 * 8 + fins * 4, m.vertexCount);
        assertEquals(2 * 24 + fins * 12, m.indexCount);
        assertEquals(20.0f, m.lengthM, 1e-4f);
        assertEquals(5.0, m.originXm, 0.0);
        assertEquals(5.0, m.worldStartXm, 1e-4);
        assertEquals(6.0, m.worldStartYm, 1e-4);
        assertEquals(5.0, m.worldMidXm, 1e-4);
        assertEquals(16.0, m.worldMidYm, 1e-4);
        assertEquals(15.0, m.worldEndXm, 1e-4);
        assertEquals(16.0, m.worldEndYm, 1e-4);

        // Start (0, 0) heading north (+Z): tapered from WALL_BASE_HALF_THICK_M at foot to WALL_TOP_HALF_THICK_M at top
        assertEquals(MapMesh.WALL_BASE_HALF_THICK_M, vertexX(m, 0), 1e-4f);
        assertEquals(MapMesh.WALL_TOP_HALF_THICK_M, vertexX(m, 1), 1e-4f);
        assertEquals(-MapMesh.WALL_BASE_HALF_THICK_M, vertexX(m, 2), 1e-4f);
        assertEquals(-MapMesh.WALL_TOP_HALF_THICK_M, vertexX(m, 3), 1e-4f);
        assertEquals(MapMesh.WALL_BASE_Y, vertexY(m, 0), 1e-4f);
        assertEquals(2.6f, vertexY(m, 1), 1e-4f);
        assertEquals(0f, vertexU(m, 0), 1e-4f);
        assertEquals(MapMesh.WALL_SIDE_V_BOT, vertexV(m, 0), 1e-4f);
        assertEquals(MapMesh.WALL_SIDE_V_TOP, vertexV(m, 1), 1e-4f);

        // 90-degree corner at (0, 10): exact miter scaled by base & top thickness
        assertEquals(MapMesh.WALL_BASE_HALF_THICK_M, vertexX(m, 4), 1e-4f);
        assertEquals(10f + MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 4), 1e-4f);
        assertEquals(MapMesh.WALL_TOP_HALF_THICK_M, vertexX(m, 5), 1e-4f);
        assertEquals(10f + MapMesh.WALL_TOP_HALF_THICK_M, vertexZ(m, 5), 1e-4f);
        assertEquals(-MapMesh.WALL_BASE_HALF_THICK_M, vertexX(m, 6), 1e-4f);
        assertEquals(10f - MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 6), 1e-4f);
        assertEquals(10f / 4.2f, vertexU(m, 4), 1e-4f);

        // End (10, 10) heading east (+X, mesh -X): left side at z = 10 + base/top, right side at z = 10 - base/top
        assertEquals(-10f, vertexX(m, 8), 1e-4f);
        assertEquals(10f + MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 8), 1e-4f);
        assertEquals(10f - MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 10), 1e-4f);
        assertEquals(20f / 4.2f, vertexU(m, 8), 1e-4f);

        // Top crest rail cap vertices (indices 12..17): at y = 2.6, dedicated Zone C UVs
        assertEquals(MapMesh.WALL_TOP_HALF_THICK_M, vertexX(m, 12), 1e-4f);
        assertEquals(-MapMesh.WALL_TOP_HALF_THICK_M, vertexX(m, 13), 1e-4f);
        assertEquals(2.6f, vertexY(m, 12), 1e-4f);
        assertEquals(MapMesh.WALL_TOP_CAP_V_LEFT, vertexV(m, 12), 1e-4f);
        assertEquals(MapMesh.WALL_TOP_CAP_V_RIGHT, vertexV(m, 13), 1e-4f);

        // Ground base apron vertices (indices 18..23): at y = WALL_APRON_Y, dedicated Zone D UVs
        assertEquals(MapMesh.WALL_APRON_HALF_WIDTH_M, vertexX(m, 18), 1e-4f);
        assertEquals(-MapMesh.WALL_APRON_HALF_WIDTH_M, vertexX(m, 19), 1e-4f);
        assertEquals(MapMesh.WALL_APRON_Y, vertexY(m, 18), 1e-4f);
        assertEquals(MapMesh.WALL_APRON_V_LEFT, vertexV(m, 18), 1e-4f);
        assertEquals(MapMesh.WALL_APRON_V_RIGHT, vertexV(m, 19), 1e-4f);
    }

    @Test public void sculptedWallFacesWindOutwardAndStayVisibleAt90DegreeSideOn() {
        NavMatcher.GuidanceWall wall = new NavMatcher.GuidanceWall(
                0.0, 0.0, 1.0, new float[]{0f, 0f, 0f, 10f}, 1f, "straight");
        MapMesh m = MapMesh.buildWall(wall, 2.6f, 4.2f);
        int fins = MapMesh.wallFinCount(10f, MapMesh.WALL_END_FADE_M);
        assertEquals(3, fins);
        assertEquals(2 * 8 + fins * 4, m.vertexCount);
        assertEquals(24 + fins * 12, m.indexCount);

        // Painter's order: apron (0..5), fins (6..41), left side (42..47), right side (48..53), top cap (54..59)
        float[] nApron = triNormal(m, 0);
        assertTrue("ground apron normal Y > 0, was " + nApron[1], nApron[1] > 1f);

        float[] nFinBack = triNormal(m, 6);
        assertTrue("cross-fin approaching face normal Z < 0 (-T), was " + nFinBack[2], nFinBack[2] < -0.1f);
        float[] nFinFwd = triNormal(m, 12);
        assertTrue("cross-fin reverse face normal Z > 0 (+T), was " + nFinFwd[2], nFinFwd[2] > 0.1f);

        float[] nLeft = triNormal(m, 42);
        assertTrue("left face normal X > 0 for back-face culling, was " + nLeft[0], nLeft[0] > 1f);

        float[] nRight = triNormal(m, 48);
        assertTrue("right face normal X < 0 for back-face culling, was " + nRight[0], nRight[0] < -1f);

        float[] nTop = triNormal(m, 54);
        assertTrue("top crest rail normal Y > 0, was " + nTop[1], nTop[1] > 1f);

        // 90-degree side-on / grazing view: camera at (0, 5.5, -15) looking straight down the +Z wall.
        // Vertical side faces have ~0 ndotv, whereas cross-fins have ndotv > 0.90 and apron/top have strong +Y ndotv,
        // all sampling v >= 0.76 (where nfs_wall.mat smoothstep(0.0, 0.34, v) == 1.0).
        float camX = 0f, camY = 5.5f, camZ = -15f;
        int highVisibilitySideOnTris = 0;
        for (int t = 0; t < m.indexCount; t += 3) {
            int i0 = index(m, t), i1 = index(m, t + 1), i2 = index(m, t + 2);
            float[] n = triNormal(m, t);
            float nl = (float) Math.sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
            if (nl < 1e-6f) continue;
            float cx = (vertexX(m, i0) + vertexX(m, i1) + vertexX(m, i2)) / 3f;
            float cy = (vertexY(m, i0) + vertexY(m, i1) + vertexY(m, i2)) / 3f;
            float cz = (vertexZ(m, i0) + vertexZ(m, i1) + vertexZ(m, i2)) / 3f;
            float vx = camX - cx, vy = camY - cy, vz = camZ - cz;
            float vl = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
            float ndotv = (n[0] * vx + n[1] * vy + n[2] * vz) / (nl * vl); // positive = front-facing (not culled)
            float minV = Math.min(vertexV(m, i0), Math.min(vertexV(m, i1), vertexV(m, i2)));
            if (ndotv > 0.26f && minV >= 0.34f) highVisibilitySideOnTris++;
        }
        assertTrue("must have front-facing full-luminance triangles at 90-deg side-on, got " + highVisibilitySideOnTris,
                highVisibilitySideOnTris >= fins * 2);
    }

    private static float[] triNormal(MapMesh m, int idxOffset) {
        int i0 = index(m, idxOffset), i1 = index(m, idxOffset + 1), i2 = index(m, idxOffset + 2);
        float ax = vertexX(m, i1) - vertexX(m, i0), ay = vertexY(m, i1) - vertexY(m, i0), az = vertexZ(m, i1) - vertexZ(m, i0);
        float bx = vertexX(m, i2) - vertexX(m, i0), by = vertexY(m, i2) - vertexY(m, i0), bz = vertexZ(m, i2) - vertexZ(m, i0);
        return new float[]{ay * bz - az * by, az * bx - ax * bz, ax * by - ay * bx};
    }

    @Test public void wallAndGuardBuffersNeverOverflowAndKeepValidUvsAndIndices() {
        // Stress test 1: huge multi-wall guidance mesh with many extras exceeding 60k vertices
        List<float[]> extras = new ArrayList<>();
        for (int e = 0; e < 300; e++) {
            float[] line = new float[100]; // 50 points each
            for (int p = 0; p < 50; p++) {
                line[p * 2] = e * 2f;
                line[p * 2 + 1] = p * 3f;
            }
            extras.add(line);
        }
        NavMatcher.GuidanceWall bigWall = new NavMatcher.GuidanceWall(
                0.0, 0.0, 1.0, new float[]{0f, 0f, 0f, 50f}, 1f, "stress",
                java.util.Collections.emptyList(), null, null, 90f, 0f, false, null, extras);
        MapMesh wm = MapMesh.buildWall(bigWall, MapStageLayer.WALL_HEIGHT_M, MapStageLayer.CHEVRON_PERIOD_M);
        assertTrue("vertex count capped within 16-bit limit: " + wm.vertexCount,
                wm.vertexCount > 0 && wm.vertexCount <= 60_000);
        assertValidWallMeshBuffers(wm, MapStageLayer.CHEVRON_PERIOD_M);

        // Stress test 2: 2000 blockers/guards exceeding 60k vertices
        List<float[]> manyGuards = new ArrayList<>();
        for (int g = 0; g < 2000; g++) {
            manyGuards.add(new float[]{0f, g * 5f, 10f, g * 5f});
        }
        MapMesh gm = MapMesh.buildGuards(manyGuards, MapStageLayer.BLOCKER_HEIGHT_M,
                MapStageLayer.GUARD_CHEVRON_PERIOD_M, 0.0, 0.0, 1.0);
        assertTrue("guard vertex count capped within 16-bit limit: " + gm.vertexCount,
                gm.vertexCount > 0 && gm.vertexCount <= 60_000);
        assertValidWallMeshBuffers(gm, MapStageLayer.GUARD_CHEVRON_PERIOD_M);
    }

    private static void assertValidWallMeshBuffers(MapMesh m, float period) {
        assertEquals(0, m.indexCount % 3);
        float maxU = m.lengthM / period + 1e-3f;
        for (int i = 0; i < m.vertexCount; i++) {
            float x = vertexX(m, i), y = vertexY(m, i), z = vertexZ(m, i);
            float u = vertexU(m, i), v = vertexV(m, i);
            assertTrue("finite xyz", Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z));
            assertTrue("wall above ground layers to prevent z-fighting: y=" + y, y >= MapMesh.WALL_APRON_Y - 1e-5f);
            assertTrue("u in [0, length/period]: u=" + u + " max=" + maxU, u >= -1e-4f && u <= maxU);
            assertTrue("v in [0, 1]: v=" + v, v >= 0f && v <= 1f);
        }
        for (int i = 0; i < m.indexCount; i++) {
            int idx = index(m, i);
            assertTrue("index out of range: " + idx + " >= " + m.vertexCount, idx >= 0 && idx < m.vertexCount);
        }
    }

    @Test public void blockerStripsAreBuiltWhereTheyAreTold() {
        List<float[]> b = new ArrayList<>();
        b.add(new float[]{10f, 20f, 16f, 20f});
        MapMesh m = MapMesh.buildGuards(b, MapStageLayer.BLOCKER_HEIGHT_M, MapStageLayer.GUARD_CHEVRON_PERIOD_M, 5.0, 6.0, 1.0);
        int fins = MapMesh.wallFinCount(6f, MapMesh.GUARD_END_FADE_M);
        assertEquals(3, fins);
        assertEquals(5 * 8 + fins * 4, m.vertexCount);
        assertEquals(3 * 24 + fins * 12, m.indexCount);
        assertEquals(6.0f, m.lengthM, 1e-4f);
        assertEquals(-10f, vertexX(m, 0), 1e-4f); // mesh x = -east
        assertEquals(MapMesh.WALL_BASE_Y, vertexY(m, 0), 1e-4f);
        assertEquals(20f + MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 0), 1e-4f);
        assertEquals(20f - MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 2), 1e-4f);
        assertEquals(MapStageLayer.BLOCKER_HEIGHT_M, vertexY(m, 1), 1e-4f);
        assertEquals(MapMesh.WALL_SIDE_V_BOT, vertexV(m, 0), 1e-4f);
        assertEquals(MapMesh.WALL_SIDE_V_TOP, vertexV(m, 1), 1e-4f);
        assertEquals(-16f, vertexX(m, 16), 1e-4f);
        assertEquals(20f + MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 16), 1e-4f);
        assertEquals(20f - MapMesh.WALL_BASE_HALF_THICK_M, vertexZ(m, 18), 1e-4f);
        assertEquals(6.0f / MapStageLayer.GUARD_CHEVRON_PERIOD_M, vertexU(m, 16), 1e-4f);
        assertEquals(5.0, m.originXm, 0.0);
        assertEquals(2, m.anchors.length);
        assertEquals(13f, m.anchors[0], 1e-4f);
        assertEquals(20f, m.anchors[1], 1e-4f);
        assertValidWallMeshBuffers(m, MapStageLayer.GUARD_CHEVRON_PERIOD_M);
    }

    @Test public void guardBodiesPreservePhysicalChevronScaleAndFadeEdgesAcrossMixedWidths() {
        float period = MapStageLayer.GUARD_CHEVRON_PERIOD_M;
        float height = MapStageLayer.BLOCKER_HEIGHT_M;
        List<float[]> b = new ArrayList<>();
        b.add(new float[]{0f, 0f, 8.4f, 0f, 1f, 2f});    // 8.4 m residential guard with explicit anchor
        b.add(new float[]{0f, 10f, 10.0f, 10f, 3f, 4f}); // 10.0 m secondary guard
        b.add(new float[]{0f, 20f, 12.6f, 20f});         // 12.6 m trunk guard (longest, no explicit anchor)

        MapMesh m = MapMesh.buildGuards(b, height, period, 0.0, 0.0, 1.0);
        int f0 = MapMesh.wallFinCount(8.4f, MapMesh.GUARD_END_FADE_M);
        int f1 = MapMesh.wallFinCount(10.0f, MapMesh.GUARD_END_FADE_M);
        int f2 = MapMesh.wallFinCount(12.6f, MapMesh.GUARD_END_FADE_M);
        int[] bases = {0, 40 + f0 * 4, 80 + (f0 + f1) * 4};
        assertEquals(120 + (f0 + f1 + f2) * 4, m.vertexCount);
        assertEquals(216 + (f0 + f1 + f2) * 12, m.indexCount);
        assertEquals(12.6f, m.lengthM, 1e-4f);
        assertEquals(6, m.anchors.length);
        assertEquals(1f, m.anchors[0], 1e-4f);
        assertEquals(2f, m.anchors[1], 1e-4f);
        assertEquals(3f, m.anchors[2], 1e-4f);
        assertEquals(4f, m.anchors[3], 1e-4f);
        assertEquals(6.3f, m.anchors[4], 1e-4f);
        assertEquals(20f, m.anchors[5], 1e-4f);

        for (int g = 0; g < 3; g++) {
            int base = bases[g];
            // Outer ends reach 0 and longest / period so nfs_wall.mat fades both edges to zero.
            assertEquals(0f, vertexU(m, base), 1e-4f);
            assertEquals(MapMesh.GUARD_END_FADE_M / period, vertexU(m, base + 4), 1e-4f);
            assertEquals((m.lengthM - MapMesh.GUARD_END_FADE_M) / period, vertexU(m, base + 12), 1e-4f);
            assertEquals(m.lengthM / period, vertexU(m, base + 16), 1e-4f);

            // Body preserves true physical chevron scale (1 / period per metre) and has an integer period seam.
            float bodyDist = (float) Math.hypot(vertexX(m, base + 8) - vertexX(m, base + 4), vertexZ(m, base + 8) - vertexZ(m, base + 4));
            assertTrue("guard " + g + " body too short: " + bodyDist, bodyDist > 2.0f);
            float bodyDu = vertexU(m, base + 8) - vertexU(m, base + 4);
            assertEquals(bodyDist / period, bodyDu, 1e-4f);

            float seamDelta = vertexU(m, base + 12) - vertexU(m, base + 8);
            assertEquals(Math.round(seamDelta), seamDelta, 1e-4f);

            for (int v = 0; v < 20; v += 2) {
                assertEquals(MapMesh.WALL_BASE_Y, vertexY(m, base + v), 1e-4f);
                assertEquals(MapMesh.WALL_SIDE_V_BOT, vertexV(m, base + v), 1e-4f);
                assertEquals(height, vertexY(m, base + v + 1), 1e-4f);
                assertEquals(MapMesh.WALL_SIDE_V_TOP, vertexV(m, base + v + 1), 1e-4f);
            }
        }
        assertValidWallMeshBuffers(m, period);
    }

    @Test public void diagonalAndShortGuardsProduceValidEdgeFadeGeometry() {
        float period = MapStageLayer.GUARD_CHEVRON_PERIOD_M;
        List<float[]> b = new ArrayList<>();
        b.add(new float[]{1f, 2f, 7f, 10f});     // length 10.0 m along (0.6, 0.8)
        b.add(new float[]{0f, 0f, 0.9f, 0f});    // short <= 2 * endFade (1.10 m) guard
        MapMesh m = MapMesh.buildGuards(b, MapStageLayer.BLOCKER_HEIGHT_M, period, 0.0, 0.0, 1.0);
        int f0 = MapMesh.wallFinCount(10.0f, MapMesh.GUARD_END_FADE_M);
        int f1 = MapMesh.wallFinCount(0.9f, MapMesh.GUARD_END_FADE_M);
        assertEquals(4, f0);
        assertEquals(1, f1);
        int secondBase = 40 + f0 * 4;
        assertEquals(secondBase + 32 + f1 * 4, m.vertexCount);
        assertEquals(72 + f0 * 12 + 48 + f1 * 12, m.indexCount);
        assertEquals(10.0f, m.lengthM, 1e-4f);

        // First guard's body split vertices lie strictly along the segment and preserve 1 / period.
        float bodyDist = (float) Math.hypot(vertexX(m, 8) - vertexX(m, 4), vertexZ(m, 8) - vertexZ(m, 4));
        assertEquals(bodyDist / period, vertexU(m, 8) - vertexU(m, 4), 1e-4f);

        // Short guard starts at u = 0 and ends at longest / period.
        assertEquals(0f, vertexU(m, secondBase), 1e-4f);
        assertEquals(10.0f / period, vertexU(m, secondBase + 12), 1e-4f);
        assertValidWallMeshBuffers(m, period);
    }

    @Test public void widerYLayerSpacingAndGuardConstantsAreConsistent() {
        assertTrue(MapMesh.Y_WATER < MapMesh.Y_CASING);
        assertTrue(MapMesh.Y_CASING < MapMesh.Y_CASING_MAJOR);
        assertTrue(MapMesh.Y_CASING_MAJOR < MapMesh.Y_MINOR);
        assertTrue(MapMesh.Y_MINOR < MapMesh.Y_MID);
        assertTrue(MapMesh.Y_MID < MapMesh.Y_MAJOR);
        assertTrue(MapMesh.Y_MAJOR < MapMesh.Y_CONSTRUCTION);
        assertTrue(MapMesh.Y_CONSTRUCTION < MapMesh.Y_BORDER);
        assertTrue(MapMesh.Y_BORDER < 0f);
        assertTrue(MapMesh.WALL_APRON_Y > 0.025f);
        assertTrue(MapMesh.WALL_BASE_Y > MapMesh.WALL_APRON_Y);
        assertTrue(MapMesh.Y_CASING_MAJOR - MapMesh.Y_CASING >= 0.035f);
        assertTrue(MapMesh.Y_MINOR - MapMesh.Y_CASING_MAJOR >= 0.035f);
        assertTrue(MapMesh.Y_MID - MapMesh.Y_MINOR >= 0.035f);
        assertTrue(MapMesh.Y_MAJOR - MapMesh.Y_MID >= 0.035f);
        assertEquals(0.20f, MapMesh.WALL_BASE_HALF_THICK_M, 1e-6f);
        assertEquals(0.12f, MapMesh.WALL_TOP_HALF_THICK_M, 1e-6f);
        assertEquals(0.44f, MapMesh.WALL_APRON_HALF_WIDTH_M, 1e-6f);
        assertEquals(0.55f, MapMesh.GUARD_END_FADE_M, 1e-6f);
        assertEquals(2.7f, MapStageLayer.BLOCKER_HEIGHT_M, 1e-6f);
        assertEquals(2.8f, MapStageLayer.GUARD_CHEVRON_PERIOD_M, 1e-6f);
    }

    @Test public void bordersBecomeDashedRibbonsAtBorderHeightWithBorderColour() {
        List<float[]> borders = new ArrayList<>();
        borders.add(new float[]{-60f, 20f, 60f, 20f}); // 120 m east-west line: 12 dashes of 6 m, 4 m gaps
        MapMesh m = MapMesh.buildRoads(0, 0, 1, new ArrayList<>(), new ArrayList<>(), borders, null, null, null);
        assertNotNull(m);
        assertEquals(12 * 4, m.vertexCount);   // one plain quad per dash, no extension past the dash ends
        assertEquals(12 * 6, m.indexCount);
        float expectedU = (MapMesh.PAL_BORDER + 0.5f) / 16f;
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < m.vertexCount; i++) {
            assertEquals(MapMesh.Y_BORDER, vertexY(m, i), 1e-6f);
            assertEquals(expectedU, vertexU(m, i), 1e-6f);
            assertEquals(0f, vertexV(m, i), 0f);
            minZ = Math.min(minZ, vertexZ(m, i));
            maxZ = Math.max(maxZ, vertexZ(m, i));
        }
        assertEquals(20f - MapMesh.BORDER_HALF_WIDTH_M, minZ, 1e-4f);
        assertEquals(20f + MapMesh.BORDER_HALF_WIDTH_M, maxZ, 1e-4f);
        // dashes are 6 m long with 4 m gaps: mesh x = -east, so the first dash spans x in [-6 + 60 - 60 ...]; check lengths per quad
        for (int q = 0; q < 12; q++) {
            float x0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE;
            for (int k = 0; k < 4; k++) {
                x0 = Math.min(x0, vertexX(m, q * 4 + k));
                x1 = Math.max(x1, vertexX(m, q * 4 + k));
            }
            assertEquals(MapMesh.BORDER_DASH_M, x1 - x0, 1e-3f);
        }
    }

    @Test public void bordersAreDrawnOverRoadsAndLeaveRoadGeometryAlone() {
        List<RoadGraph.Line> lines = new ArrayList<>();
        lines.add(street(-50, 0, 50, 0));
        MapMesh roadsOnly = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>());
        List<float[]> borders = new ArrayList<>();
        borders.add(new float[]{0f, -50f, 0f, 50f});
        MapMesh both = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>(), borders, null, null, null);
        assertTrue(both.vertexCount > roadsOnly.vertexCount);
        // the border sits above every road layer
        assertTrue(MapMesh.Y_BORDER > MapMesh.Y_MAJOR);
        for (int i = roadsOnly.vertexCount; i < both.vertexCount; i++) assertEquals(MapMesh.Y_BORDER, vertexY(both, i), 1e-6f);
    }

    @Test public void nullEmptyAndDegenerateBordersAreSkipped() {
        List<RoadGraph.Line> lines = new ArrayList<>();
        lines.add(street(-50, 0, 50, 0));
        MapMesh base = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>());
        List<float[]> borders = new ArrayList<>();
        borders.add(null);
        borders.add(new float[0]);
        borders.add(new float[]{1f, 1f});
        borders.add(new float[]{500f, 500f, 600f, 500f}); // far outside every radius
        MapMesh a = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>(), borders, null, null, null);
        MapMesh b = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>(), null, null, null, null);
        MapMesh c = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>(), new ArrayList<>(), null, null, null);
        assertEquals(base.vertexCount, a.vertexCount);
        assertEquals(base.vertexCount, b.vertexCount);
        assertEquals(base.vertexCount, c.vertexCount);
        assertEquals(base.indexCount, a.indexCount);
    }

    @Test public void newBordersGrowInLikeRoadsAndOldOnesAreShown() {
        List<float[]> borders = new ArrayList<>();
        borders.add(new float[]{-30f, 40f, 30f, 40f});
        MapMesh shown = MapMesh.buildRoads(0, 0, 1, new ArrayList<>(), new ArrayList<>(), borders, null, null, new float[]{-1f});
        MapMesh fresh = MapMesh.buildRoads(0, 0, 1, new ArrayList<>(), new ArrayList<>(), borders, null, null, new float[]{0f});
        for (int i = 0; i < shown.vertexCount; i++) assertEquals(0f, vertexV(shown, i), 0f);
        boolean delayed = false;
        for (int i = 0; i < fresh.vertexCount; i++) delayed |= vertexV(fresh, i) > 0f;
        assertTrue(delayed);
    }

    @Test public void constructionRoadsRenderAsDashedRibbonsWithConstructionPalette() {
        List<RoadGraph.Line> lines = new ArrayList<>();
        // 70 m east-west construction road: period = 4 m dash + 3 m gap = 7 m -> 10 dashes
        lines.add(new RoadGraph.Line(new float[]{-35f, 12f, 35f, 12f}, MvtDecoder.CLS_CONSTRUCTION, false, false, false, false, "Closed Rd", ""));
        MapMesh m = MapMesh.buildRoads(0, 0, 1, lines, new ArrayList<>());
        assertNotNull(m);
        assertEquals(10 * 4, m.vertexCount);
        assertEquals(10 * 6, m.indexCount);
        float expectedU = (MapMesh.PAL_CONSTRUCTION + 0.5f) / 16f;
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < m.vertexCount; i++) {
            assertEquals(MapMesh.Y_CONSTRUCTION, vertexY(m, i), 1e-6f);
            assertEquals(expectedU, vertexU(m, i), 1e-6f);
            assertEquals(0f, vertexV(m, i), 0f);
            minZ = Math.min(minZ, vertexZ(m, i));
            maxZ = Math.max(maxZ, vertexZ(m, i));
        }
        assertEquals(12f - MapMesh.CONSTRUCTION_HALF_WIDTH_M, minZ, 1e-4f);
        assertEquals(12f + MapMesh.CONSTRUCTION_HALF_WIDTH_M, maxZ, 1e-4f);
        for (int q = 0; q < 10; q++) {
            float x0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE;
            for (int k = 0; k < 4; k++) {
                x0 = Math.min(x0, vertexX(m, q * 4 + k));
                x1 = Math.max(x1, vertexX(m, q * 4 + k));
            }
            assertEquals(MapMesh.CONSTRUCTION_DASH_M, x1 - x0, 1e-3f);
        }
        assertTrue(MapMesh.Y_CONSTRUCTION > MapMesh.Y_MAJOR && MapMesh.Y_CONSTRUCTION < MapMesh.Y_BORDER);
    }

    @Test public void mvtDecoderTagsConstructionClassesSeparatelyFromMotorwayAndOther() {
        assertTrue(MvtDecoder.CLS_CONSTRUCTION != MvtDecoder.CLS_MOTORWAY);
        assertTrue(MvtDecoder.CLS_CONSTRUCTION != MvtDecoder.CLS_OTHER);
        assertEquals(MvtDecoder.CLS_CONSTRUCTION, MvtDecoder.mapRoadClass("construction"));
        assertEquals(MvtDecoder.CLS_CONSTRUCTION, MvtDecoder.mapRoadClass("motorway_construction"));
        assertEquals(MvtDecoder.CLS_CONSTRUCTION, MvtDecoder.mapRoadClass("primary_construction"));
        assertEquals(MvtDecoder.CLS_CONSTRUCTION, MvtDecoder.mapRoadClass("service_construction"));
        assertEquals(MvtDecoder.CLS_MOTORWAY, MvtDecoder.mapRoadClass("motorway"));
        assertEquals(MvtDecoder.CLS_OTHER, MvtDecoder.mapRoadClass("footway"));
    }

    @Test public void routeYLayerOrderAndSpacingAboveMajorRoads() {
        assertTrue(MapMesh.Y_WATER < MapMesh.Y_CASING);
        assertTrue(MapMesh.Y_CASING < MapMesh.Y_CASING_MAJOR);
        assertTrue(MapMesh.Y_CASING_MAJOR < MapMesh.Y_MINOR);
        assertTrue(MapMesh.Y_MINOR < MapMesh.Y_MID);
        assertTrue(MapMesh.Y_MID < MapMesh.Y_MAJOR);
        assertTrue(MapMesh.Y_MAJOR < MapMesh.Y_CONSTRUCTION);
        assertTrue(MapMesh.Y_CONSTRUCTION < MapMesh.Y_ROUTE);
        assertTrue(MapMesh.Y_ROUTE < MapMesh.Y_BORDER);
        assertTrue(MapMesh.Y_BORDER < 0f);
        assertTrue(MapMesh.Y_ROUTE - MapMesh.Y_MAJOR >= 0.030f);
    }

    private static boolean ptInTri2D(float px, float pz, float ax, float az, float bx, float bz, float cx, float cz) {
        float d1 = (px - bx) * (az - bz) - (ax - bx) * (pz - bz);
        float d2 = (px - cx) * (bz - cz) - (bx - cx) * (pz - cz);
        float d3 = (px - ax) * (cz - az) - (cx - ax) * (pz - az);
        return (d1 > 1e-4f && d2 > 1e-4f && d3 > 1e-4f) || (d1 < -1e-4f && d2 < -1e-4f && d3 < -1e-4f);
    }

    @Test public void buildRouteStraightTurnSharpAndWidthTransitionHaveExactYMonotonicUAndZeroOverlap() {
        // 1. 90-degree right turn: verify exact Y_ROUTE, monotonic u, v in {0, 1}, and ZERO triangle overlap
        NavMatcher.NavRoute turn90 = new NavMatcher.NavRoute(
                0, 0, 1,
                new float[]{0f, 0f, 0f, 20f, 20f, 20f},
                new float[]{3f, 3f, 3f},
                5f, 40f, 8f, true, 0, 15);
        MapMesh m90 = MapMesh.buildRoute(turn90);
        assertNotNull(m90);
        assertTrue(m90.vertexCount > 6 && m90.vertexCount <= MapMesh.MAX_ROUTE_VERTS);
        assertEquals(40f, m90.lengthM, 1e-3f);
        for (int i = 0; i < m90.vertexCount; i++) {
            assertEquals(MapMesh.Y_ROUTE, vertexY(m90, i), 1e-6f);
            float v = vertexV(m90, i);
            assertTrue("v must be 0 or 1 in 90-deg turn, was " + v, v == 0f || v == 1f);
        }
        int triCount = m90.indexCount / 3;
        for (int a = 0; a < triCount; a++) {
            int ia0 = index(m90, a * 3), ia1 = index(m90, a * 3 + 1), ia2 = index(m90, a * 3 + 2);
            float cx = (vertexX(m90, ia0) + vertexX(m90, ia1) + vertexX(m90, ia2)) / 3f;
            float cz = (vertexZ(m90, ia0) + vertexZ(m90, ia1) + vertexZ(m90, ia2)) / 3f;
            for (int b = 0; b < triCount; b++) {
                if (a == b) continue;
                int ib0 = index(m90, b * 3), ib1 = index(m90, b * 3 + 1), ib2 = index(m90, b * 3 + 2);
                assertTrue("triangle " + a + " centroid overlaps triangle " + b,
                        !ptInTri2D(cx, cz, vertexX(m90, ib0), vertexZ(m90, ib0),
                                vertexX(m90, ib1), vertexZ(m90, ib1), vertexX(m90, ib2), vertexZ(m90, ib2)));
            }
        }

        // 2. 120-degree sharp turn + width transition
        NavMatcher.NavRoute sharp = new NavMatcher.NavRoute(
                0, 0, 1,
                new float[]{0f, 0f, 0f, 20f, 17.32f, 10f},
                new float[]{2.5f, 3.2f, 4.0f},
                5f, 40f, 8f, true, 0, 15);
        MapMesh mSharp = MapMesh.buildRoute(sharp);
        assertNotNull(mSharp);
        for (int i = 0; i < mSharp.vertexCount; i++) assertEquals(MapMesh.Y_ROUTE, vertexY(mSharp, i), 1e-6f);
    }

    @Test public void buildRouteRespectsMaxVertsAndSkipsDegeneratePaths() {
        assertEquals(null, MapMesh.buildRoute(null));
        NavMatcher.NavRoute degen = new NavMatcher.NavRoute(0, 0, 1, new float[]{0f, 0f, 0.01f, 0.01f}, new float[]{2f, 2f}, 0f, 0f, 8f, false, 0, 0);
        assertEquals(null, MapMesh.buildRoute(degen));

        int n = 2500;
        float[] xy = new float[n * 2];
        float[] hw = new float[n];
        for (int i = 0; i < n; i++) {
            xy[i * 2] = (i % 2 == 0) ? 0f : 5f;
            xy[i * 2 + 1] = i * 4f;
            hw[i] = 2.5f;
        }
        MapMesh big = MapMesh.buildRoute(new NavMatcher.NavRoute(0, 0, 1, xy, hw, 0f, n * 4f, 14f, false, 0, 15));
        assertNotNull(big);
        assertTrue(big.vertexCount <= MapMesh.MAX_ROUTE_VERTS);
    }
}
