package dev.hizpo.aa.zbt;

import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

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

    private final ZbtClient zbt;
    private final int tcpPort;
    private SoftApController.ApInfo apInfo;
    private boolean active;

    public AaWifiBootstrap(ZbtClient zbt, int tcpPort) {
        this.zbt = zbt;
        this.tcpPort = tcpPort;
    }

    public synchronized void start(SoftApController.ApInfo ap) {
        this.apInfo = ap;
        this.active = true;
        sendVersionRequest();
    }

    public synchronized void reset() {
        this.active = false;
        this.apInfo = null;
    }

    public synchronized void onRfcommData(byte[] raw) {
        if (!active || raw == null || raw.length < 4) return;
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        int protoLen = bb.getShort() & 0xffff;
        int msgId = bb.getShort() & 0xffff;
        if (protoLen > raw.length - 4) return;
        byte[] proto = new byte[protoLen];
        bb.get(proto);

        switch (msgId) {
            case RFCOMM_WIFI_VER_RESP:
                Log.i(TAG, "WifiVersionResponse received");
                sendStartRequest();
                break;
            case RFCOMM_WIFI_START_RESP:
                Log.i(TAG, "WifiStartResponse received");
                break;
            case RFCOMM_WIFI_INFO_REQ:
                Log.i(TAG, "WifiInfoRequest received -> sending credentials");
                sendInfoResponse();
                break;
            case RFCOMM_WIFI_CONN_STATUS:
                Log.i(TAG, "WifiConnectStatus received");
                break;
            default:
                Log.d(TAG, "Unknown RFCOMM msg=" + msgId + " len=" + protoLen);
                break;
        }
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
        byte[] p = new ProtoWire.Writer(96)
                .stringField(1, apInfo.ssid)
                .stringField(2, apInfo.password)
                .stringField(3, apInfo.bssid)
                .varintField(4, 5) // WPA2_PERSONAL
                .toByteArray();
        sendRfcommMsg(RFCOMM_WIFI_INFO_RESP, p);
    }

    private void sendRfcommMsg(int msgId, byte[] proto) {
        byte[] pkt = new byte[4 + proto.length];
        ByteBuffer bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN);
        bb.putShort((short) proto.length);
        bb.putShort((short) msgId);
        System.arraycopy(proto, 0, pkt, 4, proto.length);
        zbt.sendRfcomm(pkt);
    }
}
