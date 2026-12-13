package dev.hizpo.launcher;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Single-file {@code .hmap} region pack reader and resumable {@code .hmap.part} writer.
 *
 * <p>Layout (little-endian):
 * <ul>
 *   <li>Bytes {@code 0..63}: 64-byte header ({@code "HMAP"} magic, version, flags, build epoch,
 *       16-byte {@code regionId}, z14 bounds, tile counts, {@code indexOffset}).</li>
 *   <li>Bytes {@code 64..indexOffset-1}: concatenated raw-DEFLATE {@link CompactTile} blobs.</li>
 *   <li>Bytes {@code indexOffset..eof-5}: sorted {@code tileCount} entries of 16 bytes
 *       ({@code int64 tileKey}, {@code uint32 relOffset}, {@code int32 compressedLength}).</li>
 *   <li>Last 4 bytes: {@code uint32 CRC32} over header + sorted index table.</li>
 * </ul>
 */
final class HmapPack implements Closeable {
    static final int MAGIC = 0x50414D48; // "HMAP" LE
    static final int VERSION = 1;
    static final int HEADER_SIZE = 64;
    static final int INDEX_ENTRY_SIZE = 16;
    static final int FLAG_BUILDINGS = 1 << 0;
    static final int FLAG_ZOOM_14 = 1 << 1;

    private static final int RESUME_MAGIC = 0x53455248; // "HRES" LE

    enum LookupStatus {
        HIT,
        COVERED_EMPTY,
        MISS
    }

    static final class PackInfo {
        final File file;
        final String regionId;
        final int version;
        final int flags;
        final boolean includeBuildings;
        final long buildEpochSec;
        final int minX, minY, maxX, maxY;
        final int tileCount;
        final int nonEmptyTileCount;
        final long fileSizeBytes;

        PackInfo(File file, String regionId, int version, int flags, long buildEpochSec,
                 int minX, int minY, int maxX, int maxY,
                 int tileCount, int nonEmptyTileCount, long fileSizeBytes) {
            this.file = file;
            this.regionId = regionId;
            this.version = version;
            this.flags = flags;
            this.includeBuildings = (flags & FLAG_BUILDINGS) != 0;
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

    private HmapPack(PackInfo info, RandomAccessFile raf,
                     long[] keys, int[] relOffsets, int[] lengths) {
        this.info = info;
        this.raf = raf;
        this.channel = raf.getChannel();
        this.keys = keys;
        this.relOffsets = relOffsets;
        this.lengths = lengths;
    }

    static long tileKey(int x, int y) {
        return (((long) x) << 20) | (y & 0xFFFFFL);
    }

    static int unpackX(long key) {
        return (int) (key >>> 20);
    }

    static int unpackY(long key) {
        return (int) (key & 0xFFFFFL);
    }

    /** Opens an {@code .hmap} file, validates header + CRC32, and loads the sorted tile index into RAM. */
    static HmapPack open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            long fileLen = raf.length();
            if (fileLen < HEADER_SIZE + 4L) {
                throw new IOException("HMAP file too small: " + file);
            }
            byte[] hdrBytes = new byte[HEADER_SIZE];
            raf.seek(0L);
            raf.readFully(hdrBytes);
            HeaderParsed hdr = parseHeaderBytes(hdrBytes, file, fileLen);

            long expectedEnd = hdr.indexOffset + (long) hdr.info.tileCount * INDEX_ENTRY_SIZE + 4L;
            if (fileLen != expectedEnd) {
                throw new IOException("HMAP length mismatch: expected " + expectedEnd + ", got " + fileLen);
            }

            int idxByteLen = hdr.info.tileCount * INDEX_ENTRY_SIZE;
            byte[] idxBytes = new byte[idxByteLen];
            raf.seek(hdr.indexOffset);
            raf.readFully(idxBytes);

            byte[] crcBytes = new byte[4];
            raf.readFully(crcBytes);
            int expectedCrc = ByteBuffer.wrap(crcBytes).order(ByteOrder.LITTLE_ENDIAN).getInt();

            CRC32 crc = new CRC32();
            crc.update(hdrBytes);
            crc.update(idxBytes);
            if ((int) crc.getValue() != expectedCrc) {
                throw new IOException("HMAP CRC32 verification failed for " + file.getName());
            }

            ByteBuffer bb = ByteBuffer.wrap(idxBytes).order(ByteOrder.LITTLE_ENDIAN);
            int n = hdr.info.tileCount;
            long[] keys = new long[n];
            int[] relOffsets = new int[n];
            int[] lengths = new int[n];
            long prevKey = Long.MIN_VALUE;
            for (int i = 0; i < n; i++) {
                long k = bb.getLong();
                if (i > 0 && k <= prevKey) {
                    throw new IOException("HMAP index not strictly sorted at " + i);
                }
                prevKey = k;
                keys[i] = k;
                relOffsets[i] = bb.getInt();
                lengths[i] = bb.getInt();
            }

            return new HmapPack(hdr.info, raf, keys, relOffsets, lengths);
        } catch (IOException | RuntimeException e) {
            try {
                raf.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    /** Scans all {@code .hmap} headers in {@code packDir} without loading index tables. */
    static List<PackInfo> listPacks(File packDir) {
        if (packDir == null || !packDir.isDirectory()) return Collections.emptyList();
        File[] files = packDir.listFiles((dir, name) -> name.endsWith(".hmap"));
        if (files == null || files.length == 0) return Collections.emptyList();

        List<PackInfo> out = new ArrayList<>(files.length);
        byte[] hdr = new byte[HEADER_SIZE];
        for (File f : files) {
            if (!f.isFile()) continue;
            long len = f.length();
            if (len < HEADER_SIZE + 4L) continue;
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.readFully(hdr);
                HeaderParsed parsed = parseHeaderBytes(hdr, f, len);
                if (parsed.indexOffset + (long) parsed.info.tileCount * INDEX_ENTRY_SIZE + 4L == len) {
                    out.add(parsed.info);
                }
            } catch (IOException ignored) {
            }
        }
        out.sort(Comparator.comparing(p -> p.regionId));
        return out;
    }

    PackInfo info() {
        return info;
    }

    LookupStatus statusOf(int x, int y) {
        int idx = Arrays.binarySearch(keys, tileKey(x, y));
        if (idx < 0) return LookupStatus.MISS;
        return lengths[idx] == 0 ? LookupStatus.COVERED_EMPTY : LookupStatus.HIT;
    }

    boolean containsTile(int x, int y) {
        return Arrays.binarySearch(keys, tileKey(x, y)) >= 0;
    }

    /**
     * Thread-safe random-access tile read and inflate.
     *
     * @return inflated MVT bytes if present, empty {@code byte[0]} if covered-empty, or {@code null} if not in pack.
     */
    byte[] readTile(int x, int y) throws IOException {
        byte[] compressed = readCompressedTile(x, y);
        if (compressed == null) return null;
        if (compressed.length == 0) return CompactTile.EMPTY_BYTES;
        return CompactTile.toMvtBytes(compressed);
    }

    /**
     * Thread-safe random-access raw compressed blob read (without inflating).
     *
     * @return compressed blob if present, {@code byte[0]} if covered-empty, or {@code null} if not in pack.
     */
    byte[] readCompressedTile(int x, int y) throws IOException {
        if (closed) throw new IOException("HmapPack is closed: " + info.regionId);
        int idx = Arrays.binarySearch(keys, tileKey(x, y));
        if (idx < 0) return null;
        int len = lengths[idx];
        if (len <= 0) return CompactTile.EMPTY_BYTES;

        long filePos = HEADER_SIZE + Integer.toUnsignedLong(relOffsets[idx]);
        byte[] buf = new byte[len];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        while (bb.hasRemaining()) {
            int n = channel.read(bb, filePos + bb.position());
            if (n < 0) {
                throw new IOException("Unexpected EOF reading tile " + x + "," + y + " from " + info.regionId);
            }
        }
        return buf;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        raf.close();
    }

    private static final class HeaderParsed {
        final PackInfo info;
        final long indexOffset;

        HeaderParsed(PackInfo info, long indexOffset) {
            this.info = info;
            this.indexOffset = indexOffset;
        }
    }

    private static HeaderParsed parseHeaderBytes(byte[] hdr, File file, long fileLen) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt();
        if (magic != MAGIC) throw new IOException("Invalid HMAP magic: " + Integer.toHexString(magic));
        int version = bb.getShort() & 0xFFFF;
        if (version != VERSION) throw new IOException("Unsupported HMAP version: " + version);
        int flags = bb.getShort() & 0xFFFF;
        long buildEpochSec = bb.getLong();

        byte[] idBytes = new byte[16];
        bb.get(idBytes);
        int idLen = 0;
        while (idLen < idBytes.length && idBytes[idLen] != 0) idLen++;
        String regionId = new String(idBytes, 0, idLen, StandardCharsets.UTF_8);

        int minX = bb.getInt();
        int minY = bb.getInt();
        int maxX = bb.getInt();
        int maxY = bb.getInt();
        int tileCount = bb.getInt();
        int nonEmptyCount = bb.getInt();
        long indexOffset = bb.getLong();

        if (tileCount < 0 || nonEmptyCount < 0 || nonEmptyCount > tileCount || indexOffset < HEADER_SIZE) {
            throw new IOException("Corrupt HMAP header counts in " + file.getName());
        }
        PackInfo info = new PackInfo(file, regionId, version, flags, buildEpochSec,
                minX, minY, maxX, maxY, tileCount, nonEmptyCount, fileLen);
        return new HeaderParsed(info, indexOffset);
    }

    // -------------------------------------------------------------------------
    // Resumable Streaming Pack Writer (.hmap.part + .hmap.resume -> .hmap)

    static final class Writer implements Closeable {
        private static final class Entry {
            final long key;
            final int relOffset;
            final int length;

            Entry(long key, int relOffset, int length) {
                this.key = key;
                this.relOffset = relOffset;
                this.length = length;
            }
        }

        private final File finalFile;
        private final File partFile;
        private final File resumeFile;
        private final String regionId;
        private final boolean includeBuildings;
        private final long buildEpochSec;
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final List<Entry> entries = new ArrayList<>(1024);

        private long dataBytesWritten;
        private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        private int resumedCompletedChunks;
        private boolean finished;

        Writer(File finalFile, String regionId, boolean includeBuildings, long buildEpochSec) throws IOException {
            this(finalFile, regionId, includeBuildings, buildEpochSec, false);
        }

        private Writer(File finalFile, String regionId, boolean includeBuildings,
                       long buildEpochSec, boolean tryResume) throws IOException {
            this.finalFile = finalFile;
            File parent = finalFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Cannot create pack directory: " + parent);
            }
            this.partFile = new File(parent, finalFile.getName() + ".part");
            this.resumeFile = new File(parent, finalFile.getName() + ".resume");
            this.regionId = regionId;
            this.includeBuildings = includeBuildings;
            this.buildEpochSec = buildEpochSec;

            boolean resumed = false;
            if (tryResume && partFile.isFile() && resumeFile.isFile()) {
                resumed = loadResumeState();
            }

            if (resumed) {
                this.raf = new RandomAccessFile(partFile, "rw");
                this.raf.setLength(HEADER_SIZE + dataBytesWritten);
                this.channel = raf.getChannel();
                this.channel.position(HEADER_SIZE + dataBytesWritten);
            } else {
                if (resumeFile.exists()) resumeFile.delete();
                this.raf = new RandomAccessFile(partFile, "rw");
                this.raf.setLength(0L);
                this.channel = raf.getChannel();
                ByteBuffer zeros = ByteBuffer.allocate(HEADER_SIZE);
                writeAll(zeros);
                this.dataBytesWritten = 0L;
            }
        }

        /** Opens an existing {@code .hmap.part} + {@code .hmap.resume} for resumption, or starts fresh if absent/corrupt. */
        static Writer openOrResume(File finalFile, String regionId, boolean includeBuildings,
                                   long buildEpochSec) throws IOException {
            return new Writer(finalFile, regionId, includeBuildings, buildEpochSec, true);
        }

        int resumedCompletedChunks() {
            return resumedCompletedChunks;
        }

        File partFile() {
            return partFile;
        }

        File resumeFile() {
            return resumeFile;
        }

        private boolean loadResumeState() {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(resumeFile)))) {
                if (in.readInt() != RESUME_MAGIC) return false;
                if (in.readInt() != 1) return false;
                String savedRegion = in.readUTF();
                boolean savedBld = in.readBoolean();
                if (!regionId.equals(savedRegion) || savedBld != includeBuildings) return false;
                int chunks = in.readInt();
                long dataBytes = in.readLong();
                if (partFile.length() < HEADER_SIZE + dataBytes) return false;
                int count = in.readInt();
                if (count < 0) return false;
                List<Entry> loaded = new ArrayList<>(count);
                int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE;
                int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
                for (int i = 0; i < count; i++) {
                    long k = in.readLong();
                    int off = in.readInt();
                    int len = in.readInt();
                    loaded.add(new Entry(k, off, len));
                    int tx = unpackX(k), ty = unpackY(k);
                    if (tx < x0) x0 = tx;
                    if (tx > x1) x1 = tx;
                    if (ty < y0) y0 = ty;
                    if (ty > y1) y1 = ty;
                }
                entries.clear();
                entries.addAll(loaded);
                this.dataBytesWritten = dataBytes;
                this.resumedCompletedChunks = chunks;
                this.minX = x0;
                this.minY = y0;
                this.maxX = x1;
                this.maxY = y1;
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        /** Appends a tile's compacted blob (pass null or empty {@code byte[0]} for covered empty tiles). */
        void addTile(int x, int y, byte[] compactBlob) throws IOException {
            if (finished) throw new IllegalStateException("Writer already finished");
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;

            long key = tileKey(x, y);
            if (compactBlob == null || compactBlob.length == 0) {
                entries.add(new Entry(key, 0, 0));
                return;
            }
            if (dataBytesWritten + compactBlob.length > 0xFFFFFFFFL) {
                throw new IOException("HMAP pack exceeds 4 GB data limit");
            }
            int relOffset = (int) dataBytesWritten;
            writeAll(ByteBuffer.wrap(compactBlob));
            dataBytesWritten += compactBlob.length;
            entries.add(new Entry(key, relOffset, compactBlob.length));
        }

        /** Flushes partial tile data and writes a {@code .hmap.resume} checkpoint. */
        void checkpoint(int completedChunks) throws IOException {
            if (finished) return;
            channel.force(false);
            File tmp = new File(resumeFile.getParentFile(), resumeFile.getName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
                out.writeInt(RESUME_MAGIC);
                out.writeInt(1);
                out.writeUTF(regionId);
                out.writeBoolean(includeBuildings);
                out.writeInt(completedChunks);
                out.writeLong(dataBytesWritten);
                out.writeInt(entries.size());
                for (Entry e : entries) {
                    out.writeLong(e.key);
                    out.writeInt(e.relOffset);
                    out.writeInt(e.length);
                }
                out.flush();
            }
            if (resumeFile.exists()) resumeFile.delete();
            if (!tmp.renameTo(resumeFile)) {
                throw new IOException("Failed to commit resume checkpoint: " + resumeFile);
            }
        }

        /** Sorts index entries, writes index + CRC32 + header, fsyncs, and atomically renames {@code .part} to {@code .hmap}. */
        void finish() throws IOException {
            if (finished) return;
            finished = true;

            // Sort by tileKey ascending and deduplicate (keep latest entry on duplicate tile)
            entries.sort(Comparator.comparingLong(e -> e.key));
            List<Entry> deduped = new ArrayList<>(entries.size());
            for (int i = 0; i < entries.size(); i++) {
                Entry cur = entries.get(i);
                if (i + 1 < entries.size() && entries.get(i + 1).key == cur.key) continue;
                deduped.add(cur);
            }

            int tileCount = deduped.size();
            int nonEmptyCount = 0;
            for (Entry e : deduped) {
                if (e.length > 0) nonEmptyCount++;
            }

            long indexOffset = HEADER_SIZE + dataBytesWritten;
            ByteBuffer idxBuf = ByteBuffer.allocate(tileCount * INDEX_ENTRY_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            for (Entry e : deduped) {
                idxBuf.putLong(e.key);
                idxBuf.putInt(e.relOffset);
                idxBuf.putInt(e.length);
            }
            idxBuf.flip();

            channel.position(indexOffset);
            writeAll(idxBuf);

            int flags = FLAG_ZOOM_14 | (includeBuildings ? FLAG_BUILDINGS : 0);
            int bx0 = tileCount == 0 ? 0 : minX;
            int by0 = tileCount == 0 ? 0 : minY;
            int bx1 = tileCount == 0 ? 0 : maxX;
            int by1 = tileCount == 0 ? 0 : maxY;

            ByteBuffer hdrBuf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            hdrBuf.putInt(MAGIC);
            hdrBuf.putShort((short) VERSION);
            hdrBuf.putShort((short) flags);
            hdrBuf.putLong(buildEpochSec);
            byte[] idBytes = regionId.getBytes(StandardCharsets.UTF_8);
            byte[] paddedId = new byte[16];
            System.arraycopy(idBytes, 0, paddedId, 0, Math.min(16, idBytes.length));
            hdrBuf.put(paddedId);
            hdrBuf.putInt(bx0);
            hdrBuf.putInt(by0);
            hdrBuf.putInt(bx1);
            hdrBuf.putInt(by1);
            hdrBuf.putInt(tileCount);
            hdrBuf.putInt(nonEmptyCount);
            hdrBuf.putLong(indexOffset);
            hdrBuf.flip();

            CRC32 crc = new CRC32();
            crc.update(hdrBuf.array());
            crc.update(idxBuf.array());

            ByteBuffer crcBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            crcBuf.putInt((int) crc.getValue());
            crcBuf.flip();

            channel.position(indexOffset + (long) tileCount * INDEX_ENTRY_SIZE);
            writeAll(crcBuf);

            channel.position(0L);
            writeAll(hdrBuf);

            channel.force(true);
            raf.close();

            if (resumeFile.exists()) resumeFile.delete();
            if (finalFile.exists() && !finalFile.delete()) {
                throw new IOException("Cannot replace existing HMAP file: " + finalFile);
            }
            if (!partFile.renameTo(finalFile)) {
                throw new IOException("Cannot rename " + partFile + " to " + finalFile);
            }
        }

        private void writeAll(ByteBuffer bb) throws IOException {
            while (bb.hasRemaining()) {
                channel.write(bb);
            }
        }

        @Override
        public void close() throws IOException {
            if (!finished) {
                raf.close();
            }
        }
    }
}
