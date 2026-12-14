package dev.hizpo.aa.zbt;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.hizpo.aa.ProtoWire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AaWifiBootstrapTest {

    private static byte[] rfcommFrame(int msgId, byte[] proto) {
        byte[] pkt = new byte[4 + proto.length];
        ByteBuffer bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN);
        bb.putShort((short) proto.length);
        bb.putShort((short) msgId);
        System.arraycopy(proto, 0, pkt, 4, proto.length);
        return pkt;
    }

    private static int readMsgId(byte[] pkt) {
        return ((pkt[2] & 0xff) << 8) | (pkt[3] & 0xff);
    }

    private static byte[] readProto(byte[] pkt) {
        return Arrays.copyOfRange(pkt, 4, pkt.length);
    }

    @Test
    public void handlesCoalescedAndFragmentedRfcommFrames() {
        List<byte[]> sent = new ArrayList<>();
        AaWifiBootstrap bs = new AaWifiBootstrap(sent::add, 5277);
        SoftApController.ApInfo ap = new SoftApController.ApInfo(
                "206_AA_1234", "secretpass12", "192.168.43.42", "AA:BB:CC:DD:EE:FF", false);

        bs.start(ap);
        assertEquals(1, sent.size());
        assertEquals(4, readMsgId(sent.get(0))); // RFCOMM_WIFI_VER_REQ

        // Coalesce WifiVersionResponse (5) + WifiStartResponse (7) + WifiInfoRequest (2)
        byte[] verResp = rfcommFrame(5, new ProtoWire.Writer(8).varintField(1, 1).toByteArray());
        byte[] startResp = rfcommFrame(7, new ProtoWire.Writer(8).varintField(3, 0).toByteArray());
        byte[] infoReq = rfcommFrame(2, new byte[0]);
        byte[] stream = new byte[verResp.length + startResp.length + infoReq.length];
        System.arraycopy(verResp, 0, stream, 0, verResp.length);
        System.arraycopy(startResp, 0, stream, verResp.length, startResp.length);
        System.arraycopy(infoReq, 0, stream, verResp.length + startResp.length, infoReq.length);

        // Deliver fragmented across arbitrary byte boundaries (including inside headers)
        bs.onRfcommData(Arrays.copyOfRange(stream, 0, 2));
        bs.onRfcommData(Arrays.copyOfRange(stream, 2, verResp.length + 3));
        bs.onRfcommData(Arrays.copyOfRange(stream, verResp.length + 3, stream.length));

        assertEquals(3, sent.size());
        assertEquals(1, readMsgId(sent.get(1))); // RFCOMM_WIFI_START_REQ
        assertEquals(3, readMsgId(sent.get(2))); // RFCOMM_WIFI_INFO_RESP

        // Verify WPA2_PERSONAL (5) and STATIC (0)
        int secMode = -1, apType = -1;
        ProtoWire.Reader r = new ProtoWire.Reader(readProto(sent.get(2)));
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int f = tag >>> 3, w = tag & 7;
            if (f == 4 && w == ProtoWire.WIRE_VARINT) secMode = (int) r.readVarint();
            else if (f == 5 && w == ProtoWire.WIRE_VARINT) apType = (int) r.readVarint();
            else if (!r.skip(w)) break;
        }
        assertEquals(5, secMode);
        assertEquals(0, apType);
    }

    @Test
    public void queuesEarlyInfoRequestUntilSoftApStartsAndHandlesOpenAp() {
        List<byte[]> sent = new ArrayList<>();
        AaWifiBootstrap bs = new AaWifiBootstrap(sent::add, 5277);

        // Phone requests Wi-Fi credentials before SoftAP finishes starting
        bs.onRfcommData(rfcommFrame(2, new byte[0]));
        assertTrue(sent.isEmpty());

        SoftApController.ApInfo openDynamicAp = new SoftApController.ApInfo(
                "OpenAP", "", "192.168.43.10", "11:22:33:44:55:66", true);
        bs.start(openDynamicAp);

        assertEquals(2, sent.size());
        assertEquals(4, readMsgId(sent.get(0))); // RFCOMM_WIFI_VER_REQ
        assertEquals(3, readMsgId(sent.get(1))); // RFCOMM_WIFI_INFO_RESP

        int secMode = -1, apType = -1;
        ProtoWire.Reader r = new ProtoWire.Reader(readProto(sent.get(1)));
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int f = tag >>> 3, w = tag & 7;
            if (f == 4 && w == ProtoWire.WIRE_VARINT) secMode = (int) r.readVarint();
            else if (f == 5 && w == ProtoWire.WIRE_VARINT) apType = (int) r.readVarint();
            else if (!r.skip(w)) break;
        }
        assertEquals(1, secMode); // OPEN
        assertEquals(1, apType);  // DYNAMIC
    }

    @Test
    public void prepareSendsEarlyVersionRequestAndAvoidsDuplicateOnStart() {
        List<byte[]> sent = new ArrayList<>();
        AaWifiBootstrap bs = new AaWifiBootstrap(sent::add, 5277);

        bs.prepareForSession();
        assertEquals(1, sent.size());
        assertEquals(4, readMsgId(sent.get(0))); // RFCOMM_WIFI_VER_REQ
        assertFalse(bs.hasAnyRfcommResponse());

        // Phone replies while SoftAP is still starting
        bs.onRfcommData(rfcommFrame(5, new ProtoWire.Writer(8).varintField(1, 1).toByteArray()));
        assertTrue(bs.hasAnyRfcommResponse());
        assertTrue(bs.hasPendingHandshake());

        SoftApController.ApInfo ap = new SoftApController.ApInfo(
                "206_AA_1234", "secretpass12", "192.168.43.42", "AA:BB:CC:DD:EE:FF", false);
        bs.start(ap);

        // Should NOT re-send WifiVersionRequest; immediately fulfills WifiStartRequest
        assertEquals(2, sent.size());
        assertEquals(1, readMsgId(sent.get(1))); // RFCOMM_WIFI_START_REQ
    }

    @Test
    public void probeDetectsUnlockAndTracksWifiConnectFailure() {
        List<byte[]> sent = new ArrayList<>();
        int[] readyCalls = {0};
        int[] lastStatus = {AaWifiBootstrap.STATUS_UNSET};
        AaWifiBootstrap bs = new AaWifiBootstrap(sent::add, 5277, new AaWifiBootstrap.Listener() {
            @Override public void onPhoneRfcommReady() { readyCalls[0]++; }
            @Override public void onWifiConnectStatus(int status) { lastStatus[0] = status; }
        });

        assertTrue(bs.sendProbeIfIdle());
        assertEquals(1, sent.size());
        assertEquals(4, readMsgId(sent.get(0)));
        assertFalse(bs.hasAnyRfcommResponse());

        // Once phone unlocks and answers WifiVersionResponse, listener wakes session
        bs.onRfcommData(rfcommFrame(5, new ProtoWire.Writer(8).varintField(1, 1).toByteArray()));
        assertEquals(1, readyCalls[0]);
        // Probe does not re-send when handshake response is already queued
        assertFalse(bs.sendProbeIfIdle());
        assertEquals(1, sent.size());
        // Additional response while still idle re-notifies listener instead of getting stuck
        bs.onRfcommData(rfcommFrame(2, new byte[0]));
        assertEquals(2, readyCalls[0]);

        SoftApController.ApInfo ap = new SoftApController.ApInfo(
                "206_AA_1234", "secretpass12", "192.168.43.42", "AA:BB:CC:DD:EE:FF", false);
        bs.start(ap);
        assertEquals(3, sent.size());
        assertEquals(1, readMsgId(sent.get(1))); // RFCOMM_WIFI_START_REQ
        assertEquals(3, readMsgId(sent.get(2))); // RFCOMM_WIFI_INFO_RESP

        // Non-zero WifiConnectStatus marks join failure
        bs.onRfcommData(rfcommFrame(6, new ProtoWire.Writer(8).varintField(1, 2).toByteArray()));
        assertTrue(bs.hasWifiJoinFailed());
        assertEquals(2, lastStatus[0]);

        bs.reset();
        assertFalse(bs.hasAnyRfcommResponse());
        assertFalse(bs.hasWifiJoinFailed());
    }

    @Test
    public void resendVersionRequestStopsOncePhoneReplies() {
        List<byte[]> sent = new ArrayList<>();
        AaWifiBootstrap bs = new AaWifiBootstrap(sent::add, 5277);
        SoftApController.ApInfo ap = new SoftApController.ApInfo(
                "206_AA_1234", "secretpass12", "192.168.43.42", "AA:BB:CC:DD:EE:FF", false);

        bs.start(ap);
        assertEquals(1, sent.size());
        assertTrue(bs.resendVersionRequestIfNoResponse());
        assertTrue(bs.resendVersionRequestIfNoResponse());
        assertEquals(3, sent.size());

        bs.onRfcommData(rfcommFrame(5, new ProtoWire.Writer(8).varintField(1, 1).toByteArray()));
        assertFalse(bs.resendVersionRequestIfNoResponse());
        assertEquals(4, sent.size()); // +1 for WifiStartRequest
    }
}
