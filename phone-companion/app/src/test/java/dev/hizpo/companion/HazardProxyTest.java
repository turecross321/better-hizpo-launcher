package dev.hizpo.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class HazardProxyTest {

    @Test
    public void parsesDigitrafficGeoJsonFiltersRadiusAndSortsNearestFirst() {
        String geoJson = "{"
                + "\"type\": \"FeatureCollection\","
                + "\"features\": ["
                + "  {"
                + "    \"type\": \"Feature\","
                + "    \"geometry\": {\"type\": \"Point\", \"coordinates\": [24.9500, 60.1850]},"
                + "    \"properties\": {"
                + "      \"situationId\": \"GUID_NEAR_1\","
                + "      \"situationType\": \"ROAD_WORK\","
                + "      \"announcements\": [{"
                + "        \"language\": \"FI\","
                + "        \"title\": \"Tie 101, Helsinki. Tietyö.\","
                + "        \"location\": {\"description\": \"Kehä I välillä Leppävaara - Pakila.\"},"
                + "        \"locationDetails\": {\"roadAddressLocation\": {\"primaryPoint\": {\"roadAddress\": {\"road\": 101}}}},"
                + "        \"features\": [{\"name\": \"Kaista suljettu\"}]"
                + "      }]"
                + "    }"
                + "  },"
                + "  {"
                + "    \"type\": \"Feature\","
                + "    \"geometry\": {\"type\": \"MultiLineString\", \"coordinates\": [[[24.8200, 60.2100], [25.3000, 60.3500]]]},"
                + "    \"properties\": {"
                + "      \"situationId\": \"GUID_MID_2\","
                + "      \"situationType\": \"TRAFFIC_ANNOUNCEMENT\","
                + "      \"announcements\": [{"
                + "        \"language\": \"FI\","
                + "        \"title\": \"Tie 1, Espoo. Liikennetiedote.\","
                + "        \"location\": {\"description\": \"Turunväylä, liittymä 4.\"},"
                + "        \"locationDetails\": {\"roadAddressLocation\": {\"primaryPoint\": {\"roadAddress\": {\"road\": 1}}}},"
                + "        \"features\": [{\"name\": \"Hidastunut liikenne\"}]"
                + "      }]"
                + "    }"
                + "  },"
                + "  {"
                + "    \"type\": \"Feature\","
                + "    \"geometry\": {\"type\": \"Point\", \"coordinates\": [23.7610, 61.4978]},"
                + "    \"properties\": {"
                + "      \"situationId\": \"GUID_FAR_TAMPERE\","
                + "      \"situationType\": \"TRAFFIC_ANNOUNCEMENT\","
                + "      \"announcements\": [{"
                + "        \"language\": \"FI\","
                + "        \"title\": \"Tie 3, Tampere. Liikennetiedote.\","
                + "        \"location\": {\"description\": \"Kaukana Helsingistä.\"}"
                + "      }]"
                + "    }"
                + "  }"
                + "]"
                + "}";

        // Reference: Helsinki center (60.1699, 24.9384), 25 km radius
        JsonObject res = HazardProxy.parseDigitrafficGeoJson(
                geoJson, 60.1699, 24.9384, 25.0, 1_767_000_000_000L);
        assertNotNull(res);
        assertTrue(res.get("ok").getAsBoolean());
        assertFalse(res.get("cached").getAsBoolean());
        assertEquals(2, res.get("count").getAsInt());

        JsonArray hazards = res.getAsJsonArray("hazards");
        assertEquals(2, hazards.size());

        JsonObject first = hazards.get(0).getAsJsonObject();
        assertEquals("GUID_NEAR_1", first.get("id").getAsString());
        assertEquals("ROAD_WORK", first.get("type").getAsString());
        assertEquals("Tie 101", first.get("road").getAsString());
        assertTrue(first.get("description").getAsString().contains("Kaista suljettu"));

        JsonObject second = hazards.get(1).getAsJsonObject();
        assertEquals("GUID_MID_2", second.get("id").getAsString());
        assertEquals("Tie 1", second.get("road").getAsString());
        assertTrue(first.get("distanceKm").getAsDouble() < second.get("distanceKm").getAsDouble());

        // Expanding radius to 200 km clamps to 100 km (still excludes Tampere at ~160 km)
        assertEquals(100.0, HazardProxy.clampRadiusKm(200.0), 0.001);
        assertEquals(1.0, HazardProxy.clampRadiusKm(0.2), 0.001);
        assertEquals(25.0, HazardProxy.clampRadiusKm(-5.0), 0.001);
    }

    @Test
    public void haversineAndFiveMinuteSpatialCacheTtl() {
        double helsinkiToTampereKm = HazardProxy.haversineKm(60.1699, 24.9384, 61.4978, 23.7610);
        assertTrue(helsinkiToTampereKm > 155.0 && helsinkiToTampereKm < 168.0);

        assertEquals("60.2,24.9:25", HazardProxy.hazardCellKey(60.1699, 24.9384, 25.0));
        assertEquals("60.2,24.9:100", HazardProxy.hazardCellKey(60.1699, 24.9384, 250.0));

        HeadUnitProxyServer.TtlCache cache = new HeadUnitProxyServer.TtlCache(HazardProxy.CACHE_TTL_MS, 8);
        JsonObject payload = new JsonObject();
        payload.addProperty("count", 3);
        long t0 = 1_767_000_000_000L;
        cache.put("60.2,24.9:25", payload, t0);

        assertNotNull(cache.getFresh("60.2,24.9:25", t0 + 4 * 60 * 1000L));
        assertNull(cache.getFresh("60.2,24.9:25", t0 + 5 * 60 * 1000L));
    }
}
