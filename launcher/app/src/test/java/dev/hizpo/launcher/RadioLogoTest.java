package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RadioLogoTest {

    @Test
    public void stationKey_normalizesNamedUnnamedAmAndUntuned() {
        assertNull(RadioLogoCatalog.stationKey(false, 0, "P3 SR"));
        assertNull(RadioLogoCatalog.stationKey(true, -1, ""));
        assertEquals("n:P3 SR", RadioLogoCatalog.stationKey(false, 9930, "  p3   sr "));
        assertEquals("n:P3 SR", RadioLogoCatalog.stationKey(false, 10110, "P3 SR"));
        assertEquals("f:9850", RadioLogoCatalog.stationKey(false, 9850, ""));
        assertEquals("f:9850", RadioLogoCatalog.stationKey(false, 9850, "   "));
        assertEquals("a:999", RadioLogoCatalog.stationKey(true, 999, ""));
        assertEquals("a:999", RadioLogoCatalog.stationKey(true, 999, "TALK AM"));
    }

    @Test
    public void matchesRequiredNordicStations() {
        RadioLogoCatalog.BrandSpec p3 = RadioLogoCatalog.match("P3 SR");
        assertNotNull(p3);
        assertEquals("se_sr_p3", p3.id);
        assertEquals("P3", p3.primaryLabel);
        assertEquals("SR", p3.subLabel);
        assertEquals(0xFF19A972, p3.bgTop);
        assertEquals(164, p3.srChannelId);
        assertEquals(RadioLogoCatalog.Provider.SR_API, p3.provider);

        RadioLogoCatalog.BrandSpec p4Ost = RadioLogoCatalog.match("P4 ÖSTERGÖTLAND");
        assertNotNull(p4Ost);
        assertEquals("se_sr_p4", p4Ost.id);
        assertEquals("P4", p4Ost.primaryLabel);
        assertEquals("SR", p4Ost.subLabel);
        assertEquals(0xFFC31CA5, p4Ost.bgTop);
        assertEquals(RadioLogoCatalog.Provider.SR_API, p4Ost.provider);

        RadioLogoCatalog.BrandSpec mix = RadioLogoCatalog.match("MIX MEGAPOL");
        assertNotNull(mix);
        assertEquals("se_mix_megapol", mix.id);
        assertEquals("MIX", mix.primaryLabel);
        assertEquals("MEGAPOL", mix.subLabel);
        assertEquals(0xFF1E1754, mix.bgTop);
        assertEquals(0xFFE6007E, mix.accentStripe);

        RadioLogoCatalog.BrandSpec ylex = RadioLogoCatalog.match("YLE X");
        assertNotNull(ylex);
        assertEquals("fi_ylex", ylex.id);
        assertEquals("YleX", ylex.primaryLabel);
        assertEquals("", ylex.subLabel);
        assertEquals(0xFF00C4DC, ylex.accentStripe);

        RadioLogoCatalog.BrandSpec nrkP3 = RadioLogoCatalog.match("NRK P3");
        assertNotNull(nrkP3);
        assertEquals("no_nrk_p3", nrkP3.id);
        assertEquals("NRK", nrkP3.primaryLabel);
        assertEquals("P3", nrkP3.subLabel);
        assertEquals(0xFF008B8B, nrkP3.bgTop);

        RadioLogoCatalog.BrandSpec drP3 = RadioLogoCatalog.match("DR P3");
        assertNotNull(drP3);
        assertEquals("dk_dr_p3", drP3.id);
        assertEquals("DR", drP3.primaryLabel);
        assertEquals("P3", drP3.subLabel);
        assertEquals(0xFF00A859, drP3.bgTop);
    }

    @Test
    public void matchesFullNordicCatalogAndRdsTruncations() {
        // Swedish
        assertEquals("se_sr_p1", RadioLogoCatalog.match("P1_SR").id);
        assertEquals(132, RadioLogoCatalog.match("SR P1").srChannelId);
        assertEquals("se_sr_p2", RadioLogoCatalog.match("P2 SR").id);
        assertEquals(163, RadioLogoCatalog.match("P2").srChannelId);
        assertEquals("se_sr_p4", RadioLogoCatalog.match("P4 STHLM").id);
        assertEquals("se_mix_megapol", RadioLogoCatalog.match("MIXMEGAP").id);
        assertEquals("se_rix_fm", RadioLogoCatalog.match("RIXFM").id);
        assertEquals("nordic_nrj", RadioLogoCatalog.match("NRJ SVER").id);
        assertEquals("se_rockklassiker", RadioLogoCatalog.match("ROCKKLAS").id);
        assertEquals("se_bandit_rock", RadioLogoCatalog.match("BANDITRK").id);
        assertEquals("se_star_fm", RadioLogoCatalog.match("STAR_FM").id);
        assertEquals("se_lugna_favoriter", RadioLogoCatalog.match("LUGNAFAV").id);
        assertEquals("se_vinyl_fm", RadioLogoCatalog.match("VINYL107").id);

        // Finnish
        assertEquals("fi_yle_suomi", RadioLogoCatalog.match("YLESUOMI").id);
        assertEquals("fi_yle_r1", RadioLogoCatalog.match("YLE R1").id);
        assertEquals("fi_yle_puhe", RadioLogoCatalog.match("YLE PUHE").id);
        assertEquals("fi_yle_vega", RadioLogoCatalog.match("YLE VEGA").id);
        assertEquals("fi_yle_x3m", RadioLogoCatalog.match("YLE X3M").id);
        assertEquals("fi_radio_nova", RadioLogoCatalog.match("RADIONOV").id);
        assertEquals("fi_suomipop", RadioLogoCatalog.match("SUOMIPOP").id);
        assertEquals("fi_radio_rock", RadioLogoCatalog.match("RADIOROC").id);
        assertEquals("fi_kiss", RadioLogoCatalog.match("KISS FM").id);
        assertEquals("fi_hitmix", RadioLogoCatalog.match("HIT MIX").id);

        // Norwegian & Danish
        assertEquals("no_nrk_p1", RadioLogoCatalog.match("NRK P1+").id);
        assertEquals("no_nrk_p2", RadioLogoCatalog.match("NRK_P2").id);
        assertEquals("no_nrk_p3", RadioLogoCatalog.match("NRK MP3").id);
        assertEquals("no_p4", RadioLogoCatalog.match("P4 NORGE").id);
        assertEquals("no_radio_norge", RadioLogoCatalog.match("RADIONOR").id);
        assertEquals("dk_dr_p1", RadioLogoCatalog.match("DR P1").id);
        assertEquals("dk_dr_p2", RadioLogoCatalog.match("DR_P2").id);
        assertEquals("dk_dr_p4", RadioLogoCatalog.match("DR P4 SYD").id);
    }

    @Test
    public void gpsDisambiguatesShortAmbiguousNames() {
        // Bare P4: Stockholm -> SR P4, Oslo -> Norway P4
        assertEquals("se_sr_p4", RadioLogoCatalog.match("P4", 59.33, 18.07).id);
        assertEquals("no_p4", RadioLogoCatalog.match("P4", 59.91, 10.75).id);
        assertEquals("se_sr_p4", RadioLogoCatalog.match("P4").id);

        // "RADIO NO": Helsinki -> FI Radio Nova, Oslo -> NO Radio Norge
        assertEquals("fi_radio_nova", RadioLogoCatalog.match("RADIO NO", 60.17, 24.94).id);
        assertEquals("no_radio_norge", RadioLogoCatalog.match("RADIO NO", 59.91, 10.75).id);
        assertEquals("fi_radio_nova", RadioLogoCatalog.match("RADIO NO").id);
    }

    @Test
    public void unknownNamedStation_deterministicMonogramAndContrast() {
        assertNull(RadioLogoCatalog.match("CITY POP"));
        assertNull(RadioLogoCatalog.match("RADIO JAZZ"));
        assertNull(RadioLogoCatalog.match("NRJ h"));
        assertNull(RadioLogoCatalog.match("NRJ 9"));
        assertNull(RadioLogoCatalog.match("P4 h"));
        assertNull(RadioLogoCatalog.match("P4 ,5-"));
        assertNull(RadioLogoCatalog.match("P1 S,5-"));
        assertNull(RadioLogoCatalog.match("DR P4 h"));
        assertNull(RadioLogoCatalog.match("YLE X h"));

        assertTrue(RadioLogoCatalog.isKnownCleanBrand("NRJ"));
        assertTrue(RadioLogoCatalog.isKnownCleanBrand("NRJ SE"));
        assertTrue(RadioLogoCatalog.isKnownCleanBrand("P4 ÖSTERGÖTLAND"));
        assertTrue(RadioLogoCatalog.isKnownCleanBrand("MIX MEGA"));
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("NRJ h"));
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("P1 S,5-"));
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("SJ"));
        assertFalse(RadioLogoCatalog.isKnownCleanBrand("CITY POP"));

        assertEquals("CP", RadioLogoCatalog.unknownMonogram("CITY POP"));
        assertEquals("JAZZ", RadioLogoCatalog.unknownMonogram("RADIO JAZZ"));
        assertEquals("BASS", RadioLogoCatalog.unknownMonogram("FM BASS"));
        assertEquals("KLAS", RadioLogoCatalog.unknownMonogram("KLASSIKER"));
        assertEquals("RADI", RadioLogoCatalog.unknownMonogram("RADIO"));

        int c1 = RadioLogoCatalog.unknownColor("CITY POP");
        int c2 = RadioLogoCatalog.unknownColor("CITY POP");
        assertEquals(c1, c2);

        for (int bg : RadioLogoCatalog.UNKNOWN_PALETTE) {
            double ratio = RadioLogoCatalog.contrastRatio(0xFFFFFFFF, bg);
            assertTrue("Expected readable contrast for " + Integer.toHexString(bg) + ", got " + ratio,
                    ratio >= 4.2);
        }
    }

    @Test
    public void unnamedFmAndAmPlates_useMutedSlateBronzeAndFormattedFreq() {
        assertEquals("98.5", RadioLogoCatalog.formatPlateFreq(false, 9850));
        assertEquals("108.0", RadioLogoCatalog.formatPlateFreq(false, 10800));
        assertEquals("999", RadioLogoCatalog.formatPlateFreq(true, 999));
        assertEquals("--", RadioLogoCatalog.formatPlateFreq(false, 0));

        assertEquals(0xFF2F3E4E, RadioLogoCatalog.SLATE_TOP);
        assertEquals(0xFF1F2A36, RadioLogoCatalog.SLATE_BOTTOM);
        assertEquals(0xFF5A4236, RadioLogoCatalog.BRONZE_TOP);
        assertEquals(0xFF3C2B22, RadioLogoCatalog.BRONZE_BOTTOM);
    }

    @Test
    public void srAndRadioBrowserHelpers_validateAndFilterProperly() {
        assertTrue(RadioLogoCatalog.matchSrChannelName("P4 STHLM", "P4 Stockholm"));
        assertTrue(RadioLogoCatalog.matchSrChannelName("P4 ÖSTERGÖTLAND", "P4 Östergötland"));
        assertTrue(RadioLogoCatalog.matchSrChannelName("P4 GBG", "P4 Göteborg"));
        assertFalse(RadioLogoCatalog.matchSrChannelName("P4 STHLM", "P4 Malmöhus"));

        assertEquals("https://example.com/logo.png", RadioLogoCatalog.toHttpsUrl("http://example.com/logo.png"));
        assertEquals("https://example.com/logo.png", RadioLogoCatalog.toHttpsUrl("https://example.com/logo.png"));
        assertNull(RadioLogoCatalog.toHttpsUrl("ftp://example.com/logo.png"));

        assertTrue(RadioLogoCatalog.isUnsupportedImageUrl("https://a.se/icon.svg?v=1"));
        assertTrue(RadioLogoCatalog.isUnsupportedImageUrl("https://a.se/favicon.ico"));
        assertFalse(RadioLogoCatalog.isUnsupportedImageUrl("https://a.se/logo.png"));

        assertTrue(RadioLogoCatalog.acceptRadioBrowserCandidate("CITY POP", "City Pop FM", 12, false));
        assertFalse(RadioLogoCatalog.acceptRadioBrowserCandidate("CITY POP", "City Pop FM", 2, false));
        assertFalse(RadioLogoCatalog.acceptRadioBrowserCandidate("JAZZ", "Smooth Rock", 100, false));
        assertTrue(RadioLogoCatalog.acceptRadioBrowserCandidate("NRJ", "NRJ Sweden", 1, true));

        assertTrue(RadioLogoStore.isAllowedImageContentType("image/png"));
        assertTrue(RadioLogoStore.isAllowedImageContentType("image/jpeg; charset=utf-8"));
        assertTrue(RadioLogoStore.isAllowedImageContentType("image/webp"));
        assertFalse(RadioLogoStore.isAllowedImageContentType("image/svg+xml"));

        assertEquals(16, RadioLogoStore.sha256_16("n:P3 SR").length());
        assertEquals(RadioLogoStore.sha256_16("n:P3 SR"), RadioLogoStore.sha256_16("n:P3 SR"));
        assertNull(RadioLogoStore.getCachedForArtKey(null));
        assertNull(RadioLogoStore.getCachedForArtKey("aa\u0001abc"));

        RadioLogoStore.IndexEntry okEntry = new RadioLogoStore.IndexEntry();
        okEntry.status = "ok";
        RadioLogoStore.IndexEntry missEntry = new RadioLogoStore.IndexEntry();
        missEntry.status = "miss";
        assertTrue(RadioLogoStore.isNamedIconUncached(false, "n:P3 SR", false, true, null));
        assertFalse(RadioLogoStore.isNamedIconUncached(true, "n:P3 SR", false, true, null));
        assertFalse(RadioLogoStore.isNamedIconUncached(false, "n:P3 SR", true, false, null));
        assertFalse(RadioLogoStore.isNamedIconUncached(false, "n:P3 SR", false, true, okEntry));
        assertFalse(RadioLogoStore.isNamedIconUncached(false, "n:P3 SR", false, true, missEntry));
        assertFalse(RadioLogoStore.isNamedIconUncached(false, "f:9850", false, true, null));
    }
}
