package dev.hizpo.companion;

import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Reverse TCP tunnel client that connects over Tailscale/4G to the Pi 5 Car Bridge Daemon
 * ({@code /ws/adb-tunnel}) and forwards multiplexed TCP streams to the head unit's root
 * {@code adbd} on {@code <headUnitIp>:5555} over the local Wi-Fi network.
 */
public final class AdbTunnelClient {
    private static final String TAG = "206AdbTunnel";
    private static final int ADB_PORT = 5555;

    public interface StatusListener {
        void onTunnelStatus(boolean connected, String detail);
    }

    private final Prefs prefs;
    private final WifiTracker wifiTracker;
    private final StatusListener statusListener;
    private final Gson gson = new Gson();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private final OkHttpClient client = new OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build();

    private final ConcurrentHashMap<Integer, Socket> sockets = new ConcurrentHashMap<>();
    private volatile WebSocket ws;
    private volatile boolean running;
    private volatile boolean connected;
    private int reconnectDelayMs = 2000;

    private final Runnable reconnectTask = this::connectNow;

    public AdbTunnelClient(Prefs prefs, WifiTracker wifiTracker, StatusListener statusListener) {
        this.prefs = prefs;
        this.wifiTracker = wifiTracker;
        this.statusListener = statusListener;
    }

    public void start() {
        if (running) return;
        running = true;
        reconnectDelayMs = 2000;
        connectNow();
    }

    public void stop() {
        running = false;
        main.removeCallbacks(reconnectTask);
        closeAllSockets();
        WebSocket current = ws;
        ws = null;
        if (current != null) {
            try { current.close(1000, "stopped"); } catch (Exception ignored) {}
        }
        setConnected(false, "Stopped");
    }

    public boolean isConnected() {
        return connected;
    }

    public void sendHello() {
        WebSocket current = ws;
        if (current == null || !connected) return;
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "hello");
        String huIp = wifiTracker.resolveHeadUnitIp(prefs);
        if (huIp != null) obj.addProperty("headUnitIp", huIp);
        obj.addProperty("phoneName", Build.MANUFACTURER + " " + Build.MODEL);
        current.send(gson.toJson(obj));
    }

    private void connectNow() {
        if (!running) return;
        String token = prefs.getToken();
        if (token.isEmpty()) {
            setConnected(false, "Set bridge token");
            scheduleReconnect();
            return;
        }
        String wsUrl = prefs.getBridgeUrl()
                .replaceFirst("^https://", "wss://")
                .replaceFirst("^http://", "ws://")
                + "/ws/adb-tunnel";

        Request req = prefs.applyAuthHeaders(new Request.Builder().url(wsUrl)).build();

        setConnected(false, "Connecting to Pi 5…");
        ws = client.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                reconnectDelayMs = 2000;
                setConnected(true, "Tunnel live");
                sendHello();
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                handleControl(text);
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                handleBinary(bytes.toByteArray());
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                closeAllSockets();
                setConnected(false, "Closed (" + code + ")");
                scheduleReconnect();
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                closeAllSockets();
                String msg = t != null ? t.getMessage() : "Connection failed";
                Log.w(TAG, "Tunnel failure: " + msg);
                setConnected(false, msg != null ? msg : "Disconnected");
                scheduleReconnect();
            }
        });
    }

    private void handleControl(String text) {
        try {
            JsonObject msg = gson.fromJson(text, JsonObject.class);
            if (msg == null || !msg.has("type")) return;
            String type = msg.get("type").getAsString();
            if ("open".equals(type)) {
                int id = msg.get("id").getAsInt();
                ioPool.execute(() -> openHeadUnitSocket(id));
            } else if ("close".equals(type)) {
                int id = msg.get("id").getAsInt();
                closeSocket(id, false);
            } else if ("ping".equals(type)) {
                JsonObject pong = new JsonObject();
                pong.addProperty("type", "pong");
                if (msg.has("ts")) pong.addProperty("ts", msg.get("ts").getAsLong());
                WebSocket current = ws;
                if (current != null) current.send(gson.toJson(pong));
            }
        } catch (Exception e) {
            Log.w(TAG, "Bad control message: " + e.getMessage());
        }
    }

    private void handleBinary(byte[] data) {
        if (data.length < 4) return;
        int id = ByteBuffer.wrap(data, 0, 4).getInt();
        Socket sock = sockets.get(id);
        if (sock == null || sock.isClosed()) return;
        try {
            OutputStream out = sock.getOutputStream();
            out.write(data, 4, data.length - 4);
            out.flush();
        } catch (IOException e) {
            closeSocket(id, true);
        }
    }

    private void openHeadUnitSocket(int id) {
        String huIp = wifiTracker.resolveHeadUnitIp(prefs);
        if (huIp == null || huIp.isEmpty()) {
            Log.w(TAG, "No head unit IP for stream " + id);
            sendClose(id, "no_head_unit_ip");
            return;
        }
        Socket sock = null;
        try {
            Network wifiNet = wifiTracker.getWifiNetwork();
            sock = wifiNet != null ? wifiNet.getSocketFactory().createSocket() : new Socket();
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress(huIp, ADB_PORT), 5000);
            sockets.put(id, sock);

            JsonObject opened = new JsonObject();
            opened.addProperty("type", "opened");
            opened.addProperty("id", id);
            WebSocket current = ws;
            if (current != null) current.send(gson.toJson(opened));

            InputStream in = sock.getInputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                WebSocket cur = ws;
                if (cur == null || !connected) break;
                byte[] frame = new byte[4 + n];
                ByteBuffer.wrap(frame, 0, 4).putInt(id);
                System.arraycopy(buf, 0, frame, 4, n);
                if (!cur.send(ByteString.of(frame))) break;
            }
        } catch (Exception e) {
            Log.w(TAG, "Stream " + id + " error: " + e.getMessage());
        } finally {
            closeSocket(id, true);
        }
    }

    private void closeSocket(int id, boolean notifyRemote) {
        Socket sock = sockets.remove(id);
        if (sock != null) {
            try { sock.close(); } catch (Exception ignored) {}
        }
        if (notifyRemote) sendClose(id, null);
    }

    private void sendClose(int id, String reason) {
        WebSocket current = ws;
        if (current == null || !connected) return;
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "close");
        obj.addProperty("id", id);
        if (reason != null) obj.addProperty("reason", reason);
        current.send(gson.toJson(obj));
    }

    private void closeAllSockets() {
        for (Socket s : sockets.values()) {
            try { s.close(); } catch (Exception ignored) {}
        }
        sockets.clear();
    }

    private void scheduleReconnect() {
        if (!running) return;
        main.removeCallbacks(reconnectTask);
        main.postDelayed(reconnectTask, reconnectDelayMs);
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, 15000);
    }

    private void setConnected(boolean value, String detail) {
        connected = value;
        if (statusListener != null) {
            main.post(() -> statusListener.onTunnelStatus(value, detail));
        }
    }
}
