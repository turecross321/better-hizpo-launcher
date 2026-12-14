package dev.hizpo.aa.transport;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.KeyStore;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import dev.hizpo.aa.R;

/**
 * TLS 1.2 SSLEngine wrapper for Android Auto Protocol (HU acts as TLS client).
 */
public final class TlsChannel {
    private static final Object CTX_LOCK = new Object();
    private static volatile SSLContext cachedContext;

    private final SSLEngine engine;
    private ByteBuffer peerNetData;
    private ByteBuffer myAppData;
    private ByteBuffer myNetData;

    private static SSLContext getOrCreateContext(Context context) throws Exception {
        SSLContext ctx = cachedContext;
        if (ctx != null) return ctx;
        synchronized (CTX_LOCK) {
            ctx = cachedContext;
            if (ctx != null) return ctx;
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream is = context.getResources().openRawResource(R.raw.aa_hu)) {
                ks.load(is, "aa1234".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "aa1234".toCharArray());

            TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
                @Override public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
                @Override public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
                @Override public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            }};

            ctx = SSLContext.getInstance("TLSv1.2");
            ctx.init(kmf.getKeyManagers(), trustAll, null);
            cachedContext = ctx;
            return ctx;
        }
    }

    public TlsChannel(Context context) throws Exception {
        this(getOrCreateContext(context).createSSLEngine());
    }

    TlsChannel(SSLEngine engine) throws Exception {
        this.engine = engine;
        this.engine.setUseClientMode(true);
        this.engine.beginHandshake();

        int netSize = engine.getSession().getPacketBufferSize();
        int appSize = engine.getSession().getApplicationBufferSize();
        this.peerNetData = ByteBuffer.allocate(netSize * 2);
        this.myAppData = ByteBuffer.allocate(appSize * 2);
        this.myNetData = ByteBuffer.allocate(netSize + 4096);
    }

    public synchronized boolean isHandshakeFinished() {
        SSLEngineResult.HandshakeStatus st = engine.getHandshakeStatus();
        return st == SSLEngineResult.HandshakeStatus.FINISHED
                || st == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    }

    /**
     * Feeds incoming TLS handshake bytes from AAP 0x0003 and returns any handshake bytes to send back.
     */
    public synchronized byte[] stepHandshake(byte[] incoming) throws Exception {
        if (incoming != null && incoming.length > 0) {
            if (peerNetData.remaining() < incoming.length) {
                ByteBuffer grown = ByteBuffer.allocate(peerNetData.position() + incoming.length + 16384);
                peerNetData.flip();
                grown.put(peerNetData);
                peerNetData = grown;
            }
            peerNetData.put(incoming);
        }

        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteBuffer emptyApp = ByteBuffer.allocate(0);

        boolean progress = true;
        while (progress) {
            progress = false;
            SSLEngineResult.HandshakeStatus st = engine.getHandshakeStatus();
            switch (st) {
                case NEED_UNWRAP: {
                    peerNetData.flip();
                    myAppData.clear();
                    SSLEngineResult res = engine.unwrap(peerNetData, myAppData);
                    peerNetData.compact();
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        myAppData = ByteBuffer.allocate(myAppData.capacity() * 2);
                        progress = true;
                    } else if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new EOFException("TLS closed during handshake unwrap");
                    } else if (res.getStatus() == SSLEngineResult.Status.OK) {
                        progress = true;
                    }
                    break;
                }
                case NEED_WRAP: {
                    myNetData.clear();
                    SSLEngineResult res = engine.wrap(emptyApp, myNetData);
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        myNetData = ByteBuffer.allocate(myNetData.capacity() * 2);
                        progress = true;
                    } else if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new EOFException("TLS closed during handshake wrap");
                    } else if (res.getStatus() == SSLEngineResult.Status.OK) {
                        myNetData.flip();
                        byte[] b = new byte[myNetData.remaining()];
                        myNetData.get(b);
                        outBytes.write(b);
                        progress = true;
                    }
                    break;
                }
                case NEED_TASK: {
                    Runnable task;
                    while ((task = engine.getDelegatedTask()) != null) {
                        task.run();
                    }
                    progress = true;
                    break;
                }
                default:
                    break;
            }
        }
        return outBytes.toByteArray();
    }

    public synchronized byte[] encrypt(byte[] plain) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(plain);
        ByteArrayOutputStream out = null;
        while (src.hasRemaining()) {
            myNetData.clear();
            SSLEngineResult res = engine.wrap(src, myNetData);
            if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                myNetData = ByteBuffer.allocate(myNetData.capacity() * 2);
                continue;
            }
            if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                throw new EOFException("TLS closed during encrypt");
            }
            if (res.bytesConsumed() == 0 && res.bytesProduced() == 0) {
                throw new javax.net.ssl.SSLException("TLS wrap stalled: " + res.getHandshakeStatus());
            }
            myNetData.flip();
            byte[] chunk = new byte[myNetData.remaining()];
            myNetData.get(chunk);
            if (out == null && !src.hasRemaining()) {
                return chunk;
            }
            if (out == null) {
                out = new ByteArrayOutputStream(plain.length + 128);
            }
            out.write(chunk);
        }
        return out != null ? out.toByteArray() : new byte[0];
    }

    public synchronized byte[] decrypt(byte[] cipher) throws Exception {
        if (peerNetData.remaining() < cipher.length) {
            ByteBuffer grown = ByteBuffer.allocate(peerNetData.position() + cipher.length + 16384);
            peerNetData.flip();
            grown.put(peerNetData);
            peerNetData = grown;
        }
        peerNetData.put(cipher);
        ByteArrayOutputStream out = new ByteArrayOutputStream(cipher.length);
        while (true) {
            peerNetData.flip();
            myAppData.clear();
            SSLEngineResult res = engine.unwrap(peerNetData, myAppData);
            peerNetData.compact();
            if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                myAppData = ByteBuffer.allocate(myAppData.capacity() * 2);
                continue;
            }
            if (myAppData.position() > 0) {
                myAppData.flip();
                byte[] chunk = new byte[myAppData.remaining()];
                myAppData.get(chunk);
                out.write(chunk);
            }
            if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                if (out.size() > 0) break;
                throw new EOFException("TLS closed by peer");
            }
            if (res.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW || peerNetData.position() == 0) {
                break;
            }
            if (res.bytesConsumed() == 0 && res.bytesProduced() == 0) {
                throw new javax.net.ssl.SSLException("TLS unwrap stalled: " + res.getHandshakeStatus());
            }
        }
        return out.toByteArray();
    }
}
