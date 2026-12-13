package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class SpeedingFinesTest {
    private static SpeedingFines loadDataset() throws Exception {
        File[] candidates = {
                new File("src/main/assets/speeding_fines.json"),
                new File("app/src/main/assets/speeding_fines.json"),
                new File("launcher/app/src/main/assets/speeding_fines.json")
        };
        File found = null;
        for (File f : candidates) {
            if (f.isFile()) {
                found = f;
                break;
            }
        }
        assertNotNull("speeding_fines.json asset not found from working dir", found);
        try (Reader r = Files.newBufferedReader(found.toPath(), StandardCharsets.UTF_8)) {
            return SpeedingFines.parse(r);
        }
    }

    @Test public void loads200CountriesFromDataset() throws Exception {
        SpeedingFines fines = loadDataset();
        assertEquals("2026-12-10", fines.datasetUpdatedDate());
        assertEquals(200, fines.countries().size());
        assertNotNull(fines.findCountry("SE"));
        assertNotNull(fines.findCountry("FI"));
        assertNotNull(fines.findCountry("GB"));
        assertNotNull(fines.findCountry("AL"));
        assertNull(fines.findCountry("AUTO"));
    }

    @Test public void finlandLowHighAndDayFine() throws Exception {
        SpeedingFines fines = loadDataset();
        SpeedingFines.Country fi = fines.findCountry("FI");
        assertNotNull(fi);

        assertNull(SpeedingFines.lookup(fi, 50, 50));
        assertNull(SpeedingFines.lookup(fi, 50, 45));
        assertNull(SpeedingFines.lookup(fi, 0, 60));

        // <= 60 km/h zone
        SpeedingFines.FineResult r1 = SpeedingFines.lookup(fi, 50, 60);
        assertNotNull(r1);
        assertEquals("€100", r1.label);
        assertFalse(r1.severe);
        assertEquals(10, r1.overKmh);
        assertEquals("FI", r1.countryCode);

        SpeedingFines.FineResult r2 = SpeedingFines.lookup(fi, 60, 75);
        assertNotNull(r2);
        assertEquals("€170", r2.label);
        assertFalse(r2.severe);

        SpeedingFines.FineResult r3 = SpeedingFines.lookup(fi, 60, 80);
        assertNotNull(r3);
        assertEquals("€200", r3.label);
        assertFalse(r3.severe);

        SpeedingFines.FineResult dayLow = SpeedingFines.lookup(fi, 50, 71);
        assertNotNull(dayLow);
        assertEquals("Day-fine (income-based)", dayLow.label);
        assertTrue(dayLow.severe);

        // > 60 km/h zone
        SpeedingFines.FineResult r4 = SpeedingFines.lookup(fi, 80, 90);
        assertNotNull(r4);
        assertEquals("€70", r4.label);
        assertFalse(r4.severe);

        SpeedingFines.FineResult r5 = SpeedingFines.lookup(fi, 80, 95);
        assertNotNull(r5);
        assertEquals("€140", r5.label);
        assertFalse(r5.severe);

        SpeedingFines.FineResult r6 = SpeedingFines.lookup(fi, 80, 100);
        assertNotNull(r6);
        assertEquals("€170", r6.label);
        assertFalse(r6.severe);

        SpeedingFines.FineResult dayHigh = SpeedingFines.lookup(fi, 80, 101);
        assertNotNull(dayHigh);
        assertEquals("Day-fine (income-based)", dayHigh.label);
        assertTrue(dayHigh.severe);
    }

    @Test public void swedenLowHighAndLicenceReview() throws Exception {
        SpeedingFines fines = loadDataset();
        SpeedingFines.Country se = fines.findCountry("SE");
        assertNotNull(se);

        // <= 50 km/h zone
        SpeedingFines.FineResult r1 = SpeedingFines.lookup(se, 50, 60);
        assertNotNull(r1);
        assertEquals("2 000 kr", r1.label);
        assertFalse(r1.severe);

        SpeedingFines.FineResult r2 = SpeedingFines.lookup(se, 50, 65);
        assertNotNull(r2);
        assertEquals("2 400 kr", r2.label);
        assertFalse(r2.severe);

        SpeedingFines.FineResult r3 = SpeedingFines.lookup(se, 50, 81);
        assertNotNull(r3);
        assertEquals("4 000 kr + licence review", r3.label);
        assertTrue(r3.severe);

        // > 50 km/h zone
        SpeedingFines.FineResult r4 = SpeedingFines.lookup(se, 70, 80);
        assertNotNull(r4);
        assertEquals("1 500 kr", r4.label);
        assertFalse(r4.severe);

        SpeedingFines.FineResult r5 = SpeedingFines.lookup(se, 70, 101);
        assertNotNull(r5);
        assertEquals("3 600 kr", r5.label);
        assertFalse(r5.severe);

        SpeedingFines.FineResult r6 = SpeedingFines.lookup(se, 70, 106);
        assertNotNull(r6);
        assertEquals("4 000 kr + licence review", r6.label);
        assertTrue(r6.severe);
    }

    @Test public void ukMphConversion() throws Exception {
        SpeedingFines fines = loadDataset();
        SpeedingFines.Country gb = fines.findCountry("GB");
        assertNotNull(gb);

        assertNull(SpeedingFines.lookup(gb, 113, 113));

        // 48 km/h (~30 mph) -> 52 km/h (~32 mph, +2 mph)
        SpeedingFines.FineResult low = SpeedingFines.lookup(gb, 48, 52);
        assertNotNull(low);
        assertEquals("Usually below enforcement threshold", low.label);
        assertFalse(low.severe);

        // 48 km/h (~30 mph) -> 72 km/h (~45 mph, +15 mph)
        SpeedingFines.FineResult mid = SpeedingFines.lookup(gb, 48, 72);
        assertNotNull(mid);
        assertEquals("£100 + 3 pts (or speed awareness course)", mid.label);
        assertFalse(mid.severe);

        // 48 km/h (~30 mph) -> 105 km/h (~65 mph, +35 mph)
        SpeedingFines.FineResult high = SpeedingFines.lookup(gb, 48, 105);
        assertNotNull(high);
        assertTrue(high.severe);
        assertTrue(high.label.startsWith("Court:"));
    }

    @Test public void genericCountriesReturnNullFailSafe() throws Exception {
        SpeedingFines fines = loadDataset();
        for (String code : new String[]{"AL", "AD", "MC", "VA"}) {
            SpeedingFines.Country c = fines.findCountry(code);
            assertNotNull(code, c);
            assertTrue(code, c.generic);
            assertNull(code, SpeedingFines.lookup(c, 50, 80));
        }
        assertNull(SpeedingFines.lookup(null, 50, 80));
    }

    @Test public void percentageBasisAndGraceThresholds() throws Exception {
        SpeedingFines fines = loadDataset();
        SpeedingFines.Country ru = fines.findCountry("RU");
        assertNotNull(ru);
        assertNull(SpeedingFines.lookup(ru, 60, 79));
        assertNotNull(SpeedingFines.lookup(ru, 60, 80));

        SpeedingFines.Country cn = fines.findCountry("CN");
        assertNotNull(cn);
        assertNull(SpeedingFines.lookup(cn, 100, 109));
        SpeedingFines.FineResult cnMin = SpeedingFines.lookup(cn, 100, 110);
        assertNotNull(cnMin);
        assertFalse(cnMin.severe);

        SpeedingFines.Country br = fines.findCountry("BR");
        assertNotNull(br);
        SpeedingFines.FineResult br20 = SpeedingFines.lookup(br, 100, 120);
        assertNotNull(br20);
        assertFalse(br20.severe);
        SpeedingFines.FineResult br21 = SpeedingFines.lookup(br, 100, 121);
        assertNotNull(br21);
        assertTrue(br21.severe);
    }

    @Test public void gpsBboxResolutionAndHysteresis() throws Exception {
        SpeedingFines fines = loadDataset();

        // Stockholm -> Gothenburg (sticky SE hysteresis) -> Helsinki (leaves SE bbox -> FI)
        SpeedingFines.Country stockholm = fines.resolveCountry(59.33, 18.07, "AUTO", null);
        assertNotNull(stockholm);
        assertEquals("SE", stockholm.code);

        SpeedingFines.Country gothenburgSticky = fines.resolveCountry(57.71, 11.97, "AUTO", null);
        assertNotNull(gothenburgSticky);
        assertEquals("SE", gothenburgSticky.code);

        SpeedingFines.Country helsinki = fines.resolveCountry(60.17, 24.94, "AUTO", "SE");
        assertNotNull(helsinki);
        assertEquals("FI", helsinki.code);

        // Cold-start Gothenburg with SE device locale tie-breaker
        SpeedingFines cold = loadDataset();
        SpeedingFines.Country gothenburgLocale = cold.resolveCountry(57.71, 11.97, "AUTO", "SE");
        assertNotNull(gothenburgLocale);
        assertEquals("SE", gothenburgLocale.code);

        // Enclave microstates override surrounding country bboxes
        SpeedingFines.Country vaduz = cold.resolveCountry(47.14, 9.52, "AUTO", "CH");
        assertNotNull(vaduz);
        assertEquals("LI", vaduz.code);

        SpeedingFines.Country vatican = cold.resolveCountry(41.90, 12.45, "AUTO", "IT");
        assertNotNull(vatican);
        assertEquals("VA", vatican.code);

        // Manual override takes unconditional precedence
        SpeedingFines.Country override = cold.resolveCountry(59.33, 18.07, "FI", "SE");
        assertNotNull(override);
        assertEquals("FI", override.code);
    }
}
