package dev.hizpo.companion;

import com.google.gson.JsonObject;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class FuelPriceProxyTest {

    @Test
    public void resolvesBorderDisambiguatedCountriesAndCurrencies() {
        // Finland (mainland, Bothnia coast, Tornio border, Lapland, Åland)
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(60.1699, 24.9384)); // Helsinki
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(63.0951, 21.6165)); // Vaasa
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(65.8500, 24.1500)); // Tornio
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(67.9600, 23.6800)); // Muonio
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(60.1000, 19.9300)); // Åland (Mariehamn)
        assertEquals("FI", FuelPriceProxy.resolveCountryFallback(69.9000, 27.0300)); // Utsjoki

        // Sweden (Stockholm, Umeå, Haparanda, Pajala, Kiruna, Malmö)
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(59.3293, 18.0686)); // Stockholm
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(63.8258, 20.2630)); // Umeå
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(65.8400, 24.1200)); // Haparanda
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(67.2100, 23.3700)); // Pajala
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(67.8558, 20.2253)); // Kiruna
        assertEquals("SE", FuelPriceProxy.resolveCountryFallback(55.6050, 13.0038)); // Malmö

        // France (Paris, Lyon, Strasbourg)
        assertEquals("FR", FuelPriceProxy.resolveCountryFallback(48.8566, 2.3522));  // Paris
        assertEquals("FR", FuelPriceProxy.resolveCountryFallback(45.7640, 4.8357));  // Lyon
        assertEquals("FR", FuelPriceProxy.resolveCountryFallback(48.5734, 7.7521));  // Strasbourg

        // Unsupported countries with clean ISO codes & currencies
        assertEquals("DE", FuelPriceProxy.resolveCountryFallback(52.5200, 13.4050)); // Berlin
        assertEquals("DE", FuelPriceProxy.resolveCountryFallback(50.9375, 6.9603));  // Cologne
        assertEquals("NO", FuelPriceProxy.resolveCountryFallback(59.9139, 10.7522)); // Oslo
        assertEquals("DK", FuelPriceProxy.resolveCountryFallback(55.6761, 12.5683)); // Copenhagen
        assertEquals("EE", FuelPriceProxy.resolveCountryFallback(59.4370, 24.7536)); // Tallinn
        assertEquals("GB", FuelPriceProxy.resolveCountryFallback(51.5074, -0.1278)); // London
        assertEquals("US", FuelPriceProxy.resolveCountryFallback(40.7128, -74.0060)); // New York

        assertEquals("€", FuelPriceProxy.currencyForCountry("FI"));
        assertEquals("€", FuelPriceProxy.currencyForCountry("FR"));
        assertEquals("€", FuelPriceProxy.currencyForCountry("DE"));
        assertEquals("kr", FuelPriceProxy.currencyForCountry("SE"));
        assertEquals("kr", FuelPriceProxy.currencyForCountry("NO"));
        assertEquals("£", FuelPriceProxy.currencyForCountry("GB"));
        assertEquals("$", FuelPriceProxy.currencyForCountry("US"));

        // Unsupported country returns clean 502 with countryCode & currency (never wrong-country data)
        FuelPriceProxy proxy = new FuelPriceProxy(null, null);
        FuelPriceProxy.FetchResult unsupported = proxy.fetch(52.5200, 13.4050, "95");
        assertEquals(502, unsupported.httpCode);
        assertFalse(unsupported.body.get("ok").getAsBoolean());
        assertEquals("DE", unsupported.body.get("countryCode").getAsString());
        assertEquals("€", unsupported.body.get("currency").getAsString());
        assertEquals("No live fuel feed for DE", unsupported.body.get("error").getAsString());
    }

    @Test
    public void parsesPolttoaineCityAndHomeHtml() {
        String cityHtml = "<table class=\"e10\">"
                + "<thead><tr><td class=\"Asema\">Jakeluasema</td><td>PVM</td><td>95E10</td><td>98E</td><td>Di</td></tr></thead>"
                + "<tr class=\"bg1\"><td class=\"Keskihinnat\">Keskihinnat:</td><td class=\"PvmTd\">&nbsp;</td>"
                + "<td class=\"Hinnat\">2.098</td><td class=\"Hinnat\">2.203</td><td class=\"Hinnat\">2.468</td></tr>"
                + "<tr class=\" bg1 E10\"><td>Neste Express, Kamppi</td><td class=\"PvmTD\">29.12.</td>"
                + "<td title=\"95E10\" class=\"Hinnat\">1.989</td><td class=\"Hinnat\">2.099</td><td class=\"Hinnat\">2.369</td></tr>"
                + "<tr class=\" bg2 E10\"><td>St1, Ala-Tikkurila (E85 1.726) (*Vpower)</td><td class=\"PvmTD\">28.12.</td>"
                + "<td title=\"95E10\" class=\"Hinnat\">2.049</td><td class=\"Hinnat\">*2.159</td><td class=\"Hinnat\">2.419</td></tr>"
                + "<tr class=\" bg1 E10\"><td>ABC, Pihlajisto (Re85 1.375)</td><td class=\"PvmTD\">28.12.</td>"
                + "<td title=\"95E10\" class=\"Hinnat\">2.099</td><td class=\"Hinnat\">-</td><td class=\"Hinnat\">2.350</td></tr>"
                + "</table>";

        FuelPriceProxy.ParsedFeed feed95 = FuelPriceProxy.parsePolttoaineHtml(cityHtml, "95");
        assertNotNull(feed95);
        assertEquals(3, feed95.stations.size());
        assertEquals("Neste Express, Kamppi", feed95.stations.get(0).name);
        assertEquals(1.989, feed95.stations.get(0).price, 0.0001);
        assertEquals("29.12.", feed95.stations.get(0).updated);
        assertNotNull(feed95.explicitAverage);
        assertEquals(2.098, feed95.explicitAverage, 0.0001);

        FuelPriceProxy.ParsedFeed feed98 = FuelPriceProxy.parsePolttoaineHtml(cityHtml, "98E5");
        assertNotNull(feed98);
        assertEquals(2, feed98.stations.size());
        assertEquals(2.099, feed98.stations.get(0).price, 0.0001);

        FuelPriceProxy.ParsedFeed feedDiesel = FuelPriceProxy.parsePolttoaineHtml(cityHtml, "Diesel");
        assertNotNull(feedDiesel);
        assertEquals("ABC, Pihlajisto", feedDiesel.stations.get(0).name);
        assertEquals(2.350, feedDiesel.stations.get(0).price, 0.0001);

        FuelPriceProxy.ParsedFeed feedE85 = FuelPriceProxy.parsePolttoaineHtml(cityHtml, "E85");
        assertNotNull(feedE85);
        assertEquals(2, feedE85.stations.size());
        assertEquals(1.375, feedE85.stations.get(0).price, 0.0001);

        String homeHtml = "<table id=\"Halvin_Kallein\">"
                + "<tr class=\"bg1\"><td class=\"Keskihinnat\" colspan=\"5\">Eilisen keskihinnat:</td></tr>"
                + "<tr class=\"bg2\"><td>&nbsp;</td><td class=\"PvmTd\">&nbsp;</td>"
                + "<td class=\"Hinnat\">2.006</td><td class=\"Hinnat\">2.122</td><td class=\"Hinnat\">2.354</td></tr>"
                + "<tr class=\"bg1\"><td class=\"Halvin_Kallein\" colspan=\"5\">Halvin Bensa (95E10):</td></tr>"
                + "<tr class=\"bg2\"><td><a href=\"https://polttoaine.net/Salo\"><b>Salo</b></a>, St1, Turuntie 18</td>"
                + "<td class=\"PvmTd\">29.12.</td><td class=\"Hinnat Halpa\">1.832</td><td class=\"Hinnat Halpa\">1.942</td><td class=\"Hinnat Halpa\">2.147</td></tr>"
                + "<tr class=\"bg1\"><td class=\"Halvin_Kallein\" colspan=\"5\">Halvin Diesel:</td></tr>"
                + "<tr class=\"bg2\"><td><a href=\"https://polttoaine.net/Alavus\"><b>Alavus</b></a>, Kyläkauppa</td>"
                + "<td class=\"PvmTd\">29.12.</td><td class=\"Hinnat Halpa\">1.859</td><td class=\"Hinnat Halpa\">-</td><td class=\"Hinnat Halpa\">2.129</td></tr>"
                + "</table>";
        FuelPriceProxy.ParsedFeed homeFeed = FuelPriceProxy.parsePolttoaineHtml(homeHtml, "95");
        assertNotNull(homeFeed);
        assertEquals(2, homeFeed.stations.size());
        assertEquals("Salo, St1, Turuntie 18", homeFeed.stations.get(0).name);
        assertEquals(1.832, homeFeed.stations.get(0).price, 0.0001);
        assertEquals(2.006, homeFeed.explicitAverage, 0.0001);
    }

    @Test
    public void parsesBensinpriserNuHtmlAndRejectsChallenge() {
        String swedenHtml = "<table>"
                + "<thead><tr><th>Station</th><th>95</th><th>98</th><th>Diesel</th><th>E85</th><th>Uppdaterad</th></tr></thead>"
                + "<tbody>"
                + "<tr><td>Ingo Kungens Kurva</td><td>16,89 kr</td><td>17,99 kr</td><td>17,49 kr</td><td>14,29 kr</td><td>2026-12-29</td></tr>"
                + "<tr><td>Circle K Solna</td><td>17,19 kr</td><td>18,29 kr</td><td>17,79 kr</td><td>-</td><td>2026-12-29</td></tr>"
                + "<tr><td>OKQ8 Kista</td><td>16,99 kr</td><td>18,09 kr</td><td>17,39 kr</td><td>14,19 kr</td><td>2026-12-28</td></tr>"
                + "</tbody></table>";

        FuelPriceProxy.ParsedFeed feed95 = FuelPriceProxy.parseBensinpriserHtml(swedenHtml, "95");
        assertNotNull(feed95);
        assertEquals(3, feed95.stations.size());
        assertEquals("Ingo Kungens Kurva", feed95.stations.get(0).name);
        assertEquals(16.89, feed95.stations.get(0).price, 0.001);
        assertEquals("2026-12-29", feed95.stations.get(0).updated);

        FuelPriceProxy.ParsedFeed feedDiesel = FuelPriceProxy.parseBensinpriserHtml(swedenHtml, "Diesel");
        assertNotNull(feedDiesel);
        assertEquals("OKQ8 Kista", feedDiesel.stations.get(0).name);
        assertEquals(17.39, feedDiesel.stations.get(0).price, 0.001);

        FuelPriceProxy.ParsedFeed feedE85 = FuelPriceProxy.parseBensinpriserHtml(swedenHtml, "E85");
        assertNotNull(feedE85);
        assertEquals(2, feedE85.stations.size());
        assertEquals(14.19, feedE85.stations.get(0).price, 0.001);

        String cloudflareHtml = "<html><head><title>Just a moment...</title></head><body>_cf_chl_opt</body></html>";
        assertNull(FuelPriceProxy.parseBensinpriserHtml(cloudflareHtml, "95"));
    }

    @Test
    public void parsesFrenchEconomieGouvJson() {
        String frJson = "{"
                + "\"total_count\": 2,"
                + "\"results\": ["
                + "  {"
                + "    \"id\": 92230008,"
                + "    \"adresse\": \"192 Avenue Louis Roche\","
                + "    \"ville\": \"Gennevilliers\","
                + "    \"e10_prix\": 1.849, \"e10_maj\": \"2026-12-29T10:00:00+00:00\","
                + "    \"sp95_prix\": 1.899, \"sp95_maj\": \"2026-12-29T10:00:00+00:00\","
                + "    \"sp98_prix\": 1.969, \"sp98_maj\": \"2026-12-29T10:00:00+00:00\","
                + "    \"gazole_prix\": 1.789, \"gazole_maj\": \"2026-12-29T10:00:00+00:00\","
                + "    \"e85_prix\": null"
                + "  },"
                + "  {"
                + "    \"id\": 75015001,"
                + "    \"adresse\": \"45 Boulevard Lefebvre\","
                + "    \"ville\": \"Paris\","
                + "    \"e10_prix\": null,"
                + "    \"sp95_prix\": 1.879, \"sp95_maj\": \"2026-12-29T08:00:00+00:00\","
                + "    \"sp98_prix\": 1.949, \"sp98_maj\": \"2026-12-29T08:00:00+00:00\","
                + "    \"gazole_prix\": 1.819, \"gazole_maj\": \"2026-12-29T08:00:00+00:00\","
                + "    \"e85_prix\": 0.899, \"e85_maj\": \"2026-12-29T08:00:00+00:00\""
                + "  }"
                + "]"
                + "}";

        FuelPriceProxy.ParsedFeed feed95 = FuelPriceProxy.parseFrenchGovJson(frJson, "95");
        assertNotNull(feed95);
        assertEquals(2, feed95.stations.size());
        assertEquals("192 Avenue Louis Roche, Gennevilliers", feed95.stations.get(0).name);
        assertEquals(1.849, feed95.stations.get(0).price, 0.0001);

        FuelPriceProxy.ParsedFeed feed98 = FuelPriceProxy.parseFrenchGovJson(frJson, "98");
        assertNotNull(feed98);
        assertEquals("45 Boulevard Lefebvre, Paris", feed98.stations.get(0).name);
        assertEquals(1.949, feed98.stations.get(0).price, 0.0001);

        FuelPriceProxy.ParsedFeed feedDiesel = FuelPriceProxy.parseFrenchGovJson(frJson, "Diesel");
        assertNotNull(feedDiesel);
        assertEquals(1.789, feedDiesel.stations.get(0).price, 0.0001);

        FuelPriceProxy.ParsedFeed feedE85 = FuelPriceProxy.parseFrenchGovJson(frJson, "E85");
        assertNotNull(feedE85);
        assertEquals(1, feedE85.stations.size());
        assertEquals(0.899, feedE85.stations.get(0).price, 0.0001);
    }

    @Test
    public void fuelSpatialKeyAndThirtyMinuteCacheTtl() {
        assertEquals("95", FuelPriceProxy.normalizeFuelType("95E10"));
        assertEquals("98", FuelPriceProxy.normalizeFuelType("98e5"));
        assertEquals("Diesel", FuelPriceProxy.normalizeFuelType("di"));
        assertEquals("E85", FuelPriceProxy.normalizeFuelType("re85"));

        String k1 = FuelPriceProxy.fuelCacheKey(60.1699, 24.9384, "95");
        String k2 = FuelPriceProxy.fuelCacheKey(60.1601, 24.9500, "95");
        assertEquals(k1, k2);
        assertTrue(k1.endsWith(":95"));

        HeadUnitProxyServer.TtlCache cache = new HeadUnitProxyServer.TtlCache(FuelPriceProxy.CACHE_TTL_MS, 8);
        JsonObject payload = new JsonObject();
        payload.addProperty("pricePerLiter", 1.899);
        long t0 = 1_767_000_000_000L;
        cache.put(k1, payload, t0);

        assertNotNull(cache.getFresh(k1, t0 + 29 * 60 * 1000L));
        assertNull(cache.getFresh(k1, t0 + 30 * 60 * 1000L));
    }
}
