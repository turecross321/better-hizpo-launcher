package dev.hizpo.launcher;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.*;

public class OfflineBasemapTest {

    @Test
    public void decodeCompletesCleanlyWithLandRingsAndCities() throws Exception {
        OfflineBasemap basemap = new OfflineBasemap();
        assertFalse(basemap.isReady());
        assertNull(basemap.nearestCity(59.33, 18.07));
        assertFalse(basemap.isLand(OfflineBasemap.lonToU(23.76), OfflineBasemap.latToV(61.50)));

        basemap.decode();
        assertTrue(basemap.isReady());

        Field ringCountField = OfflineBasemap.class.getDeclaredField("ringCount");
        ringCountField.setAccessible(true);
        int ringCount = ringCountField.getInt(basemap);
        assertTrue("Expected > 0 land rings, got " + ringCount, ringCount > 0);

        Field citiesField = OfflineBasemap.class.getDeclaredField("cities");
        citiesField.setAccessible(true);
        Object[] cities = (Object[]) citiesField.get(basemap);
        assertNotNull(cities);
        assertTrue("Expected > 50 cities, got " + cities.length, cities.length > 50);

        // Idempotent second call
        basemap.decode();
        assertEquals(ringCount, ringCountField.getInt(basemap));
    }

    @Test
    public void nearestCityMatchesStockholmAndHelsinki() {
        OfflineBasemap basemap = new OfflineBasemap();
        basemap.decode();

        assertEquals("Stockholm", basemap.nearestCity(59.33, 18.07));
        assertEquals("Helsinki", basemap.nearestCity(60.17, 24.94));
        assertNull(basemap.nearestCity(0.0, -30.0));
    }

    @Test
    public void isLandDistinguishesContinentsFromSeaAndCaspianHole() {
        OfflineBasemap basemap = new OfflineBasemap();
        basemap.decode();

        assertTrue(basemap.isLand(OfflineBasemap.lonToU(23.76), OfflineBasemap.latToV(61.50))); // Tampere
        assertTrue(basemap.isLand(OfflineBasemap.lonToU(13.40), OfflineBasemap.latToV(52.52))); // Berlin
        assertFalse(basemap.isLand(OfflineBasemap.lonToU(-40.0), OfflineBasemap.latToV(30.0))); // Atlantic
        assertFalse(basemap.isLand(OfflineBasemap.lonToU(51.0), OfflineBasemap.latToV(41.5)));  // Caspian Sea hole
    }

    @Test
    public void countRingsAndVarintsHandleTruncatedAndMalformedInputSafely() throws Exception {
        Method countRings = OfflineBasemap.class.getDeclaredMethod("countRings", String.class, int[].class);
        countRings.setAccessible(true);
        Method readVarint = OfflineBasemap.class.getDeclaredMethod("readVarint", String.class, int[].class);
        readVarint.setAccessible(true);
        Method readSigned = OfflineBasemap.class.getDeclaredMethod("readSigned", String.class, int[].class);
        readSigned.setAccessible(true);

        // Null / empty / truncated ring count / truncated mid-varint / invalid char / overlong varint
        String[] malformed = {
            null,
            "",
            "g",                 // continuation bit set at EOF
            "e",                 // n=15, no coordinates
            "eABCD",             // truncated before all 15 vertices
            "GAAAA!",            // invalid char '!'
            "ggggggggggA"        // overlong varint (>32 bits)
        };
        for (String sample : malformed) {
            int[] counts = new int[2];
            countRings.invoke(null, sample, counts);
            assertEquals("Malformed input must not produce rings: " + sample, 0, counts[0]);
            assertEquals("Malformed input must not count vertices: " + sample, 0, counts[1]);
        }

        // Valid ring followed by truncated trailing ring keeps only the complete ring
        // "GAAAAACCCCC": n=3 (G=6 -> 3), x=0 (A), y=0 (A), dx=0, dy=0, dx=1 (C), dy=1 (C) -> 1 ring of 3
        // Let's use actual valid 3-vertex ring: G (n=3), A (0), A (0), C (1), A (0), A (0), C (1) -> "GAAACAC"
        int[] validPlusTruncated = new int[2];
        countRings.invoke(null, "GAAACAC" + "eABCD", validPlusTruncated);
        assertEquals(1, validPlusTruncated[0]);
        assertEquals(3, validPlusTruncated[1]);

        int[] pos = {0};
        assertEquals(0, readVarint.invoke(null, "g", pos));
        assertEquals(-1, pos[0]);

        pos[0] = 0;
        assertEquals(0, readSigned.invoke(null, "g", pos));
        assertEquals(-1, pos[0]);
    }

    @Test
    public void loadAsyncWhenReadyIsNoOp() {
        OfflineBasemap basemap = new OfflineBasemap();
        basemap.decode();
        basemap.loadAsync(null);
        assertTrue(basemap.isReady());
    }
}
