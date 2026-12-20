package dev.hizpo.aa.transport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Framed Android Auto Protocol (AAP) message reader/writer over a Socket (TCP or future USB wrapper).
 */
public final class AaTransport {
    public static final int FLAG_FIRST = 1 << 0;
    public static final int FLAG_LAST = 1 << 1;
    public static final int FLAG_BULK = FLAG_FIRST | FLAG_LAST;
    public static final int FLAG_CONTROL = 1 << 2;
    public static final int FLAG_ENCRYPTED = 1 << 3;

    private static final int MAX_CHUNK = 16384;
    private static final int MAX_REASSEMBLY_BYTES = 4 * 1024 * 1024;

    public static final class Frame {
        public final int channel;
        public final int flags;
        public final byte[] payload;

        Frame(int channel, int flags, byte[] payload) {
            this.channel = channel;
            this.flags = flags;
            this.payload = payload;
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object txLock = new Object();
    private final byte[] hdr4 = new byte[4];
    private final byte[] len4 = new byte[4];
    private final byte[] txHdr4 = new byte[4];
    private volatile TlsChannel tls;

    @SuppressWarnings("unchecked")
    private final ByteArrayOutputStream[] reassembly = new ByteArrayOutputStream[16];

    public AaTransport(Socket socket) throws IOException {
        this.socket = socket;
        this.socket.setTcpNoDelay(true);
        this.socket.setKeepAlive(true);
        this.socket.setSoTimeout(10_000);
        this.socket.setReceiveBufferSize(256 * 1024);
        this.socket.setSendBufferSize(64 * 1024);
        this.in = new BufferedInputStream(socket.getInputStream(), 65536);
        this.out = new BufferedOutputStream(socket.getOutputStream(), 16384);
    }

    public void setReadTimeout(int timeoutMs) {
        try {
            socket.setSoTimeout(timeoutMs);
        } catch (IOException ignored) { }
    }

    public void setTls(TlsChannel tls) {
        this.tls = tls;
    }

    public Frame readMessage() throws Exception {
        while (true) {
            readFully(in, hdr4, 4);
            int ch = hdr4[0] & 0xff;
            int flags = hdr4[1] & 0xff;
            int frameLen = ((hdr4[2] & 0xff) << 8) | (hdr4[3] & 0xff);
            boolean first = (flags & FLAG_FIRST) != 0;
            boolean last = (flags & FLAG_LAST) != 0;
            if (first && !last) {
                readFully(in, len4, 4); // total_len
            }
            byte[] body = new byte[frameLen];
            if (frameLen > 0) readFully(in, body, frameLen);
            if ((flags & FLAG_ENCRYPTED) != 0 && tls != null) {
                body = tls.decrypt(body);
            }
            if (first && last) {
                return new Frame(ch, flags, body);
            }
            int slot = ch & 0x0f;
            if (first || reassembly[slot] == null) {
                reassembly[slot] = new ByteArrayOutputStream(frameLen * 2);
            }
            if (reassembly[slot].size() + body.length > MAX_REASSEMBLY_BYTES) {
                reassembly[slot] = null;
                throw new IOException("AAP reassembly exceeded " + MAX_REASSEMBLY_BYTES + " bytes on ch" + ch);
            }
            reassembly[slot].write(body);
            if (last) {
                byte[] full = reassembly[slot].toByteArray();
                reassembly[slot] = null;
                return new Frame(ch, flags, full);
            }
        }
    }

    public void sendMessage(int channel, int msgType, byte[] proto, boolean encrypted, boolean control) throws Exception {
        byte[] plain = new byte[2 + (proto == null ? 0 : proto.length)];
        plain[0] = (byte) ((msgType >>> 8) & 0xff);
        plain[1] = (byte) (msgType & 0xff);
        if (proto != null && proto.length > 0) {
            System.arraycopy(proto, 0, plain, 2, proto.length);
        }

        int flags = FLAG_FIRST | FLAG_LAST | (encrypted ? FLAG_ENCRYPTED : 0) | (control ? FLAG_CONTROL : 0);

        synchronized (txLock) {
            byte[] wire = (encrypted && tls != null) ? tls.encrypt(plain) : plain;
            if (wire.length <= MAX_CHUNK) {
                txHdr4[0] = (byte) channel;
                txHdr4[1] = (byte) flags;
                txHdr4[2] = (byte) ((wire.length >>> 8) & 0xff);
                txHdr4[3] = (byte) (wire.length & 0xff);
                out.write(txHdr4);
                out.write(wire);
            } else {
                int off = 0;
                while (off < wire.length) {
                    int n = Math.min(MAX_CHUNK, wire.length - off);
                    boolean first = off == 0;
                    boolean last = off + n == wire.length;
                    int f = (first ? FLAG_FIRST : 0) | (last ? FLAG_LAST : 0)
                            | (encrypted ? FLAG_ENCRYPTED : 0) | (control ? FLAG_CONTROL : 0);
                    if (first && !last) {
                        ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN);
                        bb.put((byte) channel);
                        bb.put((byte) f);
                        bb.putShort((short) n);
                        bb.putInt(wire.length);
                        out.write(bb.array());
                    } else {
                        byte[] hdr = {(byte) channel, (byte) f, (byte) ((n >>> 8) & 0xff), (byte) (n & 0xff)};
                        out.write(hdr);
                    }
                    out.write(wire, off, n);
                    off += n;
                }
            }
            out.flush();
        }
    }

    public void close() {
        try { socket.close(); } catch (IOException ignored) { }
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
