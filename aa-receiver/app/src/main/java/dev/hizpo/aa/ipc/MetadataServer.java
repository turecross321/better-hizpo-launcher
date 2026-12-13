package dev.hizpo.aa.ipc;

import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Localhost TCP metadata server on 127.0.0.1:1555 (wire-compatible with NavFeed.java).
 * Supports multiple concurrent clients and replays the latest cached state on connect.
 */
public final class MetadataServer {
    private static final String TAG = "206MetaServer";
    public static final int PORT = 1555;

    private final CopyOnWriteArrayList<Socket> clients = new CopyOnWriteArrayList<>();
    private final Map<Integer, byte[]> latestByType = new LinkedHashMap<>();
    private volatile boolean stopped;
    private ServerSocket server;
    private Thread acceptThread;

    public synchronized void start() {
        if (acceptThread != null) return;
        stopped = false;
        acceptThread = new Thread(this::acceptLoop, "206MetaServer");
        acceptThread.start();
    }

    public synchronized void stop() {
        stopped = true;
        if (server != null) {
            try { server.close(); } catch (IOException ignored) { }
            server = null;
        }
        for (Socket s : clients) {
            try { s.close(); } catch (IOException ignored) { }
        }
        clients.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    public void publish(int type, byte[] payload) {
        if (payload == null) payload = new byte[0];
        byte[] packet = frame(type, payload);
        synchronized (latestByType) {
            latestByType.put(type, packet);
        }
        Iterator<Socket> it = clients.iterator();
        while (it.hasNext()) {
            Socket s = it.next();
            if (!writePacket(s, packet)) {
                clients.remove(s);
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    public synchronized void clearSessionState() {
        synchronized (latestByType) {
            latestByType.clear();
        }
    }

    private void acceptLoop() {
        try {
            server = new ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"));
            Log.i(TAG, "Listening on 127.0.0.1:" + PORT);
            while (!stopped) {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                clients.add(client);
                synchronized (latestByType) {
                    for (byte[] pkt : latestByType.values()) {
                        if (!writePacket(client, pkt)) break;
                    }
                }
            }
        } catch (IOException e) {
            if (!stopped) Log.w(TAG, "MetadataServer error: " + e.getMessage());
        }
    }

    private static byte[] frame(int type, byte[] payload) {
        ByteBuffer bb = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(type);
        bb.putInt(payload.length);
        bb.put(payload);
        return bb.array();
    }

    private static boolean writePacket(Socket s, byte[] packet) {
        try {
            OutputStream os = s.getOutputStream();
            synchronized (s) {
                os.write(packet);
                os.flush();
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
