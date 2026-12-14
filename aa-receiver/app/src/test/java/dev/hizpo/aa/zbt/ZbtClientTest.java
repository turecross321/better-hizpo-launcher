package dev.hizpo.aa.zbt;

import org.junit.Test;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ZbtClientTest {
    @Test(timeout = 8000)
    public void silentBridgeIsNotAReplyAndStopUnblocksTheReader() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(3000);
            ZbtClient client = new ZbtClient(new ZbtClient.Listener() {
                @Override public void onBtLinkChanged(boolean up, String mac, String name, String pm, String pn) {}
                @Override public void onRfcommData(byte[] data) { received.countDown(); }
            }, server.getLocalPort());
            client.start(true);
            try (Socket bridge = server.accept()) {
                bridge.setSoTimeout(3000);
                DataInputStream in = new DataInputStream(bridge.getInputStream());
                assertEquals(0xffff, in.readInt());
                in.readInt();
                assertEquals(ZbtClient.MSG_INIT_REQ, in.readInt());
                in.readFully(new byte[in.readInt()]);
                assertTrue(client.isConnected());
                assertFalse(client.hasAnyRxSince(1L));
                bridge.getOutputStream().write(ByteBuffer.allocate(17)
                        .putInt(0xffff).putInt(0x101).putInt(ZbtClient.MSG_RFCOMM_DATA)
                        .putInt(1).put((byte) 1).array());
                assertTrue(received.await(3, TimeUnit.SECONDS));
                assertTrue(client.hasAnyRxSince(1L));
                client.stop();
                assertEquals(-1, in.read());
            } finally {
                client.stop();
            }
        }
    }
}
