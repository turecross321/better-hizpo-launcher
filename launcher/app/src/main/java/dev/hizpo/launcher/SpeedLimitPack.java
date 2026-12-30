package dev.hizpo.launcher;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Compact offline {@code .hspd} speed-limit region pack reader and tile decoder.
 * Pure Java (zero Android imports) so it runs identically on Android and JVM unit tests.
 *
 * <p>Layout (little-endian, mirroring {@link HmapPack}):
 * <ul>
 *   <li>Bytes {@code 0..63}: 64-byte header ({@code "HSPD"} magic, version 1, flags, buildEpochSec,
 *       16-byte regionId, z14 bounds, tileCount, nonEmptyTileCount, indexOffset).</li>
 *   <li>Bytes {@code 64..indexOffset-1}: concatenated raw-DEFLATE speed-tile blobs.</li>
 *   <li>Bytes {@code indexOffset..eof-5}: sorted {@code tileCount} entries of 16 bytes
 *       ({@code int64 tileKey}, {@code uint32 relOffset}, {@code int32 compressedLength}).</li>
 *   <li>Last 4 bytes: {@code uint32 CRC32} over header + sorted index table.</li>
 * </ul>
 */
final class SpeedLimitPack implements Closeable {
    static final int MAGIC = 0x44505348; // "HSPD" LE
    static final int VERSION = 1;
    static final int HEADER_SIZE = 68;
    static final int INDEX_ENTRY_SIZE = 16;
    static final int ZOOM = 14;
    static final double HALF_WORLD = 20037508.342789244;
    static final float QUANT_EXTENT = 4096f;

    static final int BIT_ONEWAY = 1 << 0;
    static final int BIT_UNCERTAIN = 1 << 1;
    static final int BIT_BIDIR_SPLIT = 1 << 2;
    static final int BIT_PRIORITY_ROAD = 1 << 3;

    static final class SpeedWay {
        final int limitFwdKph;
        final int limitRevKph;
        final int flags;
        /** Tile-relative Web Mercator metres (x east, y north from tile center), length = 2 * pointCount. */
        final float[] xy;

        SpeedWay(int limitFwdKph, int limitRevKph, int flags, float[] xy) {
            this.limitFwdKph = limitFwdKph;
            this.limitRevKph = limitRevKph;
            this.flags = flags;
            this.xy = xy;
        }

        boolean isOneway() { return (flags & BIT_ONEWAY) != 0; }
        boolean isUncertain() { return (flags & BIT_UNCERTAIN) != 0; }
        boolean isBidirSplit() { return (flags & BIT_BIDIR_SPLIT) != 0; }
        boolean isPriorityRoad() { return (flags & BIT_PRIORITY_ROAD) != 0; }
    }

    static final class SpeedTile {
        final int tx, ty;
        final double centerXm, centerYm;
        final SpeedWay[] ways;

        SpeedTile(int tx, int ty, double centerXm, double centerYm, SpeedWay[] ways) {
            this.tx = tx;
            this.ty = ty;
            this.centerXm = centerXm;
            this.centerYm = centerYm;
            this.ways = ways;
        }
    }

    static final class PackInfo {
        final File file;
        final String regionId;
        final int version;
        final long buildEpochSec;
        final int minX, minY, maxX, maxY;
        final int tileCount;
        final int nonEmptyTileCount;
        final long fileSizeBytes;

        PackInfo(File file, String regionId, int version, long buildEpochSec,
                 int minX, int minY, int maxX, int maxY,
                 int tileCount, int nonEmptyTileCount, long fileSizeBytes) {
            this.file = file;
            this.regionId = regionId;
            this.version = version;
            this.buildEpochSec = buildEpochSec;
            this.minX = minX;
            this.minY = minY;
            this.maxX = maxX;
            this.maxY = maxY;
            this.tileCount = tileCount;
            this.nonEmptyTileCount = nonEmptyTileCount;
            this.fileSizeBytes = fileSizeBytes;
        }
    }

    private final PackInfo info;
    private final RandomAccessFile raf;
    private final FileChannel channel;
    private final long[] keys;
    private final int[] relOffsets;
    private final int[] lengths;
    private volatile boolean closed;

    private SpeedLimitPack(PackInfo info, RandomAccessFile raf,
                           long[] keys, int[] relOffsets, int[] lengths) {
        this.info = info;
        this.raf = raf;
        this.channel = raf.getChannel();
        this.keys = keys;
        this.relOffsets = relOffsets;
        this.lengths = lengths;
    }

    static long tileKey(int tx, int ty) {
        return (((long) tx) << 32) | (ty & 0xffffffffL);
    }

    static SpeedLimitPack open(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("Pack not found: " + file);
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            long fileLen = raf.length();
            if (fileLen < HEADER_SIZE + 4) throw new IOException("Truncated HSPD pack: " + file);
            byte[] hdr = new byte[HEADER_SIZE];
            raf.seek(0L);
            raf.readFully(hdr);
            ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int magic = hb.getInt();
            if (magic != MAGIC) throw new IOException("Bad HSPD magic: 0x" + Integer.toHexString(magic));
            int version = hb.getInt();
            if (version != VERSION) throw new IOException("Unsupported HSPD version: " + version);
            hb.getInt(); // flags
            long buildEpoch = hb.getLong();
            byte[] idBytes = new byte[16];
            hb.get(idBytes);
            int idLen = 0;
            while (idLen < idBytes.length && idBytes[idLen] != 0) idLen++;
            String regionId = new String(idBytes, 0, idLen, StandardCharsets.US_ASCII);
            int minX = hb.getInt(), minY = hb.getInt(), maxX = hb.getInt(), maxY = hb.getInt();
            int tileCount = hb.getInt(), nonEmpty = hb.getInt();
            long indexOffset = hb.getLong();
            long expectedIndexBytes = (long) tileCount * INDEX_ENTRY_SIZE;
            if (tileCount < 0 || indexOffset < HEADER_SIZE || indexOffset + expectedIndexBytes + 4L != fileLen) {
                throw new IOException("Corrupt HSPD header/index size");
            }

            byte[] idxBytes = new byte[(int) expectedIndexBytes];
            raf.seek(indexOffset);
            raf.readFully(idxBytes);
            byte[] crcBytes = new byte[4];
            raf.readFully(crcBytes);
            long expectedCrc = ByteBuffer.wrap(crcBytes).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xffffffffL;
            CRC32 crc = new CRC32();
            crc.update(hdr);
            crc.update(idxBytes);
            if (crc.getValue() != expectedCrc) {
                throw new IOException("HSPD CRC32 mismatch");
            }

            ByteBuffer ib = ByteBuffer.wrap(idxBytes).order(ByteOrder.LITTLE_ENDIAN);
            long[] keys = new long[tileCount];
            int[] relOffsets = new int[tileCount];
            int[] lengths = new int[tileCount];
            for (int i = 0; i < tileCount; i++) {
                keys[i] = ib.getLong();
                relOffsets[i] = ib.getInt();
                lengths[i] = ib.getInt();
            }
            PackInfo info = new PackInfo(file, regionId, version, buildEpoch,
                    minX, minY, maxX, maxY, tileCount, nonEmpty, fileLen);
            return new SpeedLimitPack(info, raf, keys, relOffsets, lengths);
        } catch (Throwable t) {
            try { raf.close(); } catch (IOException ignored) { }
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException(t);
        }
    }

    PackInfo info() { return info; }

    boolean containsBounds(int tx, int ty) {
        return tx >= info.minX && tx <= info.maxX && ty >= info.minY && ty <= info.maxY;
    }

    SpeedTile readTile(int tx, int ty) throws IOException {
        if (closed) return null;
        int idx = Arrays.binarySearch(keys, tileKey(tx, ty));
        if (idx < 0) return null;
        int len = lengths[idx];
        if (len <= 0) return null;
        long absOffset = (long) HEADER_SIZE + (relOffsets[idx] & 0xffffffffL);
        byte[] compressed = new byte[len];
        ByteBuffer buf = ByteBuffer.wrap(compressed);
        long pos = absOffset;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) throw new IOException("Unexpected EOF reading HSPD tile");
            pos += n;
        }
        byte[] raw = inflateRaw(compressed);
        return decodeTile(raw, tx, ty);
    }

    static byte[] inflateRaw(byte[] compressed) throws IOException {
        Inflater inf = new Inflater(true);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(compressed.length * 2)) {
            inf.setInput(compressed);
            byte[] scratch = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(scratch);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    out.write(scratch, 0, n);
                }
            }
            return out.toByteArray();
        } catch (DataFormatException e) {
            throw new IOException("Invalid DEFLATE speed tile", e);
        } finally {
            inf.end();
        }
    }

    static SpeedTile decodeTile(byte[] raw, int tx, int ty) throws IOException {
        double tileSizeM = (2.0 * HALF_WORLD) / (1 << ZOOM);
        double centerXm = -HALF_WORLD + (tx + 0.5) * tileSizeM;
        double centerYm = HALF_WORLD - (ty + 0.5) * tileSizeM;
        double cosLat = Math.cos(Math.toRadians(MvtDecoder.ymToLat(centerYm)));
        if (raw == null || raw.length < 2) {
            return new SpeedTile(tx, ty, centerXm, centerYm, new SpeedWay[0]);
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int wayCount = bb.getShort() & 0xffff;
        SpeedWay[] ways = new SpeedWay[wayCount];
        for (int i = 0; i < wayCount; i++) {
            if (bb.remaining() < 5) throw new IOException("Truncated speed way");
            int fwd = bb.get() & 0xff;
            int rev = bb.get() & 0xff;
            int flags = bb.get() & 0xff;
            int pts = bb.getShort() & 0xffff;
            if (bb.remaining() < pts * 4) throw new IOException("Truncated speed way points");
            float[] xy = new float[pts * 2];
            for (int p = 0; p < pts; p++) {
                short qx = bb.getShort();
                short qy = bb.getShort();
                float lx = (float) (((qx / QUANT_EXTENT) - 0.5) * tileSizeM * cosLat);
                float ly = (float) ((0.5 - (qy / QUANT_EXTENT)) * tileSizeM * cosLat);
                xy[p * 2] = lx;
                xy[p * 2 + 1] = ly;
            }
            ways[i] = new SpeedWay(fwd, rev, flags, xy);
        }
        return new SpeedTile(tx, ty, centerXm, centerYm, ways);
    }

    @Override public void close() throws IOException {
        closed = true;
        raf.close();
    }
}
