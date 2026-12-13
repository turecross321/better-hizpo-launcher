package dev.hizpo.aa.transport;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.KeyStore;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

public class TlsChannelTest {
    @Test
    public void clientServerEncryptDecryptMultiple() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("aa_hu.p12")) {
            // fallback to file path
        } catch (Exception ignored) { }
        try (InputStream is = new java.io.FileInputStream("src/main/res/raw/aa_hu.p12")) {
            ks.load(is, "aa1234".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "aa1234".toCharArray());
        TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
            @Override public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
            @Override public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
        }};
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(kmf.getKeyManagers(), trustAll, null);

        SSLEngine client = ctx.createSSLEngine();
        client.setUseClientMode(true);
        client.beginHandshake();

        SSLEngine server = ctx.createSSLEngine();
        server.setUseClientMode(false);
        server.setNeedClientAuth(true);
        server.beginHandshake();

        byte[] c2s = step(client, new byte[0]);
        while (!isDone(client) || !isDone(server)) {
            byte[] s2c = step(server, c2s);
            c2s = step(client, s2c);
        }
        assertTrue(isDone(client) && isDone(server));

        for (int len : new int[]{284, 6, 4, 4, 4, 4, 4, 4, 4, 4}) {
            byte[] plain = new byte[len];
            for (int i = 0; i < len; i++) plain[i] = (byte) (i + len);
            byte[] enc = wrap(client, plain);
            byte[] dec = unwrap(server, enc);
            assertArrayEquals(plain, dec);
        }
    }

    private static boolean isDone(SSLEngine e) {
        return e.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED
                || e.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    }

    private static byte[] step(SSLEngine e, byte[] in) throws Exception {
        ByteBuffer netIn = ByteBuffer.wrap(in);
        ByteBuffer app = ByteBuffer.allocate(32768);
        ByteBuffer netOut = ByteBuffer.allocate(32768);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < 20; i++) {
            SSLEngineResult.HandshakeStatus st = e.getHandshakeStatus();
            if (st == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) {
                if (!netIn.hasRemaining()) break;
                e.unwrap(netIn, app);
            } else if (st == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                netOut.clear();
                e.wrap(ByteBuffer.allocate(0), netOut);
                netOut.flip();
                byte[] b = new byte[netOut.remaining()];
                netOut.get(b);
                out.write(b);
            } else if (st == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                Runnable r;
                while ((r = e.getDelegatedTask()) != null) r.run();
            } else {
                break;
            }
        }
        return out.toByteArray();
    }

    private static byte[] wrap(SSLEngine e, byte[] plain) throws Exception {
        ByteBuffer dst = ByteBuffer.allocate(32768);
        e.wrap(ByteBuffer.wrap(plain), dst);
        dst.flip();
        byte[] b = new byte[dst.remaining()];
        dst.get(b);
        return b;
    }

    private static byte[] unwrap(SSLEngine e, byte[] enc) throws Exception {
        ByteBuffer dst = ByteBuffer.allocate(32768);
        e.unwrap(ByteBuffer.wrap(enc), dst);
        dst.flip();
        byte[] b = new byte[dst.remaining()];
        dst.get(b);
        return b;
    }
}
