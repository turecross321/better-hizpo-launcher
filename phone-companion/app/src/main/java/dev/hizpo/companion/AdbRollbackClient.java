package dev.hizpo.companion;

import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal pure-Java ADB-over-TCP client for offline rollback on the Hizpo head unit
 * (whose {@code adbd} runs unauthenticated root on TCP port 5555).
 *
 * <p>Supports {@link #pushFile(File, String)} (ADB SYNC SEND) and {@link #shell(String)} so the
 * Phone Companion App can restore a cached {@code launcher} or {@code aa-receiver} APK directly
 * over the AA SoftAP Wi-Fi even with zero cell signal or Pi 5 offline.
 */
public final class AdbRollbackClient implements AutoCloseable {
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_VERSION = 0x01000000;
    private static final int MAX_DATA = 64 * 1024;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private int maxPayload = MAX_DATA;
    private int nextLocalId = 1;

    public AdbRollbackClient(Network wifiNet, String host, int port) throws IOException {
        this.socket = wifiNet != null ? wifiNet.getSocketFactory().createSocket() : new Socket();
        this.socket.setTcpNoDelay(true);
        this.socket.setSoTimeout(30000);
        this.socket.connect(new InetSocketAddress(host, port), 5000);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        connectHandshake();
    }

    private void connectHandshake() throws IOException {
        byte[] banner = "host::features=cmd,stat_v2\0".getBytes(StandardCharsets.UTF_8);
        sendPacket(A_CNXN, A_VERSION, MAX_DATA, banner);
        Packet resp = readPacket();
        if (resp.cmd != A_CNXN) {
            throw new IOException("Unexpected ADB handshake response: 0x" + Integer.toHexString(resp.cmd));
        }
        if (resp.arg1 > 0) {
            maxPayload = Math.min(resp.arg1, MAX_DATA);
        }
    }

    public String shell(String command) throws IOException {
        int localId = nextLocalId++;
        byte[] dest = ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8);
        sendPacket(A_OPEN, localId, 0, dest);

        int remoteId = -1;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (true) {
            Packet p = readPacket();
            if (p.cmd == A_OKAY && p.arg1 == localId) {
                remoteId = p.arg0;
            } else if (p.cmd == A_WRTE && p.arg1 == localId) {
                output.write(p.data);
                sendPacket(A_OKAY, localId, p.arg0, new byte[0]);
            } else if (p.cmd == A_CLSE && p.arg1 == localId) {
                if (remoteId != -1) sendPacket(A_CLSE, localId, remoteId, new byte[0]);
                break;
            }
        }
        return output.toString(StandardCharsets.UTF_8.name());
    }

    public void pushFile(File localFile, String remotePath) throws IOException {
        int localId = nextLocalId++;
        sendPacket(A_OPEN, localId, 0, "sync:\0".getBytes(StandardCharsets.UTF_8));
        Packet openResp = readPacket();
        if (openResp.cmd != A_OKAY) {
            throw new IOException("ADB sync open failed: 0x" + Integer.toHexString(openResp.cmd));
        }
        int remoteId = openResp.arg0;

        String sendSpec = remotePath + ",33188"; // 0644
        byte[] specBytes = sendSpec.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream syncBuf = new ByteArrayOutputStream();
        syncBuf.write("SEND".getBytes(StandardCharsets.US_ASCII));
        syncBuf.write(le32(specBytes.length));
        syncBuf.write(specBytes);
        writeSyncChunk(localId, remoteId, syncBuf.toByteArray());

        byte[] fileBuf = new byte[Math.min(32768, maxPayload - 8)];
        try (InputStream fis = new FileInputStream(localFile)) {
            int n;
            while ((n = fis.read(fileBuf)) > 0) {
                ByteArrayOutputStream chunk = new ByteArrayOutputStream(8 + n);
                chunk.write("DATA".getBytes(StandardCharsets.US_ASCII));
                chunk.write(le32(n));
                chunk.write(fileBuf, 0, n);
                writeSyncChunk(localId, remoteId, chunk.toByteArray());
            }
        }

        int mtime = (int) (localFile.lastModified() / 1000L);
        ByteArrayOutputStream done = new ByteArrayOutputStream(8);
        done.write("DONE".getBytes(StandardCharsets.US_ASCII));
        done.write(le32(mtime));
        writeSyncChunk(localId, remoteId, done.toByteArray());

        // Read SYNC OKAY/FAIL response
        while (true) {
            Packet p = readPacket();
            if (p.cmd == A_WRTE && p.arg1 == localId) {
                sendPacket(A_OKAY, localId, remoteId, new byte[0]);
                String tag = p.data.length >= 4 ? new String(p.data, 0, 4, StandardCharsets.US_ASCII) : "";
                if ("FAIL".equals(tag)) {
                    throw new IOException("ADB sync push failed: " + new String(p.data, StandardCharsets.UTF_8));
                }
                if ("OKAY".equals(tag)) break;
            } else if (p.cmd == A_CLSE && p.arg1 == localId) {
                break;
            }
        }
        sendPacket(A_CLSE, localId, remoteId, new byte[0]);
    }

    private void writeSyncChunk(int localId, int remoteId, byte[] bytes) throws IOException {
        int off = 0;
        while (off < bytes.length) {
            int len = Math.min(maxPayload, bytes.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(bytes, off, slice, 0, len);
            sendPacket(A_WRTE, localId, remoteId, slice);
            while (true) {
                Packet p = readPacket();
                if (p.cmd == A_OKAY && p.arg1 == localId) break;
                if (p.cmd == A_CLSE && p.arg1 == localId) throw new IOException("ADB sync stream closed");
            }
            off += len;
        }
    }

    private void sendPacket(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += (b & 0xff);
        ByteBuffer hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd);
        hdr.putInt(arg0);
        hdr.putInt(arg1);
        hdr.putInt(data.length);
        hdr.putInt(sum);
        hdr.putInt(cmd ^ 0xffffffff);
        out.write(hdr.array());
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private Packet readPacket() throws IOException {
        byte[] hdrBytes = new byte[24];
        in.readFully(hdrBytes);
        ByteBuffer hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = hdr.getInt();
        int arg0 = hdr.getInt();
        int arg1 = hdr.getInt();
        int len = hdr.getInt();
        hdr.getInt(); // checksum
        hdr.getInt(); // magic
        byte[] data = new byte[Math.max(0, len)];
        if (len > 0) in.readFully(data);
        return new Packet(cmd, arg0, arg1, data);
    }

    private static byte[] le32(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }

    @Override
    public void close() {
        try { socket.close(); } catch (Exception ignored) {}
    }

    private static final class Packet {
        final int cmd, arg0, arg1;
        final byte[] data;
        Packet(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }
}
