package dev.hizpo.aa.zbt;

import android.os.SystemClock;
import android.util.Log;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import dev.hizpo.aa.ProtoWire;

/**
 * TCP client for gocsdk_8800's Bluetooth / AA RFCOMM bridge on 127.0.0.1:3152.
 */
public final class ZbtClient {
    private static final String TAG = "206ZbtClient";
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 3152;
    private static final int MAGIC = 0x0000FFFF;
    private static final int VERSION = 0x00000101;

    static final int MSG_INIT_REQ = 0x0101;
    static final int MSG_INIT_INFO = 0x0102;
    static final int MSG_LINK_INFO_REQ = 0x0103;
    static final int MSG_LINK_INFO = 0x0104;
    static final int MSG_RFCOMM_DATA = 0x0105;
    static final int MSG_DISCONNECT_CMD = 0x0106;
    static final int MSG_LINK_INFO2 = 0x010c;
    static final int MSG_HFP_LINK_INFO = 0x0115;
    static final int MSG_LOCAL_BT_INFO = 0x011d;
    static final int MSG_PHONE_LINK_STATE = 0x011f;
    static final int MSG_A2DP_STATE = 0x0140;

    public interface Listener {
        default void onZbtConnected() {}
        default void onZbtDisconnected() {}
        default void onHfpLinkChanged() {}
        void onBtLinkChanged(boolean aaConnected, String localMac, String localName, String phoneMac, String phoneName);
        void onRfcommData(byte[] data);
    }

    private final Listener listener;
    private final int port;
    private volatile boolean stopped;
    private volatile boolean enabled;
    private volatile boolean reconnectImmediate;
    private volatile Socket activeSocket;
    private volatile OutputStream activeOut;
    private volatile boolean lastAaConnected;
    private volatile long lastRxElapsedMs;
    private volatile long lastLinkInfoElapsedMs;
    private volatile long pendingProbeSinceMs;
    private final Object txLock = new Object();
    private volatile Thread thread;

    private volatile String localMac = "00:88:00:A4:0E:10";
    private volatile String localName = "BC8-Android";

    public ZbtClient(Listener listener) {
        this(listener, PORT);
    }

    ZbtClient(Listener listener, int port) {
        this.listener = listener;
        this.port = port;
    }

    public synchronized void start(boolean enableAa) {
        this.enabled = enableAa;
        if (thread != null) return;
        stopped = false;
        thread = new Thread(this::runLoop, "206ZbtClient");
        thread.start();
    }

    public void setEnabled(boolean enableAa) {
        this.enabled = enableAa;
        if (activeOut != null) {
            sendInit(enableAa);
        }
    }

    public void rearm(boolean enableAa) {
        this.enabled = enableAa;
        if (activeOut != null) {
            sendInit(enableAa);
            requestLinkInfo();
        } else {
            forceReconnect();
        }
    }

    public void forceReconnect() {
        if (stopped) return;
        reconnectImmediate = true;
        Socket s = activeSocket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    public boolean isConnected() {
        return activeOut != null;
    }

    public boolean isResponsive(long maxIdleMs) {
        if (activeOut == null) return false;
        long pendingSince = pendingProbeSinceMs;
        if (pendingSince == 0L) return true;
        return (elapsedMs() - pendingSince) <= maxIdleMs;
    }

    public boolean hasAnyRxSince(long sinceElapsedMs) {
        return activeOut != null && lastRxElapsedMs >= sinceElapsedMs;
    }

    public boolean hasLinkInfoSince(long sinceElapsedMs) {
        return activeOut != null && lastLinkInfoElapsedMs >= sinceElapsedMs;
    }

    public synchronized void stop() {
        stopped = true;
        Socket s = activeSocket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    public void sendRfcomm(byte[] data) {
        sendFrame(MSG_RFCOMM_DATA, data);
    }

    public void setPhoneLinkState(boolean linked) {
        byte[] p = new ProtoWire.Writer(16)
                .varintField(1, MSG_PHONE_LINK_STATE)
                .varintField(2, linked ? 1 : 0)
                .varintField(3, 1) // Android Auto
                .toByteArray();
        sendFrame(MSG_PHONE_LINK_STATE, p);
    }

    public void setA2dpEnabled(boolean enable) {
        byte[] p = new ProtoWire.Writer(16)
                .varintField(1, MSG_A2DP_STATE)
                .varintField(2, enable ? 1 : 0)
                .toByteArray();
        sendFrame(MSG_A2DP_STATE, p);
    }

    public void disconnectBt() {
        sendFrame(MSG_DISCONNECT_CMD, new byte[0]);
    }

    public void requestLinkInfo() {
        markProbeSent();
        byte[] p = new ProtoWire.Writer(8).varintField(1, MSG_LINK_INFO_REQ).toByteArray();
        sendFrame(MSG_LINK_INFO_REQ, p);
    }

    public String getLocalName() {
        return localName;
    }

    public String getLocalMac() {
        return localMac;
    }

    private void markProbeSent() {
        if (activeOut != null && pendingProbeSinceMs == 0L) {
            pendingProbeSinceMs = elapsedMs();
        }
    }

    private void sendInit(boolean enableAa) {
        markProbeSent();
        byte[] p = new ProtoWire.Writer(16)
                .varintField(1, MSG_INIT_REQ)
                .varintField(2, enableAa ? 2 : 0) // 2 = Android Auto bitmask
                .toByteArray();
        sendFrame(MSG_INIT_REQ, p);
    }

    private void sendFrame(int msgId, byte[] payload) {
        if (payload == null) payload = new byte[0];
        ByteBuffer hdr = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        hdr.putInt(MAGIC);
        hdr.putInt(VERSION);
        hdr.putInt(msgId);
        hdr.putInt(payload.length);
        synchronized (txLock) {
            OutputStream out = activeOut;
            if (out == null) return;
            try {
                out.write(hdr.array());
                if (payload.length > 0) out.write(payload);
                out.flush();
            } catch (IOException e) {
                Log.w(TAG, "sendFrame 0x" + Integer.toHexString(msgId) + " failed: " + e);
                if (!stopped) reconnectImmediate = true;
                Socket s = activeSocket;
                if (s != null) {
                    try { s.close(); } catch (IOException ignored) { }
                }
            }
        }
    }

    private void runLoop() {
        long backoffMs = 500L;
        byte[] hdrBytes = new byte[16];
        ByteBuffer hdrBuf = ByteBuffer.wrap(hdrBytes).order(ByteOrder.BIG_ENDIAN);
        while (!stopped) {
            Socket sock = null;
            try {
                sock = new Socket();
                activeSocket = sock;
                if (stopped) break;
                sock.setTcpNoDelay(true);
                sock.setKeepAlive(true);
                sock.connect(new InetSocketAddress(HOST, port), 3000);
                synchronized (txLock) {
                    activeOut = sock.getOutputStream();
                }
                reconnectImmediate = false;
                pendingProbeSinceMs = 0L;
                // A TCP connect alone is not a reply to the wake watchdog.
                lastRxElapsedMs = 0L;
                lastLinkInfoElapsedMs = 0L;
                backoffMs = 500L;
                sendInit(enabled);
                if (listener != null) listener.onZbtConnected();

                InputStream in = sock.getInputStream();
                while (!stopped) {
                    readFully(in, hdrBytes, 16);
                    hdrBuf.clear();
                    int magic = hdrBuf.getInt();
                    hdrBuf.getInt(); // version
                    int msgId = hdrBuf.getInt();
                    int len = hdrBuf.getInt();
                    if (magic != MAGIC || len < 0 || len > 1024 * 1024) break;
                    byte[] payload = new byte[len];
                    if (len > 0) readFully(in, payload, len);
                    lastRxElapsedMs = elapsedMs();
                    pendingProbeSinceMs = 0L;
                    handleFrame(msgId, payload);
                }
            } catch (IOException | RuntimeException e) {
                if (!stopped) Log.w(TAG, "ZBT loop error: " + e.getMessage());
            } finally {
                boolean wasConnected = activeOut != null;
                // Unblock a pending writer before waiting for its lock.
                if (sock != null) {
                    try { sock.close(); } catch (IOException ignored) { }
                }
                synchronized (txLock) {
                    activeOut = null;
                }
                activeSocket = null;
                pendingProbeSinceMs = 0L;
                boolean hadAa = lastAaConnected;
                lastAaConnected = false;
                if ((wasConnected || hadAa) && listener != null && !stopped) {
                    listener.onZbtDisconnected();
                }
            }
            if (stopped) break;
            if (reconnectImmediate) {
                reconnectImmediate = false;
                backoffMs = 500L;
                continue;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                if (stopped) break;
                if (reconnectImmediate) {
                    reconnectImmediate = false;
                    backoffMs = 500L;
                    continue;
                }
            }
            backoffMs = Math.min(backoffMs * 2L, 5000L);
        }
    }

    private void handleFrame(int msgId, byte[] payload) {
        if (msgId == MSG_RFCOMM_DATA) {
            if (listener != null) listener.onRfcommData(payload);
            return;
        }
        if (msgId == MSG_INIT_INFO) {
            ProtoWire.Reader r = new ProtoWire.Reader(payload);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                int f = tag >>> 3, w = tag & 7;
                if (f == 3 && w == ProtoWire.WIRE_LEN) localName = r.readString();
                else if (f == 4 && w == ProtoWire.WIRE_LEN) localMac = formatMac(r.readString());
                else if (!r.skip(w)) break;
            }
            if (enabled) requestLinkInfo();
            return;
        }
        if (msgId == MSG_HFP_LINK_INFO) {
            if (listener != null) listener.onHfpLinkChanged();
            if (enabled) requestLinkInfo();
            return;
        }
        if (msgId == MSG_LOCAL_BT_INFO) {
            ProtoWire.Reader r = new ProtoWire.Reader(payload);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                int f = tag >>> 3, w = tag & 7;
                if (f == 2 && w == ProtoWire.WIRE_LEN) localName = r.readString();
                else if (f == 3 && w == ProtoWire.WIRE_LEN) localMac = formatMac(r.readString());
                else if (!r.skip(w)) break;
            }
            return;
        }
        if (msgId == MSG_LINK_INFO || msgId == MSG_LINK_INFO2) {
            int phoneType = -1, isConnect = 0;
            String mac = localMac, name = localName, phoneMac = "", phoneName = "";
            ProtoWire.Reader r = new ProtoWire.Reader(payload);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                int f = tag >>> 3, w = tag & 7;
                if (f == 2 && w == ProtoWire.WIRE_VARINT) phoneType = (int) r.readVarint();
                else if (f == 3 && w == ProtoWire.WIRE_VARINT) isConnect = (int) r.readVarint();
                else if (f == 5 && w == ProtoWire.WIRE_LEN) mac = formatMac(r.readString());
                else if (f == 6 && w == ProtoWire.WIRE_LEN) name = r.readString();
                else if (f == 7 && w == ProtoWire.WIRE_LEN) phoneMac = formatMac(r.readString());
                else if (f == 8 && w == ProtoWire.WIRE_LEN) phoneName = r.readString();
                else if (!r.skip(w)) break;
            }
            boolean aaUp = (phoneType == 1 && isConnect == 1);
            lastAaConnected = aaUp;
            lastLinkInfoElapsedMs = elapsedMs();
            Log.i(TAG, "BT link msg=0x" + Integer.toHexString(msgId) + " type=" + phoneType + " conn=" + isConnect + " phone=" + phoneName);
            if (listener != null) listener.onBtLinkChanged(aaUp, mac, name, phoneMac, phoneName);
        }
    }

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }

    private static String formatMac(String raw) {
        if (raw == null || raw.contains(":") || raw.length() != 12) return raw == null ? "" : raw;
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(Character.toUpperCase(raw.charAt(i)));
            sb.append(Character.toUpperCase(raw.charAt(i + 1)));
        }
        return sb.toString();
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }
}
