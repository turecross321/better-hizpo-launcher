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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    private volatile ExecutorService writeExec;

    public synchronized void start() {
        if (acceptThread != null) return;
        stopped = false;
        writeExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "206MetaWrite");
            t.setDaemon(true);
            return t;
        });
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
        if (writeExec != null) {
            writeExec.shutdownNow();
            writeExec = null;
        }
    }

    public void publish(int type, byte[] payload) {
        if (payload == null) payload = new byte[0];
        final byte[] packet = frame(type, payload);
        final Iterator<Socket> it;
        synchronized (latestByType) {
            latestByType.put(type, packet);
            if (stopped || clients.isEmpty()) return;
            it = clients.iterator();
        }
        ExecutorService exec = writeExec;
        if (exec == null || exec.isShutdown()) return;
        try {
            exec.execute(() -> {
                if (stopped) return;
                while (it.hasNext()) {
                    Socket s = it.next();
                    if (!writePacket(s, packet)) {
                        clients.remove(s);
                        try { s.close(); } catch (IOException ignored) { }
                    }
                }
            });
        } catch (Exception ignored) { }
    }

    public void clearSessionState() {
        synchronized (latestByType) {
            latestByType.clear();
        }
    }

    private void acceptLoop() {
        Thread owner = Thread.currentThread();
        try (ServerSocket listener = new ServerSocket()) {
            synchronized (this) {
                if (stopped || acceptThread != owner) return;
                listener.setReuseAddress(true);
                listener.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
                server = listener;
            }
            Log.i(TAG, "Listening on 127.0.0.1:" + PORT);
            while (!stopped) {
                Socket client = listener.accept();
                boolean ready = false;
                try {
                    client.setTcpNoDelay(true);
                    // Subscribe and snapshot atomically. Live writes wait behind the
                    // replay on this socket, without blocking stop or cache updates.
                    synchronized (client) {
                        byte[][] replay;
                        synchronized (this) {
                            if (stopped || acceptThread != owner) return;
                            synchronized (latestByType) {
                                clients.add(client);
                                replay = latestByType.values().toArray(new byte[0][]);
                            }
                        }
                        for (byte[] pkt : replay) {
                            if (!writePacket(client, pkt)) throw new IOException("client closed during replay");
                        }
                    }
                    ready = true;
                } catch (IOException e) {
                    if (!stopped) Log.d(TAG, "Client disconnected: " + e.getMessage());
                } finally {
                    if (!ready) {
                        clients.remove(client);
                        try { client.close(); } catch (IOException ignored) { }
                    }
                }
            }
        } catch (IOException e) {
            if (!stopped) Log.w(TAG, "MetadataServer error: " + e.getMessage());
        } finally {
            synchronized (this) {
                if (acceptThread == owner) {
                    acceptThread = null;
                    server = null;
                }
            }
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
