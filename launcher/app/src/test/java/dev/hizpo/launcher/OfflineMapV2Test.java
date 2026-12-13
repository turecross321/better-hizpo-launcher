package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPOutputStream;

public class OfflineMapV2Test {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    // -------------------------------------------------------------------------
    // 1. CompactTile tests

    @Test
    public void compactTile_syntheticMultiLayer_stripsUnusedAndMatchesMvtDecoder() throws Exception {
        byte[] synthetic = buildSyntheticRichMvt();

        byte[] compactBld = CompactTile.compactMvt(synthetic, true);
        byte[] compactRoads = CompactTile.compactMvt(synthetic, false);

        assertTrue("Expected >50% reduction with buildings, raw=" + synthetic.length + " compact=" + compactBld.length,
                compactBld.length < synthetic.length * 0.5);
        assertTrue("Expected roads-only smaller than +buildings",
                compactRoads.length < compactBld.length);

        MvtDecoder.DecodedTile orig = MvtDecoder.decode(synthetic, 14, 9326, 4742);
        MvtDecoder.DecodedTile decBld = CompactTile.decode(compactBld, 14, 9326, 4742);
        MvtDecoder.DecodedTile decRoads = CompactTile.decode(compactRoads, 14, 9326, 4742);

        assertTilesEqual(orig, decBld, true);
        assertTilesEqual(orig, decRoads, false);
        assertTrue("Roads-only must drop buildings", decRoads.buildings.isEmpty());
        assertFalse("With-buildings must keep ground building", decBld.buildings.isEmpty());
        assertEquals(1, decBld.buildings.size()); // overhang with render_min_height=5 was filtered out
        assertEquals(1, decBld.borders.size());   // only admin_level=2, maritime=0 survived
        assertEquals(1, decBld.waterways.size());
        assertEquals(2, decBld.roads.size());     // footway and driveway filtered out
        assertEquals("Main Street", decBld.roads.get(0).name);
        assertEquals("E4", decBld.roads.get(0).ref);
    }

    @Test
    public void compactTile_emptyAfterStrip_returnsEmptyBytes() throws Exception {
        byte[] onlyPoi = buildPoiOnlyMvt();
        byte[] compact = CompactTile.compactMvt(onlyPoi, false);
        assertEquals(0, compact.length);

        MvtDecoder.DecodedTile tile = CompactTile.decode(compact, 14, 9000, 4500);
        assertTrue(tile.roads.isEmpty());
        assertTrue(tile.waterways.isEmpty());
        assertTrue(tile.borders.isEmpty());
        assertTrue(tile.buildings.isEmpty());
    }

    @Test
    public void compactTile_realCorpusIfPresent_hugeReductionAndBitExactDecode() throws Exception {
        File mvtDir = findDumpMaptilesDir();
        if (mvtDir == null) return; // Optional corpus when running outside repo root

        File[] pbfs = mvtDir.listFiles((d, name) -> name.matches("14_\\d+_\\d+\\.pbf"));
        assertNotNull(pbfs);
        assertTrue("Expected real tiles in " + mvtDir, pbfs.length > 0);
        Arrays.sort(pbfs);

        long totalRaw = 0L;
        long totalCompactBld = 0L;
        long totalCompactRoads = 0L;

        for (File f : pbfs) {
            String[] parts = f.getName().replace(".pbf", "").split("_");
            int tx = Integer.parseInt(parts[1]);
            int ty = Integer.parseInt(parts[2]);
            byte[] raw = Files.readAllBytes(f.toPath());
            totalRaw += raw.length;

            byte[] compBld = CompactTile.compactMvt(raw, true);
            byte[] compRoads = CompactTile.compactMvt(raw, false);
            totalCompactBld += compBld.length;
            totalCompactRoads += compRoads.length;

            MvtDecoder.DecodedTile orig = MvtDecoder.decode(raw, 14, tx, ty);
            MvtDecoder.DecodedTile decBld = MvtDecoder.decode(CompactTile.toMvtBytes(compBld), 14, tx, ty);
            MvtDecoder.DecodedTile decRoads = MvtDecoder.decode(CompactTile.toMvtBytes(compRoads), 14, tx, ty);

            assertTilesEqual(orig, decBld, true);
            assertTilesEqual(orig, decRoads, false);
            assertTrue(decRoads.buildings.isEmpty());
        }

        assertTrue("Expected >50% reduction (+bld): raw=" + totalRaw + " compact=" + totalCompactBld,
                totalCompactBld < totalRaw * 0.5);
        assertTrue("Expected >50% reduction (roads): raw=" + totalRaw + " compact=" + totalCompactRoads,
                totalCompactRoads < totalRaw * 0.5);
    }

    // -------------------------------------------------------------------------
    // 2. PmTilesClient tests

    @Test
    public void pmTiles_hilbertCurveRoundTrip_z0ToZ14() {
        // Exhaustive bijection and continuity check for z0..z7
        long expectedId = 0L;
        for (int z = 0; z <= 7; z++) {
            int n = 1 << z;
            long count = (long) n * n;
            Set<Long> seen = new HashSet<>();
            int prevX = -1, prevY = -1;
            for (long i = 0; i < count; i++) {
                int[] zxy = PmTilesClient.tileIdToZxy(expectedId);
                assertEquals(z, zxy[0]);
                int x = zxy[1], y = zxy[2];
                assertTrue(x >= 0 && x < n && y >= 0 && y < n);
                assertEquals(expectedId, PmTilesClient.xyToTileId(z, x, y));
                assertTrue(seen.add(expectedId));
                if (prevX >= 0) {
                    int manhattan = Math.abs(x - prevX) + Math.abs(y - prevY);
                    assertEquals("Hilbert curve must step by 1 at z=" + z, 1, manhattan);
                }
                prevX = x;
                prevY = y;
                expectedId++;
            }
            assertEquals(count, seen.size());
        }

        // Targeted z8..z14 round-trips (corners, edges, Nordic tiles)
        int[][] samples = {
                {8, 0, 0}, {8, 255, 255}, {8, 139, 76},
                {10, 563, 299}, {12, 2255, 1196},
                {14, 0, 0}, {14, 16383, 16383}, {14, 16383, 0}, {14, 0, 16383},
                {14, 9012, 4802}, // Stockholm
                {14, 8738, 4951}, // Gothenburg
                {14, 8785, 5131}, // Malmo
                {14, 9112, 3967}, // Kiruna
                {14, 9326, 4742}  // Helsinki
        };
        for (int[] s : samples) {
            long tid = PmTilesClient.xyToTileId(s[0], s[1], s[2]);
            int[] back = PmTilesClient.tileIdToZxy(tid);
            assertArrayEquals("Round-trip failed for " + Arrays.toString(s), s, back);
        }
    }

    @Test
    public void pmTiles_discoveryHeaderDirectoryAndCoalescing() throws Exception {
        String filesTxt = "areas/planet/20261108_120000_pt/tiles.pmtiles\n"
                + "areas/planet/20261122_124456_pt/tiles.pmtiles\n"
                + "areas/planet/20261115_090000_pt/tiles.pmtiles\n"
                + "other/readme.txt\n";
        assertEquals("areas/planet/20261122_124456_pt/tiles.pmtiles",
                PmTilesClient.parseLatestPlanetPath(filesTxt));

        byte[] hdrBytes = new byte[PmTilesClient.HEADER_SIZE];
        ByteBuffer hb = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);
        hb.put("PMTiles".getBytes(StandardCharsets.US_ASCII));
        hb.put((byte) 3); // specVersion
        hb.putLong(127L); // rootDirOffset
        hb.putLong(64L);  // rootDirLength
        hb.putLong(191L); // jsonOffset
        hb.putLong(0L);   // jsonLength
        hb.putLong(200L); // leafDirsOffset
        hb.putLong(100L); // leafDirsLength
        hb.putLong(1000L);// tileDataOffset
        hb.putLong(50000L); // tileDataLength
        hb.putLong(10L);  // addressed
        hb.putLong(5L);   // entries
        hb.putLong(5L);   // contents
        hb.put((byte) 1); // clustered
        hb.put((byte) PmTilesClient.COMPRESSION_GZIP);
        hb.put((byte) PmTilesClient.COMPRESSION_GZIP);
        hb.put((byte) PmTilesClient.TILE_TYPE_MVT);
        hb.put((byte) 0); // minZoom
        hb.put((byte) 14); // maxZoom

        PmTilesClient.Header header = PmTilesClient.parseHeader(hdrBytes);
        assertEquals(3, header.specVersion);
        assertEquals(1000L, header.tileDataOffset);
        assertEquals(PmTilesClient.COMPRESSION_GZIP, header.internalCompression);

        // Encode a small directory with 1 leaf entry and 2 contiguous tile entries
        long t0 = PmTilesClient.xyToTileId(14, 9012, 4802);
        long t1 = PmTilesClient.xyToTileId(14, 9012, 4803);
        byte[] dirGz = encodePmTilesDirectoryGzip(
                new long[]{t0, t1},
                new int[]{1, 1},
                new int[]{500, 700},
                new long[]{0L, 500L}
        );
        List<PmTilesClient.Entry> entries = PmTilesClient.parseDirectory(dirGz, PmTilesClient.COMPRESSION_GZIP);
        assertEquals(2, entries.size());
        assertEquals(t0, entries.get(0).tileId);
        assertEquals(0L, entries.get(0).offset);
        assertEquals(500, entries.get(0).length);
        assertEquals(t1, entries.get(1).tileId);
        assertEquals(500L, entries.get(1).offset); // contiguous decoded from rawOffset=0
        assertEquals(700, entries.get(1).length);

        // Coalescing test: gap <= 256 KB merges, gap > 256 KB splits, > 3 MB splits
        List<PmTilesClient.TileSpan> spans = Arrays.asList(
                new PmTilesClient.TileSpan(1, 1, 10, 1_000L, 10_000),
                new PmTilesClient.TileSpan(1, 2, 11, 200_000L, 20_000),   // gap = 189 KB <= 256 KB -> merge
                new PmTilesClient.TileSpan(1, 3, 12, 600_000L, 15_000),   // gap = 380 KB > 256 KB -> split
                new PmTilesClient.TileSpan(1, 4, 13, 615_000L, 3_200_000) // > 3 MB -> split
        );
        List<PmTilesClient.RangeChunk> chunks = PmTilesClient.coalesceRanges(spans);
        assertEquals(3, chunks.size());
        assertEquals(1_000L, chunks.get(0).startOffset);
        assertEquals(219_000, chunks.get(0).length);
        assertEquals(2, chunks.get(0).tiles.size());
        assertEquals(600_000L, chunks.get(1).startOffset);
        assertEquals(15_000, chunks.get(1).length);
        assertEquals(615_000L, chunks.get(2).startOffset);
        assertEquals(3_200_000, chunks.get(2).length);

        // End-to-end planRegion with a root directory pointing to a leaf directory (Hilbert-sorted tileIds)
        long[] leafIds = {t0, t0 + 1, t0 + 2};
        int[] zxy0 = PmTilesClient.tileIdToZxy(leafIds[0]);
        int[] zxy1 = PmTilesClient.tileIdToZxy(leafIds[1]);
        int[] zxy2 = PmTilesClient.tileIdToZxy(leafIds[2]);
        int[] zxyMissing = PmTilesClient.tileIdToZxy(t0 + 10);
        byte[] leafGz = encodePmTilesDirectoryGzip(
                leafIds,
                new int[]{1, 1, 1},
                new int[]{500, 700, 900},
                new long[]{0L, 500L, 1200L}
        );
        List<PmTilesClient.Entry> rootDir = Arrays.asList(
                new PmTilesClient.Entry(leafIds[0], 0L, leafGz.length, 0) // runLength=0 -> leaf directory
        );
        long[] requestedKeys = {
                HmapPack.tileKey(zxy0[1], zxy0[2]),
                HmapPack.tileKey(zxy1[1], zxy1[2]),
                HmapPack.tileKey(zxy2[1], zxy2[2]),
                HmapPack.tileKey(zxyMissing[1], zxyMissing[2])
        };
        PmTilesClient.DownloadPlan plan = PmTilesClient.planRegion(
                header,
                rootDir,
                (off, len) -> PmTilesClient.parseDirectory(leafGz, PmTilesClient.COMPRESSION_GZIP),
                14,
                requestedKeys
        );
        assertEquals(4, plan.totalTilesRequested);
        assertEquals(3, plan.presentTileCount);
        assertEquals(1, plan.chunks.size());
        assertEquals(1000L, plan.chunks.get(0).startOffset);
        assertEquals(2100L, plan.totalWireBytes);
    }

    // -------------------------------------------------------------------------
    // 3. HmapPack tests

    @Test
    public void hmapPack_writeResumeOpenReadAndListPacks() throws Exception {
        File packDir = temp.newFolder("mappacks");
        File packFile = new File(packDir, "se_test.hmap");

        byte[] rawMvt1 = buildSyntheticRichMvt();
        byte[] rawMvt2 = buildSyntheticRichMvt();
        byte[] comp1 = CompactTile.compactMvt(rawMvt1, true);
        byte[] comp2 = CompactTile.compactMvt(rawMvt2, true);

        // Write part 1, checkpoint, simulate crash/restart via openOrResume, add empty + remaining, finish
        try (HmapPack.Writer w1 = new HmapPack.Writer(packFile, "se_test", true, 1733840000L)) {
            w1.addTile(9012, 4802, comp1);
            w1.checkpoint(1);
            assertTrue(w1.partFile().isFile());
            assertTrue(w1.resumeFile().isFile());
            assertFalse(packFile.exists());
        }

        try (HmapPack.Writer w2 = HmapPack.Writer.openOrResume(packFile, "se_test", true, 1733840000L)) {
            assertEquals(1, w2.resumedCompletedChunks());
            w2.addTile(9013, 4802, CompactTile.EMPTY_BYTES); // covered-empty
            w2.addTile(9012, 4803, comp2);
            w2.finish();
        }
        assertTrue(packFile.isFile());
        assertFalse(new File(packDir, "se_test.hmap.part").exists());
        assertFalse(new File(packDir, "se_test.hmap.resume").exists());

        // listPacks
        List<HmapPack.PackInfo> infos = HmapPack.listPacks(packDir);
        assertEquals(1, infos.size());
        HmapPack.PackInfo info = infos.get(0);
        assertEquals("se_test", info.regionId);
        assertTrue(info.includeBuildings);
        assertEquals(3, info.tileCount);
        assertEquals(2, info.nonEmptyTileCount);

        // Open, readTile, statusOf, and concurrent reads
        try (HmapPack pack = HmapPack.open(packFile)) {
            assertEquals(HmapPack.LookupStatus.HIT, pack.statusOf(9012, 4802));
            assertEquals(HmapPack.LookupStatus.COVERED_EMPTY, pack.statusOf(9013, 4802));
            assertEquals(HmapPack.LookupStatus.MISS, pack.statusOf(9999, 9999));

            byte[] mvtOut1 = pack.readTile(9012, 4802);
            assertNotNull(mvtOut1);
            assertArrayEquals(CompactTile.toMvtBytes(comp1), mvtOut1);

            byte[] emptyOut = pack.readTile(9013, 4802);
            assertNotNull(emptyOut);
            assertEquals(0, emptyOut.length);

            assertNull(pack.readTile(9999, 9999));

            MvtDecoder.DecodedTile orig = MvtDecoder.decode(rawMvt1, 14, 9012, 4802);
            MvtDecoder.DecodedTile fromPack = MvtDecoder.decode(mvtOut1, 14, 9012, 4802);
            assertTilesEqual(orig, fromPack, true);

            // Thread-safety verification
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Boolean>> tasks = new ArrayList<>();
                for (int t = 0; t < 16; t++) {
                    final int idx = t;
                    tasks.add(() -> {
                        byte[] b = (idx % 2 == 0) ? pack.readTile(9012, 4802) : pack.readTile(9012, 4803);
                        return b != null && b.length > 0;
                    });
                }
                for (Future<Boolean> fut : pool.invokeAll(tasks)) {
                    assertTrue(fut.get());
                }
            } finally {
                pool.shutdownNow();
            }
        }

        // Verify CRC32 detects corruption
        File corrupt = temp.newFile("corrupt.hmap");
        Files.write(corrupt.toPath(), Files.readAllBytes(packFile.toPath()));
        try (RandomAccessFile raf = new RandomAccessFile(corrupt, "rw")) {
            raf.seek(corrupt.length() - 10); // flip a byte inside index
            int b = raf.read();
            raf.seek(corrupt.length() - 10);
            raf.write(b ^ 0xFF);
        }
        try {
            HmapPack.open(corrupt);
            fail("Expected CRC32 verification failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("CRC32"));
        }
    }

    // -------------------------------------------------------------------------
    // 4. RegionCatalog tests

    @Test
    public void regionCatalog_swedenAndEuropeMetadataAndPolygons() {
        RegionCatalog.Country se = RegionCatalog.country("SE");
        assertNotNull(se);
        assertEquals(7, se.regions.size());

        double seMbBld = se.estimatedMb(true);
        double seMbRoads = se.estimatedMb(false);
        assertTrue("Sweden with buildings must be < 500 MB, was " + seMbBld, seMbBld < 500.0);
        assertTrue("Sweden with buildings expected ~125 MB, was " + seMbBld, seMbBld > 80.0 && seMbBld < 180.0);
        assertTrue("Sweden roads-only expected ~63 MB, was " + seMbRoads, seMbRoads > 40.0 && seMbRoads < 90.0);

        // Verify required countries exist with expected region counts
        assertEquals(3, RegionCatalog.country("FI").regions.size());
        assertEquals(3, RegionCatalog.country("NO").regions.size());
        assertEquals(2, RegionCatalog.country("DK").regions.size());
        assertEquals(1, RegionCatalog.country("EE").regions.size());
        assertEquals(1, RegionCatalog.country("LV").regions.size());
        assertEquals(1, RegionCatalog.country("LT").regions.size());
        assertEquals(2, RegionCatalog.country("DE").regions.size());
        assertEquals(3, RegionCatalog.country("PL").regions.size());
        assertEquals(3, RegionCatalog.country("GB").regions.size());
        assertEquals(4, RegionCatalog.country("FR").regions.size());
        assertEquals(3, RegionCatalog.country("ES").regions.size());
        assertEquals(3, RegionCatalog.country("IT").regions.size());

        // Verify key Swedish cities hit their exact expected region and never overlap
        assertOnlyRegion("se_skane", 55.605, 13.004, se.regions);     // Malmo
        assertOnlyRegion("se_skane", 56.161, 15.587, se.regions);     // Karlskrona
        assertOnlyRegion("se_west", 57.709, 11.975, se.regions);      // Gothenburg
        assertOnlyRegion("se_west", 56.674, 12.858, se.regions);      // Halmstad
        assertOnlyRegion("se_east", 57.783, 14.161, se.regions);      // Jonkoping
        assertOnlyRegion("se_east", 57.635, 18.295, se.regions);      // Visby (Gotland)
        assertOnlyRegion("se_stockholm", 59.329, 18.069, se.regions); // Stockholm
        assertOnlyRegion("se_stockholm", 59.859, 17.639, se.regions); // Uppsala
        assertOnlyRegion("se_stockholm", 59.275, 15.213, se.regions); // Orebro
        assertOnlyRegion("se_central", 59.379, 13.504, se.regions);   // Karlstad
        assertOnlyRegion("se_central", 60.675, 17.141, se.regions);   // Gavle
        assertOnlyRegion("se_norr_s", 62.391, 17.307, se.regions);    // Sundsvall
        assertOnlyRegion("se_norr_s", 63.177, 14.636, se.regions);    // Ostersund
        assertOnlyRegion("se_norr_s", 63.826, 20.263, se.regions);    // Umea
        assertOnlyRegion("se_norr_n", 65.585, 22.157, se.regions);    // Lulea
        assertOnlyRegion("se_norr_n", 67.856, 20.225, se.regions);    // Kiruna
        assertOnlyRegion("se_norr_n", 68.350, 18.830, se.regions);    // Abisko
        assertOnlyRegion("se_norr_n", 65.835, 24.136, se.regions);    // Haparanda

        // Check tile enumeration + border overlap halo (+2 tiles)
        RegionCatalog.Region skane = RegionCatalog.region("se_skane");
        long[] noHalo = RegionCatalog.enumerateTiles(skane, 0);
        long[] withHalo = RegionCatalog.enumerateTiles(skane);
        assertTrue("Skane tile enumeration must be non-empty", noHalo.length > 5000);
        assertTrue("Halo (+2) must add border tiles", withHalo.length > noHalo.length);

        // Ensure border tiles between se_west and se_east overlap due to +2 halo
        long[] westTiles = RegionCatalog.enumerateTiles(RegionCatalog.region("se_west"));
        long[] eastTiles = RegionCatalog.enumerateTiles(RegionCatalog.region("se_east"));
        Set<Long> westSet = new HashSet<>(westTiles.length);
        for (long k : westTiles) westSet.add(k);
        int overlap = 0;
        for (long k : eastTiles) if (westSet.contains(k)) overlap++;
        assertTrue("Adjacent regions must overlap along seam via +2 tile halo", overlap > 50);
    }

    // -------------------------------------------------------------------------
    // Helpers

    private static void assertOnlyRegion(String expectedId, double lat, double lon,
                                         List<RegionCatalog.Region> regions) {
        List<String> matches = new ArrayList<>();
        for (RegionCatalog.Region r : regions) {
            if (RegionCatalog.containsPoint(r, lat, lon)) matches.add(r.id);
        }
        assertEquals("Point (" + lat + "," + lon + ") matched " + matches,
                Arrays.asList(expectedId), matches);
    }

    private static File findDumpMaptilesDir() {
        String env = System.getenv("MVT_DIR");
        if (env != null && !env.isEmpty()) {
            File f = new File(env);
            if (f.isDirectory()) return f;
        }
        String[] candidates = {"dump/maptiles", "../dump/maptiles", "../../dump/maptiles"};
        for (String c : candidates) {
            File f = new File(c);
            if (f.isDirectory()) return f;
        }
        return null;
    }

    private static void assertTilesEqual(MvtDecoder.DecodedTile expected, MvtDecoder.DecodedTile actual,
                                         boolean checkBuildings) {
        assertEquals(expected.roads.size(), actual.roads.size());
        for (int i = 0; i < expected.roads.size(); i++) {
            MvtDecoder.RoadWay e = expected.roads.get(i);
            MvtDecoder.RoadWay a = actual.roads.get(i);
            assertArrayEquals("Road xy mismatch at " + i, e.xy, a.xy, 1e-4f);
            assertEquals(e.roadClass, a.roadClass);
            assertEquals(e.oneway, a.oneway);
            assertEquals(e.ramp, a.ramp);
            assertEquals(e.roundabout, a.roundabout);
            assertEquals(e.bridge, a.bridge);
            assertEquals(e.tunnel, a.tunnel);
            assertEquals(e.name, a.name);
            assertEquals(e.ref, a.ref);
        }
        assertEquals(expected.waterways.size(), actual.waterways.size());
        for (int i = 0; i < expected.waterways.size(); i++) {
            assertArrayEquals(expected.waterways.get(i), actual.waterways.get(i), 1e-4f);
        }
        assertEquals(expected.borders.size(), actual.borders.size());
        for (int i = 0; i < expected.borders.size(); i++) {
            assertArrayEquals(expected.borders.get(i), actual.borders.get(i), 1e-4f);
        }
        if (checkBuildings) {
            assertEquals(expected.buildings.size(), actual.buildings.size());
            for (int i = 0; i < expected.buildings.size(); i++) {
                assertArrayEquals(expected.buildings.get(i).xy, actual.buildings.get(i).xy, 1e-4f);
                assertEquals(expected.buildings.get(i).heightM, actual.buildings.get(i).heightM, 1e-4f);
            }
        }
    }

    private static byte[] encodePmTilesDirectoryGzip(long[] tileIds, int[] runLengths,
                                                    int[] lengths, long[] offsets) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        writeVarint(raw, tileIds.length);
        long prevId = 0L;
        for (long id : tileIds) {
            writeVarint(raw, id - prevId);
            prevId = id;
        }
        for (int rl : runLengths) writeVarint(raw, rl);
        for (int l : lengths) writeVarint(raw, l);
        for (int i = 0; i < offsets.length; i++) {
            if (i > 0 && offsets[i] == offsets[i - 1] + lengths[i - 1]) {
                writeVarint(raw, 0L);
            } else {
                writeVarint(raw, offsets[i] + 1L);
            }
        }
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(gz)) {
            gzos.write(raw.toByteArray());
        }
        return gz.toByteArray();
    }

    private static byte[] buildPoiOnlyMvt() throws IOException {
        ByteArrayOutputStream tile = new ByteArrayOutputStream();
        List<byte[]> poiFeats = new ArrayList<>();
        poiFeats.add(buildFeature(1, new int[]{0, 0}, encodePoint(1000, 1000)));
        byte[] poiLayer = buildLayer("poi", 4096, poiFeats,
                Arrays.asList("name", "class"),
                Arrays.asList(strVal("Cafe"), strVal("cafe")));
        writeLayerField(tile, poiLayer);
        return tile.toByteArray();
    }

    private static byte[] buildSyntheticRichMvt() throws IOException {
        ByteArrayOutputStream tile = new ByteArrayOutputStream();

        // Unused heavy layers to strip
        List<byte[]> poiFeats = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            poiFeats.add(buildFeature(1, new int[]{0, 0, 1, 1}, encodePoint(100 + i * 20, 200 + i * 10)));
        }
        writeLayerField(tile, buildLayer("poi", 4096, poiFeats,
                Arrays.asList("name", "class"),
                Arrays.asList(strVal("Shop with very long descriptive name for test"), strVal("shop"))));
        writeLayerField(tile, buildLayer("landcover", 4096,
                Arrays.asList(buildFeature(3, new int[]{0, 0}, encodeRectPoly(100, 100, 900, 900))),
                Arrays.asList("class"), Arrays.asList(strVal("forest"))));
        writeLayerField(tile, buildLayer("landuse", 4096,
                Arrays.asList(buildFeature(3, new int[]{0, 0}, encodeRectPoly(200, 200, 800, 800))),
                Arrays.asList("class"), Arrays.asList(strVal("residential"))));
        writeLayerField(tile, buildLayer("housenumber", 4096,
                Arrays.asList(buildFeature(1, new int[]{0, 0}, encodePoint(500, 500))),
                Arrays.asList("housenumber"), Arrays.asList(strVal("12A"))));

        // transportation: 2 kept roads + 1 footway (dropped) + 1 driveway (dropped)
        List<byte[]> trFeats = Arrays.asList(
                buildFeature(2, new int[]{0, 0, 1, 1, 2, 2, 3, 3, 4, 4},
                        encodeLine(1000, 2000, 2000, 2000, 3000, 2000)),
                buildFeature(2, new int[]{0, 5, 6, 7},
                        encodeLine(2000, 1000, 2000, 3000)),
                buildFeature(2, new int[]{0, 8},
                        encodeLine(500, 500, 600, 600)),
                buildFeature(2, new int[]{0, 9, 6, 11},
                        encodeLine(700, 700, 800, 800))
        );
        writeLayerField(tile, buildLayer("transportation", 4096, trFeats,
                Arrays.asList("class", "oneway", "ramp", "brunnel", "surface", "subclass", "service"),
                Arrays.asList(
                        strVal("primary"),      // 0
                        intVal(1),              // 1
                        intVal(1),              // 2
                        strVal("bridge"),       // 3
                        strVal("asphalt"),      // 4 (stripped)
                        strVal("secondary"),    // 5
                        strVal("tunnel"),       // 6
                        strVal("trunk"),        // 7
                        strVal("footway"),      // 8 (dropped feature)
                        strVal("service"),      // 9
                        strVal("service"),      // 10
                        strVal("driveway")      // 11 (dropped feature)
                )));

        // transportation_name: name:latin fallback + 20 foreign name:* tags to strip
        List<String> tnKeys = new ArrayList<>();
        List<byte[]> tnVals = new ArrayList<>();
        tnKeys.add("name:latin"); tnVals.add(strVal("Main Street"));
        tnKeys.add("ref"); tnVals.add(strVal("E4"));
        tnKeys.add("class"); tnVals.add(strVal("primary"));
        int[] tnTags = new int[6 + 20 * 2];
        tnTags[0] = 0; tnTags[1] = 0;
        tnTags[2] = 1; tnTags[3] = 1;
        tnTags[4] = 2; tnTags[5] = 2;
        for (int i = 0; i < 20; i++) {
            tnKeys.add("name:lang" + i);
            tnVals.add(strVal("ForeignStreetNameNumber" + i));
            tnTags[6 + i * 2] = 3 + i;
            tnTags[6 + i * 2 + 1] = 3 + i;
        }
        writeLayerField(tile, buildLayer("transportation_name", 4096,
                Arrays.asList(buildFeature(2, tnTags, encodeLine(1000, 2000, 2000, 2000, 3000, 2000))),
                tnKeys, tnVals));

        // waterway
        writeLayerField(tile, buildLayer("waterway", 4096,
                Arrays.asList(buildFeature(2, new int[]{0, 0}, encodeLine(400, 100, 400, 3500))),
                Arrays.asList("class"), Arrays.asList(strVal("river"))));

        // boundary: 1 valid international land border + 1 maritime (dropped) + 1 admin_level=4 (dropped)
        writeLayerField(tile, buildLayer("boundary", 4096,
                Arrays.asList(
                        buildFeature(2, new int[]{0, 0, 1, 1}, encodeLine(100, 100, 3900, 100)),
                        buildFeature(2, new int[]{0, 0, 1, 2}, encodeLine(100, 200, 3900, 200)),
                        buildFeature(2, new int[]{0, 3, 1, 1}, encodeLine(100, 300, 3900, 300))
                ),
                Arrays.asList("admin_level", "maritime"),
                Arrays.asList(intVal(2), intVal(0), intVal(1), intVal(4))));

        // building: 1 valid ground building + 1 overhang (render_min_height=5 -> dropped)
        writeLayerField(tile, buildLayer("building", 4096,
                Arrays.asList(
                        buildFeature(3, new int[]{0, 0, 1, 1}, encodeRectPoly(1200, 1200, 1500, 1500)),
                        buildFeature(3, new int[]{0, 0, 1, 2}, encodeRectPoly(2200, 2200, 2500, 2500))
                ),
                Arrays.asList("render_height", "render_min_height"),
                Arrays.asList(floatVal(18f), floatVal(0f), floatVal(5f))));

        return tile.toByteArray();
    }

    private static void writeLayerField(ByteArrayOutputStream tile, byte[] layer) throws IOException {
        writeVarint(tile, (3 << 3) | 2);
        writeVarint(tile, layer.length);
        tile.write(layer);
    }

    private static byte[] buildLayer(String name, int extent, List<byte[]> features,
                                     List<String> keys, List<byte[]> vals) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, (15 << 3) | 0);
        writeVarint(out, 2);
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, (1 << 3) | 2);
        writeVarint(out, nb.length);
        out.write(nb);
        for (byte[] f : features) {
            writeVarint(out, (2 << 3) | 2);
            writeVarint(out, f.length);
            out.write(f);
        }
        for (String k : keys) {
            byte[] kb = k.getBytes(StandardCharsets.UTF_8);
            writeVarint(out, (3 << 3) | 2);
            writeVarint(out, kb.length);
            out.write(kb);
        }
        for (byte[] v : vals) {
            writeVarint(out, (4 << 3) | 2);
            writeVarint(out, v.length);
            out.write(v);
        }
        if (extent != 4096) {
            writeVarint(out, (5 << 3) | 0);
            writeVarint(out, extent);
        }
        return out.toByteArray();
    }

    private static byte[] buildFeature(int geomType, int[] tags, int[] geomInts) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        if (tags.length > 0) {
            ByteArrayOutputStream tb = new ByteArrayOutputStream();
            for (int t : tags) writeVarint(tb, t);
            writeVarint(f, (2 << 3) | 2);
            writeVarint(f, tb.size());
            tb.writeTo(f);
        }
        writeVarint(f, (3 << 3) | 0);
        writeVarint(f, geomType);
        ByteArrayOutputStream gb = new ByteArrayOutputStream();
        for (int g : geomInts) writeVarint(gb, g);
        writeVarint(f, (4 << 3) | 2);
        writeVarint(f, gb.size());
        gb.writeTo(f);
        return f.toByteArray();
    }

    private static int[] encodePoint(int x, int y) {
        return new int[]{(1 << 3) | 1, zigZag(x), zigZag(y)};
    }

    private static int[] encodeLine(int... xy) {
        int pts = xy.length / 2;
        int[] out = new int[2 + xy.length];
        out[0] = (1 << 3) | 1; // MoveTo(1)
        out[1] = zigZag(xy[0]);
        out[2] = zigZag(xy[1]);
        out[3] = ((pts - 1) << 3) | 2; // LineTo(pts-1)
        int px = xy[0], py = xy[1];
        int idx = 4;
        for (int i = 2; i < xy.length; i += 2) {
            out[idx++] = zigZag(xy[i] - px);
            out[idx++] = zigZag(xy[i + 1] - py);
            px = xy[i];
            py = xy[i + 1];
        }
        return out;
    }

    private static int[] encodeRectPoly(int x0, int y0, int x1, int y1) {
        // Clockwise exterior ring in tile coords (positive signed area)
        return new int[]{
                (1 << 3) | 1, zigZag(x0), zigZag(y0),
                (3 << 3) | 2, zigZag(x1 - x0), zigZag(0),
                zigZag(0), zigZag(y1 - y0),
                zigZag(x0 - x1), zigZag(0),
                (1 << 3) | 7 // ClosePath(1)
        };
    }

    private static int zigZag(int n) {
        return (n << 1) ^ (n >> 31);
    }

    private static byte[] strVal(String s) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] sb = s.getBytes(StandardCharsets.UTF_8);
        writeVarint(b, (1 << 3) | 2);
        writeVarint(b, sb.length);
        b.write(sb);
        return b.toByteArray();
    }

    private static byte[] intVal(long v) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeVarint(b, (4 << 3) | 0);
        writeVarint(b, v);
        return b.toByteArray();
    }

    private static byte[] floatVal(float v) {
        ByteBuffer bb = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN);
        bb.put((byte) ((2 << 3) | 5));
        bb.putFloat(v);
        return bb.array();
    }

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        long u = v;
        while ((u & ~0x7FL) != 0L) {
            out.write((int) ((u & 0x7FL) | 0x80L));
            u >>>= 7;
        }
        out.write((int) u);
    }
}
