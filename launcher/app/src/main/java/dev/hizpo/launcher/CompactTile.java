package dev.hizpo.launcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * Pure-Java MVT v2 layer/tag stripper and raw-DEFLATE compressor for Offline Map v2.
 *
 * <p>Strips unused OpenMapTiles layers ({@code poi}, {@code landcover}, {@code landuse}, {@code park},
 * {@code place}, {@code aeroway}, {@code water}, {@code mountain_peak}, {@code housenumber}, etc.),
 * drops non-drivable {@code transportation} features and foreign {@code name:*} tags, and compresses
 * the remaining valid MVT v2 protobuf with raw DEFLATE (level 6). Inflating with {@link #toMvtBytes}
 * yields a standard MVT payload that {@link MvtDecoder#decode} decodes identically.
 */
final class CompactTile {
    static final byte[] EMPTY_BYTES = new byte[0];
    private static final int DEFLATE_LEVEL = 6;

    private CompactTile() { }

    /** Compacts a raw or gzipped MVT v2 tile into a stripped, raw-DEFLATE blob. */
    static byte[] compact(byte[] rawMvt, boolean includeBuildings) throws IOException {
        return compactMvt(rawMvt, includeBuildings);
    }

    /** Compacts a raw or gzipped MVT v2 tile into a stripped, raw-DEFLATE blob (empty array if no kept features). */
    static byte[] compactMvt(byte[] rawMvt, boolean includeBuildings) throws IOException {
        if (rawMvt == null || rawMvt.length == 0) return EMPTY_BYTES;
        byte[] mvt = maybeGunzip(rawMvt);
        if (mvt.length == 0) return EMPTY_BYTES;

        ByteArrayOutputStream strippedTile = new ByteArrayOutputStream(Math.max(256, mvt.length / 4));
        Reader r = new Reader(mvt, 0, mvt.length);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 3 && wire == 2) {
                int len = r.readVarint32();
                int end = Math.min(mvt.length, r.pos + Math.max(0, len));
                byte[] strippedLayer = stripLayer(mvt, r.pos, end, includeBuildings);
                if (strippedLayer != null && strippedLayer.length > 0) {
                    writeVarint32(strippedTile, (3 << 3) | 2);
                    writeVarint32(strippedTile, strippedLayer.length);
                    strippedTile.write(strippedLayer);
                }
                r.pos = end;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        byte[] stripped = strippedTile.toByteArray();
        if (stripped.length == 0) return EMPTY_BYTES;
        return deflateRaw(stripped);
    }

    /** Inflates a compacted blob produced by {@link #compactMvt} back into valid MVT v2 protobuf bytes. */
    static byte[] toMvtBytes(byte[] compactBlob) throws IOException {
        if (compactBlob == null || compactBlob.length == 0) return EMPTY_BYTES;
        if (compactBlob.length >= 2 && (compactBlob[0] & 0xFF) == 0x1F && (compactBlob[1] & 0xFF) == 0x8B) {
            return maybeGunzip(compactBlob);
        }
        return inflateRaw(compactBlob);
    }

    /** Convenience decoder: inflates {@code compactBlob} and runs {@link MvtDecoder#decode}. */
    static MvtDecoder.DecodedTile decode(byte[] compactBlob, int z, int x, int y) throws IOException {
        byte[] mvt = toMvtBytes(compactBlob);
        return MvtDecoder.decode(mvt, z, x, y);
    }

    static byte[] deflateRaw(byte[] raw) {
        if (raw == null || raw.length == 0) return EMPTY_BYTES;
        Deflater deflater = new Deflater(DEFLATE_LEVEL, true);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) baos.write(buf, 0, n);
                else if (deflater.needsInput()) break;
            }
            return baos.toByteArray();
        } finally {
            deflater.end();
        }
    }

    static byte[] inflateRaw(byte[] compressed) throws IOException {
        if (compressed == null || compressed.length == 0) return EMPTY_BYTES;
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(128, compressed.length * 3));
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n > 0) {
                    baos.write(buf, 0, n);
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
            return baos.toByteArray();
        } catch (DataFormatException e) {
            throw new IOException("Corrupt compact tile deflate stream", e);
        } finally {
            inflater.end();
        }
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

    private static final int LAYER_TRANSPORT = 1;
    private static final int LAYER_TRANSPORT_NAME = 2;
    private static final int LAYER_WATERWAY = 3;
    private static final int LAYER_BOUNDARY = 4;
    private static final int LAYER_BUILDING = 5;

    private static int classifyLayer(String name, boolean includeBuildings) {
        switch (name) {
            case "transportation": return LAYER_TRANSPORT;
            case "transportation_name": return LAYER_TRANSPORT_NAME;
            case "waterway": return LAYER_WATERWAY;
            case "boundary": return LAYER_BOUNDARY;
            case "building": return includeBuildings ? LAYER_BUILDING : 0;
            default: return 0;
        }
    }

    private static byte[] stripLayer(byte[] data, int start, int end, boolean includeBuildings) throws IOException {
        String layerName = "";
        int extent = 4096;
        int version = 2;
        List<String> keys = new ArrayList<>();
        List<ValueSlice> vals = new ArrayList<>();
        List<int[]> featRanges = new ArrayList<>();

        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) {
                layerName = r.readString();
            } else if (field == 5 && wire == 0) {
                extent = Math.max(1, r.readVarint32());
            } else if (field == 15 && wire == 0) {
                version = r.readVarint32();
            } else if (field == 3 && wire == 2) {
                keys.add(r.readString());
            } else if (field == 4 && wire == 2) {
                int len = r.readVarint32();
                int vStart = r.pos;
                int vEnd = Math.min(end, r.pos + Math.max(0, len));
                vals.add(parseValueSlice(data, vStart, vEnd));
                r.pos = vEnd;
            } else if (field == 2 && wire == 2) {
                int len = r.readVarint32();
                int fEnd = Math.min(end, r.pos + Math.max(0, len));
                featRanges.add(new int[]{r.pos, fEnd});
                r.pos = fEnd;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        int layerKind = classifyLayer(layerName, includeBuildings);
        if (layerKind == 0 || featRanges.isEmpty()) return null;

        LayerBuilder builder = new LayerBuilder(layerName, version, extent);
        for (int[] range : featRanges) {
            filterAndEmitFeature(data, range[0], range[1], layerKind, keys, vals, builder);
        }
        if (builder.featureCount == 0) return null;
        return builder.toByteArray();
    }

    private static void filterAndEmitFeature(byte[] data, int start, int end, int layerKind,
                                             List<String> keys, List<ValueSlice> vals,
                                             LayerBuilder out) throws IOException {
        int geomType = 0;
        int tagsStart = -1, tagsEnd = -1;
        int geomStart = -1, geomEnd = -1;

        Reader r = new Reader(data, start, end);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 3 && wire == 0) {
                geomType = r.readVarint32();
            } else if (field == 2 && wire == 2) {
                int len = r.readVarint32();
                tagsStart = r.pos;
                tagsEnd = Math.min(end, r.pos + Math.max(0, len));
                r.pos = tagsEnd;
            } else if (field == 4 && wire == 2) {
                int len = r.readVarint32();
                geomStart = r.pos;
                geomEnd = Math.min(end, r.pos + Math.max(0, len));
                r.pos = geomEnd;
            } else if (!r.skip(wire)) {
                break;
            }
        }

        int expectedGeom = (layerKind == LAYER_BUILDING) ? 3 : 2;
        if (geomType != expectedGeom || geomStart < 0 || geomEnd <= geomStart) return;

        // Collect surviving (key, ValueSlice) pairs while applying exact MvtDecoder filters
        List<String> keptKeys = new ArrayList<>(4);
        List<ValueSlice> keptVals = new ArrayList<>(4);

        if (layerKind == LAYER_TRANSPORT) {
            String cls = "", service = "", access = "";
            if (tagsStart >= 0) {
                Reader tr = new Reader(data, tagsStart, tagsEnd);
                while (tr.hasRemaining()) {
                    int kIdx = tr.readVarint32();
                    if (!tr.hasRemaining()) break;
                    int vIdx = tr.readVarint32();
                    if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                    String k = keys.get(kIdx);
                    ValueSlice vs = vals.get(vIdx);
                    if (vs.parsed == null) continue;
                    switch (k) {
                        case "class":
                            cls = String.valueOf(vs.parsed);
                            keptKeys.add(k);
                            keptVals.add(vs);
                            break;
                        case "oneway":
                        case "ramp":
                        case "brunnel":
                        case "layer":
                            keptKeys.add(k);
                            keptVals.add(vs);
                            break;
                        case "service":
                            service = String.valueOf(vs.parsed);
                            break;
                        case "access":
                            access = String.valueOf(vs.parsed);
                            break;
                    }
                }
            }
            if (MvtDecoder.mapRoadClass(cls) == MvtDecoder.CLS_OTHER) return;
            if ("driveway".equals(service) || "parking_aisle".equals(service) || "drive-through".equals(service)) return;
            if ("no".equals(access) || "private".equals(access)) return;

        } else if (layerKind == LAYER_TRANSPORT_NAME) {
            String name = "", nameLatin = "", ref = "";
            ValueSlice nameVs = null, nameLatinVs = null, refVs = null, classVs = null;
            if (tagsStart >= 0) {
                Reader tr = new Reader(data, tagsStart, tagsEnd);
                while (tr.hasRemaining()) {
                    int kIdx = tr.readVarint32();
                    if (!tr.hasRemaining()) break;
                    int vIdx = tr.readVarint32();
                    if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                    String k = keys.get(kIdx);
                    ValueSlice vs = vals.get(vIdx);
                    if (vs.parsed == null) continue;
                    switch (k) {
                        case "name":
                            name = String.valueOf(vs.parsed);
                            nameVs = vs;
                            break;
                        case "name:latin":
                            if (nameLatin.isEmpty()) {
                                nameLatin = String.valueOf(vs.parsed);
                                nameLatinVs = vs;
                            }
                            break;
                        case "ref":
                            ref = String.valueOf(vs.parsed);
                            refVs = vs;
                            break;
                        case "class":
                            classVs = vs;
                            break;
                    }
                }
            }
            if (name.isEmpty() && !nameLatin.isEmpty()) {
                name = nameLatin;
                nameVs = nameLatinVs;
            }
            if (name.isEmpty() && ref.isEmpty()) return;
            if (nameVs != null && !name.isEmpty()) {
                keptKeys.add("name");
                keptVals.add(nameVs);
            }
            if (refVs != null && !ref.isEmpty()) {
                keptKeys.add("ref");
                keptVals.add(refVs);
            }
            if (classVs != null) {
                keptKeys.add("class");
                keptVals.add(classVs);
            }

        } else if (layerKind == LAYER_WATERWAY) {
            if (tagsStart >= 0) {
                Reader tr = new Reader(data, tagsStart, tagsEnd);
                while (tr.hasRemaining()) {
                    int kIdx = tr.readVarint32();
                    if (!tr.hasRemaining()) break;
                    int vIdx = tr.readVarint32();
                    if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                    String k = keys.get(kIdx);
                    ValueSlice vs = vals.get(vIdx);
                    if (vs.parsed == null) continue;
                    if ("class".equals(k)) {
                        keptKeys.add(k);
                        keptVals.add(vs);
                    }
                }
            }

        } else if (layerKind == LAYER_BOUNDARY) {
            if (tagsStart < 0) return;
            int adminLevel = -1, maritime = 0;
            Reader tr = new Reader(data, tagsStart, tagsEnd);
            while (tr.hasRemaining()) {
                int kIdx = tr.readVarint32();
                if (!tr.hasRemaining()) break;
                int vIdx = tr.readVarint32();
                if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                String k = keys.get(kIdx);
                ValueSlice vs = vals.get(vIdx);
                if (vs.parsed == null) continue;
                if ("admin_level".equals(k)) {
                    adminLevel = asInt(vs.parsed);
                    keptKeys.add(k);
                    keptVals.add(vs);
                } else if ("maritime".equals(k)) {
                    maritime = asInt(vs.parsed);
                    keptKeys.add(k);
                    keptVals.add(vs);
                }
            }
            if (adminLevel != 2 || maritime == 1) return;

        } else if (layerKind == LAYER_BUILDING) {
            float minHeight = 0f;
            if (tagsStart >= 0) {
                Reader tr = new Reader(data, tagsStart, tagsEnd);
                while (tr.hasRemaining()) {
                    int kIdx = tr.readVarint32();
                    if (!tr.hasRemaining()) break;
                    int vIdx = tr.readVarint32();
                    if (kIdx < 0 || kIdx >= keys.size() || vIdx < 0 || vIdx >= vals.size()) continue;
                    String k = keys.get(kIdx);
                    ValueSlice vs = vals.get(vIdx);
                    if (vs.parsed == null) continue;
                    switch (k) {
                        case "render_min_height":
                            if (vs.parsed instanceof Number) minHeight = ((Number) vs.parsed).floatValue();
                            keptKeys.add(k);
                            keptVals.add(vs);
                            break;
                        case "render_height":
                        case "height":
                        case "hide_3d":
                            keptKeys.add(k);
                            keptVals.add(vs);
                            break;
                    }
                }
            }
            if (minHeight > 1f) return;
        }

        out.addFeature(geomType, keptKeys, keptVals, data, geomStart, geomEnd);
    }

    private static final class LayerBuilder {
        final String name;
        final int version;
        final int extent;
        final List<String> keys = new ArrayList<>();
        final Map<String, Integer> keyMap = new HashMap<>();
        final List<byte[]> values = new ArrayList<>();
        final Map<ByteArrayKey, Integer> valueMap = new HashMap<>();
        final ByteArrayOutputStream featuresOut = new ByteArrayOutputStream(512);
        final ByteArrayOutputStream featScratch = new ByteArrayOutputStream(128);
        final ByteArrayOutputStream tagsScratch = new ByteArrayOutputStream(32);
        int featureCount;

        LayerBuilder(String name, int version, int extent) {
            this.name = name;
            this.version = version;
            this.extent = extent;
        }

        void addFeature(int geomType, List<String> fKeys, List<ValueSlice> fVals,
                        byte[] data, int geomStart, int geomEnd) throws IOException {
            tagsScratch.reset();
            for (int i = 0; i < fKeys.size(); i++) {
                int kIdx = internKey(fKeys.get(i));
                int vIdx = internValue(fVals.get(i).raw);
                writeVarint32(tagsScratch, kIdx);
                writeVarint32(tagsScratch, vIdx);
            }

            featScratch.reset();
            if (tagsScratch.size() > 0) {
                writeVarint32(featScratch, (2 << 3) | 2);
                writeVarint32(featScratch, tagsScratch.size());
                tagsScratch.writeTo(featScratch);
            }
            writeVarint32(featScratch, (3 << 3) | 0);
            writeVarint32(featScratch, geomType);

            int geomLen = geomEnd - geomStart;
            writeVarint32(featScratch, (4 << 3) | 2);
            writeVarint32(featScratch, geomLen);
            featScratch.write(data, geomStart, geomLen);

            writeVarint32(featuresOut, (2 << 3) | 2);
            writeVarint32(featuresOut, featScratch.size());
            featScratch.writeTo(featuresOut);
            featureCount++;
        }

        private int internKey(String k) {
            Integer idx = keyMap.get(k);
            if (idx != null) return idx;
            int next = keys.size();
            keys.add(k);
            keyMap.put(k, next);
            return next;
        }

        private int internValue(byte[] rawVal) {
            ByteArrayKey key = new ByteArrayKey(rawVal);
            Integer idx = valueMap.get(key);
            if (idx != null) return idx;
            int next = values.size();
            values.add(rawVal);
            valueMap.put(key, next);
            return next;
        }

        byte[] toByteArray() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(featuresOut.size() + 256);
            writeVarint32(out, (15 << 3) | 0);
            writeVarint32(out, version);

            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            writeVarint32(out, (1 << 3) | 2);
            writeVarint32(out, nameBytes.length);
            out.write(nameBytes);

            featuresOut.writeTo(out);

            for (String k : keys) {
                byte[] kb = k.getBytes(StandardCharsets.UTF_8);
                writeVarint32(out, (3 << 3) | 2);
                writeVarint32(out, kb.length);
                out.write(kb);
            }
            for (byte[] v : values) {
                writeVarint32(out, (4 << 3) | 2);
                writeVarint32(out, v.length);
                out.write(v);
            }
            if (extent != 4096) {
                writeVarint32(out, (5 << 3) | 0);
                writeVarint32(out, extent);
            }
            return out.toByteArray();
        }
    }

    private static final class ByteArrayKey {
        final byte[] bytes;
        final int hash;

        ByteArrayKey(byte[] bytes) {
            this.bytes = bytes;
            this.hash = Arrays.hashCode(bytes);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            return o instanceof ByteArrayKey && Arrays.equals(bytes, ((ByteArrayKey) o).bytes);
        }
    }

    private static final class ValueSlice {
        final byte[] raw;
        final Object parsed;

        ValueSlice(byte[] raw, Object parsed) {
            this.raw = raw;
            this.parsed = parsed;
        }
    }

    private static ValueSlice parseValueSlice(byte[] data, int start, int end) {
        byte[] raw = Arrays.copyOfRange(data, start, end);
        Reader r = new Reader(data, start, end);
        Object out = null;
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) out = r.readString();
            else if (field == 2 && wire == 5) out = Float.intBitsToFloat(r.readFixed32());
            else if (field == 3 && wire == 1) out = Double.longBitsToDouble(r.readFixed64());
            else if (field == 4 && wire == 0) out = r.readVarint64();
            else if (field == 5 && wire == 0) out = r.readVarint64();
            else if (field == 6 && wire == 0) {
                long v = r.readVarint64();
                out = (v >>> 1) ^ -(v & 1);
            } else if (field == 7 && wire == 0) out = r.readVarint32() != 0;
            else if (!r.skip(wire)) break;
        }
        return new ValueSlice(raw, out);
    }

    private static int asInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void writeVarint32(ByteArrayOutputStream out, int v) {
        int u = v;
        while ((u & ~0x7F) != 0) {
            out.write((u & 0x7F) | 0x80);
            u >>>= 7;
        }
        out.write(u);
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
            int v = (buf[pos] & 0xFF)
                    | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16)
                    | ((buf[pos + 3] & 0xFF) << 24);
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
            if (len <= 0 || pos + len > end) {
                pos = Math.min(end, pos + Math.max(0, len));
                return "";
            }
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        boolean skip(int wire) {
            switch (wire) {
                case 0: readVarint64(); return true;
                case 1: pos = Math.min(end, pos + 8); return true;
                case 2:
                    int len = readVarint32();
                    pos = Math.min(end, pos + Math.max(0, len));
                    return true;
                case 5: pos = Math.min(end, pos + 4); return true;
                default: return false;
            }
        }
    }
}
