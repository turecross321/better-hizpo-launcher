package dev.hizpo.companion;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WifiTrackerTest {
    @Test
    public void noGatewaySoftApFallsBackToDhcpDnsAndDotOne() {
        List<String> out = WifiTracker.collectCandidateIps(
                Collections.emptyList(),
                "192.168.43.1",
                Arrays.asList("192.168.43.1", "8.8.8.8"),
                Collections.singletonList("192.168.43.128"),
                "");
        assertEquals(Collections.singletonList("192.168.43.1"), out);
    }

    @Test
    public void noGatewayOrDhcpDerivesDotOneFromPhoneSubnet() {
        List<String> out = WifiTracker.collectCandidateIps(
                Collections.emptyList(),
                null,
                Collections.singletonList("1.1.1.1"),
                Collections.singletonList("192.168.49.42"),
                "");
        assertEquals(Collections.singletonList("192.168.49.1"), out);
    }

    @Test
    public void homeOverrideCoexistsWithSoftApGateway() {
        List<String> out = WifiTracker.collectCandidateIps(
                Collections.singletonList("192.168.43.1"),
                "192.168.43.1",
                Collections.emptyList(),
                Collections.singletonList("192.168.43.100"),
                "192.168.1.143");
        assertEquals(Arrays.asList("192.168.43.1", "192.168.1.143"), out);
    }

    @Test
    public void skipsSelfIpAndLoopback() {
        List<String> out = WifiTracker.collectCandidateIps(
                Arrays.asList("0.0.0.0", "127.0.0.1"),
                "192.168.1.50",
                Collections.singletonList("192.168.1.1"),
                Collections.singletonList("192.168.1.50"),
                "192.168.1.143");
        assertEquals(Arrays.asList("192.168.1.1", "192.168.1.143"), out);
        assertFalse(out.contains("192.168.1.50"));
        assertTrue(WifiTracker.isPrivateIpv4("172.20.10.1"));
        assertFalse(WifiTracker.isPrivateIpv4("8.8.8.8"));
    }
}
