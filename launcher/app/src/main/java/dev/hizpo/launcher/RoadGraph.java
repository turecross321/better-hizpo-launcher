package dev.hizpo.launcher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A directed road graph built from decoded road polylines (local metres: x = east, y = north), for
 * map-matching and for finding the real junction or roundabout exit a navigation instruction means.
 *
 * <p>Map data only gives lines, not junctions, so this finds them: vertices that two lines share,
 * and line ends that touch the middle of another line (T-junctions, where the tile's simplification
 * dropped the through road's vertex). Lines are split there into edges. One-way lines get one edge,
 * the rest two. Roundabouts carry no flag in OpenMapTiles data, so they are recognised from their
 * shape: a short one-way cycle whose turning happens inside its edges rather than at corners.
 *
 * <p>Pure Java, built off the UI thread and immutable afterwards (except the roundabout flags, set
 * before the graph is handed out).
 */
final class RoadGraph {
    /** A decoded road centre line. */
    static final class Line {
        final float[] xy; // [x0, y0, x1, y1, ...] metres
        final int roadClass, layer;
        final boolean oneway, ramp, bridge, tunnel;
        final String name, ref;

        Line(float[] xy, int roadClass, boolean oneway, boolean ramp, boolean bridge, boolean tunnel,
             String name, String ref) {
            this(xy, roadClass, oneway, ramp, bridge, tunnel, name, ref, 0);
        }

        Line(float[] xy, int roadClass, boolean oneway, boolean ramp, boolean bridge, boolean tunnel,
             String name, String ref, int layer) {
            this.xy = xy;
            this.roadClass = roadClass;
            this.oneway = oneway;
            this.ramp = ramp;
            this.bridge = bridge;
            this.tunnel = tunnel;
            this.name = name != null ? name : "";
            this.ref = ref != null ? ref : "";
            this.layer = layer;
        }
    }

    static final class Node {
        final int id;
        final float x, y;
        final List<Edge> out = new ArrayList<>(4);
        final List<Edge> in = new ArrayList<>(4);

        Node(int id, float x, float y) {
            this.id = id;
            this.x = x;
            this.y = y;
        }
    }

    static final class Edge {
        final Node from, to;
        final float[] xy; // oriented from -> to
        final float lengthM;
        final float startBearingDeg, endBearingDeg; // 0 = north, 90 = east; measured over a few metres, not one segment
        final int roadClass, layer;
        boolean oneway;
        final boolean ramp, bridge, tunnel;
        final String name, ref;
        boolean roundabout;
        boolean suspectWrongWay;
        Edge reverse; // null for one-way edges
        int mark;     // scratch for de-duplicating searches

        Edge(Node from, Node to, float[] xy, float lengthM, Line meta) {
            this.from = from;
            this.to = to;
            this.xy = xy;
            this.lengthM = lengthM;
            this.startBearingDeg = bearingAlong(xy, true);
            this.endBearingDeg = bearingAlong(xy, false);
            this.roadClass = meta.roadClass;
            this.layer = meta.layer;
            this.oneway = meta.oneway;
            this.ramp = meta.ramp;
            this.bridge = meta.bridge;
            this.tunnel = meta.tunnel;
            this.name = meta.name;
            this.ref = meta.ref;
        }
    }

    // Tolerances, metres
    private static final float SHARE_TOL = 1.2f;   // two vertices this close are one junction
    private static final float TJUNCTION_TOL = 1.6f; // a line end this close to another line's body joins it
    private static final float MIN_EDGE = 0.4f;
    private static final float CELL = 24f;          // spatial index cell
    private static final float BEARING_SPAN = 6f;   // how far along an edge its start and end bearing are read

    final List<Node> nodes = new ArrayList<>(256);
    final List<Edge> edges = new ArrayList<>(512);
    private final Map<Long, List<Edge>> grid = new HashMap<>();
    private int stamp;

    private RoadGraph() { }

    // ---------------------------------------------------------------------------------------------------------------
    // Building

    private static final class Work {
        final Line line;
        float[] xy;
        boolean[] node;   // vertices where the line is cut into edges
        boolean[] shared; // vertices where another road meets this one (not just its own ends)
        boolean ring;     // a closed line that is a roundabout

        Work(Line line) {
            this.line = line;
            this.xy = line.xy;
            this.node = new boolean[line.xy.length / 2];
            this.shared = new boolean[line.xy.length / 2];
            node[0] = true;
            node[node.length - 1] = true;
        }
    }

    static RoadGraph build(List<Line> lines) {
        List<Work> work = new ArrayList<>(lines.size());
        for (Line l : lines) if (l.xy.length >= 4 && l.roadClass != MvtDecoder.CLS_CONSTRUCTION) work.add(new Work(l));

        markSharedVertices(work);
        joinTJunctions(work);
        splitXCrossings(work);
        markRingLines(work);

        RoadGraph g = new RoadGraph();
        g.splitIntoEdges(work);
        g.detectRoundabouts();
        g.inferDualCarriagewayOneway();
        g.indexEdges();
        return g;
    }

    private static long cellKey(int cx, int cy) {
        return ((long) cx << 32) | (cy & 0xFFFFFFFFL);
    }

    /** Vertices of different lines (on the same level, not a bridge over a road) that coincide are junctions. */
    private static void markSharedVertices(List<Work> work) {
        Map<Long, List<int[]>> cells = new HashMap<>();
        final float cell = 2f;
        for (int w = 0; w < work.size(); w++) {
            float[] xy = work.get(w).xy;
            for (int v = 0; v * 2 + 1 < xy.length; v++) {
                long key = cellKey((int) Math.floor(xy[v * 2] / cell), (int) Math.floor(xy[v * 2 + 1] / cell));
                cells.computeIfAbsent(key, k -> new ArrayList<>(2)).add(new int[]{w, v});
            }
        }
        float tol2 = SHARE_TOL * SHARE_TOL;
        for (int w = 0; w < work.size(); w++) {
            Work a = work.get(w);
            for (int v = 0; v * 2 + 1 < a.xy.length; v++) {
                float x = a.xy[v * 2], y = a.xy[v * 2 + 1];
                int cx = (int) Math.floor(x / cell), cy = (int) Math.floor(y / cell);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        List<int[]> bucket = cells.get(cellKey(cx + dx, cy + dy));
                        if (bucket == null) continue;
                        for (int[] o : bucket) {
                            if (o[0] == w) continue;
                            Work b = work.get(o[0]);
                            if (!sameLevel(a.line, b.line)) continue;
                            float ddx = b.xy[o[1] * 2] - x, ddy = b.xy[o[1] * 2 + 1] - y;
                            if (ddx * ddx + ddy * ddy <= tol2) {
                                a.node[v] = true;
                                b.node[o[1]] = true;
                                a.shared[v] = true;
                                b.shared[o[1]] = true;
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean sameLevel(Line a, Line b) {
        return a.layer == b.layer && a.bridge == b.bridge && a.tunnel == b.tunnel;
    }

    private static final class Insert {
        final int seg;
        final float t, x, y;

        Insert(int seg, float t, float x, float y) {
            this.seg = seg;
            this.t = t;
            this.x = x;
            this.y = y;
        }
    }

    /**
     * A side road whose end touches the body of a through road, with no vertex on the through road
     * there (the tile's simplification drops collinear ones), gets one: the through road is split.
     */
    private static void joinTJunctions(List<Work> work) {
        // segment index
        final float cell = 8f;
        Map<Long, List<int[]>> segs = new HashMap<>();
        for (int w = 0; w < work.size(); w++) {
            float[] xy = work.get(w).xy;
            for (int s = 0; s + 3 < xy.length; s += 2) {
                int x0 = (int) Math.floor(Math.min(xy[s], xy[s + 2]) / cell), x1 = (int) Math.floor(Math.max(xy[s], xy[s + 2]) / cell);
                int y0 = (int) Math.floor(Math.min(xy[s + 1], xy[s + 3]) / cell), y1 = (int) Math.floor(Math.max(xy[s + 1], xy[s + 3]) / cell);
                if ((x1 - x0 + 1) * (y1 - y0 + 1) > 400) continue; // absurdly long segment, not a road we can join to
                for (int cx = x0; cx <= x1; cx++) {
                    for (int cy = y0; cy <= y1; cy++) {
                        segs.computeIfAbsent(cellKey(cx, cy), k -> new ArrayList<>(2)).add(new int[]{w, s / 2});
                    }
                }
            }
        }
        Map<Work, List<Insert>> inserts = new HashMap<>();
        float tol2 = TJUNCTION_TOL * TJUNCTION_TOL;
        for (int w = 0; w < work.size(); w++) {
            Work a = work.get(w);
            int n = a.xy.length / 2;
            for (int end = 0; end < 2; end++) {
                int v = end == 0 ? 0 : n - 1;
                float x = a.xy[v * 2], y = a.xy[v * 2 + 1];
                int cx = (int) Math.floor(x / cell), cy = (int) Math.floor(y / cell);
                Map<Integer, Insert> bestPerLine = null;
                Map<Integer, Float> bestDistPerLine = null;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        List<int[]> bucket = segs.get(cellKey(cx + dx, cy + dy));
                        if (bucket == null) continue;
                        for (int[] sg : bucket) {
                            if (sg[0] == w) continue;
                            Work b = work.get(sg[0]);
                            if (!sameLevel(a.line, b.line)) continue;
                            int s = sg[1] * 2;
                            float ax = b.xy[s], ay = b.xy[s + 1], bx = b.xy[s + 2], by = b.xy[s + 3];
                            float vx = bx - ax, vy = by - ay;
                            float len2 = vx * vx + vy * vy;
                            if (len2 < 0.01f) continue;
                            float t = Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / len2));
                            float qx = ax + t * vx, qy = ay + t * vy;
                            float d2 = (x - qx) * (x - qx) + (y - qy) * (y - qy);
                            if (d2 > tol2) continue;
                            float segLen = (float) Math.sqrt(len2);
                            if (t * segLen < SHARE_TOL || (1f - t) * segLen < SHARE_TOL) {
                                int bv = sg[1] + (t > 0.5f ? 1 : 0);
                                b.shared[bv] = true;
                                b.node[bv] = true;
                                a.shared[v] = true;
                                a.node[v] = true;
                                continue;
                            }
                            if (bestPerLine == null) {
                                bestPerLine = new HashMap<>(4);
                                bestDistPerLine = new HashMap<>(4);
                            }
                            Float prev = bestDistPerLine.get(sg[0]);
                            if (prev == null || d2 < prev) {
                                bestDistPerLine.put(sg[0], d2);
                                bestPerLine.put(sg[0], new Insert(sg[1], t, qx, qy));
                            }
                        }
                    }
                }
                if (bestPerLine != null) {
                    for (Map.Entry<Integer, Insert> be : bestPerLine.entrySet()) {
                        inserts.computeIfAbsent(work.get(be.getKey()), k -> new ArrayList<>(2)).add(be.getValue());
                        a.shared[v] = true;
                    }
                }
            }
        }
        for (Map.Entry<Work, List<Insert>> en : inserts.entrySet()) {
            Work b = en.getKey();
            List<Insert> list = en.getValue();
            list.sort(Comparator.<Insert>comparingInt(i -> i.seg).thenComparingDouble(i -> i.t));
            int n = b.xy.length / 2;
            float[] nxy = new float[b.xy.length + list.size() * 2];
            boolean[] nnode = new boolean[n + list.size()];
            boolean[] nshared = new boolean[n + list.size()];
            int o = 0, li = 0;
            for (int v = 0; v < n; v++) {
                nxy[o * 2] = b.xy[v * 2];
                nxy[o * 2 + 1] = b.xy[v * 2 + 1];
                nshared[o] = b.shared[v];
                nnode[o++] = b.node[v];
                while (li < list.size() && list.get(li).seg == v) {
                    Insert in = list.get(li++);
                    nxy[o * 2] = in.x;
                    nxy[o * 2 + 1] = in.y;
                    nshared[o] = true;
                    nnode[o++] = true;
                }
            }
            b.xy = nxy;
            b.node = nnode;
            b.shared = nshared;
        }
        // the touching ends themselves are junctions too
        for (Work a : work) {
            a.node[0] = true;
            a.node[a.node.length - 1] = true;
        }
    }

    private void splitIntoEdges(List<Work> work) {
        Map<Long, List<Node>> nodeGrid = new HashMap<>();
        for (Work w : work) {
            int n = w.xy.length / 2;
            int startV = 0;
            Node startNode = nodeAt(w.xy[0], w.xy[1], nodeGrid);
            for (int v = 1; v < n; v++) {
                if (!w.node[v]) continue;
                Node endNode = nodeAt(w.xy[v * 2], w.xy[v * 2 + 1], nodeGrid);
                float[] part = Arrays.copyOfRange(w.xy, startV * 2, v * 2 + 2);
                addEdge(startNode, endNode, part, w.line, w.ring);
                startV = v;
                startNode = endNode;
            }
        }
    }

    private Node nodeAt(float x, float y, Map<Long, List<Node>> nodeGrid) {
        final float cell = 2f;
        int cx = (int) Math.floor(x / cell), cy = (int) Math.floor(y / cell);
        Node best = null;
        float best2 = SHARE_TOL * SHARE_TOL;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                List<Node> bucket = nodeGrid.get(cellKey(cx + dx, cy + dy));
                if (bucket == null) continue;
                for (Node n : bucket) {
                    float d2 = (n.x - x) * (n.x - x) + (n.y - y) * (n.y - y);
                    if (d2 <= best2) {
                        best2 = d2;
                        best = n;
                    }
                }
            }
        }
        if (best != null) return best;
        Node created = new Node(nodes.size(), x, y);
        nodes.add(created);
        nodeGrid.computeIfAbsent(cellKey(cx, cy), k -> new ArrayList<>(2)).add(created);
        return created;
    }

    private void addEdge(Node a, Node b, float[] xy, Line line, boolean ring) {
        float len = length(xy);
        if (len < MIN_EDGE) return;
        if (a == b && len < 8f && !ring) return; // a dead-end stub that loops onto itself
        // a roundabout is one way round, whatever the tile says
        Line meta = ring ? new Line(xy, line.roadClass, true, line.ramp, line.bridge, line.tunnel, line.name, line.ref, line.layer) : line;
        Edge fwd = new Edge(a, b, xy, len, meta);
        if (ring) fwd.roundabout = true;
        a.out.add(fwd);
        b.in.add(fwd);
        edges.add(fwd);
        if (!meta.oneway) {
            Edge rev = new Edge(b, a, reversed(xy), len, meta);
            fwd.reverse = rev;
            rev.reverse = fwd;
            b.out.add(rev);
            a.in.add(rev);
            edges.add(rev);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Roundabouts

    private static final float RING_MAX_LEN = 300f, RING_MIN_LEN = 14f;

    /** Traffic keeps to the right (as in Finland and Sweden), so roundabouts run anticlockwise. */
    static boolean rightHandTraffic = true;

    /**
     * OpenMapTiles has no roundabout flag and only marks one-way where the tag says so, so a roundabout arrives as a
     * closed line, often "two-way", in either direction. A closed line of roundabout size that turns one way all the
     * way round, gently, and that at least two roads meet, is one: it is made one-way in the direction of traffic.
     * A loop with a single road on it (a turning circle) is not.
     */
    private static void splitXCrossings(List<Work> work) {
        final float cell = 12f;
        Map<Long, List<int[]>> segs = new HashMap<>();
        for (int w = 0; w < work.size(); w++) {
            float[] xy = work.get(w).xy;
            for (int s = 0; s + 3 < xy.length; s += 2) {
                int x0 = (int) Math.floor(Math.min(xy[s], xy[s + 2]) / cell), x1 = (int) Math.floor(Math.max(xy[s], xy[s + 2]) / cell);
                int y0 = (int) Math.floor(Math.min(xy[s + 1], xy[s + 3]) / cell), y1 = (int) Math.floor(Math.max(xy[s + 1], xy[s + 3]) / cell);
                if ((x1 - x0 + 1) * (y1 - y0 + 1) > 400) continue;
                for (int cx = x0; cx <= x1; cx++) {
                    for (int cy = y0; cy <= y1; cy++) {
                        segs.computeIfAbsent(cellKey(cx, cy), k -> new ArrayList<>(4)).add(new int[]{w, s / 2});
                    }
                }
            }
        }
        Map<Work, List<Insert>> inserts = new HashMap<>();
        java.util.HashSet<Long> seenPairs = new java.util.HashSet<>();
        for (List<int[]> bucket : segs.values()) {
            int m = bucket.size();
            if (m < 2) continue;
            for (int i = 0; i < m; i++) {
                int[] sa = bucket.get(i);
                Work a = work.get(sa[0]);
                int ia = sa[1] * 2;
                float ax = a.xy[ia], ay = a.xy[ia + 1], bx = a.xy[ia + 2], by = a.xy[ia + 3];
                float ux = bx - ax, uy = by - ay;
                float lenA = (float) Math.hypot(ux, uy);
                if (lenA < 0.2f) continue;
                for (int j = i + 1; j < m; j++) {
                    int[] sb = bucket.get(j);
                    if (sa[0] == sb[0]) continue;
                    int loW = Math.min(sa[0], sb[0]), hiW = Math.max(sa[0], sb[0]);
                    int loS = sa[0] < sb[0] ? sa[1] : sb[1], hiS = sa[0] < sb[0] ? sb[1] : sa[1];
                    long pairKey = (((long) loW << 14 | loS) << 30) | ((long) hiW << 14 | hiS);
                    if (!seenPairs.add(pairKey)) continue;
                    Work b = work.get(sb[0]);
                    if (!sameLevel(a.line, b.line)) continue;
                    int ib = sb[1] * 2;
                    float cx = b.xy[ib], cy = b.xy[ib + 1], dx = b.xy[ib + 2], dy = b.xy[ib + 3];
                    if (Math.max(ax, bx) < Math.min(cx, dx) || Math.max(cx, dx) < Math.min(ax, bx)
                            || Math.max(ay, by) < Math.min(cy, dy) || Math.max(cy, dy) < Math.min(ay, by)) continue;
                    float vx = dx - cx, vy = dy - cy;
                    float lenB = (float) Math.hypot(vx, vy);
                    if (lenB < 0.2f) continue;
                    float denom = ux * vy - uy * vx;
                    if (Math.abs(denom) < 0.26f * lenA * lenB) continue; // crossing angle < 15 deg
                    float qpx = cx - ax, qpy = cy - ay;
                    float tA = (qpx * vy - qpy * vx) / denom;
                    float tB = (qpx * uy - qpy * ux) / denom;
                    if (tA < 0f || tA > 1f || tB < 0f || tB > 1f) continue;
                    float ix = ax + tA * ux, iy = ay + tA * uy;
                    boolean nearA = tA * lenA < SHARE_TOL || (1f - tA) * lenA < SHARE_TOL;
                    boolean nearB = tB * lenB < SHARE_TOL || (1f - tB) * lenB < SHARE_TOL;
                    if (nearA) {
                        int av = sa[1] + (tA > 0.5f ? 1 : 0);
                        a.node[av] = true; a.shared[av] = true;
                    } else {
                        inserts.computeIfAbsent(a, k -> new ArrayList<>(2)).add(new Insert(sa[1], tA, ix, iy));
                    }
                    if (nearB) {
                        int bv = sb[1] + (tB > 0.5f ? 1 : 0);
                        b.node[bv] = true; b.shared[bv] = true;
                    } else {
                        inserts.computeIfAbsent(b, k -> new ArrayList<>(2)).add(new Insert(sb[1], tB, ix, iy));
                    }
                }
            }
        }
        applyInserts(inserts);
    }

    private static void applyInserts(Map<Work, List<Insert>> inserts) {
        for (Map.Entry<Work, List<Insert>> en : inserts.entrySet()) {
            Work b = en.getKey();
            List<Insert> raw = en.getValue();
            raw.sort(Comparator.<Insert>comparingInt(i -> i.seg).thenComparingDouble(i -> i.t));
            List<Insert> list = new ArrayList<>(raw.size());
            for (Insert in : raw) {
                if (!list.isEmpty()) {
                    Insert last = list.get(list.size() - 1);
                    if (last.seg == in.seg && Math.hypot(last.x - in.x, last.y - in.y) < 0.3f) continue;
                }
                list.add(in);
            }
            int n = b.xy.length / 2;
            float[] nxy = new float[b.xy.length + list.size() * 2];
            boolean[] nnode = new boolean[n + list.size()];
            boolean[] nshared = new boolean[n + list.size()];
            int o = 0, li = 0;
            for (int v = 0; v < n; v++) {
                nxy[o * 2] = b.xy[v * 2];
                nxy[o * 2 + 1] = b.xy[v * 2 + 1];
                nshared[o] = b.shared[v];
                nnode[o++] = b.node[v];
                while (li < list.size() && list.get(li).seg == v) {
                    Insert in = list.get(li++);
                    nxy[o * 2] = in.x;
                    nxy[o * 2 + 1] = in.y;
                    nshared[o] = true;
                    nnode[o++] = true;
                }
            }
            b.xy = nxy;
            b.node = nnode;
            b.shared = nshared;
        }
    }

    private static void markRingLines(List<Work> work) {
        for (Work w : work) {
            int n = w.xy.length / 2;
            if (n < 6 || w.line.roadClass == MvtDecoder.CLS_MOTORWAY) continue;
            if (Math.hypot(w.xy[0] - w.xy[n * 2 - 2], w.xy[1] - w.xy[n * 2 - 1]) > 1.5) continue;
            float len = length(w.xy);
            if (len < RING_MIN_LEN || len > RING_MAX_LEN) continue;
            float total = 0f, sharpest = 0f, prev = Float.NaN, first = Float.NaN;
            for (int i = 0; i + 3 < w.xy.length; i += 2) {
                float dx = w.xy[i + 2] - w.xy[i], dy = w.xy[i + 3] - w.xy[i + 1];
                if (dx * dx + dy * dy < 0.04f) continue;
                float b = bearing(dx, dy);
                if (Float.isNaN(first)) first = b;
                if (!Float.isNaN(prev)) {
                    float d = angleDiff(prev, b);
                    total += d;
                    sharpest = Math.max(sharpest, Math.abs(d));
                }
                prev = b;
            }
            if (Float.isNaN(first)) continue;
            float closing = angleDiff(prev, first);
            total += closing;
            sharpest = Math.max(sharpest, Math.abs(closing));
            if (Math.abs(total) < 300f || Math.abs(total) > 430f || sharpest > 65f) continue;
            int arms = 0;
            for (int v = 0; v < n - 1; v++) if (w.shared[v] || (v == 0 && w.shared[n - 1])) arms++;
            if (arms < 2) continue;
            // turning clockwise is positive: traffic on the right goes anticlockwise (negative)
            boolean clockwise = total > 0f;
            if (clockwise == rightHandTraffic) {
                w.xy = reversed(w.xy);
                boolean[] node = new boolean[n], shared = new boolean[n];
                for (int v = 0; v < n; v++) {
                    node[v] = w.node[n - 1 - v];
                    shared[v] = w.shared[n - 1 - v];
                }
                w.node = node;
                w.shared = shared;
            }
            w.ring = true;
        }
    }

    private void detectRoundabouts() {
        // Pass 1: one-way rings (may be split into many short edges between arms)
        for (Edge e : new ArrayList<>(edges)) {
            if (!e.oneway || e.roundabout || e.lengthM > RING_MAX_LEN || e.roadClass == MvtDecoder.CLS_MOTORWAY) continue;
            ArrayList<Edge> path = new ArrayList<>(12);
            path.add(e);
            int[] budget = {120};
            ringSearch(e, e, e.lengthM, internalTurning(e.xy), 0, path, false, budget);
        }
        // Pass 2: multi-edge two-way rings where OpenMapTiles omitted oneway=1 (e.g., split closed rings like Laivasillankatu)
        // Search strictly in the traffic direction (anticlockwise for RHT, clockwise for LHT)
        for (Edge e : new ArrayList<>(edges)) {
            if (e.roundabout || e.oneway || !edges.contains(e) || e.lengthM > 140f || e.roadClass == MvtDecoder.CLS_MOTORWAY || e.roadClass == MvtDecoder.CLS_SERVICE) continue;
            float it = internalTurning(e.xy);
            if (rightHandTraffic ? it > 10f : it < -10f) continue; // curves the wrong way for traffic direction
            ArrayList<Edge> path = new ArrayList<>(12);
            path.add(e);
            int[] budget = {80};
            ringSearch(e, e, e.lengthM, it, 0, path, true, budget);
        }
    }

    /**
     * Depth-first search for a one-way cycle through {@code start}. A roundabout is a cycle that is short, turns one
     * way all along (about a full circle) and does most of that turning inside its edges: a one-way block loop
     * turns 90 degrees at each of four corners, which a roundabout does not.
     */
    private boolean ringSearch(Edge start, Edge cur, float len, float signedTurn, int depth, ArrayList<Edge> path, boolean allowTwoWay, int[] budget) {
        if (depth > 16 || --budget[0] <= 0) return false;
        float maxLen = allowTwoWay ? 220f : RING_MAX_LEN;
        float maxTurn = allowTwoWay ? 55f : 65f;
        float wantSign = rightHandTraffic ? -1f : 1f;
        for (Edge o : cur.to.out) {
            if (!allowTwoWay && !o.oneway) continue;
            if (o == cur.reverse) continue;
            if (o.roadClass == MvtDecoder.CLS_MOTORWAY || o.roadClass == MvtDecoder.CLS_SERVICE) continue;
            float turn = angleDiff(cur.endBearingDeg, o.startBearingDeg);
            if (Math.abs(turn) > maxTurn) continue;
            // Must turn consistently in the traffic direction (allow tiny +8 deg quantization jitter)
            if (turn * wantSign < -8f) continue;
            if (o == start) {
                if (len < RING_MIN_LEN) continue;
                // Compute EXACT polygon turning, sharpest vertex angle, and signed area directly from edge segments
                float exactTurn = 0f, sharpest = 0f, prevB = Float.NaN, firstB = Float.NaN;
                double area2 = 0.0;
                for (Edge pe : path) {
                    float[] xy = pe.xy;
                    for (int k = 0; k + 3 < xy.length; k += 2) {
                        float dx = xy[k + 2] - xy[k], dy = xy[k + 3] - xy[k + 1];
                        area2 += (double) xy[k] * xy[k + 3] - (double) xy[k + 2] * xy[k + 1];
                        if (dx * dx + dy * dy < 0.04f) continue;
                        float b = bearing(dx, dy);
                        if (Float.isNaN(firstB)) firstB = b;
                        if (!Float.isNaN(prevB)) {
                            float d = angleDiff(prevB, b);
                            exactTurn += d;
                            sharpest = Math.max(sharpest, Math.abs(d));
                        }
                        prevB = b;
                    }
                }
                if (Float.isNaN(firstB)) continue;
                float closing = angleDiff(prevB, firstB);
                exactTurn += closing;
                sharpest = Math.max(sharpest, Math.abs(closing));
                if (sharpest > maxTurn) continue;
                if (exactTurn * wantSign < 300f || exactTurn * wantSign > 430f) continue;
                double area = Math.abs(area2) * 0.5;
                double circularity = 4.0 * Math.PI * area / (len * (double) len);
                if (circularity < (allowTwoWay ? 0.55 : 0.45)) continue;
                int arms = 0;
                java.util.HashSet<Edge> ringSet = new java.util.HashSet<>(path);
                for (Edge pe : path) if (pe.reverse != null) ringSet.add(pe.reverse);
                for (Edge pe : path) {
                    boolean hasExt = false;
                    for (Edge x : pe.from.out) if (!ringSet.contains(x)) { hasExt = true; break; }
                    if (!hasExt) for (Edge x : pe.from.in) if (!ringSet.contains(x)) { hasExt = true; break; }
                    if (hasExt) arms++;
                }
                if (arms < 2) continue;
                markCycleAsRoundabout(path);
                return true;
            }
            if (len + o.lengthM > maxLen || o.roundabout) continue;
            // Prune if remaining distance budget can't possibly close back to start.from
            if (Math.hypot(o.to.x - start.from.x, o.to.y - start.from.y) > maxLen - (len + o.lengthM) + 2f) continue;
            // Cannot revisit any interior node already in path
            boolean revisited = false;
            for (int k = 1; k < path.size(); k++) if (path.get(k).from == o.to) { revisited = true; break; }
            if (revisited) continue;
            if (path.contains(o) || (o.reverse != null && path.contains(o.reverse))) continue;
            float oInt = internalTurning(o.xy);
            if (oInt * wantSign < -12f) continue;
            path.add(o);
            if (ringSearch(start, o, len + o.lengthM, signedTurn + turn + oInt, depth + 1, path, allowTwoWay, budget)) return true;
            path.remove(path.size() - 1);
        }
        return false;
    }

    private void markCycleAsRoundabout(List<Edge> cycle) {
        for (Edge pe : cycle) {
            pe.roundabout = true;
            pe.oneway = true;
            if (pe.reverse != null) {
                Edge r = pe.reverse;
                r.from.out.remove(r);
                r.to.in.remove(r);
                edges.remove(r);
                pe.reverse = null;
                r.reverse = null;
            }
        }
    }

    /** The largest bearing change at any one vertex of a polyline. */
    private static float sharpestTurn(float[] xy) {
        float worst = 0f, prev = Float.NaN;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float dx = xy[i + 2] - xy[i], dy = xy[i + 3] - xy[i + 1];
            if (dx * dx + dy * dy < 0.04f) continue;
            float b = bearing(dx, dy);
            if (!Float.isNaN(prev)) worst = Math.max(worst, Math.abs(angleDiff(prev, b)));
            prev = b;
        }
        return worst;
    }

    /** Sum of signed bearing changes along a polyline, for judging how curved an edge is. */
    private static float internalTurning(float[] xy) {
        float sum = 0f;
        float prev = Float.NaN;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float dx = xy[i + 2] - xy[i], dy = xy[i + 3] - xy[i + 1];
            if (dx * dx + dy * dy < 0.04f) continue;
            float b = bearing(dx, dy);
            if (!Float.isNaN(prev)) sum += angleDiff(prev, b);
            prev = b;
        }
        return sum;
    }

    /**
     * Infers one-way directionality for untagged two-way carriageways sitting 3.5-13 m beside an explicit
     * one-way parallel carriageway of a divided road, flagging the opposing direction as {@code suspectWrongWay}.
     */
    private void inferDualCarriagewayOneway() {
        Map<Long, List<Edge>> owGrid = new HashMap<>();
        for (Edge p : edges) {
            if (!p.oneway || p.roundabout || p.ramp || p.lengthM < 12f) continue;
            float[] xy = p.xy;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                int x0 = (int) Math.floor(Math.min(xy[i], xy[i + 2]) / CELL), x1 = (int) Math.floor(Math.max(xy[i], xy[i + 2]) / CELL);
                int y0 = (int) Math.floor(Math.min(xy[i + 1], xy[i + 3]) / CELL), y1 = (int) Math.floor(Math.max(xy[i + 1], xy[i + 3]) / CELL);
                if ((x1 - x0 + 1) * (y1 - y0 + 1) > 400) continue;
                for (int cx = x0; cx <= x1; cx++) {
                    for (int cy = y0; cy <= y1; cy++) {
                        List<Edge> bucket = owGrid.computeIfAbsent(cellKey(cx, cy), k -> new ArrayList<>(2));
                        if (bucket.isEmpty() || bucket.get(bucket.size() - 1) != p) bucket.add(p);
                    }
                }
            }
        }
        if (owGrid.isEmpty()) return;

        float[] midE = new float[2], spanA = new float[2], spanB = new float[2], proj = new float[5];
        for (Edge e : edges) {
            if (e.oneway || e.roundabout || e.reverse == null) continue;
            if (e.from.id > e.to.id || (e.from.id == e.to.id && System.identityHashCode(e) > System.identityHashCode(e.reverse))) continue;
            if (e.roadClass < MvtDecoder.CLS_MINOR || e.roadClass > MvtDecoder.CLS_TRUNK || e.lengthM < 12f) continue;

            pointAt(e.xy, e.lengthM * 0.5f, midE);
            int cx = (int) Math.floor(midE[0] / CELL), cy = (int) Math.floor(midE[1] / CELL);
            stamp++;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    List<Edge> bucket = owGrid.get(cellKey(cx + dx, cy + dy));
                    if (bucket == null) continue;
                    for (Edge p : bucket) {
                        if (p.mark == stamp) continue;
                        p.mark = stamp;
                        if (Math.abs(p.roadClass - e.roadClass) > 1) continue;
                        if (p.layer != e.layer || p.bridge != e.bridge || p.tunnel != e.tunnel) continue;
                        boolean sameName = !e.name.isEmpty() && e.name.equals(p.name);
                        boolean compatibleClass = e.roadClass >= MvtDecoder.CLS_TERTIARY && p.roadClass >= MvtDecoder.CLS_TERTIARY
                                && (e.name.isEmpty() || p.name.isEmpty() || e.name.equals(p.name));
                        if (!sameName && !compatibleClass) continue;

                        float diffFwd = Math.abs(angleDiff(e.startBearingDeg, p.startBearingDeg));
                        float diffRev = Math.abs(angleDiff(e.reverse.startBearingDeg, p.startBearingDeg));
                        Edge eSame = diffFwd <= diffRev ? e : e.reverse;
                        Edge eOpp = eSame.reverse;
                        if (Math.abs(angleDiff(eSame.startBearingDeg, p.startBearingDeg)) > 15f) continue;
                        if (Math.abs(angleDiff(eSame.endBearingDeg, p.endBearingDeg)) > 15f) continue;

                        if (!projectOntoPolyline(p.xy, p.lengthM, midE[0], midE[1], proj)) continue;
                        float tFrac = proj[0], perp = proj[1], qx = proj[2], qy = proj[3];
                        float segAng = proj[4]; // tangent angle not needed; proj[2..3] is q, recompute dir below
                        if (tFrac < 0.1f || tFrac > 0.9f || perp < 3.5f || perp > 13.0f) continue;

                        pointAt(eSame.xy, eSame.lengthM * 0.15f, spanA);
                        pointAt(eSame.xy, eSame.lengthM * 0.85f, spanB);
                        if (projectOntoPolyline(p.xy, p.lengthM, spanA[0], spanA[1], proj)) {
                            if (proj[0] >= 0.02f && proj[0] <= 0.98f && Math.abs(proj[1] - perp) > 2.5f) continue;
                        }
                        if (projectOntoPolyline(p.xy, p.lengthM, spanB[0], spanB[1], proj)) {
                            if (proj[0] >= 0.02f && proj[0] <= 0.98f && Math.abs(proj[1] - perp) > 2.5f) continue;
                        }

                        // Direction of p at midpoint projection
                        double rad = Math.toRadians(segAng);
                        float ptx = (float) Math.sin(rad), pty = (float) Math.cos(rad);
                        float side = ptx * (midE[1] - qy) - pty * (midE[0] - qx); // > 0 = LEFT of p
                        boolean onWrongSideInSameDir = rightHandTraffic ? (side > 0f) : (side < 0f);
                        if (onWrongSideInSameDir) {
                            eSame.suspectWrongWay = true;
                        } else if (side != 0f) {
                            eOpp.suspectWrongWay = true;
                        }
                    }
                }
            }
        }
    }

    /** Projects (x, y) onto xy, writing [tFrac, perpDist, qx, qy, segBearingDeg] to out[0..4]. */
    private static boolean projectOntoPolyline(float[] xy, float totalLen, float x, float y, float[] out) {
        if (totalLen < 0.1f) return false;
        float acc = 0f, bestD2 = Float.MAX_VALUE, bestAlong = 0f, bestQx = 0f, bestQy = 0f, bestB = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float ax = xy[i], ay = xy[i + 1], bx = xy[i + 2], by = xy[i + 3];
            float vx = bx - ax, vy = by - ay;
            float seg2 = vx * vx + vy * vy;
            if (seg2 < 1e-4f) continue;
            float seg = (float) Math.sqrt(seg2);
            float t = Math.max(0f, Math.min(1f, ((x - ax) * vx + (y - ay) * vy) / seg2));
            float qx = ax + t * vx, qy = ay + t * vy;
            float d2 = (x - qx) * (x - qx) + (y - qy) * (y - qy);
            if (d2 < bestD2) {
                bestD2 = d2;
                bestAlong = acc + t * seg;
                bestQx = qx;
                bestQy = qy;
                bestB = bearing(vx, vy);
            }
            acc += seg;
        }
        if (bestD2 == Float.MAX_VALUE) return false;
        out[0] = bestAlong / totalLen;
        out[1] = (float) Math.sqrt(bestD2);
        out[2] = bestQx;
        out[3] = bestQy;
        out[4] = bestB;
        return true;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Spatial queries

    private void indexEdges() {
        for (Edge e : edges) {
            float[] xy = e.xy;
            for (int i = 0; i + 3 < xy.length; i += 2) {
                int x0 = (int) Math.floor(Math.min(xy[i], xy[i + 2]) / CELL), x1 = (int) Math.floor(Math.max(xy[i], xy[i + 2]) / CELL);
                int y0 = (int) Math.floor(Math.min(xy[i + 1], xy[i + 3]) / CELL), y1 = (int) Math.floor(Math.max(xy[i + 1], xy[i + 3]) / CELL);
                for (int cx = x0; cx <= x1; cx++) {
                    for (int cy = y0; cy <= y1; cy++) {
                        List<Edge> bucket = grid.computeIfAbsent(cellKey(cx, cy), k -> new ArrayList<>(4));
                        if (bucket.isEmpty() || bucket.get(bucket.size() - 1) != e) bucket.add(e);
                    }
                }
            }
        }
    }

    /** Edges with a vertex region within {@code radius} of the point (a superset; callers measure exactly). */
    synchronized void nearEdges(float x, float y, float radius, List<Edge> out) {
        stamp++;
        int x0 = (int) Math.floor((x - radius) / CELL), x1 = (int) Math.floor((x + radius) / CELL);
        int y0 = (int) Math.floor((y - radius) / CELL), y1 = (int) Math.floor((y + radius) / CELL);
        for (int cx = x0; cx <= x1; cx++) {
            for (int cy = y0; cy <= y1; cy++) {
                List<Edge> bucket = grid.get(cellKey(cx, cy));
                if (bucket == null) continue;
                for (Edge e : bucket) {
                    if (e.mark == stamp) continue;
                    e.mark = stamp;
                    out.add(e);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Geometry helpers

    static float length(float[] xy) {
        float sum = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) sum += (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
        return sum;
    }

    static float[] reversed(float[] xy) {
        float[] out = new float[xy.length];
        for (int i = 0; i < xy.length; i += 2) {
            out[i] = xy[xy.length - 2 - i];
            out[i + 1] = xy[xy.length - 1 - i];
        }
        return out;
    }

    /** Compass bearing of a vector in (east, north): 0 north, 90 east. */
    static float bearing(float dx, float dy) {
        float deg = (float) Math.toDegrees(Math.atan2(dx, dy));
        return (deg + 360f) % 360f;
    }

    /** Signed difference to - from in degrees, in (-180, 180]; positive is clockwise, a turn to the right. */
    static float angleDiff(float fromDeg, float toDeg) {
        float d = (toDeg - fromDeg) % 360f;
        if (d > 180f) d -= 360f;
        if (d <= -180f) d += 360f;
        return d;
    }

    /** Bearing over the first (or last) few metres of a polyline, which short first segments do not disturb. */
    static float bearingAlong(float[] xy, boolean atStart) {
        int n = xy.length / 2;
        float px = atStart ? xy[0] : xy[(n - 1) * 2], py = atStart ? xy[1] : xy[(n - 1) * 2 + 1];
        float acc = 0f;
        float fx = px, fy = py;
        for (int k = 1; k < n; k++) {
            int i = atStart ? k : n - 1 - k;
            fx = xy[i * 2];
            fy = xy[i * 2 + 1];
            acc = (float) Math.hypot(fx - px, fy - py);
            if (acc >= BEARING_SPAN) break;
        }
        float dx = atStart ? fx - px : px - fx, dy = atStart ? fy - py : py - fy;
        return bearing(dx, dy);
    }

    /** Point on the polyline {@code dist} metres from its start, clamped to the ends, written to {@code out[0..1]}. */
    static void pointAt(float[] xy, float dist, float[] out) {
        float acc = 0f;
        for (int i = 0; i + 3 < xy.length; i += 2) {
            float seg = (float) Math.hypot(xy[i + 2] - xy[i], xy[i + 3] - xy[i + 1]);
            if (acc + seg >= dist && seg > 0f) {
                float t = (dist - acc) / seg;
                out[0] = xy[i] + t * (xy[i + 2] - xy[i]);
                out[1] = xy[i + 1] + t * (xy[i + 3] - xy[i + 1]);
                return;
            }
            acc += seg;
        }
        out[0] = xy[xy.length - 2];
        out[1] = xy[xy.length - 1];
    }
}
