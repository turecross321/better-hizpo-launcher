package dev.hizpo.launcher;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Vertex and index data for the map's roads and for the arrow wall, built on the map thread so the render
 * thread only has to hand finished buffers to Filament.
 *
 * <p>Vertices are {@code x, y, z, u, v} (20 bytes). Space is that of CarStageView with the snapshot origin at
 * (0,0,0): +Z north, +X west (the car faces +Z, its left is +X, so east is -X), +Y up. The renderer moves and turns
 * the whole mesh to follow the car.
 */
final class MapMesh {
    static final int STRIDE = 20;
    // Road layers on their own heights, a hair below the car's ground (the roads are opaque and write depth, see map_roads.mat):
    // water < outlines < minor < mid < major fills, ~2.5x wider spacing so depth precision holds out to the fade.
    static final float Y_WATER = -0.28f, Y_CASING = -0.21f, Y_CASING_MAJOR = -0.17f, Y_MINOR = -0.13f, Y_MID = -0.085f, Y_MAJOR = -0.045f;
    static final float Y_CONSTRUCTION = -0.030f;
    static final float CONSTRUCTION_DASH_M = 4f, CONSTRUCTION_GAP_M = 3f, CONSTRUCTION_HALF_WIDTH_M = 2.2f;
    /** Road-surface navigation route highlight: cleanly above major roads and construction, below borders and car tyres. */
    static final float Y_ROUTE = -0.014f;
    /** Country borders: above the major road fills, so the dashes cross over roads without z-fighting. */
    static final float Y_BORDER = -0.004f;
    static final float BORDER_DASH_M = 6f, BORDER_GAP_M = 4f, BORDER_HALF_WIDTH_M = 1.1f;
    private static final int MAX_VERTS = 60_000; // 16-bit indices
    static final int MAX_ROUTE_VERTS = 4096;

    // Palette slots (u = (slot + 0.5) / 16): MapStageLayer fills the texture
    static final int PAL_WATER = 0, PAL_CASING = 1, PAL_CASING_MAJOR = 2, PAL_MINOR = 3, PAL_MID = 4, PAL_MAJOR = 5,
            PAL_ROOF = 6, PAL_WALL_LIT = 7, PAL_WALL_SHADE = 8, PAL_BORDER = 9, PAL_CONSTRUCTION = 10;

    final double originXm, originYm, cosLat;
    final ByteBuffer vertices, indices;
    final int vertexCount, indexCount;
    final float radiusM;
    float lengthM; // of a wall or route, along its path
    double worldStartXm, worldStartYm, worldMidXm, worldMidYm, worldEndXm, worldEndYm; // world-space wall anchors
    float[] anchors; // blockers: the junction each belongs to, [x, y, ...] in the snapshot's local metres
    float[] routeXy; // route centerline [e0, n0, ...] in snapshot-local metres
    float[] routeCumS; // cumulative arc-length per routeXy vertex
    float routeEndFadeM;
    boolean fresh; // holds roads that have just arrived (they grow in); false: everything in it was there already

    private MapMesh(double originXm, double originYm, double cosLat, ByteBuffer vertices, int vertexCount,
                    ByteBuffer indices, int indexCount) {
        this(originXm, originYm, cosLat, vertices, vertexCount, indices, indexCount, 0f);
    }

    private MapMesh(double originXm, double originYm, double cosLat, ByteBuffer vertices, int vertexCount,
                    ByteBuffer indices, int indexCount, float radiusM) {
        this.originXm = originXm;
        this.originYm = originYm;
        this.cosLat = cosLat;
        this.vertices = vertices;
        this.vertexCount = vertexCount;
        this.indices = indices;
        this.indexCount = indexCount;
        this.radiusM = radiusM;
    }

    private static final class Builder {
        float[] v = new float[4096 * 5];
        short[] ix = new short[8192];
        int vc, ic;

        void ensure(int moreVerts, int moreIdx) {
            if ((vc + moreVerts) * 5 > v.length) v = java.util.Arrays.copyOf(v, Math.max(v.length * 2, (vc + moreVerts) * 5));
            if (ic + moreIdx > ix.length) ix = java.util.Arrays.copyOf(ix, Math.max(ix.length * 2, ic + moreIdx));
        }

        void vert(float x, float y, float z, float u, float tv) {
            int o = vc * 5;
            v[o] = x; v[o + 1] = y; v[o + 2] = z; v[o + 3] = u; v[o + 4] = tv;
            vc++;
        }

        void tri(int a, int b, int c) {
            ix[ic++] = (short) a;
            ix[ic++] = (short) b;
            ix[ic++] = (short) c;
        }

        MapMesh finish(double ox, double oy, double cos) {
            return finish(ox, oy, cos, 0f);
        }

        MapMesh finish(double ox, double oy, double cos, float radiusM) {
            ByteBuffer vb = ByteBuffer.allocateDirect(vc * STRIDE).order(ByteOrder.nativeOrder());
            vb.asFloatBuffer().put(v, 0, vc * 5);
            ByteBuffer ib = ByteBuffer.allocateDirect(ic * 2).order(ByteOrder.nativeOrder());
            ib.asShortBuffer().put(ix, 0, ic);
            return new MapMesh(ox, oy, cos, vb, vc, ib, ic, radiusM);
        }
    }

    /** v of a vertex that is always fully shown (see map_roads.mat: v = (delay + 2) / 3). */
    private static final float V_SHOWN = 0f;
    static final float REVEAL_SPREAD_S = 0.45f; // new roads far from the car start this much later than near ones

    /** v for a vertex of something that arrived {@code ageS} seconds ago (negative: it was there before), {@code r} m from the origin. */
    static float revealV(float ageS, float r) {
        if (ageS < 0f) return V_SHOWN;
        float delay = REVEAL_SPREAD_S * Math.min(1f, r / 130f) - ageS;
        return Math.max(0f, Math.min(1f, (delay + 2f) / 3f));
    }

    /**
     * The road map, as flat ribbons: water, then road outlines, then road fills from minor to major.
     * {@code roadAges}/{@code waterAges} (nullable) say per line how many seconds ago it first arrived; negative or
     * missing means it was there already and is simply shown.
     */
    static MapMesh buildRoads(double originXm, double originYm, double cosLat, List<RoadGraph.Line> roads, List<float[]> waterways,
                              float[] roadAges, float[] waterAges) {
        return buildRoads(originXm, originYm, cosLat, roads, waterways, null, roadAges, waterAges, null);
    }

    /** As above, plus international borders (nullable) as dashed ribbons; {@code borderAges} is per border polyline. */
    static MapMesh buildRoads(double originXm, double originYm, double cosLat, List<RoadGraph.Line> roads, List<float[]> waterways,
                              List<float[]> borders, float[] roadAges, float[] waterAges, float[] borderAges) {
        float[] radii = {320f, 240f, 170f, 120f};
        for (float r : radii) {
            Builder b = new Builder();
            if (fillRoads(b, roads, waterways, borders, roadAges, waterAges, borderAges, r, true)) {
                return b.finish(originXm, originYm, cosLat, r);
            }
        }
        Builder b = new Builder();
        fillRoads(b, roads, waterways, borders, roadAges, waterAges, borderAges, 80f, false);
        return b.finish(originXm, originYm, cosLat, 80f);
    }

    static MapMesh buildRoads(double originXm, double originYm, double cosLat, List<RoadGraph.Line> roads, List<float[]> waterways) {
        return buildRoads(originXm, originYm, cosLat, roads, waterways, null, null);
    }

    private static float ageOf(float[] ages, int i) {
        return ages == null || i >= ages.length ? -1f : ages[i];
    }

    private static boolean fillRoads(Builder b, List<RoadGraph.Line> roads, List<float[]> waterways, List<float[]> borders,
                                     float[] roadAges, float[] waterAges, float[] borderAges, float radius, boolean stopOnCap) {
        for (int i = 0; i < waterways.size(); i++) {
            float[] w = waterways.get(i);
            if (inRange(w, radius) && !ribbon(b, w, 2.2f, Y_WATER, PAL_WATER, ageOf(waterAges, i)) && stopOnCap) {
                return false;
            }
        }
        // outlines first, so every fill covers every outline and junctions merge
        for (int i = 0; i < roads.size(); i++) {
            RoadGraph.Line l = roads.get(i);
            if (l.roadClass == MvtDecoder.CLS_CONSTRUCTION || !inRange(l.xy, radius)) continue;
            if (!ribbon(b, l.xy, halfWidth(l) + 0.9f, l.roadClass >= MvtDecoder.CLS_PRIMARY ? Y_CASING_MAJOR : Y_CASING,
                    l.roadClass >= MvtDecoder.CLS_PRIMARY ? PAL_CASING_MAJOR : PAL_CASING, ageOf(roadAges, i)) && stopOnCap) {
                return false;
            }
        }
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < roads.size(); i++) {
                RoadGraph.Line l = roads.get(i);
                int cls = l.roadClass;
                if (cls == MvtDecoder.CLS_CONSTRUCTION) continue;
                int p = cls >= MvtDecoder.CLS_PRIMARY ? 2 : cls >= MvtDecoder.CLS_TERTIARY ? 1 : 0;
                if (p != pass || !inRange(l.xy, radius)) continue;
                if (!ribbon(b, l.xy, halfWidth(l), pass == 2 ? Y_MAJOR : pass == 1 ? Y_MID : Y_MINOR,
                        pass == 2 ? PAL_MAJOR : pass == 1 ? PAL_MID : PAL_MINOR, ageOf(roadAges, i)) && stopOnCap) {
                    return false;
                }
            }
        }
        for (int i = 0; i < roads.size(); i++) {
            RoadGraph.Line l = roads.get(i);
            if (l.roadClass != MvtDecoder.CLS_CONSTRUCTION || l.xy == null || l.xy.length < 4 || !inRange(l.xy, radius)) continue;
            if (!dashedRibbon(b, l.xy, CONSTRUCTION_HALF_WIDTH_M, Y_CONSTRUCTION, PAL_CONSTRUCTION, ageOf(roadAges, i),
                    CONSTRUCTION_DASH_M, CONSTRUCTION_GAP_M, radius) && stopOnCap) {
                return false;
            }
        }
        if (borders != null) {
            for (int i = 0; i < borders.size(); i++) {
                float[] bd = borders.get(i);
                if (bd == null || bd.length < 4 || !inRange(bd, radius)) continue;
                if (!dashedRibbon(b, bd, BORDER_HALF_WIDTH_M, Y_BORDER, PAL_BORDER, ageOf(borderAges, i),
                        BORDER_DASH_M, BORDER_GAP_M, radius) && stopOnCap) {
                    return false;
                }
            }
        }
        return b.vc <= MAX_VERTS;
    }

    /**
     * The polyline as a row of dashes ({@code dash} m of ribbon, {@code gap} m of nothing, starting with a dash), square
     * ended: unlike {@link #ribbon} the dashes are not extended, so the gaps stay as long as asked. Dashes whose middle is
     * beyond {@code radius} from the origin are left out. A final stub shorter than half a metre is dropped.
     */
    private static boolean dashedRibbon(Builder b, float[] xy, float half, float y, int slot, float ageS, float dash, float gap, float radius) {
        int n = xy.length / 2;
        if (n < 2) return true;
        float[] cum = new float[n];
        for (int i = 1; i < n; i++) cum[i] = cum[i - 1] + (float) Math.hypot(xy[i * 2] - xy[i * 2 - 2], xy[i * 2 + 1] - xy[i * 2 - 1]);
        float total = cum[n - 1];
        float period = dash + gap, r2 = radius * radius;
        float[] pts = new float[(n + 2) * 2];
        int seg = 0;
        for (float s0 = 0f; s0 < total; s0 += period) {
            float s1 = Math.min(total, s0 + dash);
            if (s1 - s0 < 0.5f) break;
            while (seg < n - 2 && cum[seg + 1] <= s0) seg++;
            int pl = 0;
            float t = cum[seg + 1] > cum[seg] ? (s0 - cum[seg]) / (cum[seg + 1] - cum[seg]) : 0f;
            pts[pl++] = xy[seg * 2] + (xy[seg * 2 + 2] - xy[seg * 2]) * t;
            pts[pl++] = xy[seg * 2 + 1] + (xy[seg * 2 + 3] - xy[seg * 2 + 1]) * t;
            int j = seg + 1;
            while (j < n - 1 && cum[j] < s1) {
                pts[pl++] = xy[j * 2];
                pts[pl++] = xy[j * 2 + 1];
                j++;
            }
            t = cum[j] > cum[j - 1] ? Math.max(0f, Math.min(1f, (s1 - cum[j - 1]) / (cum[j] - cum[j - 1]))) : 1f;
            pts[pl++] = xy[j * 2 - 2] + (xy[j * 2] - xy[j * 2 - 2]) * t;
            pts[pl++] = xy[j * 2 - 1] + (xy[j * 2 + 1] - xy[j * 2 - 1]) * t;
            float mx = (pts[0] + pts[pl - 2]) * 0.5f, my = (pts[1] + pts[pl - 1]) * 0.5f;
            if (mx * mx + my * my > r2) continue;
            if (!ribbon(b, java.util.Arrays.copyOf(pts, pl), half, y, slot, ageS, 0f)) return false;
        }
        return true;
    }

    private static float cornerStartAngle(float dx0, float dy0, float dx1, float dy1) {
        float side = (dx0 * dy1 - dy0 * dx1) > 0f ? -1f : 1f; // > 0: turning left, outside is the right
        return (float) Math.atan2(side * dx0, -side * dy0);
    }

    private static float cornerSweep(float dx0, float dy0, float dx1, float dy1) {
        float side = (dx0 * dy1 - dy0 * dx1) > 0f ? -1f : 1f;
        float a0 = (float) Math.atan2(side * dx0, -side * dy0);
        float a1 = (float) Math.atan2(side * dx1, -side * dy1);
        float da = a1 - a0;
        while (da > Math.PI) da -= 2 * Math.PI;
        while (da < -Math.PI) da += 2 * Math.PI;
        return da;
    }

    private static boolean inRange(float[] xy, float radius) {
        float r2 = radius * radius;
        for (int i = 0; i + 1 < xy.length; i += 2) if (xy[i] * xy[i] + xy[i + 1] * xy[i + 1] <= r2) return true;
        return false;
    }

    static float halfWidth(RoadGraph.Line l) {
        return halfWidth(l.roadClass, l.oneway, l.ramp);
    }

    static float halfWidth(int roadClass, boolean oneway, boolean ramp) {
        float w;
        switch (roadClass) {
            case MvtDecoder.CLS_MOTORWAY: w = 5.5f; break;
            case MvtDecoder.CLS_TRUNK: w = 5.0f; break;
            case MvtDecoder.CLS_PRIMARY: w = 4.6f; break;
            case MvtDecoder.CLS_SECONDARY: w = 4.0f; break;
            case MvtDecoder.CLS_TERTIARY: w = 3.6f; break;
            case MvtDecoder.CLS_SERVICE: w = 2.2f; break;
            case MvtDecoder.CLS_CONSTRUCTION: return CONSTRUCTION_HALF_WIDTH_M;
            default: w = 3.1f; break;
        }
        if (oneway) w *= 0.7f;
        if (ramp) w *= 0.8f;
        return w;
    }

    /** Ribbon ends reach this far past the line's end: tile borders and T-junctions then overlap instead of leaving slivers. */
    static final float END_EXTEND_M = 1.2f;
    /** Corners up to this turn (cosine of the angle between the segments) share mitred vertices; sharper ones get a round-ish join. */
    private static final float MITRE_COS = 0.9f;

    /**
     * A flat strip along the polyline, (east, north) in, mesh space out. Gentle corners are mitred (shared vertices, so
     * dense curves stay cheap); sharp ones get each segment's own edge plus a fan on the outside, so a road never pinches
     * at a corner. Ends are extended by {@link #END_EXTEND_M}.
     */
    private static boolean ribbon(Builder b, float[] xy, float half, float y, int slot, float ageS) {
        return ribbon(b, xy, half, y, slot, ageS, END_EXTEND_M);
    }

    private static boolean ribbon(Builder b, float[] xy, float half, float y, int slot, float ageS, float extend) {
        int n0 = xy.length / 2;
        if (n0 < 2) return true;
        // drop repeated points
        float[] px = new float[n0], py = new float[n0];
        int n = 0;
        for (int i = 0; i < n0; i++) {
            if (n > 0 && Math.hypot(xy[i * 2] - px[n - 1], xy[i * 2 + 1] - py[n - 1]) < 0.05) continue;
            px[n] = xy[i * 2];
            py[n] = xy[i * 2 + 1];
            n++;
        }
        if (n < 2) return true;
        float u = (slot + 0.5f) / 16f;
        float[] dx = new float[n - 1], dy = new float[n - 1];
        for (int i = 0; i < n - 1; i++) {
            float x = px[i + 1] - px[i], z = py[i + 1] - py[i], l = (float) Math.hypot(x, z);
            dx[i] = x / l;
            dy[i] = z / l;
        }
        // Compute exact vertex/index budget up front so dense cities can never overflow 16-bit USHORT indices
        int neededVerts = 2 * n;
        int neededIdx = (n - 1) * 6;
        for (int i = 0; i < n - 2; i++) {
            float cosT = dx[i] * dx[i + 1] + dy[i] * dy[i + 1];
            if (cosT < MITRE_COS) {
                float da = cornerSweep(dx[i], dy[i], dx[i + 1], dy[i + 1]);
                int steps = Math.max(1, (int) Math.ceil(Math.abs(da) / 0.5f));
                neededVerts += steps + 4;
                neededIdx += steps * 3;
            }
        }
        if (b.vc + neededVerts > MAX_VERTS) return false;
        b.ensure(neededVerts, neededIdx);
        int l = -1, r = -1;
        for (int i = 0; i < n - 1; i++) {
            float nx = -dy[i], ny = dx[i]; // left normal
            if (i == 0) {
                float ax = px[0] - dx[0] * extend, ay = py[0] - dy[0] * extend;
                l = vert(b, ax + nx * half, ay + ny * half, y, u, ageS);
                r = vert(b, ax - nx * half, ay - ny * half, y, u, ageS);
            }
            int el, er;
            if (i == n - 2) {
                float ex = px[n - 1] + dx[i] * extend, ey = py[n - 1] + dy[i] * extend;
                el = vert(b, ex + nx * half, ey + ny * half, y, u, ageS);
                er = vert(b, ex - nx * half, ey - ny * half, y, u, ageS);
            } else {
                float cosT = dx[i] * dx[i + 1] + dy[i] * dy[i + 1];
                if (cosT >= MITRE_COS) {
                    float mx = -(dy[i] + dy[i + 1]), my = dx[i] + dx[i + 1];
                    float ml = (float) Math.hypot(mx, my);
                    mx /= ml;
                    my /= ml;
                    float k = half / Math.max(0.5f, mx * nx + my * ny);
                    el = vert(b, px[i + 1] + mx * k, py[i + 1] + my * k, y, u, ageS);
                    er = vert(b, px[i + 1] - mx * k, py[i + 1] - my * k, y, u, ageS);
                } else {
                    el = vert(b, px[i + 1] + nx * half, py[i + 1] + ny * half, y, u, ageS);
                    er = vert(b, px[i + 1] - nx * half, py[i + 1] - ny * half, y, u, ageS);
                }
            }
            b.tri(l, r, er);
            b.tri(l, er, el);
            if (i < n - 2) {
                float cosT = dx[i] * dx[i + 1] + dy[i] * dy[i + 1];
                if (cosT >= MITRE_COS) {
                    l = el;
                    r = er;
                } else {
                    // the next segment starts with its own edge; a fan on the outside of the corner fills the wedge
                    float cx = px[i + 1], cy = py[i + 1];
                    float a0 = cornerStartAngle(dx[i], dy[i], dx[i + 1], dy[i + 1]);
                    float da = cornerSweep(dx[i], dy[i], dx[i + 1], dy[i + 1]);
                    int steps = Math.max(1, (int) Math.ceil(Math.abs(da) / 0.5f));
                    int centre = vert(b, cx, cy, y, u, ageS);
                    int prev = vert(b, cx + (float) Math.cos(a0) * half, cy + (float) Math.sin(a0) * half, y, u, ageS);
                    for (int k = 1; k <= steps; k++) {
                        float a = a0 + da * k / steps;
                        int cur = vert(b, cx + (float) Math.cos(a) * half, cy + (float) Math.sin(a) * half, y, u, ageS);
                        b.tri(centre, prev, cur);
                        prev = cur;
                    }
                    float nx2 = -dy[i + 1], ny2 = dx[i + 1];
                    l = vert(b, cx + nx2 * half, cy + ny2 * half, y, u, ageS);
                    r = vert(b, cx - nx2 * half, cy - ny2 * half, y, u, ageS);
                }
            }
        }
        return true;
    }

    /** A vertex at (east, north) = (x, z) on height y; v carries the reveal delay. Mesh x = -east. */
    private static int vert(Builder b, float x, float z, float y, float u, float ageS) {
        b.ensure(1, 0);
        int i = b.vc;
        b.vert(-x, y, z, u, revealV(ageS, (float) Math.hypot(x, z)));
        return i;
    }

    private static int vertRoute(Builder b, float x, float z, float u, float v) {
        b.ensure(1, 0);
        int i = b.vc;
        b.vert(-x, Y_ROUTE, z, u, v);
        return i;
    }

    /**
     * Single continuous non-overlapping ribbon for the matched navigation route at {@link #Y_ROUTE}.
     * {@code u} is cumulative arc-length in metres, {@code v} is 0 (left) .. 1 (right), with exact
     * circular-arc corner joins so transparent blending never double-draws inside sharp turns.
     */
    static MapMesh buildRoute(NavMatcher.NavRoute route) {
        if (route == null || route.xy == null || route.xy.length < 4
                || route.halfW == null || route.halfW.length != route.xy.length / 2) {
            return null;
        }
        int n0 = route.xy.length / 2;
        float[] px = new float[n0], py = new float[n0], pw = new float[n0];
        int n = 0;
        for (int i = 0; i < n0; i++) {
            float x = route.xy[i * 2], y = route.xy[i * 2 + 1], w = route.halfW[i];
            if (n > 0 && Math.hypot(x - px[n - 1], y - py[n - 1]) < 0.05) {
                if (i == n0 - 1) pw[n - 1] = w;
                continue;
            }
            px[n] = x;
            py[n] = y;
            pw[n] = w;
            n++;
        }
        if (n < 2) return null;

        float[] segL = new float[n - 1];
        float[] tx = new float[n - 1], ty = new float[n - 1];
        float[] nx = new float[n - 1], ny = new float[n - 1];
        float[] cumS = new float[n];
        for (int i = 0; i < n - 1; i++) {
            float dx = px[i + 1] - px[i], dy = py[i + 1] - py[i];
            float l = (float) Math.hypot(dx, dy);
            segL[i] = l;
            tx[i] = dx / l;
            ty[i] = dy / l;
            nx[i] = -ty[i];
            ny[i] = tx[i];
            cumS[i + 1] = cumS[i] + l;
        }

        Builder b = new Builder();
        int lPrev = vertRoute(b, px[0] + nx[0] * pw[0], py[0] + ny[0] * pw[0], 0f, 0f);
        int rPrev = vertRoute(b, px[0] - nx[0] * pw[0], py[0] - ny[0] * pw[0], 0f, 1f);
        float builtLength = cumS[n - 1];
        for (int i = 0; i < n - 1; i++) {
            if (i == n - 2 || b.vc >= MAX_ROUTE_VERTS - 32) {
                float wEnd = pw[i + 1];
                float uEnd = cumS[i + 1];
                int lEnd = vertRoute(b, px[i + 1] + nx[i] * wEnd, py[i + 1] + ny[i] * wEnd, uEnd, 0f);
                int rEnd = vertRoute(b, px[i + 1] - nx[i] * wEnd, py[i + 1] - ny[i] * wEnd, uEnd, 1f);
                b.tri(lPrev, rPrev, rEnd);
                b.tri(lPrev, rEnd, lEnd);
                builtLength = uEnd;
                break;
            }
            float w = pw[i + 1];
            float cosT = Math.max(-1f, Math.min(1f, tx[i] * tx[i + 1] + ty[i] * ty[i + 1]));
            if (cosT >= MITRE_COS) {
                float mx = nx[i] + nx[i + 1], my = ny[i] + ny[i + 1];
                float ml = (float) Math.hypot(mx, my);
                if (ml > 1e-4f) {
                    mx /= ml;
                    my /= ml;
                } else {
                    mx = nx[i];
                    my = ny[i];
                }
                float k = w / Math.max(0.75f, mx * nx[i] + my * ny[i]);
                int lMid = vertRoute(b, px[i + 1] + mx * k, py[i + 1] + my * k, cumS[i + 1], 0f);
                int rMid = vertRoute(b, px[i + 1] - mx * k, py[i + 1] - my * k, cumS[i + 1], 1f);
                b.tri(lPrev, rPrev, rMid);
                b.tri(lPrev, rMid, lMid);
                lPrev = lMid;
                rPrev = rMid;
            } else {
                float cross = tx[i] * ty[i + 1] - ty[i] * tx[i + 1];
                float inSign = cross >= 0f ? 1f : -1f;
                float outSign = -inSign;
                float inV = inSign > 0f ? 0f : 1f;
                float outV = 1f - inV;
                float theta = (float) Math.acos(cosT);
                float d, wClamp;
                if (cosT < -0.70f) {
                    d = 0f;
                    wClamp = 0f;
                } else {
                    float dIdeal = w * (float) Math.sqrt(Math.max(0.0, (1.0 - cosT) / Math.max(1e-5, 1.0 + cosT)));
                    d = Math.min(dIdeal, Math.min(0.45f * segL[i], Math.min(0.45f * segL[i + 1], 1.8f * w)));
                    float tanHalf = (float) Math.tan(0.5 * theta);
                    wClamp = tanHalf > 1e-4f ? Math.min(w, d / tanHalf) : w;
                }
                float cix = px[i + 1], ciy = py[i + 1];
                float ax = cix - d * tx[i], ay = ciy - d * ty[i];
                float uBefore = cumS[i + 1] - d;
                float aLx = ax + nx[i] * (inSign > 0f ? wClamp : w);
                float aLy = ay + ny[i] * (inSign > 0f ? wClamp : w);
                float aRx = ax - nx[i] * (inSign < 0f ? wClamp : w);
                float aRy = ay - ny[i] * (inSign < 0f ? wClamp : w);
                int lEnd = vertRoute(b, aLx, aLy, uBefore, 0f);
                int rEnd = vertRoute(b, aRx, aRy, uBefore, 1f);
                b.tri(lPrev, rPrev, rEnd);
                b.tri(lPrev, rEnd, lEnd);

                float mInX = ax + inSign * wClamp * nx[i];
                float mInY = ay + inSign * wClamp * ny[i];
                float fanV = d == 0f ? 0.5f : inV;
                int centerV = vertRoute(b, mInX, mInY, cumS[i + 1], fanV);
                float rFan = w + wClamp;
                float a0 = (float) Math.atan2(outSign * ny[i], outSign * nx[i]);
                float a1 = (float) Math.atan2(outSign * ny[i + 1], outSign * nx[i + 1]);
                float da = a1 - a0;
                while (da > Math.PI) da -= (float) (2.0 * Math.PI);
                while (da < -Math.PI) da += (float) (2.0 * Math.PI);
                int steps = Math.max(2, (int) Math.ceil(Math.abs(da) / 0.35f));
                int prevFan = vertRoute(b, mInX + (float) Math.cos(a0) * rFan, mInY + (float) Math.sin(a0) * rFan, uBefore, outV);
                float uAfter = cumS[i + 1] + d;
                for (int k = 1; k <= steps; k++) {
                    float frac = (float) k / steps;
                    float ang = a0 + da * frac;
                    float uArc = uBefore + (uAfter - uBefore) * frac;
                    int curFan = vertRoute(b, mInX + (float) Math.cos(ang) * rFan, mInY + (float) Math.sin(ang) * rFan, uArc, outV);
                    b.tri(centerV, prevFan, curFan);
                    prevFan = curFan;
                }

                float bx = cix + d * tx[i + 1], by = ciy + d * ty[i + 1];
                float bLx = bx + nx[i + 1] * (inSign > 0f ? wClamp : w);
                float bLy = by + ny[i + 1] * (inSign > 0f ? wClamp : w);
                float bRx = bx - nx[i + 1] * (inSign < 0f ? wClamp : w);
                float bRy = by - ny[i + 1] * (inSign < 0f ? wClamp : w);
                lPrev = vertRoute(b, bLx, bLy, uAfter, 0f);
                rPrev = vertRoute(b, bRx, bRy, uAfter, 1f);
            }
        }

        MapMesh mesh = b.finish(route.originXm, route.originYm, route.cosLat);
        mesh.lengthM = builtLength;
        mesh.routeXy = route.xy;
        float[] origCumS = new float[n0];
        for (int i = 0; i < n0 - 1; i++) {
            origCumS[i + 1] = origCumS[i] + (float) Math.hypot(
                    route.xy[(i + 1) * 2] - route.xy[i * 2],
                    route.xy[(i + 1) * 2 + 1] - route.xy[i * 2 + 1]);
        }
        mesh.routeCumS = origCumS;
        mesh.routeEndFadeM = route.endFadeM;
        return mesh;
    }

    /**
     * The arrow wall along a path: a sculpted 3D holographic prism ({@link #WALL_BASE_HALF_THICK_M} at foot to
     * {@link #WALL_TOP_HALF_THICK_M} at top) with outward CCW chevron side faces, a luminous top crest rail cap,
     * a feathered ground base apron ({@link #WALL_APRON_HALF_WIDTH_M}), and interior 3D volumetric cross-fins
     * spaced every {@link #WALL_FIN_SPACING_M} m so the wall remains solid and readable even at 90° side-on /
     * grazing angles.
     */
    static final float WALL_END_FADE_M = 7.0f;
    static final float GUARD_END_FADE_M = 0.55f;
    static final float WALL_BASE_HALF_THICK_M = 0.20f;
    static final float WALL_TOP_HALF_THICK_M = 0.12f;
    static final float WALL_APRON_HALF_WIDTH_M = 0.44f;
    static final float WALL_APRON_Y = 0.030f;
    static final float WALL_BASE_Y = 0.035f;
    static final float WALL_FIN_SPACING_M = 3.0f;
    static final float WALL_FIN_INSET = 0.96f;
    static final int MAX_WALL_FINS = 128;

    // Texture atlas vertical bands in MapStageLayer.chevronBitmap() (256x256, WrapMode.CLAMP_TO_EDGE on T):
    // Zone A [0.00..0.75]: scrolling chevron glass panel + foot glow;
    // Zone B [0.76..0.83]: 3D volumetric cross-fins;
    // Zone C [0.84..0.91]: luminous top crest rail cap;
    // Zone D [0.91..1.00]: feathered ground base apron.
    static final float WALL_SIDE_V_TOP = 0.120f;
    static final float WALL_SIDE_V_BOT = 0.742f;
    static final float WALL_FIN_V_TOP = 0.766f;
    static final float WALL_FIN_V_BOT = 0.824f;
    static final float WALL_TOP_CAP_V_LEFT = 0.844f;
    static final float WALL_TOP_CAP_V_RIGHT = 0.902f;
    static final float WALL_APRON_V_LEFT = 0.918f;
    static final float WALL_APRON_V_RIGHT = 0.996f;

    static int wallFinCount(float totalLen, float endFade) {
        if (totalLen <= 1e-4f) return 0;
        float margin = Math.min(totalLen * 0.25f, Math.max(0.5f, endFade * 0.55f));
        float bodySpan = Math.max(0f, totalLen - 2f * margin);
        int count = bodySpan < WALL_FIN_SPACING_M * 0.5f
                ? 1
                : Math.max(2, Math.round(bodySpan / WALL_FIN_SPACING_M) + 1);
        return Math.min(MAX_WALL_FINS, count);
    }

    static int wallVertBudget(int pointCount, float totalLen, float endFade) {
        return pointCount * 8 + wallFinCount(totalLen, endFade) * 4;
    }

    static MapMesh buildWall(NavMatcher.GuidanceWall wall, float height, float period) {
        Builder b = new Builder();
        if (wall == null || wall.xy == null || wall.xy.length < 4 || period <= 1e-4f) {
            return b.finish(wall != null ? wall.originXm : 0.0, wall != null ? wall.originYm : 0.0,
                    wall != null ? wall.cosLat : 1.0);
        }
        int n = wall.xy.length / 2;
        float primaryLen = polylineLength(wall.xy);
        List<float[]> extras = wall.extraWalls;
        float longest = primaryLen;
        int fitExtraCount = 0;
        if (extras != null && !extras.isEmpty()) {
            int budgetVerts = wallVertBudget(n + 2, primaryLen, WALL_END_FADE_M);
            for (int i = 0, m = extras.size(); i < m; i++) {
                float[] extra = extras.get(i);
                if (extra == null || extra.length < 4) continue;
                float elen = polylineLength(extra);
                int need = wallVertBudget(extra.length / 2 + 2, elen, WALL_END_FADE_M);
                if (budgetVerts + need > MAX_VERTS) break;
                budgetVerts += need;
                fitExtraCount = i + 1;
                if (elen > longest) longest = elen;
            }
        }
        extrudeWall(b, wall.xy, height, period, longest, WALL_END_FADE_M);
        if (extras != null && fitExtraCount > 0) {
            for (int i = 0; i < fitExtraCount; i++) {
                float[] extra = extras.get(i);
                if (extra != null && extra.length >= 4) {
                    extrudeWall(b, extra, height, period, longest, WALL_END_FADE_M);
                }
            }
        }
        MapMesh mesh = b.finish(wall.originXm, wall.originYm, wall.cosLat);
        mesh.lengthM = longest;
        if (n >= 1) {
            float sx = wall.xy[0], sz = wall.xy[1];
            float ex = wall.xy[(n - 1) * 2], ez = wall.xy[(n - 1) * 2 + 1];
            float[] midPt = new float[]{sx, sz};
            if (primaryLen > 1e-4f) RoadGraph.pointAt(wall.xy, primaryLen * 0.5f, midPt);
            mesh.worldStartXm = wall.originXm + sx / wall.cosLat;
            mesh.worldStartYm = wall.originYm + sz / wall.cosLat;
            mesh.worldMidXm = wall.originXm + midPt[0] / wall.cosLat;
            mesh.worldMidYm = wall.originYm + midPt[1] / wall.cosLat;
            mesh.worldEndXm = wall.originXm + ex / wall.cosLat;
            mesh.worldEndYm = wall.originYm + ez / wall.cosLat;
        }
        return mesh;
    }

    private static float polylineLength(float[] xy) {
        float acc = 0f;
        for (int i = 2; i + 1 < xy.length; i += 2) {
            acc += (float) Math.hypot(xy[i] - xy[i - 2], xy[i + 1] - xy[i - 1]);
        }
        return acc;
    }

    /**
     * Extrudes one wall polyline into {@code b}. When {@code targetLength > len} (multi-wall mesh sharing one
     * {@code wallLength} shader uniform), inserts an integer-period UV seam before the far fade so the body keeps
     * exact physical chevron spacing ({@code 1 / period}) while both ends fade smoothly to zero.
     */
    private static void extrudeWall(Builder b, float[] xy, float height, float period,
                                    float targetLength, float endFade) {
        int n = xy.length / 2;
        if (n < 2) return;
        float[] cum = new float[n];
        for (int i = 1; i < n; i++) {
            cum[i] = cum[i - 1] + (float) Math.hypot(xy[i * 2] - xy[i * 2 - 2], xy[i * 2 + 1] - xy[i * 2 - 1]);
        }
        float len = cum[n - 1];
        if (len <= 1e-4f) return;

        if (targetLength <= 0f || Math.abs(targetLength - len) < 1e-3f) {
            if (b.vc + wallVertBudget(n, len, endFade) > MAX_VERTS) return;
            float[] uCoords = new float[n];
            for (int i = 0; i < n; i++) uCoords[i] = cum[i] / period;
            extrudeWallPrism(b, xy, uCoords, n, height, endFade);
            return;
        }

        if (b.vc + wallVertBudget(n + 2, len, endFade) > MAX_VERTS) return;
        float delta = targetLength - len;
        int nPeriods = Math.max(0, Math.round(delta / period));
        float edge = endFade + nPeriods * period - delta;
        if (edge > len * 0.45f && nPeriods > 0) {
            float prevEdge = edge - period;
            if (prevEdge >= 1.5f) {
                edge = prevEdge;
                nPeriods--;
            }
        }
        boolean useIntegerSeam = len > 2f * endFade && edge >= 1.5f && edge <= len - endFade;
        float sCut = useIntegerSeam ? (len - edge) : (len * 0.5f);
        float uAfter = useIntegerSeam ? ((targetLength - endFade) / period) : ((targetLength - sCut) / period);
        float fadeSpan = len - sCut;

        float[] outPts = new float[(n + 2) * 2];
        float[] outU = new float[n + 2];
        int oc = 0;
        int i = 0;
        while (i < n && cum[i] < sCut - 1e-4f) {
            outPts[oc * 2] = xy[i * 2];
            outPts[oc * 2 + 1] = xy[i * 2 + 1];
            outU[oc] = cum[i] / period;
            oc++;
            i++;
        }
        float cx, cy;
        if (i < n && Math.abs(cum[i] - sCut) <= 1e-4f) {
            cx = xy[i * 2];
            cy = xy[i * 2 + 1];
            i++;
        } else if (i > 0 && i < n) {
            float seg = cum[i] - cum[i - 1];
            float t = seg > 1e-6f ? (sCut - cum[i - 1]) / seg : 0f;
            cx = xy[(i - 1) * 2] + (xy[i * 2] - xy[(i - 1) * 2]) * t;
            cy = xy[(i - 1) * 2 + 1] + (xy[i * 2 + 1] - xy[(i - 1) * 2 + 1]) * t;
        } else {
            cx = xy[(n - 1) * 2];
            cy = xy[(n - 1) * 2 + 1];
        }
        float uBefore = sCut / period;
        outPts[oc * 2] = cx;
        outPts[oc * 2 + 1] = cy;
        outU[oc] = uBefore;
        oc++;
        if (Math.abs(uAfter - uBefore) > 1e-5f) {
            outPts[oc * 2] = cx;
            outPts[oc * 2 + 1] = cy;
            outU[oc] = uAfter;
            oc++;
        }
        for (; i < n; i++) {
            outPts[oc * 2] = xy[i * 2];
            outPts[oc * 2 + 1] = xy[i * 2 + 1];
            if (useIntegerSeam) {
                float frac = fadeSpan > 1e-4f ? Math.max(0f, Math.min(1f, (cum[i] - sCut) / fadeSpan)) : 1f;
                outU[oc] = uAfter + frac * (endFade / period);
            } else {
                outU[oc] = (targetLength - (len - cum[i])) / period;
            }
            oc++;
        }
        extrudeWallPrism(b, outPts, outU, oc, height, endFade);
    }

    /**
     * The "stay on this road" barriers: a sculpted 3D prism with top rail, ground apron, and cross-fins across each
     * way not to take. u runs along the barrier in chevron periods (the barrier texture repeats every {@code period}).
     */
    static MapMesh buildGuards(List<float[]> blockers, float height, float period, double originXm, double originYm, double cosLat) {
        return buildGuards(blockers, height, period, GUARD_END_FADE_M, originXm, originYm, cosLat);
    }

    /**
     * Splits each guard into left fade, body, and right fade so the body preserves true physical chevron spacing
     * ({@code 1 / period}) while both ends fade smoothly to zero under {@code nfs_wall.mat}'s uniform {@code wallLength}.
     */
    static MapMesh buildGuards(List<float[]> blockers, float height, float period, float endFade,
                               double originXm, double originYm, double cosLat) {
        Builder b = new Builder();
        int estVerts = Math.min(MAX_VERTS, blockers.size() * 64);
        int estIdx = Math.min(MAX_VERTS * 3, blockers.size() * 144);
        b.ensure(estVerts, estIdx);
        float longest = 0f;
        for (float[] k : blockers) longest = Math.max(longest, (float) Math.hypot(k[2] - k[0], k[3] - k[1]));
        float[] pts = new float[10];
        float[] uCoords = new float[5];
        for (float[] k : blockers) {
            float dx = k[2] - k[0], dz = k[3] - k[1];
            float len = (float) Math.hypot(dx, dz);
            if (len <= 1e-4f) continue;
            if (b.vc + wallVertBudget(5, len, endFade) > MAX_VERTS) break;
            float ux = dx / len, uz = dz / len;
            if (len <= 2f * endFade) {
                if (Math.abs(longest - len) < 1e-4f) {
                    pts[0] = k[0]; pts[1] = k[1];
                    pts[2] = k[2]; pts[3] = k[3];
                    uCoords[0] = 0f;
                    uCoords[1] = len / period;
                    extrudeWallPrism(b, pts, uCoords, 2, height, endFade);
                } else {
                    float mx = k[0] + ux * (len * 0.5f), mz = k[1] + uz * (len * 0.5f);
                    pts[0] = k[0]; pts[1] = k[1];
                    pts[2] = mx;   pts[3] = mz;
                    pts[4] = mx;   pts[5] = mz;
                    pts[6] = k[2]; pts[7] = k[3];
                    uCoords[0] = 0f;
                    uCoords[1] = endFade / period;
                    uCoords[2] = (longest - endFade) / period;
                    uCoords[3] = longest / period;
                    extrudeWallPrism(b, pts, uCoords, 4, height, endFade);
                }
                continue;
            }
            float minEdge = Math.min(0.7f, len * 0.25f);
            int nPeriods = Math.max(0, (int) Math.ceil((longest - len + 2f * (minEdge - endFade)) / period));
            float edge = endFade + (nPeriods * period - (longest - len)) * 0.5f;
            if (2f * edge >= len * 0.9f && nPeriods > 0) {
                float prevEdge = endFade + ((nPeriods - 1) * period - (longest - len)) * 0.5f;
                if (prevEdge >= 0.35f) edge = prevEdge;
            }
            if (2f * edge >= len * 0.9f) edge = Math.min(endFade, len * 0.25f);
            float x1 = k[0] + ux * edge, z1 = k[1] + uz * edge;
            float x2 = k[2] - ux * edge, z2 = k[3] - uz * edge;
            pts[0] = k[0]; pts[1] = k[1];
            pts[2] = x1;   pts[3] = z1;
            pts[4] = x2;   pts[5] = z2;
            pts[6] = x2;   pts[7] = z2;
            pts[8] = k[2]; pts[9] = k[3];
            uCoords[0] = 0f;
            uCoords[1] = endFade / period;
            uCoords[2] = (endFade + (len - 2f * edge)) / period;
            uCoords[3] = (longest - endFade) / period;
            uCoords[4] = longest / period;
            extrudeWallPrism(b, pts, uCoords, 5, height, endFade);
        }
        MapMesh mesh = b.finish(originXm, originYm, cosLat);
        mesh.lengthM = longest;
        mesh.anchors = new float[blockers.size() * 2];
        for (int i = 0; i < blockers.size(); i++) {
            float[] k = blockers.get(i);
            mesh.anchors[i * 2] = k.length >= 6 ? k[4] : (k[0] + k[2]) / 2f;
            mesh.anchors[i * 2 + 1] = k.length >= 6 ? k[5] : (k[1] + k[3]) / 2f;
        }
        return mesh;
    }

    /**
     * Extrudes a sculpted 3D holographic wall along a polyline in (east, north) space:
     * <ol>
     *   <li>Outward CCW left and right tapered chevron side faces ({@link #WALL_BASE_HALF_THICK_M} to
     *       {@link #WALL_TOP_HALF_THICK_M})</li>
     *   <li>Outward +Y luminous top crest rail cap connecting the left and right top edges</li>
     *   <li>Outward +Y feathered luminous ground base apron ({@link #WALL_APRON_HALF_WIDTH_M}) at
     *       {@link #WALL_APRON_Y}</li>
     *   <li>Interior 3D volumetric cross-fins (outward -T and +T CCW faces) spaced every
     *       {@link #WALL_FIN_SPACING_M} m so 75°–90° grazing/side-on views stay solid and readable</li>
     * </ol>
     * Consecutive coincident points (length &lt;= 1e-4 m) act as UV seams without emitting interior faces.
     * Indices are emitted in painter's order (apron → cross-fins → chevron sides → top crest rail).
     */
    private static void extrudeWallPrism(Builder b, float[] pts, float[] uCoords, int count, float height, float endFade) {
        if (count < 2 || b.vc + count * 8 > MAX_VERTS) return;
        float[] segDx = new float[count - 1];
        float[] segDz = new float[count - 1];
        float[] segLen = new float[count - 1];
        boolean[] segValid = new boolean[count - 1];
        int validSegs = 0;
        int lastValidSeg = -1;
        float totalLen = 0f;
        for (int i = 0; i < count - 1; i++) {
            float dx = pts[(i + 1) * 2] - pts[i * 2];
            float dz = pts[(i + 1) * 2 + 1] - pts[i * 2 + 1];
            float len = (float) Math.hypot(dx, dz);
            if (len > 1e-4f) {
                segDx[i] = dx / len;
                segDz[i] = dz / len;
                segLen[i] = len;
                segValid[i] = true;
                validSegs++;
                lastValidSeg = i;
                totalLen += len;
            }
        }
        if (validSegs == 0) return;

        int finCount = Math.min(wallFinCount(totalLen, endFade), (MAX_VERTS - b.vc - count * 8) / 4);
        int needVerts = count * 8 + finCount * 4;
        int needIdx = validSegs * 24 + finCount * 12;
        b.ensure(needVerts, needIdx);

        // Compute mitered left normals per vertex once for side faces, top rail cap, and ground base apron.
        float[] mitNx = new float[count];
        float[] mitNz = new float[count];
        int prevValid = -1;
        for (int i = 0; i < count; i++) {
            int nextValid = -1;
            for (int k = i; k < count - 1; k++) {
                if (segValid[k]) {
                    nextValid = k;
                    break;
                }
            }
            float nx, nz;
            if (prevValid >= 0 && nextValid >= 0) {
                float n0x = -segDz[prevValid], n0z = segDx[prevValid];
                float n1x = -segDz[nextValid], n1z = segDx[nextValid];
                float mx = n0x + n1x, mz = n0z + n1z;
                float ml = (float) Math.hypot(mx, mz);
                if (ml > 1e-4f) {
                    mx /= ml;
                    mz /= ml;
                    float k = 1f / Math.max(0.5f, mx * n0x + mz * n0z);
                    nx = mx * k;
                    nz = mz * k;
                } else {
                    nx = n0x;
                    nz = n0z;
                }
            } else {
                int s = nextValid >= 0 ? nextValid : prevValid;
                nx = -segDz[s];
                nz = segDx[s];
            }
            mitNx[i] = nx;
            mitNz[i] = nz;
            if (i < count - 1 && segValid[i]) prevValid = i;
        }

        // 1. Side chevron face vertices (vertex 0 stays at polyline start with u = uCoords[0])
        int sideBase = b.vc;
        for (int i = 0; i < count; i++) {
            float nx = mitNx[i], nz = mitNz[i];
            float bx = nx * WALL_BASE_HALF_THICK_M, bz = nz * WALL_BASE_HALF_THICK_M;
            float tx = nx * WALL_TOP_HALF_THICK_M, tz = nz * WALL_TOP_HALF_THICK_M;
            float x = pts[i * 2], z = pts[i * 2 + 1], u = uCoords[i];
            b.vert(-(x + bx), WALL_BASE_Y, z + bz, u, WALL_SIDE_V_BOT);
            b.vert(-(x + tx), height,      z + tz, u, WALL_SIDE_V_TOP);
            b.vert(-(x - bx), WALL_BASE_Y, z - bz, u, WALL_SIDE_V_BOT);
            b.vert(-(x - tx), height,      z - tz, u, WALL_SIDE_V_TOP);
        }

        // 2. Luminous top crest rail cap vertices (+Y outward)
        int topBase = b.vc;
        for (int i = 0; i < count; i++) {
            float nx = mitNx[i], nz = mitNz[i];
            float tx = nx * WALL_TOP_HALF_THICK_M, tz = nz * WALL_TOP_HALF_THICK_M;
            float x = pts[i * 2], z = pts[i * 2 + 1], u = uCoords[i];
            b.vert(-(x + tx), height, z + tz, u, WALL_TOP_CAP_V_LEFT);
            b.vert(-(x - tx), height, z - tz, u, WALL_TOP_CAP_V_RIGHT);
        }

        // 3. Feathered ground base apron vertices (+Y outward, cleanly above road/route/border layers)
        int apronBase = b.vc;
        for (int i = 0; i < count; i++) {
            float nx = mitNx[i], nz = mitNz[i];
            float ax = nx * WALL_APRON_HALF_WIDTH_M, az = nz * WALL_APRON_HALF_WIDTH_M;
            float x = pts[i * 2], z = pts[i * 2 + 1], u = uCoords[i];
            b.vert(-(x + ax), WALL_APRON_Y, z + az, u, WALL_APRON_V_LEFT);
            b.vert(-(x - ax), WALL_APRON_Y, z - az, u, WALL_APRON_V_RIGHT);
        }

        // 4. 3D volumetric cross-fin vertices (-T and +T outward faces)
        int finBase = b.vc;
        if (finCount > 0) {
            float margin = Math.min(totalLen * 0.25f, Math.max(0.5f, endFade * 0.55f));
            float bodySpan = Math.max(0f, totalLen - 2f * margin);
            float fbw = WALL_BASE_HALF_THICK_M * WALL_FIN_INSET;
            float ftw = WALL_TOP_HALF_THICK_M * WALL_FIN_INSET;
            float finTopY = Math.max(WALL_BASE_Y + 0.05f, height - 0.01f);
            int segIdx = 0;
            float segStartS = 0f;
            while (segIdx < count - 1 && !segValid[segIdx]) segIdx++;
            for (int f = 0; f < finCount; f++) {
                float targetS = finCount == 1
                        ? totalLen * 0.5f
                        : margin + bodySpan * f / (finCount - 1);
                while (segIdx < count - 1) {
                    if (!segValid[segIdx]) {
                        segIdx++;
                        continue;
                    }
                    if (segStartS + segLen[segIdx] >= targetS - 1e-4f) break;
                    segStartS += segLen[segIdx];
                    segIdx++;
                    while (segIdx < count - 1 && !segValid[segIdx]) segIdx++;
                }
                if (segIdx >= count - 1 || !segValid[segIdx]) {
                    segIdx = lastValidSeg;
                    segStartS = totalLen - segLen[lastValidSeg];
                }
                float sl = segLen[segIdx];
                float t = sl > 1e-6f ? Math.max(0f, Math.min(1f, (targetS - segStartS) / sl)) : 0.5f;
                float fx = pts[segIdx * 2] + (pts[(segIdx + 1) * 2] - pts[segIdx * 2]) * t;
                float fz = pts[segIdx * 2 + 1] + (pts[(segIdx + 1) * 2 + 1] - pts[segIdx * 2 + 1]) * t;
                float fu = uCoords[segIdx] + (uCoords[segIdx + 1] - uCoords[segIdx]) * t;
                float fnx = -segDz[segIdx], fnz = segDx[segIdx];
                float bx = fnx * fbw, bz = fnz * fbw;
                float tx = fnx * ftw, tz = fnz * ftw;
                b.vert(-(fx + bx), WALL_BASE_Y, fz + bz, fu, WALL_FIN_V_BOT);
                b.vert(-(fx + tx), finTopY,     fz + tz, fu, WALL_FIN_V_TOP);
                b.vert(-(fx - bx), WALL_BASE_Y, fz - bz, fu, WALL_FIN_V_BOT);
                b.vert(-(fx - tx), finTopY,     fz - tz, fu, WALL_FIN_V_TOP);
            }
        }

        // Emit indices in painter's order for depthWrite=false transparent compositing:
        // (a) Ground base apron (+Y CCW)
        for (int i = 0; i < count - 1; i++) {
            if (!segValid[i]) continue;
            int a = apronBase + i * 2;
            int n = a + 2;
            b.tri(a, a + 1, n + 1);
            b.tri(a, n + 1, n);
        }
        // (b) Interior 3D cross-fins (-T and +T outward CCW; back-face culling ensures only 1 side draws)
        for (int f = 0; f < finCount; f++) {
            int a = finBase + f * 4;
            // Facing -T (toward approaching car)
            b.tri(a, a + 2, a + 3);
            b.tri(a, a + 3, a + 1);
            // Facing +T (reverse view)
            b.tri(a, a + 1, a + 3);
            b.tri(a, a + 3, a + 2);
        }
        // (c) Left & right tapered chevron side faces (outward CCW)
        for (int i = 0; i < count - 1; i++) {
            if (!segValid[i]) continue;
            int a = sideBase + i * 4;
            int n = a + 4;
            // Left outward face (CCW)
            b.tri(a, a + 1, n + 1);
            b.tri(a, n + 1, n);
            // Right outward face (CCW)
            b.tri(a + 2, n + 2, n + 3);
            b.tri(a + 2, n + 3, a + 3);
        }
        // (d) Luminous top crest rail cap (+Y CCW)
        for (int i = 0; i < count - 1; i++) {
            if (!segValid[i]) continue;
            int a = topBase + i * 2;
            int n = a + 2;
            b.tri(a, a + 1, n + 1);
            b.tri(a, n + 1, n);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Buildings

    // Buildings must never pop in or out when a snapshot is rebuilt around the car. map_buildings.mat fades them to nothing
    // at SHADER_FADE_END_M from the *car* (keep the two in step), but the mesh is centred on the snapshot origin, which
    // trails the car by up to SNAPSHOT_REBUILD_M (MapTileStore.REBUILD_DIST_M) before the next rebuild. So the mesh edge,
    // seen from the car, can be as near as BUILDING_RADIUS_M - SNAPSHOT_REBUILD_M: that has to be past the fade, with some
    // slack for a rebuild that is late (tiles still loading, the build itself taking a moment at speed).
    static final float SHADER_FADE_END_M = 172f;      // smoothstep(95, 172, r) in map_buildings.mat
    static final float SNAPSHOT_REBUILD_M = 100f;     // MapTileStore.REBUILD_DIST_M
    static final float BUILDING_EDGE_SLACK_M = 28f;
    static final float BUILDING_RADIUS_M = SHADER_FADE_END_M + SNAPSHOT_REBUILD_M + BUILDING_EDGE_SLACK_M; // 300 m, from the snapshot origin
    // Unlit flat colour: vertices are cheap here (<= ~25k of 60k), the cost is fill. The cap is generous so that a dense
    // street grid still reaches the fade horizon, because a budget cut nearer than that pops buildings just like a radius does.
    static final int MAX_BUILDING_TRIS = 14000;
    static final float BUILDING_ROAD_GAP_M = 3.0f;    // clear of the road's edge (not its centre line)
    private static final float MAX_BUILDING_H = 5f, MIN_BUILDING_H = 2f;

    /**
     * Low, flat-shaded, extruded footprints from the vector tile's building layer: roofs and walls, merged into one
     * mesh, at most {@link #MAX_BUILDING_TRIS} triangles (the nearest buildings win), none within a few metres of a
     * road so that nothing stands where the car or the guidance goes. Colours come from three palette slots
     * (roof, wall lit, wall in shade). {@code ages} (per building, nullable) is as for roads.
     *
     * <p>Reaches {@link #BUILDING_RADIUS_M}, beyond the shader's fade-out even when the car has driven
     * {@link #SNAPSHOT_REBUILD_M} from the origin, so buildings that a rebuild adds or drops are always invisible at that moment;
     * buildings that stay keep age -1 (shown at once) so they never grow again.
     */
    static MapMesh buildBuildings(double originXm, double originYm, double cosLat, List<float[]> footprints, float[] heights,
                                  float[] ages, List<RoadGraph.Line> roads) {
        // road segments in a coarse grid for the clearance test
        final float cell = 40f;
        java.util.HashMap<Long, List<float[]>> grid = new java.util.HashMap<>();
        for (RoadGraph.Line l : roads) {
            float gap = halfWidth(l) + BUILDING_ROAD_GAP_M;
            for (int i = 0; i + 3 < l.xy.length; i += 2) {
                float ax = l.xy[i], ay = l.xy[i + 1], bx = l.xy[i + 2], by = l.xy[i + 3];
                int x0 = (int) Math.floor((Math.min(ax, bx) - gap) / cell), x1 = (int) Math.floor((Math.max(ax, bx) + gap) / cell);
                int y0 = (int) Math.floor((Math.min(ay, by) - gap) / cell), y1 = (int) Math.floor((Math.max(ay, by) + gap) / cell);
                for (int gx = x0; gx <= x1; gx++) {
                    for (int gy = y0; gy <= y1; gy++) {
                        grid.computeIfAbsent(((long) gx << 32) ^ (gy & 0xffffffffL), k -> new ArrayList<>(4)).add(new float[]{ax, ay, bx, by, gap});
                    }
                }
            }
        }
        // nearest first
        int n = footprints.size();
        Integer[] order = new Integer[n];
        float[] dist = new float[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
            float[] f = footprints.get(i);
            float cx = 0f, cy = 0f;
            for (int k = 0; k < f.length; k += 2) { cx += f[k]; cy += f[k + 1]; }
            dist[i] = (float) Math.hypot(cx / (f.length / 2), cy / (f.length / 2));
        }
        java.util.Arrays.sort(order, (x, y) -> Float.compare(dist[x], dist[y]));
        // the nearest ones win the triangle budget, but they are drawn far to near: the buildings blend (they write no depth), so
        // a near one has to land on top of a far one
        List<Integer> kept = new ArrayList<>();
        int tris = 0, verts = 0;
        for (int oi = 0; oi < n; oi++) {
            int i = order[oi];
            if (dist[i] > BUILDING_RADIUS_M) break;
            float[] f = footprints.get(i);
            if (f.length < 6 || !clearOfRoads(f, grid, cell)) continue;
            int pts = f.length / 2;
            int cost = (pts - 2) + 2 * pts;
            if (tris + cost > MAX_BUILDING_TRIS || verts + 5 * pts > MAX_VERTS) continue;
            tris += cost;
            verts += 5 * pts;
            kept.add(i);
        }
        Builder b = new Builder();
        for (int k = kept.size() - 1; k >= 0; k--) {
            int i = kept.get(k);
            float h = Math.max(MIN_BUILDING_H, Math.min(MAX_BUILDING_H, heights[i] * 0.22f + 1f));
            extrude(b, footprints.get(i), h, ageOf(ages, i));
        }
        return b.finish(originXm, originYm, cosLat);
    }

    private static boolean clearOfRoads(float[] f, java.util.HashMap<Long, List<float[]>> grid, float cell) {
        int pts = f.length / 2;
        for (int k = 0; k < pts; k++) {
            float ax = f[k * 2], ay = f[k * 2 + 1], bx = f[((k + 1) % pts) * 2], by = f[((k + 1) % pts) * 2 + 1];
            // sample the edge: its ends and a point every ~4 m
            int steps = Math.max(1, (int) (Math.hypot(bx - ax, by - ay) / 4f));
            for (int s = 0; s <= steps; s++) {
                float x = ax + (bx - ax) * s / steps, y = ay + (by - ay) * s / steps;
                List<float[]> segs = grid.get(((long) (int) Math.floor(x / cell) << 32) ^ ((int) Math.floor(y / cell) & 0xffffffffL));
                if (segs == null) continue;
                for (float[] sg : segs) {
                    float vx = sg[2] - sg[0], vy = sg[3] - sg[1], l2 = vx * vx + vy * vy;
                    float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((x - sg[0]) * vx + (y - sg[1]) * vy) / l2));
                    if (Math.hypot(x - sg[0] - t * vx, y - sg[1] - t * vy) < sg[4]) return false;
                }
            }
        }
        return true;
    }

    /** Roof (ear-clipped) and walls of one footprint, flat colours. False if the footprint is not usable. */
    private static boolean extrude(Builder b, float[] f, float h, float ageS) {
        int n = f.length / 2;
        // counter-clockwise (seen from above, east = +x, north = +y)
        double area = 0;
        for (int i = 0; i < n; i++) area += (double) f[i * 2] * f[((i + 1) % n) * 2 + 1] - (double) f[((i + 1) % n) * 2] * f[i * 2 + 1];
        if (Math.abs(area) < 40.0) return false; // under 20 m2: a shed
        float[] xs = new float[n], ys = new float[n];
        for (int i = 0; i < n; i++) {
            int k = area > 0 ? i : n - 1 - i;
            xs[i] = f[k * 2];
            ys[i] = f[k * 2 + 1];
        }
        int[] tri = earClip(xs, ys);
        if (tri == null) return false;
        b.ensure(5 * n, 3 * n * 3);
        float uRoof = (PAL_ROOF + 0.5f) / 16f;
        int base = b.vc;
        for (int i = 0; i < n; i++) b.vert(-xs[i], h, ys[i], uRoof, revealV(ageS, (float) Math.hypot(xs[i], ys[i])));
        for (int i = 0; i + 2 < tri.length; i += 3) b.tri(base + tri[i], base + tri[i + 1], base + tri[i + 2]);
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            float dx = xs[j] - xs[i], dy = ys[j] - ys[i], len = (float) Math.hypot(dx, dy);
            if (len < 0.05f) continue;
            // outward normal of a counter-clockwise ring is (dy, -dx); light comes from the south-west
            float nx = dy / len, ny = -dx / len;
            int slot = nx * -0.55f + ny * -0.83f > 0.05f ? PAL_WALL_LIT : PAL_WALL_SHADE;
            float u = (slot + 0.5f) / 16f;
            float v0 = revealV(ageS, (float) Math.hypot(xs[i], ys[i])), v1 = revealV(ageS, (float) Math.hypot(xs[j], ys[j]));
            int a = b.vc;
            b.vert(-xs[i], 0f, ys[i], u, v0);
            b.vert(-xs[i], h, ys[i], u, v0);
            b.vert(-xs[j], 0f, ys[j], u, v1);
            b.vert(-xs[j], h, ys[j], u, v1);
            b.tri(a, a + 2, a + 3);
            b.tri(a, a + 3, a + 1);
        }
        return true;
    }

    /** Ear clipping of a simple counter-clockwise polygon; null if it is degenerate. Indices into the arrays. */
    static int[] earClip(float[] xs, float[] ys) {
        int n = xs.length;
        if (n < 3) return null;
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        int[] out = new int[(n - 2) * 3];
        int oc = 0, left = n, guard = 0;
        int at = 0;
        while (left > 3 && guard++ < n * n) {
            boolean clipped = false;
            for (int tries = 0; tries < left; tries++) {
                int i0 = idx[(at + left - 1) % left], i1 = idx[at % left], i2 = idx[(at + 1) % left];
                float cross = (xs[i1] - xs[i0]) * (ys[i2] - ys[i0]) - (ys[i1] - ys[i0]) * (xs[i2] - xs[i0]);
                boolean ear = cross > 1e-4f;
                if (ear) {
                    for (int k = 0; k < left && ear; k++) {
                        int v = idx[k];
                        if (v == i0 || v == i1 || v == i2) continue;
                        if (inTriangle(xs[v], ys[v], xs[i0], ys[i0], xs[i1], ys[i1], xs[i2], ys[i2])) ear = false;
                    }
                }
                if (ear) {
                    out[oc++] = i0;
                    out[oc++] = i1;
                    out[oc++] = i2;
                    for (int k = at % left; k < left - 1; k++) idx[k] = idx[k + 1];
                    left--;
                    clipped = true;
                    break;
                }
                at = (at + 1) % left;
            }
            if (!clipped) return null;
        }
        if (left == 3) {
            out[oc++] = idx[0];
            out[oc++] = idx[1];
            out[oc++] = idx[2];
        }
        return oc == out.length ? out : java.util.Arrays.copyOf(out, oc);
    }

    private static boolean inTriangle(float px, float py, float ax, float ay, float bx, float by, float cx, float cy) {
        float d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by);
        float d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy);
        float d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay);
        boolean neg = d1 < 0 || d2 < 0 || d3 < 0, pos = d1 > 0 || d2 > 0 || d3 > 0;
        return !(neg && pos);
    }
}
