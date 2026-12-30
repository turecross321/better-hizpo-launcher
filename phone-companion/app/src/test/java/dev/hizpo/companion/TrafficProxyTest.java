package dev.hizpo.companion;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TrafficProxyTest {

    @Test
    public void allowlistedHttpsHostsPass() {
        String[] allowed = {
                "https://api.trafikinfo.trafikverket.se/v2/data.json",
                "https://opendata-download-warnings.smhi.se/ibww/api/version/1/warning.json",
                "https://api.krisinformation.se/v3/news",
                "https://polisen.se/api/events",
                "https://tie.digitraffic.fi/api/traffic-message/v1/messages",
                "https://overpass-api.de/api/interpreter?data=[out:json];node(60,24,61,25);out;",
                "https://overpass.kumi.systems/api/interpreter",
                "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
        };
        for (String url : allowed) {
            assertTrue("Expected allowlisted URL to pass: " + url,
                    HeadUnitProxyServer.isAllowedProxyUrl(url));
        }

        // Case-insensitivity and explicit :443 port
        assertTrue(HeadUnitProxyServer.isAllowedProxyUrl("HTTPS://POLISEN.SE:443/api/events"));
        assertTrue(HeadUnitProxyServer.isAllowedProxyUrl("https://Api.Krisinformation.SE/v3/news"));
        assertTrue(HeadUnitProxyServer.isAllowedProxyUrl("https://tie.digitraffic.fi:443/api/weathercam/v1/stations"));
    }

    @Test
    public void nonHttpsSchemesAreRejected() {
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl(null));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl(""));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("http://polisen.se/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("http://api.trafikinfo.trafikverket.se/v2/data.json"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("file:///etc/passwd"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("ftp://polisen.se/file"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("javascript:alert(1)"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("//polisen.se/api/events"));
    }

    @Test
    public void localPrivateIpsAndUnallowlistedDomainsAreRejected() {
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://localhost/api"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://127.0.0.1/api"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://192.168.1.1/api"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://192.168.43.1/local/status"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://10.0.0.1/"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://169.254.169.254/latest/meta-data/"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://[::1]/"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://example.com/"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://api.open-meteo.com/v1/forecast"));
    }

    @Test
    public void non443PortsUserinfoAndSubdomainSpoofingAreRejected() {
        // Non-443 ports
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se:8443/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se:80/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se:0/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se:0443/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se:/api/events"));

        // Userinfo / parser-differential tricks
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se@evil.com/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://user:pass@polisen.se/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://@polisen.se/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se\\@evil.com/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se%2e/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl(" https://polisen.se/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se\n/api/events"));

        // Subdomain & suffix spoofing
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se.evil.com/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://evil.polisen.se/api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://polisen.se./api/events"));
        assertFalse(HeadUnitProxyServer.isAllowedProxyUrl("https://fakeapi.krisinformation.se/v3/news"));
    }

    @Test
    public void headerSanitizationFiltersForbiddenAndPreservesSafeHeaders() {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put("Host", "evil.example.com");
        raw.put("Connection", "keep-alive");
        raw.put("Content-Length", "999");
        raw.put("Transfer-Encoding", "chunked");
        raw.put("Proxy-Connection", "keep-alive");
        raw.put("Proxy-Authorization", "Basic abc");
        raw.put("Cookie", "session=secret");
        raw.put("Authorization", "Bearer top-secret");
        raw.put("X-Forwarded-For", "1.2.3.4");
        raw.put("accept", "application/json");
        raw.put("user-agent", "HizpoLauncher/1.0");
        raw.put("Accept-Language", "sv-SE,sv;q=0.9");
        raw.put("Accept-Encoding", "gzip");

        Map<String, String> clean = HeadUnitProxyServer.sanitizeProxyHeaders(raw);
        assertEquals(3, clean.size());
        assertEquals("application/json", clean.get("Accept"));
        assertEquals("HizpoLauncher/1.0", clean.get("User-Agent"));
        assertEquals("sv-SE,sv;q=0.9", clean.get("Accept-Language"));

        assertFalse(clean.containsKey("Host"));
        assertFalse(clean.containsKey("Connection"));
        assertFalse(clean.containsKey("Content-Length"));
        assertFalse(clean.containsKey("Transfer-Encoding"));
        assertFalse(clean.containsKey("Proxy-Connection"));
        assertFalse(clean.containsKey("Proxy-Authorization"));
        assertFalse(clean.containsKey("Cookie"));
        assertFalse(clean.containsKey("Authorization"));
        assertFalse(clean.containsKey("X-Forwarded-For"));
        assertFalse(clean.containsKey("Accept-Encoding"));

        // Reject CRLF injection in header values
        Map<String, String> crlf = new LinkedHashMap<>();
        crlf.put("Accept", "application/json\r\nX-Injected: true");
        assertTrue(HeadUnitProxyServer.sanitizeProxyHeaders(crlf).isEmpty());
    }

    @Test
    public void defaultCapabilitiesIncludesTrafficProxy() {
        assertTrue(PhoneTelemetry.DEFAULT_CAPABILITIES.contains("traffic_proxy"));
        assertTrue(PhoneTelemetry.CAPABILITIES.contains("traffic_proxy"));
    }

    @Test
    public void readBoundedEnforcesByteLimit() throws IOException {
        byte[] exact = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] read = HeadUnitProxyServer.readBounded(new ByteArrayInputStream(exact), 5);
        assertNotNull(read);
        assertEquals("hello", new String(read, StandardCharsets.UTF_8));

        assertNull(HeadUnitProxyServer.readBounded(new ByteArrayInputStream(exact), 4));
    }
}
