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

public class OfflineSpeedLimitLookupTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final double BLASUT_LAT = 59.2903;
    private static final double BLASUT_LON = 18.0912;

    @Test public void matchesRoadAndSuppressesAmbiguityAndConditional() throws Exception {
        File dir = tmp.newFolder("speedpacks");
        int tx = MvtDecoder.lonToTileX(BLASUT_LON, SpeedLimitPack.ZOOM);
        int ty = MvtDecoder.latToTileY(BLASUT_LAT, SpeedLimitPack.ZOOM);
        double tileSizeM = (2.0 * SpeedLimitPack.HALF_WORLD) / (1 << SpeedLimitPack.ZOOM);
        double tileX0 = -SpeedLimitPack.HALF_WORLD + tx * tileSizeM;
        double tileY0 = SpeedLimitPack.HALF_WORLD - ty * tileSizeM;
        double xm = MvtDecoder.lonToXm(BLASUT_LON);
        double ym = MvtDecoder.latToYm(BLASUT_LAT);
        int qx = (int) Math.round((xm - tileX0) / tileSizeM * SpeedLimitPack.QUANT_EXTENT);
        int qy = (int) Math.round((tileY0 - ym) / tileSizeM * SpeedLimitPack.QUANT_EXTENT);

        // Way 1: Northbound 50 km/h right at Blåsut test point
        // Way 2: Parallel 30 km/h street ~4 m east (triggers ambiguity when both align)
        // Way 3: Eastbound 40 km/h ~120 m south (no ambiguity)
        // Way 4: Conditional/uncertain way ~240 m south
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        writeShort(raw, 4);
        writeWay(raw, 50, 0, 0, qx, qy + 30, qx, qy - 30);
        writeWay(raw, 30, 0, 0, qx + 6, qy + 30, qx + 6, qy - 30);
        writeWay(raw, 40, 0, SpeedLimitPack.BIT_ONEWAY, qx - 30, qy + 200, qx + 30, qy + 200);
        writeWay(raw, 0, 0, SpeedLimitPack.BIT_UNCERTAIN, qx - 30, qy + 400, qx + 30, qy + 400);

        writeSingleTilePack(new File(dir, "test.hspd"), "se_test", tx, ty, raw.toByteArray());

        try (OfflineSpeedLimitLookup lookup = new OfflineSpeedLimitLookup(dir)) {
            // Parallel 50 vs 30 within 5 m -> fail-safe UNKNOWN
            SpeedLimitLookup.Result ambig = lookup.lookup(new SpeedLimitLookup.Query(
                    BLASUT_LAT, BLASUT_LON, 0f, true, 5f, 10f, 1000L));
            assertFalse(ambig.isKnown());

            // Clear 40 km/h oneway eastbound -> EXACT 40
            double lat40 = MvtDecoder.ymToLat(tileY0 - (qy + 200) / SpeedLimitPack.QUANT_EXTENT * tileSizeM);
            SpeedLimitLookup.Result exact = lookup.lookup(new SpeedLimitLookup.Query(
                    lat40, BLASUT_LON, 90f, true, 5f, 10f, 2000L));
            assertTrue(exact.isKnown());
            assertEquals(40, exact.limitKph);
            assertEquals(SpeedLimitLookup.Confidence.EXACT, exact.confidence);

            // Wrong-way on oneway -> UNKNOWN
            SpeedLimitLookup.Result wrongWay = lookup.lookup(new SpeedLimitLookup.Query(
                    lat40, BLASUT_LON, 270f, true, 5f, 10f, 2000L));
            assertFalse(wrongWay.isKnown());

            // Conditional/uncertain -> UNKNOWN
            double latUnc = MvtDecoder.ymToLat(tileY0 - (qy + 400) / SpeedLimitPack.QUANT_EXTENT * tileSizeM);
            SpeedLimitLookup.Result unc = lookup.lookup(new SpeedLimitLookup.Query(
                    latUnc, BLASUT_LON, 90f, true, 5f, 10f, 3000L));
            assertFalse(unc.isKnown());

            // Poor GPS accuracy (> 15 m) -> UNKNOWN
            SpeedLimitLookup.Result poorAcc = lookup.lookup(new SpeedLimitLookup.Query(
                    lat40, BLASUT_LON, 90f, true, 18f, 10f, 4000L));
            assertFalse(poorAcc.isKnown());
        }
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
