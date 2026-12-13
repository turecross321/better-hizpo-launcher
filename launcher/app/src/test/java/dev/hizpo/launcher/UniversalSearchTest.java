package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class UniversalSearchTest {
    private static final String SPECIAL_QUERY = "Kamppi & Café äö #1+2, Helsinki";
    private static final String SPECIAL_ENCODED =
            "Kamppi%20%26%20Caf%C3%A9%20%C3%A4%C3%B6%20%231%2B2%2C%20Helsinki";

    @Test public void buildUriGoogleMaps() {
        assertEquals("geo:0,0?q=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(UniversalSearch.PKG_GOOGLE_MAPS, SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("google.navigation:q=60.1699,24.9384&mode=d",
                UniversalSearch.buildUri(UniversalSearch.PKG_GOOGLE_MAPS, "Helsinki Central", 60.1699, 24.9384));
    }

    @Test public void buildUriWaze() {
        assertEquals("waze://?q=" + SPECIAL_ENCODED + "&navigate=yes",
                UniversalSearch.buildUri(UniversalSearch.PKG_WAZE, SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("waze://?ll=60.1699,24.9384&navigate=yes",
                UniversalSearch.buildUri(UniversalSearch.PKG_WAZE, "Helsinki Central", 60.1699, 24.9384));
    }

    @Test public void buildUriOsmAnd() {
        for (String pkg : Arrays.asList(UniversalSearch.PKG_OSMAND, UniversalSearch.PKG_OSMAND_PLUS,
                UniversalSearch.PKG_OSMAND_DEV)) {
            assertEquals("geo:0,0?q=" + SPECIAL_ENCODED,
                    UniversalSearch.buildUri(pkg, SPECIAL_QUERY, Double.NaN, Double.NaN));
            assertEquals("geo:60.1699,24.9384?q=60.1699,24.9384(" + SPECIAL_ENCODED + ")",
                    UniversalSearch.buildUri(pkg, SPECIAL_QUERY, 60.1699, 24.9384));
            assertEquals("geo:60.1699,24.9384?q=60.1699,24.9384",
                    UniversalSearch.buildUri(pkg, "", 60.1699, 24.9384));
        }
    }

    @Test public void buildUriOrganicMaps() {
        assertEquals("geo:0,0?q=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(UniversalSearch.PKG_ORGANIC_MAPS, SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("om://map?ll=60.1699,24.9384&n=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(UniversalSearch.PKG_ORGANIC_MAPS, SPECIAL_QUERY, 60.1699, 24.9384));
        assertEquals("om://map?ll=60.1699,24.9384",
                UniversalSearch.buildUri(UniversalSearch.PKG_ORGANIC_MAPS, null, 60.1699, 24.9384));
    }

    @Test public void buildUriMagicEarth() {
        assertEquals("magicearth://?q=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(UniversalSearch.PKG_MAGIC_EARTH, SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("magicearth://?drive_to&lat=60.1699&lon=24.9384&name=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(UniversalSearch.PKG_MAGIC_EARTH, SPECIAL_QUERY, 60.1699, 24.9384));
        assertEquals("magicearth://?drive_to&lat=60.1699&lon=24.9384",
                UniversalSearch.buildUri(UniversalSearch.PKG_MAGIC_EARTH, "", 60.1699, 24.9384));
    }

    @Test public void buildUriGenericGeoFallbackAndOtherApps() {
        assertEquals("geo:0,0?q=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri(null, SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("geo:0,0?q=" + SPECIAL_ENCODED,
                UniversalSearch.buildUri("com.unknown.nav", SPECIAL_QUERY, Double.NaN, Double.NaN));
        assertEquals("geo:-33.8688,151.2093?q=-33.8688,151.2093(" + SPECIAL_ENCODED + ")",
                UniversalSearch.buildUri("com.unknown.nav", SPECIAL_QUERY, -33.8688, 151.2093));
        assertEquals("geo:-33.8688,151.2093?q=-33.8688,151.2093",
                UniversalSearch.buildUri("", "", -33.8688, 151.2093));

        // Sygic expects lon|lat order
        assertEquals("com.sygic.aura://coordinate|24.9384|60.1699|drive",
                UniversalSearch.buildUri(UniversalSearch.PKG_SYGIC, "Work", 60.1699, 24.9384));
        assertEquals("https://share.here.com/r/60.1699,24.9384,Work?m=d",
                UniversalSearch.buildUri(UniversalSearch.PKG_HERE_WEGO, "Work", 60.1699, 24.9384));
        assertEquals("geo:60.1699,24.9384",
                UniversalSearch.buildUri(UniversalSearch.PKG_TOMTOM_GO, "Work", 60.1699, 24.9384));
    }

    @Test public void buildUriHandlesEmptyAndZeroSentinel() {
        assertNull(UniversalSearch.buildUri(UniversalSearch.PKG_GOOGLE_MAPS, "", Double.NaN, Double.NaN));
        assertNull(UniversalSearch.buildUri(UniversalSearch.PKG_WAZE, "   ", Double.NaN, Double.NaN));
        assertNull(UniversalSearch.buildUri(UniversalSearch.PKG_ORGANIC_MAPS, null, 0.0, 0.0));
        assertEquals("geo:0,0?q=Oulu",
                UniversalSearch.buildUri(UniversalSearch.PKG_GOOGLE_MAPS, "Oulu", 0.0, 0.0));
    }

    @Test public void recentsAreCappedAtTwelveNewestFirst() {
        UniversalSearch.PlaceStore store = new UniversalSearch.PlaceStore();
        for (int i = 1; i <= 15; i++) {
            store.addRecent(new UniversalSearch.Place(
                    "", "Place " + i, "", 60.0 + i * 0.01, 24.0 + i * 0.01,
                    UniversalSearch.PKG_ORGANIC_MAPS, i * 1000L));
        }
        List<UniversalSearch.Place> recents = store.getRecents();
        assertEquals(UniversalSearch.MAX_RECENTS, recents.size());
        assertEquals(12, recents.size());
        assertEquals("Place 15", recents.get(0).label);
        assertEquals("Place 4", recents.get(11).label);
    }

    @Test public void recentsDeduplicateAndUpgradeCoords() {
        UniversalSearch.PlaceStore store = new UniversalSearch.PlaceStore();
        store.addRecent(new UniversalSearch.Place(
                "", "Kamppi", "Helsinki", 60.1695, 24.9336, UniversalSearch.PKG_GOOGLE_MAPS, 1000L));
        store.addRecent(new UniversalSearch.Place(
                "", "Pasila", "Helsinki", 60.1989, 24.9337, UniversalSearch.PKG_GOOGLE_MAPS, 2000L));

        // Same name (different casing) & within ~20m -> deduplicates and moves to front
        store.addRecent(new UniversalSearch.Place(
                "", "kamppi", "", 60.1696, 24.9337, UniversalSearch.PKG_WAZE, 3000L));
        assertEquals(2, store.getRecents().size());
        assertEquals("kamppi", store.getRecents().get(0).label);
        assertEquals("Helsinki", store.getRecents().get(0).address);
        assertEquals(UniversalSearch.PKG_WAZE, store.getRecents().get(0).navPkg);
        assertEquals("Pasila", store.getRecents().get(1).label);

        // Text-only re-search of same label preserves previously known coordinates
        store.addRecent(new UniversalSearch.Place(
                "", "Pasila", "", null, null, UniversalSearch.PKG_OSMAND, 4000L));
        assertEquals(2, store.getRecents().size());
        assertEquals("Pasila", store.getRecents().get(0).label);
        assertTrue(store.getRecents().get(0).hasCoords());
        assertEquals(60.1989, store.getRecents().get(0).lat, 1e-4);

        // Same name > 100m away stays a separate entry
        store.addRecent(new UniversalSearch.Place(
                "", "Pasila", "North", 60.2200, 24.9337, UniversalSearch.PKG_OSMAND, 5000L));
        assertEquals(3, store.getRecents().size());
    }

    @Test public void homeWorkAndJsonRoundTrip() {
        UniversalSearch.PlaceStore store = new UniversalSearch.PlaceStore();
        assertNull(store.getHome());
        assertNull(store.getWork());

        UniversalSearch.Place home = new UniversalSearch.Place(
                "home", "Mannerheimintie 10", "Helsinki", 60.1680, 24.9390, UniversalSearch.PKG_OSMAND, 100L);
        store.setHome(home);
        assertNotNull(store.getHome());
        assertEquals("Mannerheimintie 10", store.getHome().label);
        assertTrue(store.getHome().hasCoords());

        // Place without coordinates serializes/deserializes cleanly (no NaN JSON errors)
        UniversalSearch.Place textOnly = new UniversalSearch.Place(
                "work", "Technopolis", "", null, null, UniversalSearch.PKG_GOOGLE_MAPS, 200L);
        store.setWork(textOnly);
        String json = UniversalSearch.PlaceStore.toJson(store.getWork());
        UniversalSearch.Place parsed = UniversalSearch.PlaceStore.fromJson(json);
        assertNotNull(parsed);
        assertEquals("Technopolis", parsed.label);
        assertFalse(parsed.hasCoords());
        assertTrue(Double.isNaN(parsed.latOrNaN()));

        store.addRecent(home);
        store.addRecent(textOnly);
        String listJson = UniversalSearch.PlaceStore.listToJson(store.getRecents());
        List<UniversalSearch.Place> parsedList = UniversalSearch.PlaceStore.listFromJson(listJson);
        assertEquals(2, parsedList.size());
        assertEquals("Technopolis", parsedList.get(0).label);
        assertEquals("Mannerheimintie 10", parsedList.get(1).label);

        store.clearHome();
        assertNull(store.getHome());
    }

    @Test public void pickDefaultNavPkgRespectsPreferenceAndOfflineFirst() {
        List<String> installed = Arrays.asList(
                UniversalSearch.PKG_GOOGLE_MAPS,
                UniversalSearch.PKG_WAZE,
                UniversalSearch.PKG_ORGANIC_MAPS,
                UniversalSearch.PKG_OSMAND
        );
        // Saved preference wins when installed
        assertEquals(UniversalSearch.PKG_WAZE,
                UniversalSearch.pickDefaultNavPkg(installed, UniversalSearch.PKG_GOOGLE_MAPS, UniversalSearch.PKG_WAZE));
        // Uninstalled saved preference falls back to system nav pkg
        assertEquals(UniversalSearch.PKG_GOOGLE_MAPS,
                UniversalSearch.pickDefaultNavPkg(installed, UniversalSearch.PKG_GOOGLE_MAPS, UniversalSearch.PKG_SYGIC));
        // Neither saved nor system set -> prefers offline-capable app by registry order
        assertEquals(UniversalSearch.PKG_OSMAND,
                UniversalSearch.pickDefaultNavPkg(installed, "", ""));
        // Empty installed list -> empty string
        assertEquals("",
                UniversalSearch.pickDefaultNavPkg(Collections.emptyList(), UniversalSearch.PKG_GOOGLE_MAPS, UniversalSearch.PKG_WAZE));
    }

    @Test public void pickDefaultNavPkgPrioritizesAndroidAutoPhone() {
        List<String> installedWithAa = Arrays.asList(
                UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.PKG_GOOGLE_MAPS,
                UniversalSearch.PKG_WAZE,
                UniversalSearch.PKG_ORGANIC_MAPS,
                UniversalSearch.PKG_OSMAND
        );

        assertTrue(UniversalSearch.isKnownNavPackage(UniversalSearch.PKG_ANDROID_AUTO));
        assertFalse(UniversalSearch.isOfflineCapable(UniversalSearch.PKG_ANDROID_AUTO));
        assertEquals("Android Auto (Phone)",
                UniversalSearch.displayNameForPackage(UniversalSearch.PKG_ANDROID_AUTO));

        // No explicit user override -> defaults to Android Auto (Phone), even with systemNavPkg set
        assertEquals(UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, UniversalSearch.PKG_GOOGLE_MAPS, ""));
        assertEquals(UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, UniversalSearch.PKG_OSMAND, "", true));

        // Uninstalled saved override -> defaults to Android Auto (Phone)
        assertEquals(UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, UniversalSearch.PKG_GOOGLE_MAPS, UniversalSearch.PKG_SYGIC));

        // When AA is connected and user hasn't picked a local offline app, AA wins over online apps
        assertEquals(UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, "", UniversalSearch.PKG_GOOGLE_MAPS, true));
        assertEquals(UniversalSearch.PKG_ANDROID_AUTO,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, "", UniversalSearch.PKG_WAZE, true));

        // Explicit local offline choice (e.g. OsmAnd / Organic Maps) is respected even when AA is connected
        assertEquals(UniversalSearch.PKG_OSMAND,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, "", UniversalSearch.PKG_OSMAND, true));
        assertEquals(UniversalSearch.PKG_ORGANIC_MAPS,
                UniversalSearch.pickDefaultNavPkg(installedWithAa, "", UniversalSearch.PKG_ORGANIC_MAPS, false));
    }
}
