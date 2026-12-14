package dev.hizpo.aa.zbt;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import dev.hizpo.aa.ProtoWire;

/**
 * Handles the Android Auto wireless Bluetooth RFCOMM bootstrap over ZbtClient (msg_id 0x0105):
 * WifiVersionRequest (4) -> WifiVersionResponse (5) -> WifiStartRequest (1) ->
 * WifiStartResponse (7) / WifiInfoRequest (2) -> WifiInfoResponse (3) -> WifiConnectStatus (6).
 */
public final class AaWifiBootstrap {
    private static final String TAG = "206AaWifi";

    private static final int RFCOMM_WIFI_START_REQ = 1;
    private static final int RFCOMM_WIFI_INFO_REQ = 2;
    private static final int RFCOMM_WIFI_INFO_RESP = 3;
    private static final int RFCOMM_WIFI_VER_REQ = 4;
    private static final int RFCOMM_WIFI_VER_RESP = 5;
    private static final int RFCOMM_WIFI_CONN_STATUS = 6;
    private static final int RFCOMM_WIFI_START_RESP = 7;

    private static final int[] DUAL_BAND_CHANNELS = {
            2412, 2417, 2422, 2427, 2432, 2437, 2442, 2447, 2452, 2457, 2462, 2467, 2472,
            5180, 5200, 5220, 5240, 5260, 5280, 5300, 5320,
            5745, 5765, 5785, 5805, 5825,
            5210, 5250, 5290, 5760, 5800
    };

    private static final int MAX_RFCOMM_PROTO_LEN = 8192;

    interface RfcommSender {
        void sendRfcomm(byte[] data);
    }

    private final RfcommSender sender;
    private final int tcpPort;
    private final ByteArrayOutputStream rxBuf = new ByteArrayOutputStream(256);
    private SoftApController.ApInfo apInfo;
    private boolean active;
    private boolean pendingInfoReq;
    private boolean pendingVerResp;

    public AaWifiBootstrap(ZbtClient zbt, int tcpPort) {
        this(zbt::sendRfcomm, tcpPort);
    }

    AaWifiBootstrap(RfcommSender sender, int tcpPort) {
        this.sender = sender;
        this.tcpPort = tcpPort;
    }

    public synchronized void start(SoftApController.ApInfo ap) {
        this.apInfo = ap;
        this.active = true;
        if (pendingVerResp) {
            pendingVerResp = false;
            Log.i(TAG, "Fulfilling queued WifiVersionResponse -> sending WifiStartRequest");
            sendStartRequest();
        } else {
            sendVersionRequest();
        }
        if (pendingInfoReq) {
            pendingInfoReq = false;
            Log.i(TAG, "Fulfilling queued WifiInfoRequest -> sending credentials");
            sendInfoResponse();
        }
    }

    public synchronized void reset() {
        this.active = false;
        this.apInfo = null;
        this.pendingInfoReq = false;
        this.pendingVerResp = false;
        this.rxBuf.reset();
    }

    public synchronized void onRfcommData(byte[] raw) {
        if (raw == null || raw.length == 0) return;
        rxBuf.write(raw, 0, raw.length);
        byte[] buf = rxBuf.toByteArray();
        int off = 0;
        while (buf.length - off >= 4) {
            int protoLen = ((buf[off] & 0xff) << 8) | (buf[off + 1] & 0xff);
            int msgId = ((buf[off + 2] & 0xff) << 8) | (buf[off + 3] & 0xff);
            if (protoLen > MAX_RFCOMM_PROTO_LEN) {
                Log.w(TAG, "Corrupt RFCOMM protoLen=" + protoLen + " msg=" + msgId + ", resetting buffer");
                rxBuf.reset();
                return;
            }
            if (buf.length - off < 4 + protoLen) {
                break; // wait for remaining bytes of fragmented RFCOMM frame
            }
            byte[] proto = Arrays.copyOfRange(buf, off + 4, off + 4 + protoLen);
            off += 4 + protoLen;
            handleRfcommMsg(msgId, proto);
        }
        rxBuf.reset();
        if (off < buf.length) {
            rxBuf.write(buf, off, buf.length - off);
        }
    }

    private void handleRfcommMsg(int msgId, byte[] proto) {
        if (msgId == RFCOMM_WIFI_INFO_REQ) {
            if (active && apInfo != null) {
                Log.i(TAG, "WifiInfoRequest received -> sending credentials");
                sendInfoResponse();
            } else {
                Log.i(TAG, "WifiInfoRequest received before SoftAP ready -> queuing");
                pendingInfoReq = true;
            }
            return;
        }
        if (msgId == RFCOMM_WIFI_VER_RESP) {
            if (active && apInfo != null) {
                Log.i(TAG, "WifiVersionResponse received -> sending WifiStartRequest");
                sendStartRequest();
            } else {
                Log.i(TAG, "WifiVersionResponse received before SoftAP ready -> queuing");
                pendingVerResp = true;
            }
            return;
        }
        if (!active) return;

        switch (msgId) {
            case RFCOMM_WIFI_START_RESP:
                Log.i(TAG, "WifiStartResponse received status=" + parseFirstVarint(proto));
                break;
            case RFCOMM_WIFI_CONN_STATUS:
                Log.i(TAG, "WifiConnectStatus received status=" + parseFirstVarint(proto));
                break;
            default:
                Log.d(TAG, "Unknown RFCOMM msg=" + msgId + " len=" + proto.length);
                break;
        }
    }

    private static int parseFirstVarint(byte[] proto) {
        ProtoWire.Reader r = new ProtoWire.Reader(proto);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                return (int) r.readVarint();
            } else if (!r.skip(tag & 7)) {
                break;
            }
        }
        return -1;
    }

    private void sendVersionRequest() {
        ProtoWire.Writer w = new ProtoWire.Writer(128)
                .varintField(1, 1) // major_version
                .varintField(2, 0) // minor_version
                .varintField(3, 2); // DUAL_BAND
        for (int ch : DUAL_BAND_CHANNELS) w.varintField(4, ch);
        sendRfcommMsg(RFCOMM_WIFI_VER_REQ, w.toByteArray());
    }

    private void sendStartRequest() {
        if (apInfo == null) return;
        byte[] p = new ProtoWire.Writer(64)
                .stringField(1, apInfo.ipAddress)
                .varintField(2, tcpPort)
                .toByteArray();
        sendRfcommMsg(RFCOMM_WIFI_START_REQ, p);
    }

    private void sendInfoResponse() {
        if (apInfo == null) return;
        boolean hasPassword = apInfo.password != null && !apInfo.password.isEmpty();
        byte[] p = new ProtoWire.Writer(96)
                .stringField(1, apInfo.ssid)
                .stringField(2, hasPassword ? apInfo.password : "")
                .stringField(3, apInfo.bssid)
                .varintField(4, hasPassword ? 5 : 1) // 5 = WPA2_PERSONAL, 1 = OPEN
                .varintField(5, apInfo.dynamic ? 1 : 0) // 0 = STATIC, 1 = DYNAMIC
                .toByteArray();
        sendRfcommMsg(RFCOMM_WIFI_INFO_RESP, p);
    }

    private void sendRfcommMsg(int msgId, byte[] proto) {
        byte[] pkt = new byte[4 + proto.length];
        ByteBuffer bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN);
        bb.putShort((short) proto.length);
        bb.putShort((short) msgId);
        System.arraycopy(proto, 0, pkt, 4, proto.length);
        sender.sendRfcomm(pkt);
    }
}
