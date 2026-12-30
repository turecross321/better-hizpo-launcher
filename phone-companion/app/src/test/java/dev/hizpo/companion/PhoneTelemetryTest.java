package dev.hizpo.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PhoneTelemetryTest {

    @Test
    public void telemetrySnapshotJsonMatchesUnifiedSchema() {
        // 2026-07-15T12:00:00Z — DST is active in Europe/Helsinki (UTC+3 = 10_800_000 ms)
        long summerEpochMs = 1784116800000L;
        TimeZone helsinki = TimeZone.getTimeZone("Europe/Helsinki");

        PhoneTelemetry.Snapshot snap = PhoneTelemetry.buildSnapshot(
                summerEpochMs,
                helsinki,
                87,
                true,
                "usb",
                31.4,
                true,
                "5G",
                4,
                "Google Pixel 6",
                "0.1",
                PhoneTelemetry.DEFAULT_CAPABILITIES
        );

        JsonObject json = snap.toJson();
        assertEquals(summerEpochMs, json.get("epochMs").getAsLong());
        assertEquals("Europe/Helsinki", json.get("tzId").getAsString());
        assertEquals(10_800_000, json.get("utcOffsetMs").getAsInt());
        assertTrue(json.get("dstActive").getAsBoolean());

        assertEquals(87, json.get("batteryPct").getAsInt());
        assertTrue(json.get("charging").getAsBoolean());
        assertEquals("usb", json.get("chargeType").getAsString());
        assertEquals(31.4, json.get("batteryTempC").getAsDouble(), 0.001);

        assertTrue(json.get("hasInternet").getAsBoolean());
        assertEquals("5G", json.get("networkType").getAsString());
        assertEquals(4, json.get("signalLevel").getAsInt());

        assertEquals("Google Pixel 6", json.get("phoneName").getAsString());
        assertEquals("0.1", json.get("companionVersion").getAsString());

        JsonArray caps = json.getAsJsonArray("capabilities");
        assertNotNull(caps);
        List<String> expectedCaps = Arrays.asList(
                "ai_bridge", "adb_tunnel", "time_sync",
                "phone_telemetry", "weather_proxy", "internet_proxy",
                "fuel_prices", "road_hazards", "send_to_car",
                "traffic_proxy");
        assertEquals(expectedCaps.size(), caps.size());
        for (int i = 0; i < expectedCaps.size(); i++) {
            assertEquals(expectedCaps.get(i), caps.get(i).getAsString());
            assertTrue(snap.hasCapability(expectedCaps.get(i)));
        }
        assertFalse(snap.hasCapability("nonexistent_cap"));
    }

    @Test
    public void telemetryPureMappingHelpersHandleEdgeCases() {
        assertEquals("usb", PhoneTelemetry.mapPluggedType(2));
        assertEquals("ac", PhoneTelemetry.mapPluggedType(1));
        assertEquals("wireless", PhoneTelemetry.mapPluggedType(4));
        assertEquals("none", PhoneTelemetry.mapPluggedType(0));

        assertEquals(85, PhoneTelemetry.computeBatteryPct(85, 100));
        assertEquals(-1, PhoneTelemetry.computeBatteryPct(-1, 100));
        assertEquals(-1, PhoneTelemetry.computeBatteryPct(50, 0));

        assertEquals("5G", PhoneTelemetry.mapTelephonyNetworkType(20));
        assertEquals("LTE", PhoneTelemetry.mapTelephonyNetworkType(13));
        assertEquals("3G", PhoneTelemetry.mapTelephonyNetworkType(15));
        assertEquals("Offline", PhoneTelemetry.mapTelephonyNetworkType(0));

        assertEquals(4, PhoneTelemetry.clampSignalLevel(9));
        assertEquals(0, PhoneTelemetry.clampSignalLevel(-2));
        assertEquals("Google Pixel 6", PhoneTelemetry.formatPhoneName("Google", "Pixel 6"));
        assertEquals("Google Pixel 6", PhoneTelemetry.formatPhoneName("Google", "Google Pixel 6"));
    }

    @Test
    public void weatherCellKeyRoundsToFiveHundredthsDegree() {
        assertEquals("60.15,24.95", HeadUnitProxyServer.weatherCellKey(60.1699, 24.9384));
        assertEquals("60.20,24.95", HeadUnitProxyServer.weatherCellKey(60.1810, 24.9600));
        assertEquals("0.00,0.00", HeadUnitProxyServer.weatherCellKey(-0.001, 0.001));
        assertEquals("-33.85,151.20", HeadUnitProxyServer.weatherCellKey(-33.8688, 151.2093));

        assertNotNull(HeadUnitProxyServer.parseFiniteCoord("60.17", -90, 90));
        assertNull(HeadUnitProxyServer.parseFiniteCoord("91.0", -90, 90));
        assertNull(HeadUnitProxyServer.parseFiniteCoord("NaN", -180, 180));
        assertNull(HeadUnitProxyServer.parseFiniteCoord("", -180, 180));
    }

    @Test
    public void weatherCacheHonorsFifteenMinuteTtl() {
        HeadUnitProxyServer.WeatherCache cache =
                new HeadUnitProxyServer.WeatherCache(HeadUnitProxyServer.WEATHER_TTL_MS, 4);
        JsonObject payload = new JsonObject();
        payload.addProperty("temperatureC", -2.5);

        long t0 = 1_700_000_000_000L;
        cache.put("60.15,24.95", payload, t0);

        assertNotNull(cache.getFresh("60.15,24.95", t0 + 14 * 60 * 1000L));
        assertNull(cache.getFresh("60.15,24.95", t0 + 15 * 60 * 1000L));
        assertEquals(0, cache.size());
    }

    @Test
    public void openMeteoParserExtractsCurrentWeatherAndCondition() {
        String raw = "{"
                + "\"latitude\":60.15,"
                + "\"longitude\":24.95,"
                + "\"timezone\":\"Europe/Helsinki\","
                + "\"current\":{"
                + "\"time\":\"2026-12-30T03:00\","
                + "\"temperature_2m\":-2.4,"
                + "\"apparent_temperature\":-6.1,"
                + "\"relative_humidity_2m\":84,"
                + "\"wind_speed_10m\":14.2,"
                + "\"weather_code\":71,"
                + "\"is_day\":0"
                + "}"
                + "}";

        JsonObject parsed = HeadUnitProxyServer.parseOpenMeteoResponse(
                raw, 60.15, 24.95, "60.15,24.95", 1735527300000L);
        assertNotNull(parsed);
        assertTrue(parsed.get("ok").getAsBoolean());
        assertEquals("60.15,24.95", parsed.get("cellKey").getAsString());
        assertEquals(-2.4, parsed.get("temperatureC").getAsDouble(), 0.001);
        assertEquals(-6.1, parsed.get("feelsLikeC").getAsDouble(), 0.001);
        assertEquals(84, parsed.get("humidityPct").getAsInt());
        assertEquals(14.2, parsed.get("windKmh").getAsDouble(), 0.001);
        assertEquals(71, parsed.get("weatherCode").getAsInt());
        assertEquals("Snow", parsed.get("condition").getAsString());
        assertFalse(parsed.get("isDay").getAsBoolean());
        assertEquals("Europe/Helsinki", parsed.get("timezone").getAsString());

        assertNull(HeadUnitProxyServer.parseOpenMeteoResponse("{}", 60.15, 24.95, "60.15,24.95", 0));
    }

    @Test
    public void httpReasonPhrasesCoverStandardProxyCodes() {
        assertEquals("OK", HeadUnitProxyServer.reasonPhrase(200));
        assertEquals("Bad Request", HeadUnitProxyServer.reasonPhrase(400));
        assertEquals("Not Found", HeadUnitProxyServer.reasonPhrase(404));
        assertEquals("Bad Gateway", HeadUnitProxyServer.reasonPhrase(502));
    }
}
