package dev.hizpo.aa.protocol;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.hizpo.aa.ProtoWire;
import dev.hizpo.aa.ipc.MetadataServer;
import dev.hizpo.aa.transport.AaTransport;
import dev.hizpo.aa.transport.TlsChannel;

/**
 * Manages a single Android Auto Protocol (AAP v1.6+) session over AaTransport.
 * Handles Control, Sensor, NavStatus (0x8003..0x8007), MediaStatus, PhoneStatus, and heartbeats.
 */
public final class AaSession {
    private static final String TAG = "206AaSession";

    // Control messages (channel 0)
    private static final int MSG_VERSION_REQ = 0x0001;
    private static final int MSG_VERSION_RESP = 0x0002;
    private static final int MSG_SSL_HANDSHAKE = 0x0003;
    private static final int MSG_AUTH_COMPLETE = 0x0004;
    private static final int MSG_SERVICE_DISC_REQ = 0x0005;
    private static final int MSG_SERVICE_DISC_RESP = 0x0006;
    private static final int MSG_CHANNEL_OPEN_REQ = 0x0007;
    private static final int MSG_CHANNEL_OPEN_RESP = 0x0008;
    private static final int MSG_PING_REQ = 0x000B;
    private static final int MSG_PING_RESP = 0x000C;
    private static final int MSG_NAV_FOCUS_REQ = 0x000D;
    private static final int MSG_NAV_FOCUS_RESP = 0x000E;
    private static final int MSG_SHUTDOWN_REQ = 0x000F;
    private static final int MSG_SHUTDOWN_RESP = 0x0010;
    private static final int MSG_VOICE_SESSION_NOTIFY = 0x0011;
    private static final int MSG_AUDIO_FOCUS_REQ = 0x0012;
    private static final int MSG_AUDIO_FOCUS_RESP = 0x0013;

    // Channel-specific messages
    private static final int MSG_SENSOR_START_REQ = 0x8001;
    private static final int MSG_SENSOR_START_RESP = 0x8002;
    private static final int MSG_SENSOR_EVENT = 0x8003;

    private static final int MSG_MEDIA_SETUP_REQ = 0x8000;
    private static final int MSG_MEDIA_SETUP_RESP = 0x8003;
    private static final int MSG_VIDEO_FOCUS_REQ = 0x8007;
    private static final int MSG_VIDEO_FOCUS_IND = 0x8008;

    private static final int MSG_NAV_STATUS = 0x8003;
    private static final int MSG_NAV_NEXT_TURN = 0x8004;
    private static final int MSG_NAV_NEXT_DIST = 0x8005;
    private static final int MSG_NAV_NOTIFICATION = 0x8006;
    private static final int MSG_NAV_CURRENT_POS = 0x8007;

    private static final int MSG_MEDIA_STATUS = 0x8001;
    private static final int MSG_MEDIA_METADATA = 0x8003;
    private static final int MSG_PHONE_STATUS = 0x8001;

    private static final long VOICE_LEASE_START_MS = 12_000L;
    private static final long VOICE_LEASE_ACTIVE_MS = 45_000L;
    private static final long VOICE_LEASE_POST_MIC_MS = 15_000L;

    public interface Callbacks {
        void onSessionReady();
        void onSessionEnded(String reason);
        void onVideoConfig(byte[] configData);
        void onVideoFrame(byte[] nalData, int offset, int length, long timestampUs);
        void onExitToHome();
        default void onVideoStopped() {}
        default void onMicState(boolean active, float level) {}
        default void onAudioSpectrum(float[] bands) {}
    }

    private final Context context;
    private final AaTransport transport;
    private final MetadataServer metadata;
    private final Callbacks callbacks;
    private final AudioSink audioSink;
    private final MicSource micSource = new MicSource();
    private final ScheduledExecutorService pingExec = Executors.newSingleThreadScheduledExecutor();
    private final String btMac;
    private final int density;
    private final int driverPos;
    private final int videoRes;
    private final int videoFps;
    private final int touchW;
    private final int touchH;
    private final int[] channelSessions = new int[16];
    private final byte[][] cachedMediaAcks = new byte[16][];

    private final Object videoFocusLock = new Object();
    private final Object sensorLock = new Object();
    private final AtomicBoolean endedNotified = new AtomicBoolean(false);
    private final AtomicBoolean closedFlag = new AtomicBoolean(false);
    private TlsChannel tls;
    private volatile boolean encrypted;
    private volatile boolean closed;
    private volatile boolean micActive;
    private int micSessionId;
    private volatile boolean sessionReady;
    private volatile boolean shutdownByPeer;
    private volatile boolean nightMode;
    private volatile boolean sensorStarted;
    private boolean lastSentNightMode;
    private boolean nightModeSentOnce;
    private volatile boolean videoSetupDone;
    private volatile boolean videoProjected;
    private boolean voiceVideoLease;
    private ScheduledFuture<?> voiceLeaseTimeout;
    private long voiceLeaseGen;
    private boolean focusSentOnce;
    private boolean lastSentProjected;
    private volatile long lastRxElapsedMs = elapsedMs();
    private volatile boolean firstVideoFrameLogged;

    public AaSession(Context context, AaTransport transport, MetadataServer metadata, String btMac,
                     boolean nightMode, int density, int driverPos, int videoRes, int videoFps, Callbacks callbacks) {
        this.context = context;
        this.transport = transport;
        this.metadata = metadata;
        this.btMac = btMac;
        this.nightMode = nightMode;
        this.density = density;
        this.driverPos = driverPos;
        this.videoRes = videoRes;
        this.videoFps = videoFps;
        this.touchW = ServiceDiscovery.videoWidth(videoRes);
        this.touchH = ServiceDiscovery.videoHeight(videoRes);
        this.callbacks = callbacks;
        byte[] defaultAck = buildMediaAckPayload(0);
        Arrays.fill(cachedMediaAcks, defaultAck);
        this.audioSink = new AudioSink(context, new AudioSink.FocusLossListener() {
            @Override public void onMediaFocusLost() {
                AaSession.this.onMediaFocusLost();
            }

            @Override public void onAudioSpectrum(float[] bands) {
                if (callbacks != null) callbacks.onAudioSpectrum(bands);
            }
        });
    }

    private void onMediaFocusLost() {
        if (!encrypted || closed) return;
        try {
            pingExec.execute(() -> {
                if (!encrypted || closed) return;
                try {
                    transport.sendMessage(0, MSG_AUDIO_FOCUS_RESP,
                            new ProtoWire.Writer(12).varintField(1, 3 /* LOSS */).boolField(2, true).toByteArray(),
                            true, false);
                } catch (Exception ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    public void requestShutdown() {
        if (!encrypted || closed || shutdownByPeer || isStale(5_000L)) return;
        // A stalled write (including a ping already holding the transport lock) must
        // never prevent the lifecycle thread from reaching close() on ACC off.
        try {
            Future<?> sent = pingExec.submit(() -> {
                byte[] req = new ProtoWire.Writer(8).varintField(1, 1).toByteArray(); // 1 = USER_SELECTION
                transport.sendMessageAndFlush(0, MSG_SHUTDOWN_REQ, req, true, false, 180L);
                return null;
            });
            sent.get(200L, TimeUnit.MILLISECONDS);
            Thread.sleep(40L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) { }
    }

    public boolean isSessionReady() {
        return sessionReady;
    }

    public boolean isStale(long maxSilenceMs) {
        return closed || (elapsedMs() - lastRxElapsedMs > maxSilenceMs);
    }

    private void notifySessionEndedOnce(String reason) {
        if (endedNotified.compareAndSet(false, true) && callbacks != null) {
            callbacks.onSessionEnded(reason);
        }
    }

    public void run() {
        Thread.currentThread().setName("206AaRx");
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) { }
        lastRxElapsedMs = elapsedMs();
        try {
            tls = new TlsChannel(context);
            // Send VersionRequest (1, 6) as 4 big-endian uint16 bytes immediately on TCP connect
            byte[] ver = new byte[]{0x00, 0x01, 0x00, 0x06};
            transport.sendMessage(0, MSG_VERSION_REQ, ver, false, false);

            while (!closed) {
                AaTransport.Frame f = transport.readMessage();
                lastRxElapsedMs = elapsedMs();
                if (f.payload.length < 2) continue;
                int msgType = ((f.payload[0] & 0xff) << 8) | (f.payload[1] & 0xff);
                if ((msgType == 0x0000 || msgType == 0x0001)
                        && (f.channel == ServiceDiscovery.CH_VIDEO
                        || f.channel == ServiceDiscovery.CH_AUDIO_MEDIA
                        || f.channel == ServiceDiscovery.CH_AUDIO_GUIDANCE
                        || f.channel == ServiceDiscovery.CH_AUDIO_SYSTEM)) {
                    handleMediaPacket(f.channel, msgType, f.payload, 2, f.payload.length - 2);
                    continue;
                }
                byte[] body = Arrays.copyOfRange(f.payload, 2, f.payload.length);
                if (f.channel == 0 || msgType != 0x0000) {
                    Log.i(TAG, "RX ch" + f.channel + " flags=0x" + Integer.toHexString(f.flags) + " msg=0x" + Integer.toHexString(msgType) + " len=" + body.length);
                }
                handleMessage(f.channel, msgType, body);
            }
        } catch (Exception e) {
            if (!closed) {
                Log.i(TAG, "Session ended: " + e);
                notifySessionEndedOnce(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
        } finally {
            close();
        }
    }

    static boolean shouldEmitNightMode(boolean force, boolean sentOnce, boolean lastSent, boolean night) {
        return force || !sentOnce || lastSent != night;
    }

    static byte[] buildNightModeSensorEvent(boolean night) {
        return new ProtoWire.Writer(16)
                .msgField(10, new ProtoWire.Writer(8).boolField(1, night)) // night_mode_data
                .toByteArray();
    }

    public void setNightMode(boolean night) {
        sendNightMode(night, false);
    }

    private void sendNightMode(boolean night, boolean force) {
        synchronized (sensorLock) {
            this.nightMode = night;
            if (!encrypted || closed || !sensorStarted) return;
            if (!shouldEmitNightMode(force, nightModeSentOnce, lastSentNightMode, night)) return;
            try {
                transport.sendMessage(ServiceDiscovery.CH_SENSOR, MSG_SENSOR_EVENT,
                        buildNightModeSensorEvent(night), true, false);
                nightModeSentOnce = true;
                lastSentNightMode = night;
                Log.i(TAG, "CH_SENSOR night_mode=" + night + (force ? " (init)" : ""));
            } catch (Exception ignored) { }
        }
    }

    static boolean shouldGrantVideoFocus(boolean videoProjected, boolean voiceVideoLease) {
        return videoProjected || voiceVideoLease;
    }

    static boolean shouldArmVoiceLease(int keyCode, boolean videoProjected) {
        return keyCode == android.view.KeyEvent.KEYCODE_SEARCH && !videoProjected;
    }

    static boolean shouldEmitVideoFocus(boolean unsolicited, boolean focusSentOnce,
                                        boolean lastSentProjected, boolean effectiveProjected) {
        return !unsolicited || !focusSentOnce || lastSentProjected != effectiveProjected;
    }

    public void setVideoFocus(boolean projected) {
        setVideoFocus(projected, true);
    }

    public void setVideoFocus(boolean projected, boolean unsolicited) {
        synchronized (videoFocusLock) {
            this.videoProjected = projected;
            if (projected) {
                voiceVideoLease = false;
                cancelVoiceLeaseTimeoutLocked();
            }
            boolean effective = shouldGrantVideoFocus(projected, voiceVideoLease);
            if (!encrypted || closed || !videoSetupDone) return;
            if (!shouldEmitVideoFocus(unsolicited, focusSentOnce, lastSentProjected, effective)) return;
            sendVideoFocusLocked(effective, unsolicited);
        }
    }

    private void cancelVoiceLeaseTimeoutLocked() {
        voiceLeaseGen++;
        if (voiceLeaseTimeout != null) {
            voiceLeaseTimeout.cancel(false);
            voiceLeaseTimeout = null;
        }
    }

    private void scheduleVoiceLeaseTimeoutLocked(long delayMs, String reason) {
        cancelVoiceLeaseTimeoutLocked();
        final long gen = voiceLeaseGen;
        try {
            voiceLeaseTimeout = pingExec.schedule(() -> {
                synchronized (videoFocusLock) {
                    if (gen != voiceLeaseGen) return;
                    releaseVoiceVideoLeaseLocked(reason);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }
    }

    private void releaseVoiceVideoLease(String reason) {
        synchronized (videoFocusLock) {
            releaseVoiceVideoLeaseLocked(reason);
        }
    }

    private void releaseVoiceVideoLeaseLocked(String reason) {
        cancelVoiceLeaseTimeoutLocked();
        if (!voiceVideoLease) return;
        voiceVideoLease = false;
        Log.i(TAG, "Released headless voice video focus lease (" + reason + ")");
        if (!videoProjected && encrypted && !closed && videoSetupDone && lastSentProjected) {
            sendVideoFocusLocked(false, true);
        }
    }

    public void requestVideoKeyframe() {
        synchronized (videoFocusLock) {
            if (!encrypted || closed || !videoSetupDone || !videoProjected) return;
            Log.i(TAG, "Bouncing video focus to request IDR keyframe");
            sendVideoFocusLocked(false, true);
        }
        try {
            Thread.sleep(60L);
        } catch (InterruptedException ignored) { }
        synchronized (videoFocusLock) {
            if (!encrypted || closed || !videoSetupDone || !videoProjected) return;
            sendVideoFocusLocked(true, true);
        }
    }

    private void sendVideoFocusLocked(boolean projected, boolean unsolicited) {
        try {
            // 1 = VIDEO_FOCUS_PROJECTED, 2 = VIDEO_FOCUS_NATIVE
            byte[] vf = new ProtoWire.Writer(16)
                    .varintField(1, projected ? 1 : 2)
                    .boolField(2, unsolicited)
                    .toByteArray();
            transport.sendMessage(ServiceDiscovery.CH_VIDEO, MSG_VIDEO_FOCUS_IND, vf, true, false);
            focusSentOnce = true;
            lastSentProjected = projected;
            Log.i(TAG, "TX video focus=" + (projected ? "PROJECTED" : "NATIVE") + " unsolicited=" + unsolicited);
        } catch (Exception ignored) { }
    }

    public void sendTouchEvent(android.view.MotionEvent ev, int viewW, int viewH) {
        if (!encrypted || closed || ev == null || viewW <= 0 || viewH <= 0) return;
        int masked = ev.getActionMasked();
        int aaAction;
        if (masked == android.view.MotionEvent.ACTION_DOWN) aaAction = 0; // ACTION_DOWN
        else if (masked == android.view.MotionEvent.ACTION_UP || masked == android.view.MotionEvent.ACTION_CANCEL) aaAction = 1; // ACTION_UP
        else if (masked == android.view.MotionEvent.ACTION_MOVE) aaAction = 2; // ACTION_MOVED
        else if (masked == android.view.MotionEvent.ACTION_POINTER_DOWN) aaAction = 5;
        else if (masked == android.view.MotionEvent.ACTION_POINTER_UP) aaAction = 6;
        else return;

        ProtoWire.Writer touch = new ProtoWire.Writer(64)
                .varintField(3, aaAction)
                .varintField(2, ev.getActionIndex());
        for (int i = 0; i < ev.getPointerCount(); i++) {
            int x = Math.max(0, Math.min(touchW, Math.round(ev.getX(i) * touchW / (float) viewW)));
            int y = Math.max(0, Math.min(touchH, Math.round(ev.getY(i) * touchH / (float) viewH)));
            ProtoWire.Writer pt = new ProtoWire.Writer(16)
                    .varintField(1, x)
                    .varintField(2, y)
                    .varintField(3, ev.getPointerId(i));
            touch.msgField(1, pt);
        }
        byte[] pkt = new ProtoWire.Writer(96)
                .varintField(1, System.currentTimeMillis() * 1000L)
                .msgField(3, touch) // field 3 = touch_event
                .toByteArray();
        try {
            if (aaAction == 2) {
                transport.sendMessageDroppable(ServiceDiscovery.CH_INPUT, 0x8001, pkt, true, false);
            } else {
                transport.sendMessage(ServiceDiscovery.CH_INPUT, 0x8001, pkt, true, false);
            }
        } catch (Exception ignored) { }
    }

    public void sendMediaKey(int keyCode) {
        if (!encrypted || closed) return;
        Log.i(TAG, "sendMediaKey keyCode=" + keyCode);
        synchronized (videoFocusLock) {
            if (shouldArmVoiceLease(keyCode, videoProjected)) {
                voiceVideoLease = true;
                scheduleVoiceLeaseTimeoutLocked(VOICE_LEASE_START_MS, "start timeout");
                Log.i(TAG, "Armed headless voice video focus lease");
            }
        }
        try {
            long downTsUs = System.currentTimeMillis() * 1000L;
            byte[] down = buildKeyEvent(keyCode, true, downTsUs);
            transport.sendMessage(ServiceDiscovery.CH_INPUT, 0x8001, down, true, false);
            try {
                Thread.sleep(30L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (closed) return;
            long upTsUs = Math.max(downTsUs + 30_000L, System.currentTimeMillis() * 1000L);
            byte[] up = buildKeyEvent(keyCode, false, upTsUs);
            transport.sendMessage(ServiceDiscovery.CH_INPUT, 0x8001, up, true, false);
        } catch (Exception ignored) { }
    }

    static byte[] buildKeyEvent(int keyCode, boolean down, long timestampUs) {
        ProtoWire.Writer key = new ProtoWire.Writer(16)
                .varintField(1, keyCode)
                .boolField(2, down)
                .varintField(3, 0)
                .boolField(4, false);
        return new ProtoWire.Writer(32)
                .varintField(1, timestampUs)
                .msgField(4, new ProtoWire.Writer(24).msgField(1, key)) // field 4 = key_event
                .toByteArray();
    }

    public void close() {
        if (!closedFlag.compareAndSet(false, true)) return;
        closed = true;
        synchronized (videoFocusLock) {
            cancelVoiceLeaseTimeoutLocked();
            voiceVideoLease = false;
        }
        pingExec.shutdownNow();
        transport.close();
        synchronized (micSource) {
            micSource.stop();
            if (micActive) {
                micActive = false;
                if (callbacks != null) callbacks.onMicState(false, 0f);
            }
        }
        audioSink.release();
        metadata.clearSessionState();
    }

    private void handleMediaPacket(int ch, int msgType, byte[] payload, int off, int len) throws Exception {
        if (ch == ServiceDiscovery.CH_VIDEO) {
            if (msgType == 0x0001) {
                Log.i(TAG, "CH_VIDEO config len=" + len);
                byte[] config = Arrays.copyOfRange(payload, off, off + len);
                callbacks.onVideoConfig(config);
                if (VideoDecoder.containsIdr(payload, off, len)) {
                    callbacks.onVideoFrame(payload, off, len, System.nanoTime() / 1000L);
                }
                sendMediaAck(ServiceDiscovery.CH_VIDEO);
            } else if (msgType == 0x0000) {
                if (len > 8) {
                    long ptsUs = 0L;
                    for (int i = 0; i < 8; i++) ptsUs = (ptsUs << 8) | (payload[off + i] & 0xffL);
                    if (!firstVideoFrameLogged) {
                        firstVideoFrameLogged = true;
                        Log.i(TAG, "CH_VIDEO first frame len=" + (len - 8) + " ptsUs=" + ptsUs);
                    }
                    callbacks.onVideoFrame(payload, off + 8, len - 8, ptsUs);
                }
                sendMediaAck(ServiceDiscovery.CH_VIDEO);
            }
            return;
        }
        int pcmOff = off + ((msgType == 0x0000) ? 8 : 0);
        int pcmLen = (off + len) - pcmOff;
        if (pcmLen > 0) {
            audioSink.writePcm(ch, payload, pcmOff, pcmLen);
        }
        sendMediaAck(ch);
    }

    static int maxUnackedForChannel(int ch) {
        if (ch == ServiceDiscovery.CH_VIDEO) return 4;
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) return 16;
        if (ch == ServiceDiscovery.CH_AUDIO_GUIDANCE || ch == ServiceDiscovery.CH_AUDIO_SYSTEM) return 12;
        return 10;
    }

    static byte[] buildMediaAckPayload(int sessionId) {
        return new ProtoWire.Writer(16)
                .varintField(1, sessionId)
                .varintField(2, 1)
                .toByteArray();
    }

    private void setChannelSession(int ch, int sessionId) {
        int slot = ch & 0x0f;
        channelSessions[slot] = sessionId;
        cachedMediaAcks[slot] = buildMediaAckPayload(sessionId);
    }

    private void sendMediaAck(int ch) throws Exception {
        byte[] ack = cachedMediaAcks[ch & 0x0f];
        transport.sendMessage(ch, 0x8004, ack, true, false);
    }

    private void handleMessage(int ch, int msgType, byte[] body) throws Exception {
        if (msgType == MSG_CHANNEL_OPEN_REQ && ch != ServiceDiscovery.CH_CONTROL) {
            byte[] openResp = new ProtoWire.Writer(8).varintField(1, 0).toByteArray(); // STATUS_SUCCESS
            transport.sendMessage(ch, MSG_CHANNEL_OPEN_RESP, openResp, true, true);
            return;
        }
        if (ch == ServiceDiscovery.CH_CONTROL) {
            handleControl(msgType, body);
        } else if (ch == ServiceDiscovery.CH_SENSOR) {
            if (msgType == MSG_SENSOR_START_REQ) {
                synchronized (sensorLock) {
                    sensorStarted = true;
                }
                transport.sendMessage(ch, MSG_SENSOR_START_RESP,
                        new ProtoWire.Writer(8).varintField(1, 0).toByteArray(), true, false);
                sendInitialSensors();
            }
        } else if (ch == ServiceDiscovery.CH_VIDEO) {
            handleVideo(msgType, body);
        } else if (ch == ServiceDiscovery.CH_INPUT) {
            if (msgType == 0x8002) { // KeyBindingRequest -> KeyBindingResponse (0x8003, status=0)
                transport.sendMessage(ch, 0x8003, new ProtoWire.Writer(8).varintField(1, 0).toByteArray(), true, false);
            }
        } else if (ch == ServiceDiscovery.CH_AUDIO_MEDIA || ch == ServiceDiscovery.CH_AUDIO_GUIDANCE
                || ch == ServiceDiscovery.CH_AUDIO_SYSTEM) {
            if (msgType == MSG_MEDIA_SETUP_REQ) {
                byte[] cfg = new ProtoWire.Writer(16)
                        .varintField(1, 2) // STATUS_READY
                        .varintField(2, maxUnackedForChannel(ch)) // max_unacked
                        .varintField(3, 0)
                        .toByteArray();
                transport.sendMessage(ch, MSG_MEDIA_SETUP_RESP, cfg, true, false);
            } else if (msgType == 0x8001) { // AVChannelStartIndication: field 1 = session_id
                setChannelSession(ch, parseSessionId(body));
                audioSink.onChannelStart(ch);
            } else if (msgType == 0x8002) {
                audioSink.onChannelStop(ch);
            }
        } else if (ch == ServiceDiscovery.CH_MIC) {
            handleMic(msgType, body);
        } else if (ch == ServiceDiscovery.CH_NAV_STATUS) {
            if (msgType == MSG_NAV_STATUS) metadata.publish(32, body);
            else if (msgType == MSG_NAV_NEXT_TURN) metadata.publish(2, body);
            else if (msgType == MSG_NAV_NEXT_DIST) metadata.publish(3, body);
            else if (msgType == MSG_NAV_NOTIFICATION) metadata.publish(33, body);
            else if (msgType == MSG_NAV_CURRENT_POS) metadata.publish(34, body);
        } else if (ch == ServiceDiscovery.CH_MEDIA_STATUS) {
            if (msgType == MSG_MEDIA_STATUS) metadata.publish(4, body);
            else if (msgType == MSG_MEDIA_METADATA) metadata.publish(5, body);
        } else if (ch == ServiceDiscovery.CH_PHONE_STATUS) {
            if (msgType == MSG_PHONE_STATUS) metadata.publish(1, body);
        } else if (ch == ServiceDiscovery.CH_BLUETOOTH) {
            if (msgType == 0x8001) { // BluetoothPairingRequest -> BluetoothPairingResponse (0x8002)
                byte[] resp = new ProtoWire.Writer(16)
                        .varintField(1, 0) // STATUS_SUCCESS
                        .boolField(2, true) // already_paired
                        .toByteArray();
                transport.sendMessage(ch, 0x8002, resp, true, false);
            }
        }
    }

    private void handleMic(int msgType, byte[] body) throws Exception {
        if (msgType == MSG_MEDIA_SETUP_REQ) {
            byte[] cfg = new ProtoWire.Writer(16)
                    .varintField(1, 2) // STATUS_READY
                    .varintField(2, 10) // max_unacked
                    .varintField(3, 0)
                    .toByteArray();
            Log.i(TAG, "CH_MIC setup ready");
            transport.sendMessage(ServiceDiscovery.CH_MIC, MSG_MEDIA_SETUP_RESP, cfg, true, false);
        } else if (msgType == 0x8005) { // MicrophoneRequest
            boolean open = false;
            ProtoWire.Reader r = new ProtoWire.Reader(body);
            while (r.hasRemaining()) {
                int tag = r.readTag();
                if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                    open = r.readVarint() != 0;
                    break;
                } else if (!r.skip(tag & 7)) break;
            }
            int sid = open ? ++micSessionId : micSessionId;
            Log.i(TAG, "CH_MIC request open=" + open + " session=" + sid);
            byte[] resp = new ProtoWire.Writer(16)
                    .varintField(1, 0) // STATUS_SUCCESS
                    .varintField(2, sid)
                    .toByteArray();
            transport.sendMessage(ServiceDiscovery.CH_MIC, 0x8006, resp, true, false);
            setMicOpen(open);
            synchronized (videoFocusLock) {
                if (voiceVideoLease) {
                    scheduleVoiceLeaseTimeoutLocked(
                            open ? VOICE_LEASE_ACTIVE_MS : VOICE_LEASE_POST_MIC_MS,
                            open ? "mic active timeout" : "post-mic timeout");
                }
            }
        } else if (msgType == 0x8004) {
            // MediaAckIndication - ignore cleanly
        }
    }

    private void setMicOpen(boolean open) {
        synchronized (micSource) {
            if (closed) return;
            if (open) {
                micActive = true;
                if (callbacks != null) callbacks.onMicState(true, 0f);
                micSource.start(new MicSource.FrameSink() {
                    @Override public void onMicPcm(byte[] pcm, int len) {
                        if (closed || !encrypted) return;
                        try {
                            byte[] frame = new byte[8 + len];
                            long tsUs = System.nanoTime() / 1000L;
                            for (int i = 7; i >= 0; i--) {
                                frame[i] = (byte) (tsUs & 0xffL);
                                tsUs >>>= 8;
                            }
                            System.arraycopy(pcm, 0, frame, 8, len);
                            transport.sendMessageDroppable(ServiceDiscovery.CH_MIC, 0x0000, frame, true, false);
                        } catch (Exception ignored) { }
                    }

                    @Override public void onMicLevel(float level) {
                        if (!closed && micActive && callbacks != null) callbacks.onMicState(true, level);
                    }
                });
            } else {
                micSource.stop();
                micActive = false;
                if (callbacks != null) callbacks.onMicState(false, 0f);
            }
        }
    }

    private void handleControl(int msgType, byte[] body) throws Exception {
        switch (msgType) {
            case MSG_VERSION_RESP: {
                int maj = body.length >= 2 ? ((body[0] & 0xff) << 8) | (body[1] & 0xff) : -1;
                int min = body.length >= 4 ? ((body[2] & 0xff) << 8) | (body[3] & 0xff) : -1;
                int st = body.length >= 6 ? ((body[4] & 0xff) << 8) | (body[5] & 0xff) : -1;
                Log.i(TAG, "VersionResponse " + maj + "." + min + " status=" + st + " -> starting TLS");
                byte[] out = tls.stepHandshake(null);
                if (out.length > 0) transport.sendMessage(0, MSG_SSL_HANDSHAKE, out, false, false);
                break;
            }
            case MSG_SSL_HANDSHAKE: {
                byte[] out = tls.stepHandshake(body);
                if (out.length > 0) transport.sendMessage(0, MSG_SSL_HANDSHAKE, out, false, false);
                if (tls.isHandshakeFinished()) {
                    Log.i(TAG, "TLS handshake complete");
                    encrypted = true;
                    transport.setTls(tls);
                    byte[] authOk = new ProtoWire.Writer(8).varintField(1, 0).toByteArray();
                    transport.sendMessage(0, MSG_AUTH_COMPLETE, authOk, false, false);
                    transport.startAsyncTx();
                    startPingLoop();
                }
                break;
            }
            case MSG_SERVICE_DISC_REQ:
                Log.i(TAG, "ServiceDiscoveryRequest -> sending AAP v1.6 capabilities (bt=" + btMac
                        + " dpi=" + density + " dock=" + driverPos + " res=" + touchW + "x" + touchH + " fps=" + videoFps + ")");
                transport.sendMessage(0, MSG_SERVICE_DISC_RESP,
                        ServiceDiscovery.buildResponse(btMac, density, driverPos, videoRes, videoFps), true, false);
                sessionReady = true;
                transport.setReadTimeout(15_000);
                callbacks.onSessionReady();
                break;
            case MSG_CHANNEL_OPEN_REQ: {
                int targetCh = 0;
                ProtoWire.Reader r = new ProtoWire.Reader(body);
                while (r.hasRemaining()) {
                    int tag = r.readTag();
                    if ((tag >>> 3) == 2 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                        targetCh = (int) r.readVarint();
                        break;
                    } else if (!r.skip(tag & 7)) break;
                }
                byte[] openResp = new ProtoWire.Writer(8).varintField(1, 0).toByteArray(); // STATUS_SUCCESS
                transport.sendMessage(targetCh, MSG_CHANNEL_OPEN_RESP, openResp, true, true);
                break;
            }
            case MSG_PING_REQ:
                transport.sendMessage(0, MSG_PING_RESP, body, true, false);
                break;
            case MSG_PING_RESP:
                lastRxElapsedMs = elapsedMs();
                break;
            case MSG_NAV_FOCUS_REQ:
                transport.sendMessage(0, MSG_NAV_FOCUS_RESP,
                        new ProtoWire.Writer(8).varintField(1, 2).toByteArray(), true, false); // NAV_FOCUS_PROJECTED
                break;
            case MSG_AUDIO_FOCUS_REQ:
                // Request: 1=GAIN, 2=GAIN_TRANSIENT, 3=GAIN_NAVI, 4=RELEASE
                // State: 1=GAIN, 2=GAIN_TRANSIENT, 3=LOSS, 7=GAIN_TRANSIENT_GUIDANCE_ONLY
                int reqType = 1;
                ProtoWire.Reader ar = new ProtoWire.Reader(body);
                while (ar.hasRemaining()) {
                    int tag = ar.readTag();
                    if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                        reqType = (int) ar.readVarint();
                        break;
                    } else if (!ar.skip(tag & 7)) break;
                }
                int granted = reqType == 4 ? 3 /* LOSS */
                        : reqType == 3 ? 7 /* GAIN_TRANSIENT_GUIDANCE_ONLY */
                        : reqType == 2 ? 2 /* GAIN_TRANSIENT */
                        : 1 /* GAIN */;
                if (reqType == 4) audioSink.onAudioFocusRelease();
                Log.i(TAG, "AudioFocusReq reqType=" + reqType + " -> granted=" + granted);
                transport.sendMessage(0, MSG_AUDIO_FOCUS_RESP,
                        new ProtoWire.Writer(12).varintField(1, granted).boolField(2, false).toByteArray(),
                        true, false);
                break;
            case MSG_SHUTDOWN_REQ:
                shutdownByPeer = true;
                try {
                    transport.sendMessageAndFlush(0, MSG_SHUTDOWN_RESP, new byte[0], true, false, 150L);
                } catch (Exception ignored) { }
                close();
                notifySessionEndedOnce("phone shutdown");
                break;
            case MSG_VOICE_SESSION_NOTIFY: {
                int status = 0;
                ProtoWire.Reader vr = new ProtoWire.Reader(body);
                while (vr.hasRemaining()) {
                    int tag = vr.readTag();
                    if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                        status = (int) vr.readVarint();
                        break;
                    } else if (!vr.skip(tag & 7)) break;
                }
                Log.i(TAG, "VoiceSessionNotification status=" + status);
                if (status == 1) {
                    synchronized (videoFocusLock) {
                        if (voiceVideoLease) {
                            scheduleVoiceLeaseTimeoutLocked(VOICE_LEASE_ACTIVE_MS, "voice active timeout");
                        }
                    }
                    if (callbacks != null && !micActive) callbacks.onMicState(true, 0f);
                } else if (status == 2) {
                    setMicOpen(false);
                    releaseVoiceVideoLease("voice session ended");
                }
                break;
            }
            default:
                break;
        }
    }

    private void handleVideo(int msgType, byte[] body) throws Exception {
        if (msgType == MSG_MEDIA_SETUP_REQ) {
            byte[] cfg = new ProtoWire.Writer(16)
                    .varintField(1, 2) // STATUS_READY
                    .varintField(2, maxUnackedForChannel(ServiceDiscovery.CH_VIDEO)) // max_unacked
                    .varintField(3, 0)
                    .toByteArray();
            transport.sendMessage(ServiceDiscovery.CH_VIDEO, MSG_MEDIA_SETUP_RESP, cfg, true, false);
            synchronized (videoFocusLock) {
                videoSetupDone = true;
                Log.i(TAG, "CH_VIDEO setup ready (videoProjected=" + videoProjected + ")");
                if (videoProjected) {
                    sendVideoFocusLocked(true, true);
                }
            }
        } else if (msgType == 0x8001) {
            setChannelSession(ServiceDiscovery.CH_VIDEO, parseSessionId(body));
            Log.i(TAG, "CH_VIDEO start session=" + channelSessions[ServiceDiscovery.CH_VIDEO]);
        } else if (msgType == 0x8002) {
            Log.i(TAG, "CH_VIDEO stop");
            if (callbacks != null) callbacks.onVideoStopped();
        } else if (msgType == MSG_VIDEO_FOCUS_REQ) {
            int mode = 1;
            int reason = 0;
            ProtoWire.Reader vr = new ProtoWire.Reader(body);
            while (vr.hasRemaining()) {
                int tag = vr.readTag();
                int f = tag >>> 3, w = tag & 7;
                if (f == 2 && w == ProtoWire.WIRE_VARINT) mode = (int) vr.readVarint();
                else if (f == 3 && w == ProtoWire.WIRE_VARINT) reason = (int) vr.readVarint();
                else if (!vr.skip(w)) break;
            }
            Log.i(TAG, "CH_VIDEO focus req mode=" + mode + " reason=" + reason + " projected=" + videoProjected);
            // VideoFocusMode: 1=PROJECTED, 2=NATIVE, 3=NATIVE_TRANSIENT
            // VideoFocusReason: 0=UNKNOWN, 2=PHONE_SCREEN_OFF, 3=LAUNCH_NATIVE
            if (mode == 2 || mode == 3 || reason == 3) {
                synchronized (videoFocusLock) {
                    videoProjected = false;
                    voiceVideoLease = false;
                    cancelVoiceLeaseTimeoutLocked();
                    sendVideoFocusLocked(false, false);
                }
                callbacks.onExitToHome();
            } else {
                synchronized (videoFocusLock) {
                    boolean grant = shouldGrantVideoFocus(videoProjected, voiceVideoLease);
                    sendVideoFocusLocked(grant, false);
                }
            }
        }
    }

    private static int parseSessionId(byte[] body) {
        ProtoWire.Reader r = new ProtoWire.Reader(body);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRE_VARINT) {
                return (int) r.readVarint();
            } else if (!r.skip(tag & 7)) break;
        }
        return 0;
    }

    private void sendInitialSensors() throws Exception {
        byte[] drv = new ProtoWire.Writer(16)
                .msgField(13, new ProtoWire.Writer(8).varintField(1, 0)) // driving_status = UNRESTRICTED
                .toByteArray();
        transport.sendMessage(ServiceDiscovery.CH_SENSOR, MSG_SENSOR_EVENT, drv, true, false);
        sendNightMode(nightMode, true);
    }

    private void startPingLoop() {
        pingExec.scheduleAtFixedRate(() -> {
            if (closed || !encrypted) return;
            long silenceMs = elapsedMs() - lastRxElapsedMs;
            if (silenceMs > 15_000L) {
                Log.w(TAG, "No RX from phone for " + silenceMs + " ms; closing stale session");
                close();
                notifySessionEndedOnce("ping timeout");
                return;
            }
            try {
                byte[] ping = new ProtoWire.Writer(16).varintField(1, System.currentTimeMillis()).toByteArray();
                transport.sendMessage(0, MSG_PING_REQ, ping, true, false);
            } catch (Exception e) {
                close();
                notifySessionEndedOnce("ping failed");
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }
}
