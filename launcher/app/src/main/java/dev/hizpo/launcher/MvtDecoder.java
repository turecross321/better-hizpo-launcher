package dev.hizpo.launcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Minimal, zero-dependency Mapbox Vector Tile (MVT v2) protobuf decoder.
 * Decodes OpenFreeMap/OpenMapTiles {@code transportation}, {@code transportation_name},
 * and {@code waterway} layers into tile-relative Web Mercator meter polylines.
 */
final class MvtDecoder {
    static final double EARTH_R = 6_378_137.0;
    static final double WORLD_M = 2.0 * Math.PI * EARTH_R;
    static final int ZOOM = 14;

    // Road classes ordered by visual & routing hierarchy
    static final int CLS_OTHER = 0;
    static final int CLS_SERVICE = 1;
    static final int CLS_MINOR = 2;
    static final int CLS_TERTIARY = 3;
    static final int CLS_SECONDARY = 4;
    static final int CLS_PRIMARY = 5;
    static final int CLS_TRUNK = 6;
    static final int CLS_MOTORWAY = 7;
    static final int CLS_CONSTRUCTION = 8;

    static final class RoadWay {
        final float[] xy; // interleaved [x0, y0, x1, y1, ...] relative to tile center (Mercator meters)
        final int roadClass;
        final boolean oneway;
        final boolean ramp;
        final boolean roundabout;
        final boolean bridge;
        final boolean tunnel;
        final int layer;
        String name;
        String ref;

        RoadWay(float[] xy, int roadClass, boolean oneway, boolean ramp, boolean roundabout,
                boolean bridge, boolean tunnel) {
            this(xy, roadClass, oneway, ramp, roundabout, bridge, tunnel, 0);
        }

        RoadWay(float[] xy, int roadClass, boolean oneway, boolean ramp, boolean roundabout,
                boolean bridge, boolean tunnel, int layer) {
            this.xy = xy;
            this.roadClass = roadClass;
            this.oneway = oneway;
            this.ramp = ramp;
            this.roundabout = roundabout;
            this.bridge = bridge;
            this.tunnel = tunnel;
            this.layer = layer;
            this.name = "";
            this.ref = "";
        }
    }

    /** A building footprint (outer ring only, open, metres relative to the tile centre, north = +y) and its height. */
    static final class Building {
        final float[] xy;
        final float heightM;

        Building(float[] xy, float heightM) {
            this.xy = xy;
            this.heightM = heightM;
        }
    }

    static final class DecodedTile {
        final int z, x, y;
        final double centerXm, centerYm;
        final List<RoadWay> roads;
        final List<float[]> waterways;
        List<Building> buildings = new ArrayList<>(0);
        /** International land borders ({@code boundary} layer, admin_level 2, not maritime): polylines in metres from the tile centre. */
        final List<float[]> borders;

        DecodedTile(int z, int x, int y, double centerXm, double centerYm,
                    List<RoadWay> roads, List<float[]> waterways) {
            this(z, x, y, centerXm, centerYm, roads, waterways, new ArrayList<>(0));
        }

        DecodedTile(int z, int x, int y, double centerXm, double centerYm,
                    List<RoadWay> roads, List<float[]> waterways, List<float[]> borders) {
            this.z = z;
            this.x = x;
            this.y = y;
            this.centerXm = centerXm;
            this.centerYm = centerYm;
            this.roads = roads;
            this.waterways = waterways;
            this.borders = borders;
        }
    }

    static double lonToXm(double lon) {
        return EARTH_R * Math.toRadians(lon);
    }

    static double latToYm(double lat) {
        double clamped = Math.max(-85.05112878, Math.min(85.05112878, lat));
        return EARTH_R * Math.log(Math.tan(Math.PI / 4.0 + Math.toRadians(clamped) / 2.0));
    }

    static double xmToLon(double xm) {
        return Math.toDegrees(xm / EARTH_R);
    }

    static double ymToLat(double ym) {
        return Math.toDegrees(2.0 * Math.atan(Math.exp(ym / EARTH_R)) - Math.PI / 2.0);
    }

    static int lonToTileX(double lon, int z) {
        int n = 1 << z;
        return Math.max(0, Math.min(n - 1, (int) Math.floor((lon + 180.0) / 360.0 * n)));
    }

    static int latToTileY(double lat, int z) {
        int n = 1 << z;
        double rad = Math.toRadians(Math.max(-85.05112878, Math.min(85.05112878, lat)));
        double v = (1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0;
        return Math.max(0, Math.min(n - 1, (int) Math.floor(v * n)));
    }

    static double tileCenterXm(int z, int x) {
        double n = 1 << z;
        double u = (x + 0.5) / n;
        return (u - 0.5) * WORLD_M;
    }

    static double tileCenterYm(int z, int y) {
        double n = 1 << z;
        double v = (y + 0.5) / n;
        return (0.5 - v) * WORLD_M;
    }

    static DecodedTile decode(byte[] raw, int z, int x, int y) throws IOException {
        byte[] data = maybeGunzip(raw);
        double tileSizeM = WORLD_M / (1 << z);
        double centerXm = tileCenterXm(z, x);
        double centerYm = tileCenterYm(z, y);

        List<RoadWay> roads = new ArrayList<>(128);
        List<float[]> waterways = new ArrayList<>(16);
        List<NamedLine> namedLines = new ArrayList<>(64);
        List<Building> buildings = new ArrayList<>(64);
        List<float[]> borders = new ArrayList<>(2);

        Reader r = new Reader(data, 0, data.length);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 3 && wire == 2) {
                int len = r.readVarint32();
                int end = Math.min(data.length, r.pos + len);
                parseLayer(data, r.pos, end, tileSizeM, roads, waterways, namedLines, buildings, borders);
                r.pos = end;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        // Attach road names from transportation_name to nearby transportation segments
        if (!namedLines.isEmpty() && !roads.isEmpty()) {
            attachNames(roads, namedLines);
        }

        DecodedTile tile = new DecodedTile(z, x, y, centerXm, centerYm, roads, waterways, borders);
        tile.buildings = buildings;
        return tile;
    }

    private static byte[] maybeGunzip(byte[] raw) throws IOException {
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw));
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length * 3)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = gis.read(buf)) != -1) baos.write(buf, 0, n);
                return baos.toByteArray();
            }
        }
        return raw;
    }

    private static final class NamedLine {
        final float[] xy;
        final String name;
        final String ref;
        final float minX, minY, maxX, maxY;

        NamedLine(float[] xy, String name, String ref) {
            this.xy = xy;
            this.name = name;
            this.ref = ref;
            float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE;
            float x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
            for (int i = 0; i < xy.length; i += 2) {
                if (xy[i] < x0) x0 = xy[i];
                if (xy[i] > x1) x1 = xy[i];
                if (xy[i + 1] < y0) y0 = xy[i + 1];
                if (xy[i + 1] > y1) y1 = xy[i + 1];
            }
            this.minX = x0; this.minY = y0; this.maxX = x1; this.maxY = y1;
        }
    }

    private static void parseLayer(byte[] data, int start, int end, double tileSizeM,
                                   List<RoadWay> roads, List<float[]> waterways,
                                   List<NamedLine> namedLines, List<Building> buildings, List<float[]> borders) {
        String layerName = "";
        int extent = 4096;
        List<String> keys = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        List<int[]> featRanges = new ArrayList<>();

        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 2) {
                layerName = r.readString();
            } else if (field == 5 && wire == 0) {
                extent = Math.max(1, r.readVarint32());
            } else if (field == 3 && wire == 2) {
                keys.add(r.readString());
            } else if (field == 4 && wire == 2) {
                int len = r.readVarint32();
                int vEnd = Math.min(end, r.pos + len);
                vals.add(parseValue(data, r.pos, vEnd));
                r.pos = vEnd;
            } else if (field == 2 && wire == 2) {
                int len = r.readVarint32();
                int fEnd = Math.min(end, r.pos + len);
                featRanges.add(new int[]{r.pos, fEnd});
                r.pos = fEnd;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        boolean isTransport = "transportation".equals(layerName);
        boolean isTransportName = "transportation_name".equals(layerName);
        boolean isWaterway = "waterway".equals(layerName);
        boolean isBuilding = "building".equals(layerName);
        boolean isBoundary = "boundary".equals(layerName);
        if (!isTransport && !isTransportName && !isWaterway && !isBuilding && !isBoundary) return;

        float scale = (float) (tileSizeM / extent);
        float halfTile = (float) (tileSizeM * 0.5);
        if (isBuilding) {
            for (int[] range : featRanges) parseBuilding(data, range[0], range[1], scale, halfTile, extent, keys, vals, buildings);
            return;
        }
        if (isBoundary) {
            for (int[] range : featRanges) parseBorder(data, range[0], range[1], scale, halfTile, extent, keys, vals, borders);
            return;
        }

        for (int[] range : featRanges) {
            parseFeature(data, range[0], range[1], scale, halfTile, extent, keys, vals,
                    isTransport, isTransportName, isWaterway, roads, waterways, namedLines);
        }
    }

    /** One feature of the building layer: its outer ring(s) and render_height. Buildings are kept by their centre, so a tile edge never doubles one. */
    private static void parseBuilding(byte[] data, int start, int end, float scale, float halfTile, int extent,
                                      List<String> keys, List<Object> vals, List<Building> out) {
        int geomType = 0, tagsStart = -1, tagsEnd = -1, geomStart = -1, geomEnd = -1;
        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 3 && wire == 0) geomType = r.readVarint32();
            else if (field == 2 && wire == 2) { int len = r.readVarint32(); tagsStart = r.pos; tagsEnd = Math.min(end, r.pos + len); r.pos = tagsEnd; }
            else if (field == 4 && wire == 2) { int len = r.readVarint32(); geomStart = r.pos; geomEnd = Math.min(end, r.pos + len); r.pos = geomEnd; }
            else if (!r.skip(wire)) break;
        }
        if (geomType != 3 || geomStart < 0) return;
        float height = 6f, minHeight = 0f;
        if (tagsStart >= 0) {
            Reader tr = new Reader(data, tagsStart, tagsEnd);
            while (tr.hasRemaining()) {
                int kIdx = tr.readVarint32();
                if (!tr.hasRemaining()) break;
                int vIdx = tr.readVarint32();
                if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                Object v = vals.get(vIdx);
                if (v == null) continue;
                String k = keys.get(kIdx);
                if (k.equals("render_height") && v instanceof Number) height = ((Number) v).floatValue();
                else if (k.equals("render_min_height") && v instanceof Number) minHeight = ((Number) v).floatValue();
            }
        }
        if (minHeight > 1f) return; // a bridge deck or an overhang, not a building standing on the ground
        Reader gr = new Reader(data, geomStart, geomEnd);
        int cx = 0, cy = 0;
        float[] cur = new float[32];
        int curLen = 0;
        while (gr.hasRemaining()) {
            int cmdInt = gr.readVarint32();
            int cmd = cmdInt & 0x7, count = cmdInt >>> 3;
            if (cmd == 1 || cmd == 2) {
                for (int i = 0; i < count; i++) {
                    if (cmd == 1) curLen = 0;
                    cx += decodeZigZag(gr.readVarint32());
                    cy += decodeZigZag(gr.readVarint32());
                    cur = ensureCap(cur, curLen + 2);
                    cur[curLen++] = cx;
                    cur[curLen++] = cy;
                }
            } else if (cmd == 7) {
                emitBuildingRing(cur, curLen, extent, scale, halfTile, height, out);
                curLen = 0;
            }
        }
    }

    private static void emitBuildingRing(float[] pts, int len, int extent, float scale, float halfTile, float height, List<Building> out) {
        int n = len / 2;
        if (n < 3) return;
        // exterior rings are clockwise on the screen (positive area in tile units); holes the other way
        double area = 0, ccx = 0, ccy = 0;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            area += (double) pts[i * 2] * pts[j * 2 + 1] - (double) pts[j * 2] * pts[i * 2 + 1];
            ccx += pts[i * 2];
            ccy += pts[i * 2 + 1];
        }
        if (area <= 0) return;
        ccx /= n;
        ccy /= n;
        if (ccx < 0 || ccx >= extent || ccy < 0 || ccy >= extent) return;
        // drop tiny edges so the mesh stays small: points closer than 1.2 m to the last kept one
        float minStep = 1.2f / scale;
        float[] kept = new float[len];
        int kl = 0;
        for (int i = 0; i < n; i++) {
            float x = pts[i * 2], y = pts[i * 2 + 1];
            if (kl > 0 && Math.hypot(x - kept[kl - 2], y - kept[kl - 1]) < minStep) continue;
            kept[kl++] = x;
            kept[kl++] = y;
        }
        if (kl >= 6 && Math.hypot(kept[0] - kept[kl - 2], kept[1] - kept[kl - 1]) < minStep) kl -= 2;
        if (kl < 6 || kl / 2 > 48) return;
        out.add(new Building(toMetres(kept, kl, scale, halfTile), height));
    }

    /** One feature of the boundary layer: kept only if it is an international land border (admin_level 2, maritime != 1). */
    private static void parseBorder(byte[] data, int start, int end, float scale, float halfTile, int extent,
                                    List<String> keys, List<Object> vals, List<float[]> out) {
        int geomType = 0, tagsStart = -1, tagsEnd = -1, geomStart = -1, geomEnd = -1;
        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 3 && wire == 0) geomType = r.readVarint32();
            else if (field == 2 && wire == 2) { int len = r.readVarint32(); tagsStart = r.pos; tagsEnd = Math.min(end, r.pos + len); r.pos = tagsEnd; }
            else if (field == 4 && wire == 2) { int len = r.readVarint32(); geomStart = r.pos; geomEnd = Math.min(end, r.pos + len); r.pos = geomEnd; }
            else if (!r.skip(wire)) break;
        }
        if (geomType != 2 || geomStart < 0 || tagsStart < 0) return;
        int adminLevel = -1, maritime = 0;
        Reader tr = new Reader(data, tagsStart, tagsEnd);
        while (tr.hasRemaining()) {
            int kIdx = tr.readVarint32();
            if (!tr.hasRemaining()) break;
            int vIdx = tr.readVarint32();
            if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
            Object v = vals.get(vIdx);
            if (v == null) continue;
            String k = keys.get(kIdx);
            if (k.equals("admin_level")) adminLevel = asInt(v);
            else if (k.equals("maritime")) maritime = asInt(v);
        }
        if (adminLevel != 2 || maritime == 1) return;
        for (float[] xy : decodeLines(data, geomStart, geomEnd, scale, halfTile, extent)) {
            if (xy.length >= 4) out.add(xy);
        }
    }

    private static Object parseValue(byte[] data, int start, int end) {
        Reader r = new Reader(data, start, end);
        Object out = null;
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 2) out = r.readString();
            else if (field == 2 && wire == 5) out = Float.intBitsToFloat(r.readFixed32());
            else if (field == 3 && wire == 1) out = Double.longBitsToDouble(r.readFixed64());
            else if (field == 4 && wire == 0) out = r.readVarint64();
            else if (field == 5 && wire == 0) out = r.readVarint64();
            else if (field == 6 && wire == 0) { long v = r.readVarint64(); out = (v >>> 1) ^ -(v & 1); }
            else if (field == 7 && wire == 0) out = r.readVarint32() != 0;
            else if (!r.skip(wire)) break;
        }
        return out;
    }

    private static void parseFeature(byte[] data, int start, int end, float scale, float halfTile, int extent,
                                     List<String> keys, List<Object> vals,
                                     boolean isTransport, boolean isTransportName, boolean isWaterway,
                                     List<RoadWay> roads, List<float[]> waterways,
                                     List<NamedLine> namedLines) {
        int geomType = 0;
        int tagsStart = -1, tagsEnd = -1;
        int geomStart = -1, geomEnd = -1;

        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 3 && wire == 0) {
                geomType = r.readVarint32();
            } else if (field == 2 && wire == 2) {
                int len = r.readVarint32();
                tagsStart = r.pos;
                tagsEnd = Math.min(end, r.pos + len);
                r.pos = tagsEnd;
            } else if (field == 4 && wire == 2) {
                int len = r.readVarint32();
                geomStart = r.pos;
                geomEnd = Math.min(end, r.pos + len);
                r.pos = geomEnd;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        if (geomType != 2 || geomStart < 0) return; // only LineString/MultiLineString for roads/waterways

        // Parse tags
        String cls = "", subclass = "", brunnel = "", name = "", ref = "", service = "", access = "";
        boolean oneway = false, ramp = false, reverse = false;
        int layer = 0;
        if (tagsStart >= 0) {
            Reader tr = new Reader(data, tagsStart, tagsEnd);
            while (tr.hasRemaining()) {
                int kIdx = tr.readVarint32();
                if (!tr.hasRemaining()) break;
                int vIdx = tr.readVarint32();
                if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                String k = keys.get(kIdx);
                Object v = vals.get(vIdx);
                if (v == null) continue;
                switch (k) {
                    case "class": cls = String.valueOf(v); break;
                    case "subclass": subclass = String.valueOf(v); break;
                    case "brunnel": brunnel = String.valueOf(v); break;
                    case "oneway": {
                        int ow = asInt(v);
                        if (ow == 0 && (Boolean.TRUE.equals(v) || "yes".equalsIgnoreCase(String.valueOf(v))
                                || "true".equalsIgnoreCase(String.valueOf(v)))) {
                            ow = 1;
                        }
                        oneway = ow == 1 || ow == -1;
                        reverse = ow == -1;
                        break;
                    }
                    case "service": service = String.valueOf(v); break;
                    case "access": access = String.valueOf(v); break;
                    case "layer": layer = asInt(v); break;
                    case "ramp": ramp = asInt(v) == 1; break;
                    case "name": name = String.valueOf(v); break;
                    case "name:latin": if (name.isEmpty()) name = String.valueOf(v); break;
                    case "ref": ref = String.valueOf(v); break;
                }
            }
        }

        if (isTransport) {
            int roadClass = mapRoadClass(cls);
            if (roadClass == CLS_OTHER) return; // skip footways, paths, steps, rail, etc.
            // Driveways and car park aisles are not places a navigation instruction sends anyone, and as
            // branches they would make every junction look ambiguous
            if (service.equals("driveway") || service.equals("parking_aisle") || service.equals("drive-through")) return;
            if ("no".equals(access) || "private".equals(access)) return;
            boolean roundabout = false; // OpenMapTiles has no such flag: RoadGraph recognises them by shape
            boolean bridge = "bridge".equals(brunnel);
            boolean tunnel = "tunnel".equals(brunnel);
            List<float[]> lines = decodeLines(data, geomStart, geomEnd, scale, halfTile, extent);
            for (float[] xy : lines) {
                if (xy.length >= 4) {
                    roads.add(new RoadWay(reverse ? RoadGraph.reversed(xy) : xy, roadClass, oneway, ramp, roundabout, bridge, tunnel, layer));
                }
            }
        } else if (isTransportName) {
            if (name.isEmpty() && ref.isEmpty()) return;
            List<float[]> lines = decodeLines(data, geomStart, geomEnd, scale, halfTile, extent);
            for (float[] xy : lines) {
                if (xy.length >= 4) {
                    namedLines.add(new NamedLine(xy, name, ref));
                }
            }
        } else if (isWaterway) {
            List<float[]> lines = decodeLines(data, geomStart, geomEnd, scale, halfTile, extent);
            for (float[] xy : lines) {
                if (xy.length >= 4) waterways.add(xy);
            }
        }
    }

    private static int asInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException e) { return 0; }
    }

    static int mapRoadClass(String cls) {
        if (cls != null && ("construction".equals(cls) || cls.endsWith("_construction"))) {
            return CLS_CONSTRUCTION;
        }
        switch (cls) {
            case "motorway": return CLS_MOTORWAY;
            case "trunk": return CLS_TRUNK;
            case "primary": return CLS_PRIMARY;
            case "secondary": return CLS_SECONDARY;
            case "tertiary": return CLS_TERTIARY;
            case "minor":
            case "unclassified":
            case "residential":
            case "living_street": return CLS_MINOR;
            case "service": return CLS_SERVICE;
            default: return CLS_OTHER;
        }
    }

    /**
     * Decodes (Multi)LineString geometry to metres from the tile centre, clipped to the tile square. A tile's
     * features run a few pixels past its edge ("buffer"), and the neighbouring tile has the same roads there:
     * left unclipped, every tile border would be covered twice by almost identical roads.
     */
    private static List<float[]> decodeLines(byte[] data, int start, int end, float scale, float halfTile, int extent) {
        List<float[]> out = new ArrayList<>(2);
        Reader gr = new Reader(data, start, end);
        int cx = 0, cy = 0;
        float[] cur = new float[32];
        int curLen = 0;

        while (gr.hasRemaining()) {
            int cmdInt = gr.readVarint32();
            int cmd = cmdInt & 0x7;
            int count = cmdInt >>> 3;
            if (cmd == 1) { // MoveTo
                for (int i = 0; i < count; i++) {
                    if (curLen >= 4) clipAndEmit(cur, curLen, extent, scale, halfTile, out);
                    curLen = 0;
                    cx += decodeZigZag(gr.readVarint32());
                    cy += decodeZigZag(gr.readVarint32());
                    cur = ensureCap(cur, curLen + 2);
                    cur[curLen++] = cx;
                    cur[curLen++] = cy;
                }
            } else if (cmd == 2) { // LineTo
                for (int i = 0; i < count; i++) {
                    cx += decodeZigZag(gr.readVarint32());
                    cy += decodeZigZag(gr.readVarint32());
                    cur = ensureCap(cur, curLen + 2);
                    cur[curLen++] = cx;
                    cur[curLen++] = cy;
                }
            } else if (cmd == 7) { // ClosePath
                if (curLen >= 4) {
                    cur = ensureCap(cur, curLen + 2);
                    cur[curLen++] = cur[0];
                    cur[curLen++] = cur[1];
                }
            }
        }
        if (curLen >= 4) clipAndEmit(cur, curLen, extent, scale, halfTile, out);
        return out;
    }

    /** Clips a polyline in tile units to [0, extent]^2 (Liang-Barsky per segment) and emits the pieces in metres. */
    private static void clipAndEmit(float[] pts, int len, int extent, float scale, float halfTile, List<float[]> out) {
        float[] piece = new float[Math.max(8, len)];
        int pl = 0;
        final float max = extent;
        for (int i = 0; i + 3 < len; i += 2) {
            float x0 = pts[i], y0 = pts[i + 1], x1 = pts[i + 2], y1 = pts[i + 3];
            float dx = x1 - x0, dy = y1 - y0;
            float t0 = 0f, t1 = 1f;
            boolean visible = true;
            float[] p = {-dx, dx, -dy, dy};
            float[] q = {x0, max - x0, y0, max - y0};
            for (int k = 0; k < 4; k++) {
                if (p[k] == 0f) {
                    if (q[k] < 0f) { visible = false; break; }
                } else {
                    float r = q[k] / p[k];
                    if (p[k] < 0f) { if (r > t1) { visible = false; break; } if (r > t0) t0 = r; }
                    else { if (r < t0) { visible = false; break; } if (r < t1) t1 = r; }
                }
            }
            if (!visible) {
                if (pl >= 4) out.add(toMetres(piece, pl, scale, halfTile));
                pl = 0;
                continue;
            }
            float sx = x0 + t0 * dx, sy = y0 + t0 * dy, ex = x0 + t1 * dx, ey = y0 + t1 * dy;
            if (pl == 0) {
                piece[pl++] = sx;
                piece[pl++] = sy;
            }
            if (pl + 2 > piece.length) piece = Arrays.copyOf(piece, piece.length * 2);
            piece[pl++] = ex;
            piece[pl++] = ey;
            if (t1 < 1f) { // left the tile: this piece ends
                if (pl >= 4) out.add(toMetres(piece, pl, scale, halfTile));
                pl = 0;
            }
        }
        if (pl >= 4) out.add(toMetres(piece, pl, scale, halfTile));
    }

    private static float[] toMetres(float[] pts, int len, float scale, float halfTile) {
        float[] m = new float[len];
        for (int i = 0; i < len; i += 2) {
            m[i] = pts[i] * scale - halfTile;
            m[i + 1] = halfTile - pts[i + 1] * scale; // north = +y
        }
        return m;
    }

    private static float[] ensureCap(float[] arr, int needed) {
        return needed <= arr.length ? arr : Arrays.copyOf(arr, Math.max(needed, arr.length * 2));
    }

    private static int decodeZigZag(int n) {
        return (n >>> 1) ^ -(n & 1);
    }

    private static void attachNames(List<RoadWay> roads, List<NamedLine> namedLines) {
        final float[] probeFracs = {0.25f, 0.50f, 0.75f};
        final float[] px = new float[3], py = new float[3], pdx = new float[3], pdy = new float[3];
        for (RoadWay rw : roads) {
            if (rw.xy.length < 4) continue;
            float totalLen = RoadGraph.length(rw.xy);
            if (totalLen < 0.1f) continue;

            int probeCount = 0;
            for (int k = 0; k < 3; k++) {
                float targetD = totalLen * probeFracs[k];
                float acc = 0f;
                for (int i = 0; i + 3 < rw.xy.length; i += 2) {
                    float ax = rw.xy[i], ay = rw.xy[i + 1], bx = rw.xy[i + 2], by = rw.xy[i + 3];
                    float seg = (float) Math.hypot(bx - ax, by - ay);
                    if (seg < 0.05f) continue;
                    if (acc + seg >= targetD || i + 5 >= rw.xy.length) {
                        float t = Math.max(0f, Math.min(1f, (targetD - acc) / seg));
                        px[probeCount] = ax + t * (bx - ax);
                        py[probeCount] = ay + t * (by - ay);
                        pdx[probeCount] = (bx - ax) / seg;
                        pdy[probeCount] = (by - ay) / seg;
                        probeCount++;
                        break;
                    }
                    acc += seg;
                }
            }
            if (probeCount == 0) continue;

            float maxDist = rw.roadClass == CLS_SERVICE ? 3.5f : 10f;
            float maxDist2 = maxDist * maxDist;
            float pad = maxDist + 2f;
            float bestDist2 = Float.MAX_VALUE;
            int bestHits = 0;
            NamedLine best = null;
            for (NamedLine nl : namedLines) {
                float nlMinD2 = Float.MAX_VALUE;
                int nlHits = 0;
                for (int k = 0; k < probeCount; k++) {
                    float mx = px[k], my = py[k];
                    if (mx < nl.minX - pad || mx > nl.maxX + pad || my < nl.minY - pad || my > nl.maxY + pad) continue;
                    float dx = pdx[k], dy = pdy[k];
                    float probeMinD2 = maxDist2;
                    boolean hit = false;
                    for (int i = 0; i + 3 < nl.xy.length; i += 2) {
                        float d2 = pointToSegDist2(mx, my, nl.xy[i], nl.xy[i + 1], nl.xy[i + 2], nl.xy[i + 3]);
                        if (d2 < probeMinD2) {
                            float ndx = nl.xy[i + 2] - nl.xy[i];
                            float ndy = nl.xy[i + 3] - nl.xy[i + 1];
                            float nlen = (float) Math.hypot(ndx, ndy);
                            if (nlen > 0.1f && Math.abs((dx * ndx + dy * ndy) / nlen) > 0.7f) {
                                probeMinD2 = d2;
                                hit = true;
                            }
                        }
                    }
                    if (hit) {
                        nlHits++;
                        if (probeMinD2 < nlMinD2) nlMinD2 = probeMinD2;
                    }
                }
                if (nlHits > 0) {
                    if (best == null) {
                        best = nl;
                        bestDist2 = nlMinD2;
                        bestHits = nlHits;
                    } else {
                        float dNew = (float) Math.sqrt(nlMinD2);
                        float dOld = (float) Math.sqrt(bestDist2);
                        if (dNew < dOld - 1.0f || (Math.abs(dNew - dOld) <= 1.0f && (nlHits > bestHits || (nlHits == bestHits && nlMinD2 < bestDist2)))) {
                            best = nl;
                            bestDist2 = nlMinD2;
                            bestHits = nlHits;
                        }
                    }
                }
            }
            if (best != null) {
                rw.name = best.name;
                rw.ref = best.ref;
            }
        }
    }

    static float pointToSegDist2(float px, float py, float ax, float ay, float bx, float by) {
        float vx = bx - ax, vy = by - ay;
        float wx = px - ax, wy = py - ay;
        float c1 = vx * wx + vy * wy;
        if (c1 <= 0f) return wx * wx + wy * wy;
        float c2 = vx * vx + vy * vy;
        if (c2 <= c1) {
            float dx = px - bx, dy = py - by;
            return dx * dx + dy * dy;
        }
        float t = c1 / c2;
        float qx = ax + t * vx, qy = ay + t * vy;
        float dx = px - qx, dy = py - qy;
        return dx * dx + dy * dy;
    }

    private static final class Reader {
        final byte[] buf;
        final int end;
        int pos;

        Reader(byte[] buf, int start, int end) {
            this.buf = buf;
            this.pos = start;
            this.end = end;
        }

        boolean hasRemaining() { return pos < end; }

        int readVarint32() { return (int) readVarint64(); }

        long readVarint64() {
            long r = 0;
            for (int s = 0; s < 64; s += 7) {
                if (pos >= end) return r;
                byte b = buf[pos++];
                r |= (long) (b & 0x7F) << s;
                if ((b & 0x80) == 0) return r;
            }
            return r;
        }

        int readFixed32() {
            if (pos + 4 > end) { pos = end; return 0; }
            int v = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16) | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readFixed64() {
            long lo = readFixed32() & 0xFFFFFFFFL;
            long hi = readFixed32() & 0xFFFFFFFFL;
            return lo | (hi << 32);
        }

        String readString() {
            int len = readVarint32();
            if (len <= 0 || pos + len > end) { pos = Math.min(end, pos + Math.max(0, len)); return ""; }
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        boolean skip(int wire) {
            switch (wire) {
                case 0: readVarint64(); return true;
                case 1: pos = Math.min(end, pos + 8); return true;
                case 2: int len = readVarint32(); pos = Math.min(end, pos + Math.max(0, len)); return true;
                case 5: pos = Math.min(end, pos + 4); return true;
                default: return false;
            }
        }
    }
}
