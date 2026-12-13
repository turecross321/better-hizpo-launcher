package dev.hizpo.launcher;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;

import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Decodes a real OpenFreeMap tile and builds the road graph from it. Runs only with MVT_FIXTURE=path/to/z14 tile
 * (and MVT_FIXTURE_XY=x,y); nothing is downloaded by the tests.
 */
public class RealTileTest {
    @Test public void realTilesInDirectory() throws Exception {
        String dir = System.getenv("MVT_DIR");
        assumeNotNull(dir);
        java.io.File[] files = new java.io.File(dir).listFiles((d, n) -> n.matches("t_\\d+_\\d+\\.pbf"));
        for (java.io.File f : files) {
            String[] p = f.getName().replace(".pbf", "").split("_");
            int tx = Integer.parseInt(p[1]), ty = Integer.parseInt(p[2]);
            MvtDecoder.DecodedTile tile = MvtDecoder.decode(Files.readAllBytes(f.toPath()), MvtDecoder.ZOOM, tx, ty);
            List<RoadGraph.Line> lines = new ArrayList<>();
            for (MvtDecoder.RoadWay r : tile.roads) lines.add(new RoadGraph.Line(r.xy, r.roadClass, r.oneway, r.ramp, r.bridge, r.tunnel, r.name, r.ref));
            System.out.println("TILE " + tx + "," + ty);
            scenarios(tile, lines);
        }
    }

    @Test public void realTile() throws Exception {
        String path = System.getenv("MVT_FIXTURE"), xy = System.getenv("MVT_FIXTURE_XY");
        assumeNotNull(path, xy);
        int tx = Integer.parseInt(xy.split(",")[0]), ty = Integer.parseInt(xy.split(",")[1]);
        byte[] bytes = Files.readAllBytes(Paths.get(path));
        long t0 = System.nanoTime();
        MvtDecoder.DecodedTile tile = MvtDecoder.decode(bytes, MvtDecoder.ZOOM, tx, ty);
        long t1 = System.nanoTime();
        double half = (MvtDecoder.WORLD_M / (1 << MvtDecoder.ZOOM)) / 2.0 + 0.01;
        List<RoadGraph.Line> lines = new ArrayList<>();
        for (MvtDecoder.RoadWay r : tile.roads) {
            for (int i = 0; i < r.xy.length; i++) assertTrue("clipped to the tile: " + r.xy[i], Math.abs(r.xy[i]) <= half);
            lines.add(new RoadGraph.Line(r.xy, r.roadClass, r.oneway, r.ramp, r.bridge, r.tunnel, r.name, r.ref));
        }
        long t2 = System.nanoTime();
        RoadGraph g = RoadGraph.build(lines);
        long t3 = System.nanoTime();
        int rb = 0, named = 0;
        int[] deg = new int[8];
        for (RoadGraph.Edge e : g.edges) { if (e.roundabout) rb++; if (!e.name.isEmpty()) named++; }
        int[] tot = new int[8];
        int border = 0, deadInside = 0;
        for (RoadGraph.Node n : g.nodes) {
            deg[Math.min(7, n.out.size())]++;
            // distinct neighbours: a two-way edge appears in both lists, a one-way edge in one of them
            int t = 0;
            for (RoadGraph.Edge e : n.out) t++;
            for (RoadGraph.Edge e : n.in) if (e.reverse == null) t++;
            tot[Math.min(7, t)]++;
            if (t <= 1) {
                boolean onBorder = Math.abs(Math.abs(n.x) - half) < 3 || Math.abs(Math.abs(n.y) - half) < 3;
                if (onBorder) border++; else deadInside++;
            }
        }
        System.out.println("REAL total-degree histogram " + java.util.Arrays.toString(tot) + ", ends on the tile border " + border + ", dead ends inside " + deadInside);
        MapMesh mesh = MapMesh.buildRoads(0, 0, 1, lines, tile.waterways);
        long t4 = System.nanoTime();
        System.out.println("REAL decode " + (t1 - t0) / 1_000_000 + " ms, " + tile.roads.size() + " road pieces; graph "
                + (t3 - t2) / 1_000_000 + " ms: " + g.nodes.size() + " nodes, " + g.edges.size() + " edges, "
                + rb + " roundabout edges, " + named + " named; node out-degree histogram " + java.util.Arrays.toString(deg)
                + "; mesh " + mesh.vertexCount + " verts " + (t4 - t3) / 1_000_000 + " ms");
        assertTrue(g.edges.size() > 100);
        if (System.getenv("MVT_SCENARIOS") != null) scenarios(tile, lines);
    }

    /** Prints where to start a simulated drive for a real junction or roundabout: lat, lon, bearing, names. */
    private static void scenarios(MvtDecoder.DecodedTile tile, List<RoadGraph.Line> raw) {
        double lat0 = Math.toDegrees(Math.atan(Math.sinh(tile.centerYm / MvtDecoder.EARTH_R)));
        double cos = Math.cos(Math.toRadians(lat0));
        List<RoadGraph.Line> lines = new ArrayList<>();
        for (RoadGraph.Line l : raw) {
            float[] xy = new float[l.xy.length];
            for (int i = 0; i < xy.length; i++) xy[i] = (float) (l.xy[i] * cos);
            lines.add(new RoadGraph.Line(xy, l.roadClass, l.oneway, l.ramp, l.bridge, l.tunnel, l.name, l.ref));
        }
        RoadGraph g = RoadGraph.build(lines);
        int shown = 0;
        for (RoadGraph.Node n : g.nodes) {
            if (shown >= 6) break;
            for (RoadGraph.Edge in : n.in) {
                if (in.lengthM < 140f || in.name.isEmpty() || in.ramp) continue;
                if (Math.abs(RoadGraph.angleDiff(in.startBearingDeg, in.endBearingDeg)) > 6f) continue;
                if (in.roadClass == MvtDecoder.CLS_SERVICE || in.roundabout) continue;
                StringBuilder arms = new StringBuilder();
                int real = 0;
                for (RoadGraph.Edge o : n.out) {
                    if (o == in.reverse) continue;
                    real++;
                    arms.append(String.format(java.util.Locale.US, " [%s %+.0f]", o.name.isEmpty() ? "?" : o.name,
                            RoadGraph.angleDiff(in.endBearingDeg, o.startBearingDeg)));
                }
                if (real < 2) continue;
                float[] p = new float[2];
                RoadGraph.pointAt(in.xy, in.lengthM - 140f, p);
                double lon = Math.toDegrees((tile.centerXm + p[0] / cos) / MvtDecoder.EARTH_R);
                double lat = Math.toDegrees(Math.atan(Math.sinh((tile.centerYm + p[1] / cos) / MvtDecoder.EARTH_R)));
                System.out.println(String.format(java.util.Locale.US, "SCENARIO start %.6f,%.6f bearing %.0f on %s, junction 140 m ahead,%s",
                        lat, lon, in.startBearingDeg, in.name, arms));
                shown++;
                break;
            }
        }
        int ringEdges = 0, oneWayClosed = 0;
        for (RoadGraph.Edge e : g.edges) {
            if (e.roundabout) ringEdges++;
            if (e.oneway && e.from == e.to) oneWayClosed++;
        }
        for (RoadGraph.Line l : lines) {
            int m = l.xy.length;
            boolean closed = Math.hypot(l.xy[0] - l.xy[m - 2], l.xy[1] - l.xy[m - 1]) < 1.5;
            float len = RoadGraph.length(l.xy);
            if (closed && len < 400) {
                float total = 0, worst = 0, prev = Float.NaN;
                for (int i = 0; i + 3 < m; i += 2) {
                    float b = RoadGraph.bearing(l.xy[i + 2] - l.xy[i], l.xy[i + 3] - l.xy[i + 1]);
                    if (!Float.isNaN(prev)) { float d = RoadGraph.angleDiff(prev, b); total += d; worst = Math.max(worst, Math.abs(d)); }
                    prev = b;
                }
                System.out.println(String.format(java.util.Locale.US, "CLOSED line len %.0f verts %d oneway %s class %d turning %.0f sharpest %.0f name %s",
                        len, m / 2, l.oneway, l.roadClass, total, worst, l.name));
            }
        }
        System.out.println("RINGS flagged edges " + ringEdges + ", one-way closed single edges " + oneWayClosed);
        int rings = 0;
        java.util.Set<RoadGraph.Node> done = new java.util.HashSet<>();
        for (RoadGraph.Edge e : g.edges) {
            if (!e.roundabout || rings >= 4 || !done.add(e.from)) continue;
            RoadGraph.Node entry = e.from;
            for (RoadGraph.Edge in : entry.in) {
                if (in.roundabout || in.lengthM < 12f) continue;
                // 100 m back along the approach bearing from the entry (straight, as the simulated drive is)
                double rad = Math.toRadians(in.endBearingDeg);
                float sx = entry.x - (float) (100 * Math.sin(rad)), sy = entry.y - (float) (100 * Math.cos(rad));
                double lon = Math.toDegrees((tile.centerXm + sx / cos) / MvtDecoder.EARTH_R);
                double lat = Math.toDegrees(Math.atan(Math.sinh((tile.centerYm + sy / cos) / MvtDecoder.EARTH_R)));
                StringBuilder exits = new StringBuilder();
                int n = 0;
                for (RoadGraph.Edge o : entry.out) if (!o.roundabout) exits.append(" [").append(o.name.isEmpty() ? "?" : o.name).append("]");
                RoadGraph.Edge ring = e;
                for (int k = 0; k < 12; k++) {
                    for (RoadGraph.Edge o : ring.to.out) if (!o.roundabout) n++;
                    RoadGraph.Edge nx = null;
                    for (RoadGraph.Edge o : ring.to.out) if (o.roundabout) nx = o;
                    if (nx == null || nx.to == e.to) break;
                    ring = nx;
                }
                System.out.println(String.format(java.util.Locale.US, "SCENARIO ROUNDABOUT start %.6f,%.6f bearing %.0f on %s, entry 100 m ahead, %d other exits after entry; arms at entry:%s",
                        lat, lon, in.endBearingDeg, in.name.isEmpty() ? "?" : in.name, n, exits));
                rings++;
                break;
            }
        }
    }
}
