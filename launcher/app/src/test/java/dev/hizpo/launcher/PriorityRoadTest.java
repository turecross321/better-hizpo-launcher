package dev.hizpo.launcher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import static org.junit.Assert.*;

public class PriorityRoadTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final double TEST_LAT = 59.2903;
    private static final double TEST_LON = 18.0912;

    @Test
    public void speedPackBitPriorityRoadFlag() {
        assertEquals(1 << 3, SpeedLimitPack.BIT_PRIORITY_ROAD);
        SpeedLimitPack.SpeedWay plain = new SpeedLimitPack.SpeedWay(50, 0, 0, new float[]{0f, 0f, 10f, 0f});
        assertFalse(plain.isPriorityRoad());

        SpeedLimitPack.SpeedWay prio = new SpeedLimitPack.SpeedWay(
                0, 0, SpeedLimitPack.BIT_ONEWAY | SpeedLimitPack.BIT_PRIORITY_ROAD, new float[]{0f, 0f, 10f, 0f});
        assertTrue(prio.isOneway());
        assertTrue(prio.isPriorityRoad());
        assertFalse(prio.isUncertain());
    }

    @Test
    public void offlineLookupHandlesPriorityOnlyAndConflictGuards() throws Exception {
        File dir = tmp.newFolder("priopacks");
        int tx = MvtDecoder.lonToTileX(TEST_LON, SpeedLimitPack.ZOOM);
        int ty = MvtDecoder.latToTileY(TEST_LAT, SpeedLimitPack.ZOOM);
        double tileSizeM = (2.0 * SpeedLimitPack.HALF_WORLD) / (1 << SpeedLimitPack.ZOOM);
        double tileX0 = -SpeedLimitPack.HALF_WORLD + tx * tileSizeM;
        double tileY0 = SpeedLimitPack.HALF_WORLD - ty * tileSizeM;
        double xm = MvtDecoder.lonToXm(TEST_LON);
        double ym = MvtDecoder.latToYm(TEST_LAT);
        int qx = (int) Math.round((xm - tileX0) / tileSizeM * SpeedLimitPack.QUANT_EXTENT);
        int qy = (int) Math.round((tileY0 - ym) / tileSizeM * SpeedLimitPack.QUANT_EXTENT);

        // Way 1 (at qy): Speed 70 + PRIORITY_ROAD, oneway eastbound
        // Way 2 (at qy + 150): Priority-only (limit=0, !uncertain, PRIORITY_ROAD), eastbound
        // Way 3 (at qy + 300): Speed 50 + PRIORITY_ROAD overlapping parallel Way 4 (limit=0, !uncertain, !PRIORITY_ROAD)
        // Way 5 (at qy + 450): Speed 60 + PRIORITY_ROAD parallel with Way 6 (Speed 40 + PRIORITY_ROAD)
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        writeShort(raw, 6);
        writeWay(raw, 70, 0, SpeedLimitPack.BIT_ONEWAY | SpeedLimitPack.BIT_PRIORITY_ROAD, qx - 30, qy, qx + 30, qy);
        writeWay(raw, 0, 0, SpeedLimitPack.BIT_PRIORITY_ROAD, qx - 30, qy + 150, qx + 30, qy + 150);
        writeWay(raw, 50, 0, SpeedLimitPack.BIT_PRIORITY_ROAD, qx - 30, qy + 300, qx + 30, qy + 300);
        writeWay(raw, 0, 0, 0, qx - 30, qy + 304, qx + 30, qy + 304);
        writeWay(raw, 60, 0, SpeedLimitPack.BIT_PRIORITY_ROAD, qx - 30, qy + 450, qx + 30, qy + 450);
        writeWay(raw, 40, 0, SpeedLimitPack.BIT_PRIORITY_ROAD, qx - 30, qy + 454, qx + 30, qy + 454);

        writeSingleTilePack(new File(dir, "prio.hspd"), "prio_test", tx, ty, raw.toByteArray());

        try (OfflineSpeedLimitLookup lookup = new OfflineSpeedLimitLookup(dir)) {
            // Way 1: both speed 70 and priority road match eastbound
            SpeedLimitLookup.Result w1 = lookup.lookup(new SpeedLimitLookup.Query(
                    TEST_LAT, TEST_LON, 90f, true, 5f, 12f, 1000L));
            assertTrue(w1.isKnown());
            assertTrue(w1.hasRoadInfo());
            assertEquals(70, w1.limitKph);
            assertTrue(w1.priorityRoad);

            // Way 1 wrong-way on oneway -> neither speed nor priority
            SpeedLimitLookup.Result w1Wrong = lookup.lookup(new SpeedLimitLookup.Query(
                    TEST_LAT, TEST_LON, 270f, true, 5f, 12f, 1000L));
            assertFalse(w1Wrong.isKnown());
            assertFalse(w1Wrong.priorityRoad);

            // Way 2: priority-only way -> speed unknown, priorityRoad true
            double lat2 = MvtDecoder.ymToLat(tileY0 - (qy + 150) / SpeedLimitPack.QUANT_EXTENT * tileSizeM);
            SpeedLimitLookup.Result w2 = lookup.lookup(new SpeedLimitLookup.Query(
                    lat2, TEST_LON, 90f, true, 5f, 12f, 2000L));
            assertFalse(w2.isKnown());
            assertTrue(w2.hasRoadInfo());
            assertTrue(w2.priorityRoad);

            // Way 3 + Way 4: priority-only/no-limit way does NOT break 50 km/h limit,
            // while disagreement on priority suppresses priorityRoad safely
            double lat3 = MvtDecoder.ymToLat(tileY0 - (qy + 300) / SpeedLimitPack.QUANT_EXTENT * tileSizeM);
            SpeedLimitLookup.Result w3 = lookup.lookup(new SpeedLimitLookup.Query(
                    lat3, TEST_LON, 90f, true, 5f, 12f, 3000L));
            assertTrue(w3.isKnown());
            assertEquals(50, w3.limitKph);
            assertFalse(w3.priorityRoad);

            // Way 5 + Way 6: speed conflict (60 vs 40) suppresses speed, agreed priority remains true
            double lat5 = MvtDecoder.ymToLat(tileY0 - (qy + 450) / SpeedLimitPack.QUANT_EXTENT * tileSizeM);
            SpeedLimitLookup.Result w5 = lookup.lookup(new SpeedLimitLookup.Query(
                    lat5, TEST_LON, 90f, true, 5f, 12f, 4000L));
            assertFalse(w5.isKnown());
            assertTrue(w5.hasRoadInfo());
            assertTrue(w5.priorityRoad);
        }
    }

    @Test
    public void priorityTrackerHysteresisEnterExitEndedAndTimeout() {
        PriorityRoadTracker tracker = new PriorityRoadTracker();
        double lat = 59.3000;
        double lon = 18.0900;
        // ~0.0001 deg lat is ~11.1 m north
        double step11m = 0.0001;

        // 1st matched fix stays NONE (needs 2 consecutive fixes or >= 15 m)
        assertEquals(PriorityRoadTracker.State.NONE,
                tracker.update(lat, lon, 5f, true, 1000L, 1000L));

        // 2nd consecutive matched fix -> PRIORITY
        assertEquals(PriorityRoadTracker.State.PRIORITY,
                tracker.update(lat + step11m, lon, 5f, true, 2000L, 2000L));

        // Single brief miss (< 25 m) stays PRIORITY
        assertEquals(PriorityRoadTracker.State.PRIORITY,
                tracker.update(lat + 2 * step11m, lon, 5f, false, 3000L, 3000L));
        assertEquals(PriorityRoadTracker.State.PRIORITY,
                tracker.update(lat + 3 * step11m, lon, 5f, false, 4000L, 4000L)); // ~22.2 m off

        // Crossing >= 25 m off priority road -> ENDED
        assertEquals(PriorityRoadTracker.State.ENDED,
                tracker.update(lat + 4 * step11m, lon, 5f, false, 5000L, 5000L)); // ~33.3 m off

        // Holds ENDED for < 5000 ms and < 80 m
        assertEquals(PriorityRoadTracker.State.ENDED,
                tracker.update(lat + 5 * step11m, lon, 5f, false, 8000L, 8000L));

        // At +5000 ms (or via checkStaleness) returns to NONE
        assertEquals(PriorityRoadTracker.State.NONE,
                tracker.checkStaleness(10_000L));

        // Enter again, then stale GPS (> 10 s) resets to NONE
        tracker.update(lat, lon, 5f, true, 20_000L, 20_000L);
        assertEquals(PriorityRoadTracker.State.PRIORITY,
                tracker.update(lat + step11m, lon, 5f, true, 21_000L, 21_000L));
        assertEquals(PriorityRoadTracker.State.NONE,
                tracker.checkStaleness(31_500L));

        // Poor accuracy resets to NONE
        tracker.update(lat, lon, 5f, true, 40_000L, 40_000L);
        assertEquals(PriorityRoadTracker.State.PRIORITY,
                tracker.update(lat + step11m, lon, 5f, true, 41_000L, 41_000L));
        assertEquals(PriorityRoadTracker.State.NONE,
                tracker.update(lat + 2 * step11m, lon, 25f, true, 42_000L, 42_000L));

        // Debug override
        tracker.setDebugOverride(PriorityRoadTracker.State.ENDED);
        assertEquals(PriorityRoadTracker.State.ENDED, tracker.effectiveState());
        tracker.setDebugOverride(null);
        assertEquals(PriorityRoadTracker.State.NONE, tracker.effectiveState());
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
    }

    private static void writeWay(ByteArrayOutputStream out, int fwd, int rev, int flags,
                                 int x0, int y0, int x1, int y1) {
        out.write(fwd & 0xff);
        out.write(rev & 0xff);
        out.write(flags & 0xff);
        writeShort(out, 2);
        writeShort(out, x0);
        writeShort(out, y0);
        writeShort(out, x1);
        writeShort(out, y1);
    }

    private static void writeSingleTilePack(File file, String regionId, int tx, int ty, byte[] raw) throws Exception {
        Deflater def = new Deflater(6, true);
        def.setInput(raw);
        def.finish();
        ByteArrayOutputStream comp = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (!def.finished()) {
            int n = def.deflate(buf);
            if (n > 0) comp.write(buf, 0, n);
        }
        def.end();
        byte[] blob = comp.toByteArray();

        ByteBuffer hdr = ByteBuffer.allocate(SpeedLimitPack.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(SpeedLimitPack.MAGIC);
        hdr.putInt(SpeedLimitPack.VERSION);
        hdr.putInt(0);
        hdr.putLong(1700000000L);
        byte[] id = new byte[16];
        byte[] src = regionId.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(src, 0, id, 0, Math.min(16, src.length));
        hdr.put(id);
        hdr.putInt(tx);
        hdr.putInt(ty);
        hdr.putInt(tx);
        hdr.putInt(ty);
        hdr.putInt(1);
        hdr.putInt(1);
        hdr.putLong(SpeedLimitPack.HEADER_SIZE + blob.length);

        ByteBuffer idx = ByteBuffer.allocate(SpeedLimitPack.INDEX_ENTRY_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        idx.putLong(SpeedLimitPack.tileKey(tx, ty));
        idx.putInt(0);
        idx.putInt(blob.length);

        CRC32 crc = new CRC32();
        crc.update(hdr.array());
        crc.update(idx.array());
        ByteBuffer crcBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        crcBuf.putInt((int) crc.getValue());

        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(hdr.array());
            fos.write(blob);
            fos.write(idx.array());
            fos.write(crcBuf.array());
        }
    }
}
