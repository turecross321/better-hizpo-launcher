package dev.hizpo.aa.transport;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AaTransportTest {

    @Test(timeout = 10000)
    public void asyncTxPreservesFifoOrderAndReassemblesFragmentedFrames() throws Exception {
        try (ServerSocket srv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Socket clientSock = new Socket("127.0.0.1", srv.getLocalPort());
            Socket serverSock = srv.accept();
            AaTransport tx = new AaTransport(clientSock);
            AaTransport rx = new AaTransport(serverSock);
            try {
                tx.startAsyncTx();

                // Burst of small messages (coalesced into BufferedOutputStream) + large multi-fragment frame
                for (int i = 0; i < 20; i++) {
                    tx.sendMessage(4, 0x8004, new byte[]{(byte) i, (byte) (i + 1)}, false, false);
                }
                byte[] large = new byte[40_000];
                for (int i = 0; i < large.length; i++) large[i] = (byte) ((i * 31) & 0xff);
                tx.sendMessageAndFlush(2, 0x0000, large, false, false, 2000L);

                for (int i = 0; i < 20; i++) {
                    AaTransport.Frame f = rx.readMessage();
                    assertEquals(4, f.channel);
                    assertEquals(4, f.payload.length);
                    assertEquals(0x8004, ((f.payload[0] & 0xff) << 8) | (f.payload[1] & 0xff));
                    assertEquals((byte) i, f.payload[2]);
                    assertEquals((byte) (i + 1), f.payload[3]);
                }

                AaTransport.Frame bigFrame = rx.readMessage();
                assertEquals(2, bigFrame.channel);
                assertEquals(2 + large.length, bigFrame.payload.length);
                assertEquals(0x0000, ((bigFrame.payload[0] & 0xff) << 8) | (bigFrame.payload[1] & 0xff));
                assertArrayEquals(large, Arrays.copyOfRange(bigFrame.payload, 2, bigFrame.payload.length));
            } finally {
                tx.close();
                rx.close();
            }
        }
    }

    @Test(timeout = 10000)
    public void concurrentTlsEncryptAndDecryptFullDuplex() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = new FileInputStream("src/main/res/raw/aa_hu.p12")) {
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
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(kmf.getKeyManagers(), trustAll, null);

        TlsChannel client = new TlsChannel(ctx.createSSLEngine());
        SSLEngine server = ctx.createSSLEngine();
        server.setUseClientMode(false);
        server.setNeedClientAuth(true);
        server.beginHandshake();

        byte[] c2s = client.stepHandshake(new byte[0]);
        for (int i = 0; i < 10 && (!client.isHandshakeFinished() || !isDone(server)); i++) {
            byte[] s2c = step(server, c2s);
            c2s = client.stepHandshake(s2c);
        }
        assertTrue(client.isHandshakeFinished() && isDone(server));

        // Pre-encrypt 100 server->client packets so RX and TX threads hammer client.decrypt and client.encrypt simultaneously
        final int count = 100;
        byte[][] serverPlain = new byte[count][];
        byte[][] serverCipher = new byte[count][];
        for (int i = 0; i < count; i++) {
            serverPlain[i] = new byte[4096];
            Arrays.fill(serverPlain[i], (byte) (i & 0xff));
            serverCipher[i] = wrap(server, serverPlain[i]);
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<byte[][]> txFuture = pool.submit(() -> {
                start.await(2, TimeUnit.SECONDS);
                byte[][] out = new byte[count][];
                for (int i = 0; i < count; i++) {
                    byte[] p = new byte[12];
                    p[0] = (byte) i;
                    p[11] = (byte) (i ^ 0x5a);
                    out[i] = client.encrypt(p, 0, p.length);
                }
                return out;
            });
            Future<Void> rxFuture = pool.submit(() -> {
                start.await(2, TimeUnit.SECONDS);
                for (int i = 0; i < count; i++) {
                    byte[] dec = client.decrypt(serverCipher[i], 0, serverCipher[i].length);
                    assertArrayEquals(serverPlain[i], dec);
                }
                return null;
            });

            start.countDown();
            rxFuture.get(5, TimeUnit.SECONDS);
            byte[][] clientCipher = txFuture.get(5, TimeUnit.SECONDS);
            for (int i = 0; i < count; i++) {
                byte[] dec = unwrap(server, clientCipher[i]);
                assertEquals(12, dec.length);
                assertEquals((byte) i, dec[0]);
                assertEquals((byte) (i ^ 0x5a), dec[11]);
            }
        } finally {
            pool.shutdownNow();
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
