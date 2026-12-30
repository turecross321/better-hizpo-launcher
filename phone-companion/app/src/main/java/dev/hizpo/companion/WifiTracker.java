package dev.hizpo.companion;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Tracks active Wi-Fi {@link Network}s (including no-internet AA SoftAPs on Android 11+) and
 * probes candidate head-unit IPs on TCP port 5555 so the app only reports the car as connected
 * when {@code adbd} is genuinely reachable (never mistaking a home router for the car).
 *
 * <p>Candidate order per active Wi-Fi network:
 * <ol>
 *   <li>IPv4 route gateways (default route first)</li>
 *   <li>DHCP server address (Android 11+ LocalOnlyHotspot / AA SoftAP often omits default routes)</li>
 *   <li>Private RFC1918 IPv4 DNS servers</li>
 *   <li>{@code <phoneSubnet>.1} fallback derived from the phone's own IPv4 interface address</li>
 *   <li>Optional user-configured Head Unit IP override (e.g. home LAN {@code 192.168.1.143}) —
 *       probed in addition to SoftAP candidates so setting a home IP never breaks driving SoftAP</li>
 * </ol>
 */
public final class WifiTracker {
    private static final String TAG = "206WifiTracker";
    private static final int ADB_PORT = 5555;
    private static final long REPROBE_OFFLINE_SEC = 10;
    private static final long REPROBE_ONLINE_SEC = 20;

    public interface Listener {
        void onWifiChanged(Network network, String verifiedHeadUnitIp);
    }

    private final ConnectivityManager cm;
    private final Prefs prefs;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<Network, LinkProperties> activeNetworks = new ConcurrentHashMap<>();
    private final ScheduledExecutorService probeExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "206WifiProbe");
        t.setDaemon(true);
        return t;
    });

    private volatile Network verifiedNetwork;
    private volatile String verifiedHeadUnitIp;
    private ScheduledFuture<?> scheduledProbe;
    private boolean registered;

    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            LinkProperties lp = cm != null ? cm.getLinkProperties(network) : null;
            if (lp != null) activeNetworks.put(network, lp);
            reprobe();
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            if (linkProperties != null) activeNetworks.put(network, linkProperties);
            reprobe();
        }

        @Override
        public void onLost(Network network) {
            activeNetworks.remove(network);
            if (network.equals(verifiedNetwork)) {
                verifiedNetwork = null;
                verifiedHeadUnitIp = null;
                notifyListeners();
            }
            if (activeNetworks.isEmpty()) {
                cancelScheduledProbe();
            } else {
                reprobe();
            }
        }
    };

    public WifiTracker(Context ctx) {
        this.cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        this.prefs = new Prefs(ctx);
    }

    public void start() {
        if (registered || cm == null) return;
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.registerNetworkCallback(req, callback);
            registered = true;
        } catch (Exception e) {
            Log.w(TAG, "registerNetworkCallback failed: " + e.getMessage());
        }
    }

    public void stop() {
        cancelScheduledProbe();
        if (!registered || cm == null) return;
        try {
            cm.unregisterNetworkCallback(callback);
        } catch (Exception ignored) {}
        registered = false;
        activeNetworks.clear();
    }

    public void addListener(Listener l) {
        listeners.add(l);
        l.onWifiChanged(getWifiNetwork(), verifiedHeadUnitIp);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public Network getWifiNetwork() {
        Network n = verifiedNetwork;
        if (n != null) return n;
        for (Network candidate : activeNetworks.keySet()) {
            return candidate;
        }
        return null;
    }

    /** Returns the head unit IP only if its ADB port (5555) is actually reachable. */
    public String resolveHeadUnitIp(Prefs p) {
        return verifiedHeadUnitIp;
    }

    public void reprobe() {
        probeExec.execute(this::runProbeCycle);
    }

    private void runProbeCycle() {
        if (activeNetworks.isEmpty()) {
            cancelScheduledProbe();
            updateVerified(null, null);
            return;
        }

        final String override = prefs.getHeadUnitIpOverride();
        Network foundNet = null;
        String foundIp = null;

        // Fast-path: re-verify the previously matched network + IP first to avoid churning
        Network prevNet = verifiedNetwork;
        String prevIp = verifiedHeadUnitIp;
        if (prevNet != null && prevIp != null && activeNetworks.containsKey(prevNet)) {
            if (probeAdbPort(prevNet, prevIp)) {
                foundNet = prevNet;
                foundIp = prevIp;
            }
        }

        if (foundIp == null) {
            outer:
            for (Map.Entry<Network, LinkProperties> entry : activeNetworks.entrySet()) {
                Network net = entry.getKey();
                LinkProperties lp = entry.getValue();
                List<String> candidates = extractCandidates(lp, override);
                for (String ip : candidates) {
                    if (probeAdbPort(net, ip)) {
                        foundNet = net;
                        foundIp = ip;
                        break outer;
                    }
                }
            }
        }

        updateVerified(foundNet, foundIp);
        scheduleNextProbe(foundIp != null ? REPROBE_ONLINE_SEC : REPROBE_OFFLINE_SEC);
    }

    private void updateVerified(Network nextNet, String nextIp) {
        boolean changed = (nextIp == null && verifiedHeadUnitIp != null)
                || (nextIp != null && !nextIp.equals(verifiedHeadUnitIp))
                || (nextNet != null && !nextNet.equals(verifiedNetwork));
        verifiedNetwork = nextNet;
        verifiedHeadUnitIp = nextIp;
        if (changed) {
            Log.i(TAG, nextIp != null
                    ? ("Car head unit ADB verified at " + nextIp + ":" + ADB_PORT)
                    : "Car head unit ADB offline (no Wi-Fi peer listening on :" + ADB_PORT + ")");
            notifyListeners();
        }
    }

    private synchronized void scheduleNextProbe(long delaySec) {
        if (!registered || activeNetworks.isEmpty()) return;
        if (scheduledProbe != null) scheduledProbe.cancel(false);
        scheduledProbe = probeExec.schedule(this::runProbeCycle, delaySec, TimeUnit.SECONDS);
    }

    private synchronized void cancelScheduledProbe() {
        if (scheduledProbe != null) {
            scheduledProbe.cancel(false);
            scheduledProbe = null;
        }
    }

    private static boolean probeAdbPort(Network net, String ip) {
        try (Socket s = net != null ? net.getSocketFactory().createSocket() : new Socket()) {
            s.connect(new InetSocketAddress(ip, ADB_PORT), 900);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> extractCandidates(LinkProperties lp, String overrideIp) {
        List<String> gateways = new ArrayList<>();
        String dhcpServer = null;
        List<String> dnsServers = new ArrayList<>();
        List<String> localAddrs = new ArrayList<>();

        if (lp != null) {
            List<RouteInfo> routes = lp.getRoutes();
            if (routes != null) {
                for (RouteInfo r : routes) {
                    if (r != null && r.isDefaultRoute() && r.hasGateway()) {
                        addIpv4(gateways, r.getGateway());
                    }
                }
                for (RouteInfo r : routes) {
                    if (r != null && !r.isDefaultRoute() && r.hasGateway()) {
                        addIpv4(gateways, r.getGateway());
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                Inet4Address dhcp = lp.getDhcpServerAddress();
                if (dhcp != null && !dhcp.isLoopbackAddress() && !dhcp.isAnyLocalAddress()) {
                    dhcpServer = dhcp.getHostAddress();
                }
            }
            List<InetAddress> dns = lp.getDnsServers();
            if (dns != null) {
                for (InetAddress d : dns) {
                    addIpv4(dnsServers, d);
                }
            }
            List<LinkAddress> addrs = lp.getLinkAddresses();
            if (addrs != null) {
                for (LinkAddress la : addrs) {
                    if (la != null) addIpv4(localAddrs, la.getAddress());
                }
            }
        }

        return collectCandidateIps(gateways, dhcpServer, dnsServers, localAddrs, overrideIp);
    }

    private static void addIpv4(List<String> out, InetAddress addr) {
        if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isAnyLocalAddress()) {
            String host = addr.getHostAddress();
            if (host != null && !host.isEmpty()) out.add(host);
        }
    }

    /** Pure helper for deterministic candidate ordering and unit testing. */
    static List<String> collectCandidateIps(
            List<String> gateways,
            String dhcpServer,
            List<String> dnsServers,
            List<String> localAddrs,
            String overrideIp) {
        Set<String> selfIps = new LinkedHashSet<>();
        if (localAddrs != null) {
            for (String ip : localAddrs) {
                if (ip != null && !ip.trim().isEmpty()) selfIps.add(ip.trim());
            }
        }

        Set<String> out = new LinkedHashSet<>();
        if (gateways != null) {
            for (String g : gateways) addIfValidPeer(out, selfIps, g);
        }
        addIfValidPeer(out, selfIps, dhcpServer);

        if (dnsServers != null) {
            for (String d : dnsServers) {
                if (isPrivateIpv4(d)) addIfValidPeer(out, selfIps, d);
            }
        }

        // Fallback: <phoneSubnet>.1 (e.g. 192.168.43.1 on Android SoftAP when gateway/DHCP omitted)
        if (localAddrs != null) {
            for (String local : localAddrs) {
                String dotOne = subnetDotOne(local);
                if (dotOne != null) addIfValidPeer(out, selfIps, dotOne);
            }
        }

        // User-configured home LAN IP (probed in addition to SoftAP candidates, never replacing them)
        addIfValidPeer(out, selfIps, overrideIp);

        return new ArrayList<>(out);
    }

    private static void addIfValidPeer(Set<String> out, Set<String> selfIps, String ip) {
        if (ip == null) return;
        String trimmed = ip.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("127.") || "0.0.0.0".equals(trimmed)) return;
        if (selfIps.contains(trimmed)) return;
        out.add(trimmed);
    }

    static boolean isPrivateIpv4(String ip) {
        if (ip == null) return false;
        String[] p = ip.trim().split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            if (a == 10) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static String subnetDotOne(String localIp) {
        if (!isPrivateIpv4(localIp)) return null;
        int lastDot = localIp.lastIndexOf('.');
        if (lastDot <= 0) return null;
        return localIp.substring(0, lastDot) + ".1";
    }

    private void notifyListeners() {
        Network n = getWifiNetwork();
        String ip = verifiedHeadUnitIp;
        for (Listener l : listeners) {
            try { l.onWifiChanged(n, ip); } catch (Exception ignored) {}
        }
    }
}
