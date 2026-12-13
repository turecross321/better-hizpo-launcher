package dev.hizpo.launcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Pure-Java PMTiles v3 client for OpenFreeMap on Cloudflare R2.
 *
 * <p>Supports latest archive discovery via {@code btrfs.openfreemap.com/files.txt},
 * standard PMTiles v3 Hilbert curve coordinate mapping, 127-byte header and columnar
 * varint directory decoding, and coalesced HTTP Range-request streaming.
 */
final class PmTilesClient {
    static final String DEFAULT_INDEX_URL = "https://btrfs.openfreemap.com/files.txt";
    static final String DEFAULT_BASE_URL = "https://btrfs.openfreemap.com/";
    static final String USER_AGENT = "hizpo-launcher/2.0";

    static final int HEADER_SIZE = 127;
    static final int COMPRESSION_UNKNOWN = 0;
    static final int COMPRESSION_NONE = 1;
    static final int COMPRESSION_GZIP = 2;
    static final int COMPRESSION_BROTLI = 3;
    static final int COMPRESSION_ZSTD = 4;

    static final int TILE_TYPE_MVT = 1;

    static final int DEFAULT_MAX_GAP_BYTES = 256 * 1024;       // 256 KB
    static final int DEFAULT_MAX_CHUNK_BYTES = 3 * 1024 * 1024; // 3 MB

    private static final int INITIAL_FETCH_BYTES = 16_384;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_RETRIES = 3;

    private static final Pattern PLANET_PATH_RE =
            Pattern.compile("^areas/planet/(\\d+_\\d+_pt)/tiles\\.pmtiles$");

    private final String overrideUrl;

    PmTilesClient() {
        this(null);
    }

    PmTilesClient(String overrideUrl) {
        this.overrideUrl = overrideUrl;
    }

    // -------------------------------------------------------------------------
    // Discovery

    /** Resolves the latest OpenFreeMap planet PMTiles URL (or returns the override URL if set). */
    String resolveArchiveUrl() throws IOException {
        if (overrideUrl != null && !overrideUrl.isEmpty()) return overrideUrl;
        return discoverLatestUrl(DEFAULT_INDEX_URL, DEFAULT_BASE_URL);
    }

    static String discoverLatestUrl() throws IOException {
        return discoverLatestUrl(DEFAULT_INDEX_URL, DEFAULT_BASE_URL);
    }

    static String discoverLatestUrl(String indexUrl, String baseUrl) throws IOException {
        String body = fetchText(indexUrl);
        String path = parseLatestPlanetPath(body);
        if (path == null) {
            throw new IOException("No planet PMTiles path found in " + indexUrl);
        }
        String base = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        return base + path;
    }

    static String parseLatestPlanetPath(String filesTxt) {
        if (filesTxt == null || filesTxt.isEmpty()) return null;
        String bestVersion = null;
        String bestPath = null;
        String[] lines = filesTxt.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            Matcher m = PLANET_PATH_RE.matcher(line);
            if (m.matches()) {
                String ver = m.group(1);
                if (bestVersion == null || ver.compareTo(bestVersion) > 0) {
                    bestVersion = ver;
                    bestPath = line;
                }
            }
        }
        return bestPath;
    }

    // -------------------------------------------------------------------------
    // Hilbert curve: (z, x, y) <-> PMTiles v3 tileId

    static long xyToTileId(int z, int x, int y) {
        if (z < 0 || z > 26) throw new IllegalArgumentException("Invalid zoom: " + z);
        long n = 1L << z;
        if (x < 0 || x >= n || y < 0 || y >= n) {
            throw new IllegalArgumentException("Tile out of bounds for z=" + z + ": " + x + "," + y);
        }
        if (z == 0) return 0L;
        long acc = 0L;
        for (int tz = 0; tz < z; tz++) {
            acc += 1L << (2 * tz);
        }
        long[] xy = {x, y};
        long d = 0L;
        for (long s = n >>> 1; s > 0; s >>>= 1) {
            long rx = (xy[0] & s) > 0 ? 1L : 0L;
            long ry = (xy[1] & s) > 0 ? 1L : 0L;
            d += s * s * ((3L * rx) ^ ry);
            rotate(n, xy, rx, ry);
        }
        return acc + d;
    }

    static long zxyToTileId(int z, int x, int y) {
        return xyToTileId(z, x, y);
    }

    static int[] tileIdToZxy(long tileId) {
        if (tileId < 0) throw new IllegalArgumentException("Negative tileId: " + tileId);
        long acc = 0L;
        for (int z = 0; z <= 26; z++) {
            long levelTiles = 1L << (2 * z);
            if (tileId < acc + levelTiles) {
                long d = tileId - acc;
                if (z == 0) return new int[]{0, 0, 0};
                long n = 1L << z;
                long t = d;
                long[] xy = {0L, 0L};
                for (long s = 1L; s < n; s <<= 1) {
                    long rx = 1L & (t >>> 1);
                    long ry = 1L & (t ^ rx);
                    rotate(s, xy, rx, ry);
                    xy[0] += s * rx;
                    xy[1] += s * ry;
                    t >>>= 2;
                }
                return new int[]{z, (int) xy[0], (int) xy[1]};
            }
            acc += levelTiles;
        }
        throw new IllegalArgumentException("tileId exceeds z26: " + tileId);
    }

    private static void rotate(long n, long[] xy, long rx, long ry) {
        if (ry == 0L) {
            if (rx == 1L) {
                xy[0] = n - 1L - xy[0];
                xy[1] = n - 1L - xy[1];
            }
            long tmp = xy[0];
            xy[0] = xy[1];
            xy[1] = tmp;
        }
    }

    // -------------------------------------------------------------------------
    // PMTiles v3 Header & Directory

    static final class Header {
        final int specVersion;
        final long rootDirOffset, rootDirLength;
        final long jsonMetadataOffset, jsonMetadataLength;
        final long leafDirsOffset, leafDirsLength;
        final long tileDataOffset, tileDataLength;
        final long numAddressedTiles, numTileEntries, numTileContents;
        final boolean clustered;
        final int internalCompression, tileCompression, tileType;
        final int minZoom, maxZoom;
        final int minLonE7, minLatE7, maxLonE7, maxLatE7;
        final int centerZoom, centerLonE7, centerLatE7;

        Header(int specVersion,
               long rootDirOffset, long rootDirLength,
               long jsonMetadataOffset, long jsonMetadataLength,
               long leafDirsOffset, long leafDirsLength,
               long tileDataOffset, long tileDataLength,
               long numAddressedTiles, long numTileEntries, long numTileContents,
               boolean clustered, int internalCompression, int tileCompression, int tileType,
               int minZoom, int maxZoom,
               int minLonE7, int minLatE7, int maxLonE7, int maxLatE7,
               int centerZoom, int centerLonE7, int centerLatE7) {
            this.specVersion = specVersion;
            this.rootDirOffset = rootDirOffset;
            this.rootDirLength = rootDirLength;
            this.jsonMetadataOffset = jsonMetadataOffset;
            this.jsonMetadataLength = jsonMetadataLength;
            this.leafDirsOffset = leafDirsOffset;
            this.leafDirsLength = leafDirsLength;
            this.tileDataOffset = tileDataOffset;
            this.tileDataLength = tileDataLength;
            this.numAddressedTiles = numAddressedTiles;
            this.numTileEntries = numTileEntries;
            this.numTileContents = numTileContents;
            this.clustered = clustered;
            this.internalCompression = internalCompression;
            this.tileCompression = tileCompression;
            this.tileType = tileType;
            this.minZoom = minZoom;
            this.maxZoom = maxZoom;
            this.minLonE7 = minLonE7;
            this.minLatE7 = minLatE7;
            this.maxLonE7 = maxLonE7;
            this.maxLatE7 = maxLatE7;
            this.centerZoom = centerZoom;
            this.centerLonE7 = centerLonE7;
            this.centerLatE7 = centerLatE7;
        }
    }

    static final class Entry {
        final long tileId;
        final long offset;
        final int length;
        final int runLength;

        Entry(long tileId, long offset, int length, int runLength) {
            this.tileId = tileId;
            this.offset = offset;
            this.length = length;
            this.runLength = runLength;
        }
    }

    static Header parseHeader(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < HEADER_SIZE) {
            throw new IOException("PMTiles header truncated: " + (bytes == null ? 0 : bytes.length));
        }
        if (bytes[0] != 'P' || bytes[1] != 'M' || bytes[2] != 'T' || bytes[3] != 'i'
                || bytes[4] != 'l' || bytes[5] != 'e' || bytes[6] != 's') {
            throw new IOException("Invalid PMTiles magic");
        }
        int specVersion = bytes[7] & 0xFF;
        if (specVersion != 3) {
            throw new IOException("Unsupported PMTiles version: " + specVersion);
        }
        return new Header(
                specVersion,
                le64(bytes, 8), le64(bytes, 16),
                le64(bytes, 24), le64(bytes, 32),
                le64(bytes, 40), le64(bytes, 48),
                le64(bytes, 56), le64(bytes, 64),
                le64(bytes, 72), le64(bytes, 80), le64(bytes, 88),
                (bytes[96] & 0xFF) == 1,
                bytes[97] & 0xFF,
                bytes[98] & 0xFF,
                bytes[99] & 0xFF,
                bytes[100] & 0xFF,
                bytes[101] & 0xFF,
                le32(bytes, 102), le32(bytes, 106),
                le32(bytes, 110), le32(bytes, 114),
                bytes[118] & 0xFF,
                le32(bytes, 119), le32(bytes, 123)
        );
    }

    static List<Entry> parseDirectory(byte[] rawOrCompressedDir, int internalCompression) throws IOException {
        if (rawOrCompressedDir == null || rawOrCompressedDir.length == 0) {
            return Collections.emptyList();
        }
        byte[] dirBytes;
        if (internalCompression == COMPRESSION_GZIP
                || (rawOrCompressedDir.length >= 2
                && (rawOrCompressedDir[0] & 0xFF) == 0x1F && (rawOrCompressedDir[1] & 0xFF) == 0x8B)) {
            dirBytes = gunzip(rawOrCompressedDir);
        } else if (internalCompression == COMPRESSION_NONE || internalCompression == COMPRESSION_UNKNOWN) {
            dirBytes = rawOrCompressedDir;
        } else {
            throw new IOException("Unsupported PMTiles internalCompression: " + internalCompression);
        }

        VarintReader r = new VarintReader(dirBytes);
        int numEntries = (int) r.readVarint();
        if (numEntries < 0) throw new IOException("Negative PMTiles dir entry count");
        if (numEntries == 0) return Collections.emptyList();

        long[] tileIds = new long[numEntries];
        int[] runLengths = new int[numEntries];
        int[] lengths = new int[numEntries];
        long[] offsets = new long[numEntries];

        long lastId = 0L;
        for (int i = 0; i < numEntries; i++) {
            lastId += r.readVarint();
            tileIds[i] = lastId;
        }
        for (int i = 0; i < numEntries; i++) {
            runLengths[i] = (int) r.readVarint();
        }
        for (int i = 0; i < numEntries; i++) {
            lengths[i] = (int) r.readVarint();
        }
        for (int i = 0; i < numEntries; i++) {
            long rawOffset = r.readVarint();
            if (rawOffset == 0L && i > 0) {
                offsets[i] = offsets[i - 1] + lengths[i - 1];
            } else {
                offsets[i] = rawOffset - 1L;
            }
        }

        List<Entry> out = new ArrayList<>(numEntries);
        for (int i = 0; i < numEntries; i++) {
            out.add(new Entry(tileIds[i], offsets[i], lengths[i], runLengths[i]));
        }
        return out;
    }

    /** Binary searches a sorted directory for the greatest entry with {@code entry.tileId <= targetTileId}. */
    static Entry findEntry(List<Entry> dir, long targetTileId) {
        int lo = 0;
        int hi = dir.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long midId = dir.get(mid).tileId;
            if (midId < targetTileId) {
                lo = mid + 1;
            } else if (midId > targetTileId) {
                hi = mid - 1;
            } else {
                return dir.get(mid);
            }
        }
        return hi >= 0 ? dir.get(hi) : null;
    }

    // -------------------------------------------------------------------------
    // Range coalescing & region planning

    static final class TileSpan {
        final int tx, ty;
        final long tileId;
        final long offset;
        final int length;

        TileSpan(int tx, int ty, long tileId, long offset, int length) {
            this.tx = tx;
            this.ty = ty;
            this.tileId = tileId;
            this.offset = offset;
            this.length = length;
        }
    }

    static final class RangeChunk {
        final long startOffset;
        final int length;
        final List<TileSpan> tiles;

        RangeChunk(long startOffset, int length, List<TileSpan> tiles) {
            this.startOffset = startOffset;
            this.length = length;
            this.tiles = tiles;
        }
    }

    static final class DownloadPlan {
        final Header header;
        final List<RangeChunk> chunks;
        final int totalTilesRequested;
        final int presentTileCount;
        final long totalWireBytes;

        DownloadPlan(Header header, List<RangeChunk> chunks,
                     int totalTilesRequested, int presentTileCount, long totalWireBytes) {
            this.header = header;
            this.chunks = chunks;
            this.totalTilesRequested = totalTilesRequested;
            this.presentTileCount = presentTileCount;
            this.totalWireBytes = totalWireBytes;
        }
    }

    static List<RangeChunk> coalesceRanges(List<TileSpan> spans) {
        return coalesceRanges(spans, DEFAULT_MAX_GAP_BYTES, DEFAULT_MAX_CHUNK_BYTES);
    }

    static List<RangeChunk> coalesceRanges(List<TileSpan> spans, int maxGapBytes, int maxChunkBytes) {
        if (spans == null || spans.isEmpty()) return Collections.emptyList();
        List<TileSpan> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparingLong((TileSpan s) -> s.offset)
                .thenComparingInt(s -> -s.length));

        List<RangeChunk> chunks = new ArrayList<>();
        long curStart = sorted.get(0).offset;
        long curEnd = curStart + sorted.get(0).length;
        List<TileSpan> curTiles = new ArrayList<>();
        curTiles.add(sorted.get(0));

        for (int i = 1; i < sorted.size(); i++) {
            TileSpan sp = sorted.get(i);
            long spEnd = sp.offset + sp.length;
            if (spEnd <= curEnd) {
                // Contained completely inside current chunk (e.g., deduplicated tile offset)
                curTiles.add(sp);
                continue;
            }
            long gap = Math.max(0L, sp.offset - curEnd);
            long newEnd = Math.max(curEnd, spEnd);
            if (gap <= maxGapBytes && (newEnd - curStart) <= maxChunkBytes) {
                curEnd = newEnd;
                curTiles.add(sp);
            } else {
                chunks.add(new RangeChunk(curStart, (int) (curEnd - curStart), curTiles));
                curStart = sp.offset;
                curEnd = spEnd;
                curTiles = new ArrayList<>();
                curTiles.add(sp);
            }
        }
        chunks.add(new RangeChunk(curStart, (int) (curEnd - curStart), curTiles));
        return chunks;
    }

    interface LeafDirectoryFetcher {
        List<Entry> fetchLeaf(long offset, int length) throws IOException;
    }

    interface TileConsumer {
        void onTile(int tx, int ty, byte[] chunkData, int offset, int length) throws IOException;
    }

    interface ProgressCallback {
        void onProgress(int doneChunks, int totalChunks, long bytesDownloaded, long totalWireBytes);
    }

    static final class ArchiveRoot {
        final String url;
        final Header header;
        final List<Entry> rootDir;

        ArchiveRoot(String url, Header header, List<Entry> rootDir) {
            this.url = url;
            this.header = header;
            this.rootDir = rootDir;
        }
    }

    /** Fetches the 127-byte PMTiles v3 header and root directory in 1–2 Range requests. */
    ArchiveRoot fetchHeaderAndRoot(String pmUrl) throws IOException {
        byte[] initial = fetchRange(pmUrl, 0L, INITIAL_FETCH_BYTES);
        Header header = parseHeader(initial);
        byte[] rootBytes;
        long rootEnd = header.rootDirOffset + header.rootDirLength;
        if (rootEnd <= initial.length) {
            rootBytes = Arrays.copyOfRange(initial, (int) header.rootDirOffset, (int) rootEnd);
        } else {
            rootBytes = fetchRange(pmUrl, header.rootDirOffset, (int) header.rootDirLength);
        }
        List<Entry> rootDir = parseDirectory(rootBytes, header.internalCompression);
        return new ArchiveRoot(pmUrl, header, rootDir);
    }

    /** Plans a region download by resolving root/leaf directories and coalescing byte spans. */
    DownloadPlan planRegion(ArchiveRoot root, int z, long[] packedTileKeys) throws IOException {
        return planRegion(root, z, packedTileKeys, DEFAULT_MAX_GAP_BYTES, DEFAULT_MAX_CHUNK_BYTES);
    }

    DownloadPlan planRegion(ArchiveRoot root, int z, long[] packedTileKeys,
                            int maxGapBytes, int maxChunkBytes) throws IOException {
        Map<Long, List<Entry>> leafCache = new HashMap<>();
        LeafDirectoryFetcher fetcher = (offset, length) -> {
            long cacheKey = (offset << 20) ^ length;
            List<Entry> cached = leafCache.get(cacheKey);
            if (cached != null) return cached;
            byte[] leafBytes = fetchRange(root.url, offset, length);
            List<Entry> parsed = parseDirectory(leafBytes, root.header.internalCompression);
            leafCache.put(cacheKey, parsed);
            return parsed;
        };
        return planRegion(root.header, root.rootDir, fetcher, z, packedTileKeys, maxGapBytes, maxChunkBytes);
    }

    static DownloadPlan planRegion(Header header, List<Entry> rootDir, LeafDirectoryFetcher leafFetcher,
                                   int z, long[] packedTileKeys) throws IOException {
        return planRegion(header, rootDir, leafFetcher, z, packedTileKeys,
                DEFAULT_MAX_GAP_BYTES, DEFAULT_MAX_CHUNK_BYTES);
    }

    static DownloadPlan planRegion(Header header, List<Entry> rootDir, LeafDirectoryFetcher leafFetcher,
                                   int z, long[] packedTileKeys,
                                   int maxGapBytes, int maxChunkBytes) throws IOException {
        int n = packedTileKeys == null ? 0 : packedTileKeys.length;
        if (n == 0) {
            return new DownloadPlan(header, Collections.emptyList(), 0, 0, 0L);
        }

        // Convert to (tileId, tx, ty) and sort by tileId so leaf directory lookups are sequential
        long[][] items = new long[n][3];
        for (int i = 0; i < n; i++) {
            int tx = (int) (packedTileKeys[i] >>> 20);
            int ty = (int) (packedTileKeys[i] & 0xFFFFFL);
            items[i][0] = xyToTileId(z, tx, ty);
            items[i][1] = tx;
            items[i][2] = ty;
        }
        Arrays.sort(items, Comparator.comparingLong(a -> a[0]));

        List<TileSpan> spans = new ArrayList<>(n);
        long lastLeafKey = Long.MIN_VALUE;
        List<Entry> lastLeaf = null;

        for (int i = 0; i < n; i++) {
            long tid = items[i][0];
            int tx = (int) items[i][1];
            int ty = (int) items[i][2];
            Entry e = findEntry(rootDir, tid);
            if (e == null) continue;
            if (e.runLength == 0) {
                long leafOff = header.leafDirsOffset + e.offset;
                long leafKey = (leafOff << 20) ^ e.length;
                if (leafKey != lastLeafKey) {
                    lastLeaf = leafFetcher.fetchLeaf(leafOff, e.length);
                    lastLeafKey = leafKey;
                }
                e = findEntry(lastLeaf, tid);
                if (e == null || e.runLength == 0) continue;
            }
            if (tid < e.tileId + e.runLength && e.length > 0) {
                spans.add(new TileSpan(tx, ty, tid, header.tileDataOffset + e.offset, e.length));
            }
        }

        List<RangeChunk> chunks = coalesceRanges(spans, maxGapBytes, maxChunkBytes);
        long totalWire = 0L;
        for (RangeChunk c : chunks) totalWire += c.length;
        return new DownloadPlan(header, chunks, n, spans.size(), totalWire);
    }

    /** Executes all coalesced Range chunks in a {@link DownloadPlan} sequentially and streams tiles to {@code consumer}. */
    void streamPlan(String pmUrl, DownloadPlan plan, TileConsumer consumer,
                    ProgressCallback progress) throws IOException {
        int totalChunks = plan.chunks.size();
        long downloaded = 0L;
        for (int i = 0; i < totalChunks; i++) {
            RangeChunk chunk = plan.chunks.get(i);
            byte[] buf = fetchRange(pmUrl, chunk.startOffset, chunk.length);
            for (TileSpan sp : chunk.tiles) {
                int rel = (int) (sp.offset - chunk.startOffset);
                if (rel < 0 || rel + sp.length > buf.length) {
                    throw new IOException("Tile span outside fetched chunk");
                }
                consumer.onTile(sp.tx, sp.ty, buf, rel, sp.length);
            }
            downloaded += chunk.length;
            if (progress != null) {
                progress.onProgress(i + 1, totalChunks, downloaded, plan.totalWireBytes);
            }
        }
    }

    // -------------------------------------------------------------------------
    // HTTP helpers

    byte[] fetchRange(String url, long start, int length) throws IOException {
        if (length <= 0) return new byte[0];
        IOException lastErr = null;
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            try {
                return fetchRangeOnce(url, start, length);
            } catch (IOException e) {
                lastErr = e;
                if (attempt + 1 < MAX_RETRIES) {
                    try {
                        Thread.sleep(1000L << attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted during Range retry", ie);
                    }
                }
            }
        }
        throw lastErr;
    }

    private static byte[] fetchRangeOnce(String urlStr, long start, int length) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Range", "bytes=" + start + "-" + (start + length - 1L));
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " for Range " + start + "+" + length);
            }
            try (InputStream in = conn.getInputStream()) {
                if (code == HttpURLConnection.HTTP_OK && start > 0) {
                    skipFully(in, start);
                }
                byte[] out = new byte[length];
                int read = 0;
                while (read < length) {
                    int n = in.read(out, read, length - read);
                    if (n < 0) break;
                    read += n;
                }
                return read == length ? out : Arrays.copyOf(out, read);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long rem = bytes;
        byte[] scratch = new byte[8192];
        while (rem > 0) {
            long skipped = in.skip(rem);
            if (skipped > 0) {
                rem -= skipped;
            } else {
                int n = in.read(scratch, 0, (int) Math.min(scratch.length, rem));
                if (n < 0) throw new IOException("Unexpected EOF skipping " + bytes + " bytes");
                rem -= n;
            }
        }
    }

    private static String fetchText(String urlStr) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " fetching " + urlStr);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(16384)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                return new String(baos.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream baos = new ByteArrayOutputStream(compressed.length * 3)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gis.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private static long le64(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24)
                | ((b[off + 4] & 0xFFL) << 32)
                | ((b[off + 5] & 0xFFL) << 40)
                | ((b[off + 6] & 0xFFL) << 48)
                | ((b[off + 7] & 0xFFL) << 56);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static final class VarintReader {
        final byte[] buf;
        int pos;

        VarintReader(byte[] buf) {
            this.buf = buf;
        }

        long readVarint() {
            long r = 0L;
            for (int s = 0; s < 64 && pos < buf.length; s += 7) {
                byte b = buf[pos++];
                r |= (long) (b & 0x7F) << s;
                if ((b & 0x80) == 0) return r;
            }
            return r;
        }
    }
}
