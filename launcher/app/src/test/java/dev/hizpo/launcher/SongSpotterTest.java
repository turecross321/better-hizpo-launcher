package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class SongSpotterTest {

    @Test public void parsesSwedishFinnishAndEnglishSongsPreservingUnicode() {
        SongSpotter.Song s1 = SongSpotter.parse("Veronica Maggio - Välkommen in", "P3", 1000L);
        assertNotNull(s1);
        assertEquals("Veronica Maggio", s1.artist);
        assertEquals("Välkommen in", s1.title);
        assertEquals("Veronica Maggio Välkommen in", s1.query());
        assertEquals("P3", s1.stationName);
        assertEquals(1000L, s1.detectedAtMs);

        SongSpotter.Song s2 = SongSpotter.parse("Behm - Hei rakas", "Radio Nova", 2000L);
        assertNotNull(s2);
        assertEquals("Behm", s2.artist);
        assertEquals("Hei rakas", s2.title);
        assertEquals("Behm Hei rakas", s2.query());

        SongSpotter.Song s3 = SongSpotter.parse("The Weeknd - Blinding Lights", "NRJ", 3000L);
        assertNotNull(s3);
        assertEquals("The Weeknd", s3.artist);
        assertEquals("Blinding Lights", s3.title);
        assertEquals("The Weeknd Blinding Lights", s3.query());

        SongSpotter.Song yo = SongSpotter.parse("Yö - Joutsenlaulu", "Suomipop", 4000L);
        assertNotNull(yo);
        assertEquals("Yö", yo.artist);
        assertEquals("Joutsenlaulu", yo.title);

        SongSpotter.Song hakan = SongSpotter.parse("♪ Håkan Hellström – Känn ingen sorg för mig Göteborg ♪", "P3", 5000L);
        assertNotNull(hakan);
        assertEquals("Håkan Hellström", hakan.artist);
        assertEquals("Känn ingen sorg för mig Göteborg", hakan.title);

        // Decomposed Unicode (NFD) normalizes cleanly to NFC
        SongSpotter.Song nfd = SongSpotter.parse("Veronica Maggio - Va\u0308lkommen in", "P3", 6000L);
        assertNotNull(nfd);
        assertEquals("Välkommen in", nfd.title);
    }

    @Test public void stripsNowPrefixAndSupportsAlternateFormats() {
        SongSpotter.Song nowDash = SongSpotter.parse("NOW: Veronica Maggio - Välkommen in", "P3", 100L);
        assertNotNull(nowDash);
        assertEquals("Veronica Maggio", nowDash.artist);
        assertEquals("Välkommen in", nowDash.title);

        SongSpotter.Song nytSoi = SongSpotter.parse("Nyt soi: Behm - Hei rakas", "Suomipop", 200L);
        assertNotNull(nytSoi);
        assertEquals("Behm", nytSoi.artist);
        assertEquals("Hei rakas", nytSoi.title);

        SongSpotter.Song nowPlaying = SongSpotter.parse("Now Playing: The Weeknd - Blinding Lights", "NRJ", 300L);
        assertNotNull(nowPlaying);
        assertEquals("The Weeknd", nowPlaying.artist);
        assertEquals("Blinding Lights", nowPlaying.title);

        SongSpotter.Song colon = SongSpotter.parse("The Weeknd: Blinding Lights", "NRJ", 400L);
        assertNotNull(colon);
        assertEquals("The Weeknd", colon.artist);
        assertEquals("Blinding Lights", colon.title);

        SongSpotter.Song labelledPair = SongSpotter.parse("Artisti: Behm Biisi: Hei rakas", "Radio Nova", 500L);
        assertNotNull(labelledPair);
        assertEquals("Behm", labelledPair.artist);
        assertEquals("Hei rakas", labelledPair.title);

        SongSpotter.Song byOrder = SongSpotter.parse("Blinding Lights by The Weeknd", "NRJ", 600L);
        assertNotNull(byOrder);
        assertEquals("The Weeknd", byOrder.artist);
        assertEquals("Blinding Lights", byOrder.title);

        SongSpotter.Song byUnicode = SongSpotter.parse("Välkommen in by Veronica Maggio", "P3", 700L);
        assertNotNull(byUnicode);
        assertEquals("Veronica Maggio", byUnicode.artist);
        assertEquals("Välkommen in", byUnicode.title);
    }

    @Test public void stripsVersionNoiseWithoutBreakingRealTitlesOrHyphenatedArtists() {
        SongSpotter.Song radioEdit = SongSpotter.parse("Avicii - Levels (Radio Edit)", "NRJ", 1L);
        assertNotNull(radioEdit);
        assertEquals("Avicii", radioEdit.artist);
        assertEquals("Levels", radioEdit.title);

        SongSpotter.Song remaster = SongSpotter.parse("* Metallica - Nothing Else Matters (Remastered 2021) *", "Rock", 2L);
        assertNotNull(remaster);
        assertEquals("Metallica", remaster.artist);
        assertEquals("Nothing Else Matters", remaster.title);

        SongSpotter.Song acdc = SongSpotter.parse("AC/DC - Back in Black", "Rock", 3L);
        assertNotNull(acdc);
        assertEquals("AC/DC", acdc.artist);
        assertEquals("Back in Black", acdc.title);

        SongSpotter.Song nena = SongSpotter.parse("Nena - 99 Luftballons", "Retro", 4L);
        assertNotNull(nena);
        assertEquals("Nena", nena.artist);
        assertEquals("99 Luftballons", nena.title);

        SongSpotter.Song nuShooz = SongSpotter.parse("Nu Shooz - I Can't Wait", "Retro", 5L);
        assertNotNull(nuShooz);
        assertEquals("Nu Shooz", nuShooz.artist);
        assertEquals("I Can't Wait", nuShooz.title);

        SongSpotter.Song huey = SongSpotter.parse("Huey Lewis and the News - The Power of Love", "Retro", 6L);
        assertNotNull(huey);
        assertEquals("Huey Lewis and the News", huey.artist);
        assertEquals("The Power of Love", huey.title);
    }

    @Test public void rejectsUrlsPhonesSmsAdsBulletinsAndStationSlogans() {
        String[] bad = {
                null,
                "",
                "   ",
                "---",
                "http://yle.fi - Uutiset",
                "https://radionova.fi/kilpailu",
                "Lyssna på www.nrj.se",
                "Artist - nrj.se",
                "Check out spotify.com",
                "More info - radio.fi",
                "info@radionova.fi",
                "Soita studioon 020 123 4567",
                "Puh. +358 40 123 4567",
                "SMS 16123 - Osallistu",
                "Lähetä viesti 17275",
                "Ring 08-123 456",
                "Texta 72550 - Vinn",
                "Mainos - Kesäale nyt!",
                "Kilpailu: Voita liput",
                "Tävling - Vinn biljetter",
                "Sponsored by AutoCenter",
                "Win tickets - Listen live",
                "Yle Uutiset - 12:00",
                "Säätiedotus - Aurinkoista",
                "Liikennetiedote - Kehä I",
                "News: Traffic update",
                "Weather Forecast - Rain",
                "Nyheter och väder",
                "Trafik: Kö på E4",
                "Radio Nova",
                "Radio Nova - Parhaat hitit",
                "Radio Nova - Aamushow",
                "Parasta musiikkia - 98.5 MHz",
                "Hello World",
                "Stand by Me",
                "Step by Step",
                "A - B",
                "123 - 456",
                "14:30",
                "Promo 1 - Promo 2 - Promo 3 - Promo 4"
        };

        for (String rt : bad) {
            assertNull("Expected null for: " + rt, SongSpotter.parse(rt, "Radio Nova", 1000L));
        }

        // Also rejects station name inside either half for NRJ / YLE X
        assertNull(SongSpotter.parse("NRJ - Hit Music Only", "NRJ", 1000L));
        assertNull(SongSpotter.parse("YLE X - Kuuntelet parasta", "YLE X", 1000L));
    }

    @Test public void savedSongsStoreAddDedupRemoveCapAndJsonRoundTrip() {
        SavedSongsStore store = new SavedSongsStore();
        assertTrue(store.isEmpty());
        assertEquals(0, store.size());

        AtomicInteger listenerCalls = new AtomicInteger();
        store.addListener(listenerCalls::incrementAndGet);

        SongSpotter.Song s1 = SongSpotter.parse("Veronica Maggio - Välkommen in", "P3", 1000L);
        SongSpotter.Song s2 = SongSpotter.parse("Behm - Hei rakas", "Radio Nova", 2000L);
        SongSpotter.Song s3 = SongSpotter.parse("The Weeknd - Blinding Lights", "NRJ", 3000L);
        assertNotNull(s1);
        assertNotNull(s2);
        assertNotNull(s3);

        assertTrue(store.add(s1));
        assertTrue(store.add(s2));
        assertTrue(store.add(s3));
        assertEquals(3, store.size());
        assertEquals(3, listenerCalls.get());

        // Newest first
        List<SongSpotter.Song> list = store.list();
        assertEquals("The Weeknd", list.get(0).artist);
        assertEquals("Behm", list.get(1).artist);
        assertEquals("Veronica Maggio", list.get(2).artist);

        // Deduplication by normalized query (case + whitespace + NFC) moves match to front
        SongSpotter.Song s1Dup = new SongSpotter.Song("veronica  maggio", "va\u0308lkommen in", "raw", "P3", 4000L);
        assertTrue(store.add(s1Dup));
        assertEquals(3, store.size());
        assertEquals("veronica  maggio", store.list().get(0).artist);
        assertTrue(store.contains(s1));
        assertTrue(store.containsQuery("VERONICA MAGGIO VÄLKOMMEN IN"));

        // JSON round-trip preserves order and Unicode
        String json = store.toJson();
        SavedSongsStore restored = SavedSongsStore.fromJson(json);
        assertEquals(3, restored.size());
        assertEquals("veronica  maggio", restored.list().get(0).artist);
        assertEquals("The Weeknd", restored.list().get(1).artist);
        assertEquals("Behm", restored.list().get(2).artist);
        assertEquals("Hei rakas", restored.list().get(2).title);

        // Remove by song and by query
        assertTrue(restored.remove(s2));
        assertFalse(restored.contains(s2));
        assertEquals(2, restored.size());
        assertTrue(restored.removeByQuery("the weeknd blinding lights"));
        assertEquals(1, restored.size());
        assertFalse(restored.removeByQuery("nonexistent song"));

        // Malformed JSON fails gracefully without crashing
        SavedSongsStore damaged = SavedSongsStore.fromJson("{not valid json");
        assertTrue(damaged.isEmpty());

        // Capacity capped at 50, keeping the 50 newest
        SavedSongsStore capped = new SavedSongsStore();
        for (int i = 1; i <= 60; i++) {
            assertTrue(capped.add(new SongSpotter.Song("Artist " + i, "Title " + i, "raw", "FM", i * 100L)));
        }
        assertEquals(SavedSongsStore.MAX_SONGS, capped.size());
        assertEquals("Artist 60", capped.list().get(0).artist);
        assertEquals("Artist 11", capped.list().get(49).artist);
        assertFalse(capped.containsQuery("Artist 10 Title 10"));

        capped.clear();
        assertTrue(capped.isEmpty());
    }

    @Test public void songHistoryTracksStationFreqAndFavoritesFilterPreservingStars() {
        SongSpotter.Song fmSong = SongSpotter.parse("Avicii - Levels", "NRJ", 9850, false, 1000L);
        assertNotNull(fmSong);
        assertEquals(9850, fmSong.stationFreq);
        assertFalse(fmSong.stationAm);
        assertEquals("98.5 MHz", fmSong.formattedFreq());
        assertEquals("NRJ · 98.5 MHz", fmSong.stationLabel());

        SongSpotter.Song unnamedFm = SongSpotter.parse("Behm - Hei rakas", "", 9380, false, 2000L);
        assertNotNull(unnamedFm);
        assertEquals("93.8 MHz", unnamedFm.stationLabel());

        SongSpotter.Song amSong = SongSpotter.parse("Artist - Track", "", 999, true, 3000L);
        assertNotNull(amSong);
        assertEquals("999 kHz", amSong.formattedFreq());

        SavedSongsStore store = new SavedSongsStore();
        assertTrue(store.recordHeard(fmSong));
        // Same song on same station within 60s debounce is skipped
        assertFalse(store.recordHeard(SongSpotter.parse("Avicii - Levels", "NRJ", 9850, false, 20_000L)));
        assertTrue(store.recordHeard(unnamedFm));

        assertEquals(2, store.size());
        assertEquals(0, store.favoriteCount());
        assertEquals(2, store.unfavoritedCount());
        assertTrue(store.list(true).isEmpty());

        // Star fmSong -> moves into Favorites filter and highlights
        assertTrue(store.toggleFavorite(fmSong));
        assertTrue(store.isFavorite(fmSong));
        assertEquals(1, store.favoriteCount());
        assertEquals(1, store.unfavoritedCount());
        assertEquals(1, store.list(true).size());
        assertEquals("Levels", store.list(true).get(0).title);

        // Re-hearing a favorited song updates timestamp/station while preserving favorite=true
        SongSpotter.Song reheard = SongSpotter.parse("Avicii - Levels", "RIX FM", 10550, false, 90_000L);
        assertTrue(store.recordHeard(reheard));
        assertTrue(store.isFavorite(reheard));
        assertEquals("RIX FM · 105.5 MHz", store.list().get(0).stationLabel());

        // Clearing unfavorited history keeps Favorites intact
        assertTrue(store.clearUnfavorited());
        assertEquals(1, store.size());
        assertEquals(1, store.favoriteCount());

        // JSON round-trip preserves favorite, stationFreq, stationAm
        SavedSongsStore restored = SavedSongsStore.fromJson(store.toJson());
        assertEquals(1, restored.size());
        SongSpotter.Song restoredSong = restored.list().get(0);
        assertTrue(restoredSong.favorite);
        assertEquals(10550, restoredSong.stationFreq);
        assertEquals("RIX FM · 105.5 MHz", restoredSong.stationLabel());

        // Legacy JSON without "favorite" defaults to favorite=true
        SavedSongsStore legacy = SavedSongsStore.fromJson(
                "[{\"artist\":\"Veronica Maggio\",\"title\":\"Välkommen in\",\"stationName\":\"P3\",\"detectedAtMs\":500}]");
        assertEquals(1, legacy.size());
        assertTrue(legacy.list().get(0).favorite);
    }
}
