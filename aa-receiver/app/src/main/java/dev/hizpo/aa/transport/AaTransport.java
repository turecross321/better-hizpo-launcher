package dev.hizpo.aa.transport;

import android.os.Process;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Framed Android Auto Protocol (AAP) message reader/writer over a Socket (TCP or future USB wrapper).
 * Supports a dedicated async FIFO TX writer thread with burst-coalesced flushing so socket reads
 * (including audio PCM) are never head-of-line blocked by TCP TX stalls or TLS encryption.
 */
public final class AaTransport {
    public static final int FLAG_FIRST = 1 << 0;
    public static final int FLAG_LAST = 1 << 1;
    public static final int FLAG_BULK = FLAG_FIRST | FLAG_LAST;
    public static final int FLAG_CONTROL = 1 << 2;
    public static final int FLAG_ENCRYPTED = 1 << 3;

    private static final int MAX_CHUNK = 16384;
    private static final int MAX_REASSEMBLY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_REASSEMBLY_HINT = 256 * 1024;
    private static final int TX_QUEUE_CAPACITY = 512;
    private static final int TX_FLUSH_MAX_BATCH = 8;
    private static final int TX_FLUSH_MAX_BYTES = 8192;
    private static final byte[] EMPTY_BYTES = new byte[0];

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

    private static final class TxItem {
        final int channel;
        final int msgType;
        final byte[] proto;
        final boolean encrypted;
        final boolean control;
        final CountDownLatch flushLatch;

        TxItem(int channel, int msgType, byte[] proto, boolean encrypted, boolean control, CountDownLatch flushLatch) {
            this.channel = channel;
            this.msgType = msgType;
            this.proto = proto;
            this.encrypted = encrypted;
            this.control = control;
            this.flushLatch = flushLatch;
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object txLock = new Object();
    private final byte[] hdr4 = new byte[4];
    private final byte[] len4 = new byte[4];
    private final byte[] txHdr4 = new byte[4];
    private final byte[] txHdr8 = new byte[8];
    private byte[] rxBuf = new byte[MAX_CHUNK + 1024];
    private byte[] txPlainBuf = new byte[256];
    private volatile TlsChannel tls;
    private volatile boolean closed;
    private volatile Exception txError;

    private final ArrayBlockingQueue<TxItem> txQueue = new ArrayBlockingQueue<>(TX_QUEUE_CAPACITY);
    private final Object txThreadLock = new Object();
    private volatile boolean asyncTxEnabled;
    private Thread txThread;

    private final ByteArrayOutputStream[] reassembly = new ByteArrayOutputStream[16];

    public AaTransport(Socket socket) throws IOException {
        this.socket = socket;
        this.socket.setTcpNoDelay(true);
        this.socket.setKeepAlive(true);
        this.socket.setSoTimeout(10_000);
        this.socket.setReceiveBufferSize(256 * 1024);
        this.socket.setSendBufferSize(64 * 1024);
        try {
            // DSCP AF41 (0x88) maps to WMM AC_VI (Video/Interactive) on SoftAP; fallback to IPTOS_LOWDELAY.
            this.socket.setTrafficClass(0x88);
        } catch (Exception ignored) {
            try { this.socket.setTrafficClass(0x10); } catch (Exception ignored2) { }
        }
        try {
            this.socket.setPerformancePreferences(0, 2, 1);
        } catch (Exception ignored) { }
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

    /**
     * Activates the dedicated async FIFO TX writer thread (call after TLS handshake completes).
     * All subsequent {@link #sendMessage} calls enqueue without blocking the caller or RX loop.
     */
    public void startAsyncTx() {
        synchronized (txThreadLock) {
            if (closed || asyncTxEnabled) return;
            asyncTxEnabled = true;
            txThread = new Thread(this::txLoop, "206AaTx");
            txThread.start();
        }
    }

    public Frame readMessage() throws Exception {
        while (true) {
            readFully(in, hdr4, 4);
            int ch = hdr4[0] & 0xff;
            int flags = hdr4[1] & 0xff;
            int frameLen = ((hdr4[2] & 0xff) << 8) | (hdr4[3] & 0xff);
            boolean first = (flags & FLAG_FIRST) != 0;
            boolean last = (flags & FLAG_LAST) != 0;
            int totalLenHint = 0;
            if (first && !last) {
                readFully(in, len4, 4); // total_len
                totalLenHint = ((len4[0] & 0xff) << 24)
                        | ((len4[1] & 0xff) << 16)
                        | ((len4[2] & 0xff) << 8)
                        | (len4[3] & 0xff);
            }
            if (frameLen > rxBuf.length) {
                rxBuf = new byte[frameLen];
            }
            if (frameLen > 0) {
                readFully(in, rxBuf, frameLen);
            }
            TlsChannel t = tls;
            byte[] body;
            if ((flags & FLAG_ENCRYPTED) != 0 && t != null) {
                body = t.decrypt(rxBuf, 0, frameLen);
            } else {
                body = frameLen > 0 ? Arrays.copyOf(rxBuf, frameLen) : EMPTY_BYTES;
            }
            if (first && last) {
                return new Frame(ch, flags, body);
            }
            int slot = ch & 0x0f;
            if (first || reassembly[slot] == null) {
                int cap = Math.max(frameLen * 2,
                        Math.min(Math.max(0, totalLenHint), MAX_REASSEMBLY_HINT));
                reassembly[slot] = new ByteArrayOutputStream(cap);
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
        if (asyncTxEnabled) {
            enqueueAsync(channel, msgType, proto, encrypted, control, false, null);
            return;
        }
        synchronized (txLock) {
            writeMessageLocked(channel, msgType, proto, encrypted, control);
            out.flush();
        }
    }

    /**
     * Best-effort non-blocking send for high-rate droppable streams (e.g., touch moves, mic PCM).
     * Never blocks and never closes the session if the TX queue is temporarily full.
     */
    public boolean sendMessageDroppable(int channel, int msgType, byte[] proto, boolean encrypted, boolean control) {
        if (closed || txError != null) return false;
        if (asyncTxEnabled) {
            return txQueue.offer(new TxItem(channel, msgType, proto, encrypted, control, null));
        }
        try {
            sendMessage(channel, msgType, proto, encrypted, control);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Sends a message in FIFO order and waits up to {@code timeoutMs} for it to be flushed to the socket.
     * Useful for shutdown handshakes before closing the socket.
     */
    public void sendMessageAndFlush(int channel, int msgType, byte[] proto,
                                    boolean encrypted, boolean control, long timeoutMs) throws Exception {
        if (!asyncTxEnabled) {
            sendMessage(channel, msgType, proto, encrypted, control);
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        enqueueAsync(channel, msgType, proto, encrypted, control, false, latch);
        if (timeoutMs > 0L) {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    private void enqueueAsync(int channel, int msgType, byte[] proto,
                              boolean encrypted, boolean control, boolean droppable,
                              CountDownLatch latch) throws Exception {
        if (closed) throw new IOException("Transport closed");
        Exception err = txError;
        if (err != null) throw err;
        TxItem item = new TxItem(channel, msgType, proto, encrypted, control, latch);
        if (!txQueue.offer(item)) {
            if (droppable) return;
            IOException overflow = new IOException("AAP TX queue overflow (" + TX_QUEUE_CAPACITY + ")");
            txError = overflow;
            close();
            throw overflow;
        }
    }

    private void txLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) { }
        int batchCount = 0;
        int batchBytes = 0;
        try {
            while (!closed) {
                TxItem item = txQueue.take();
                if (closed) {
                    if (item.flushLatch != null) item.flushLatch.countDown();
                    break;
                }
                int written;
                synchronized (txLock) {
                    written = writeMessageLocked(item.channel, item.msgType, item.proto, item.encrypted, item.control);
                    batchCount++;
                    batchBytes += written;
                    if (item.flushLatch != null
                            || txQueue.isEmpty()
                            || batchCount >= TX_FLUSH_MAX_BATCH
                            || batchBytes >= TX_FLUSH_MAX_BYTES) {
                        out.flush();
                        batchCount = 0;
                        batchBytes = 0;
                    }
                }
                if (item.flushLatch != null) {
                    item.flushLatch.countDown();
                }
            }
        } catch (InterruptedException e) {
            // Expected on close()
        } catch (Exception e) {
            if (!closed) {
                txError = e;
                try { socket.close(); } catch (IOException ignored) { }
            }
        } finally {
            drainPendingLatches();
        }
    }

    private void drainPendingLatches() {
        TxItem leftover;
        while ((leftover = txQueue.poll()) != null) {
            if (leftover.flushLatch != null) {
                leftover.flushLatch.countDown();
            }
        }
    }

    private int writeMessageLocked(int channel, int msgType, byte[] proto, boolean encrypted, boolean control) throws Exception {
        int protoLen = proto == null ? 0 : proto.length;
        int plainLen = 2 + protoLen;
        if (plainLen > txPlainBuf.length) {
            txPlainBuf = new byte[plainLen];
        }
        txPlainBuf[0] = (byte) ((msgType >>> 8) & 0xff);
        txPlainBuf[1] = (byte) (msgType & 0xff);
        if (protoLen > 0) {
            System.arraycopy(proto, 0, txPlainBuf, 2, protoLen);
        }

        int flags = FLAG_FIRST | FLAG_LAST | (encrypted ? FLAG_ENCRYPTED : 0) | (control ? FLAG_CONTROL : 0);
        TlsChannel t = tls;
        byte[] wire;
        int wireLen;
        if (encrypted && t != null) {
            wire = t.encrypt(txPlainBuf, 0, plainLen);
            wireLen = wire.length;
        } else {
            wire = txPlainBuf;
            wireLen = plainLen;
        }

        if (wireLen <= MAX_CHUNK) {
            txHdr4[0] = (byte) channel;
            txHdr4[1] = (byte) flags;
            txHdr4[2] = (byte) ((wireLen >>> 8) & 0xff);
            txHdr4[3] = (byte) (wireLen & 0xff);
            out.write(txHdr4);
            out.write(wire, 0, wireLen);
            return 4 + wireLen;
        }

        int off = 0;
        int totalWritten = 0;
        while (off < wireLen) {
            int n = Math.min(MAX_CHUNK, wireLen - off);
            boolean first = off == 0;
            boolean last = off + n == wireLen;
            int f = (first ? FLAG_FIRST : 0) | (last ? FLAG_LAST : 0)
                    | (encrypted ? FLAG_ENCRYPTED : 0) | (control ? FLAG_CONTROL : 0);
            if (first && !last) {
                txHdr8[0] = (byte) channel;
                txHdr8[1] = (byte) f;
                txHdr8[2] = (byte) ((n >>> 8) & 0xff);
                txHdr8[3] = (byte) (n & 0xff);
                txHdr8[4] = (byte) ((wireLen >>> 24) & 0xff);
                txHdr8[5] = (byte) ((wireLen >>> 16) & 0xff);
                txHdr8[6] = (byte) ((wireLen >>> 8) & 0xff);
                txHdr8[7] = (byte) (wireLen & 0xff);
                out.write(txHdr8);
                totalWritten += 8;
            } else {
                txHdr4[0] = (byte) channel;
                txHdr4[1] = (byte) f;
                txHdr4[2] = (byte) ((n >>> 8) & 0xff);
                txHdr4[3] = (byte) (n & 0xff);
                out.write(txHdr4);
                totalWritten += 4;
            }
            out.write(wire, off, n);
            totalWritten += n;
            off += n;
        }
        return totalWritten;
    }

    public void close() {
        closed = true;
        Thread t;
        synchronized (txThreadLock) {
            t = txThread;
            txThread = null;
        }
        if (t != null) {
            t.interrupt();
        }
        drainPendingLatches();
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
