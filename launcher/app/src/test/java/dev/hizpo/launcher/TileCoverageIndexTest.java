package dev.hizpo.launcher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import static org.junit.Assert.*;

public class TileCoverageIndexTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    @Test public void parseFilenameAcceptsValidZ14AndRejectsInvalid() {
        long key = TileCoverageIndex.parseFilename("14_9325_4751.pbf");
        assertTrue(key >= 0L);
        assertEquals(9325, TileCoverageIndex.unpackX(key));
        assertEquals(4751, TileCoverageIndex.unpackY(key));

        long origin = TileCoverageIndex.parseFilename("14_0_0.pbf");
        assertEquals(0, TileCoverageIndex.unpackX(origin));
        assertEquals(0, TileCoverageIndex.unpackY(origin));

        long max = TileCoverageIndex.parseFilename("14_16383_16383.pbf");
        assertEquals(16383, TileCoverageIndex.unpackX(max));
        assertEquals(16383, TileCoverageIndex.unpackY(max));

        assertEquals(-1L, TileCoverageIndex.parseFilename(null));
        assertEquals(-1L, TileCoverageIndex.parseFilename(""));
        assertEquals(-1L, TileCoverageIndex.parseFilename("13_9325_4751.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_9325_4751.pbf.tmp"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_9325_4751.dl.tmp"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_-1_4751.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_16384_4751.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_9325_16384.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_9325.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_9325_4751_1.pbf"));
        assertEquals(-1L, TileCoverageIndex.parseFilename("14_abc_4751.pbf"));
    }

    @Test public void multiScaleAggregationCountsZ11Z8AndZ5() {
        TileCoverageIndex idx = new TileCoverageIndex();
        // (9320..9327, 4744..4751) all share z11=(1165, 593), z8=(145, 74), z5=(18, 9)
        for (int x = 9320; x <= 9323; x++) {
            idx.addTile(x, 4744, 50_000L);
        }
        // Duplicate add must not inflate counts or bytes
        assertFalse(idx.addTile(9320, 4744, 50_000L));
        // Another tile in same z8=(145,74) and z5=(18,9) but different z11=(1166, 593)
        idx.addTile(9328, 4744, 40_000L);
        // Another tile in different z8=(146,74) but same z5=(18,9)
        idx.addTile(9344, 4744, 60_000L);

        assertEquals(6, idx.tileCount());
        assertEquals(300_000L, idx.totalBytes());
        assertEquals(4, idx.z11Count(9320 >> 3, 4744 >> 3));
        assertEquals(1, idx.z11Count(9328 >> 3, 4744 >> 3));
        assertEquals(1, idx.z11Count(9344 >> 3, 4744 >> 3));
        assertEquals(5, idx.z8Count(9320 >> 6, 4744 >> 6));
        assertEquals(1, idx.z8Count(9344 >> 6, 4744 >> 6));
        assertEquals(6, idx.z5Count(9320 >> 9, 4744 >> 9));
    }

    @Test public void countMissingAndCountCached() {
        TileCoverageIndex idx = new TileCoverageIndex();
        for (int x = 100; x <= 104; x++) {
            for (int y = 200; y <= 202; y++) {
                idx.addTile(x, y, 45_000L);
            }
        }
        // 5x5 box [100..104] x [200..204] has 25 tiles; 15 cached, 10 missing
        assertEquals(10, idx.countMissing(100, 200, 104, 204));
        assertEquals(15, idx.countCached(100, 200, 104, 204));
        // Clamped at world edge (-2..2) -> 3x3 = 9 tiles
        assertEquals(9, idx.countMissing(-2, -2, 2, 2));
        // Invalid inverted box
        assertEquals(0, idx.countMissing(10, 10, 5, 10));
    }

    @Test public void liveAddRemoveUpdatesAggregatesAndBounds() {
        TileCoverageIndex idx = new TileCoverageIndex();
        assertNull(idx.bounds());

        idx.addTile(100, 200, 30_000L);
        idx.addTile(105, 204, 40_000L);
        idx.addTile(120, 220, 50_000L);

        TileCoverageIndex.Bounds b = idx.bounds();
        assertNotNull(b);
        assertEquals(100, b.minX);
        assertEquals(200, b.minY);
        assertEquals(120, b.maxX);
        assertEquals(220, b.maxY);

        // Remove the upper-right outlier (120, 220) and verify bounds shrink cleanly
        int removed = idx.removeTiles(115, 215, 125, 225);
        assertEquals(1, removed);
        assertEquals(2, idx.tileCount());
        assertEquals(70_000L, idx.totalBytes());
        assertFalse(idx.contains(120, 220));
        assertEquals(0, idx.z11Count(120 >> 3, 220 >> 3));

        b = idx.bounds();
        assertNotNull(b);
        assertEquals(100, b.minX);
        assertEquals(200, b.minY);
        assertEquals(105, b.maxX);
        assertEquals(204, b.maxY);

        // Large-box remove path (area > 2 * set size)
        assertEquals(2, idx.removeTiles(0, 0, 500, 500));
        assertEquals(0, idx.tileCount());
        assertEquals(0L, idx.totalBytes());
        assertNull(idx.bounds());
    }

    @Test public void scanDirReadsOnlyValidPbfFiles() throws IOException {
        File dir = tmp.newFolder("maptiles");
        writeFile(new File(dir, "14_9325_4751.pbf"), 1234);
        writeFile(new File(dir, "14_9326_4751.pbf"), 5678);
        writeFile(new File(dir, "14_9327_4751.dl.tmp"), 999);
        writeFile(new File(dir, "13_100_200.pbf"), 999);
        writeFile(new File(dir, "notes.txt"), 99);

        TileCoverageIndex idx = TileCoverageIndex.scanDir(dir);
        assertEquals(2, idx.tileCount());
        assertEquals(1234L + 5678L, idx.totalBytes());
        assertTrue(idx.contains(9325, 4751));
        assertTrue(idx.contains(9326, 4751));
        assertFalse(idx.contains(9327, 4751));

        TileCoverageIndex.Bounds b = idx.bounds();
        assertNotNull(b);
        assertEquals(9325, b.minX);
        assertEquals(9326, b.maxX);
        assertEquals(4751, b.minY);
        assertEquals(4751, b.maxY);
    }

    private static void writeFile(File f, int size) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[size]);
        }
    }
}
