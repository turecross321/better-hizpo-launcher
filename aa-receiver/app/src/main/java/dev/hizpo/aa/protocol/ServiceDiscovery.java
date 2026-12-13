package dev.hizpo.aa.protocol;

import dev.hizpo.aa.ProtoWire;

/**
 * Builds the AAP v1.6+ ServiceDiscoveryResponse for K2401 (1024x600 panel, 60 fps H.264,
 * 48kHz/16kHz PCM audio, 16kHz mic, NavStatus 0x8003..0x8007, MediaStatus, PhoneStatus).
 */
public final class ServiceDiscovery {
    public static final int CH_CONTROL = 0;
    public static final int CH_SENSOR = 1;
    public static final int CH_VIDEO = 2;
    public static final int CH_INPUT = 3;
    public static final int CH_AUDIO_MEDIA = 4;
    public static final int CH_AUDIO_GUIDANCE = 5;
    public static final int CH_AUDIO_SYSTEM = 6;
    public static final int CH_MIC = 7;
    public static final int CH_NAV_STATUS = 8;
    public static final int CH_MEDIA_STATUS = 9;
    public static final int CH_PHONE_STATUS = 10;
    public static final int CH_BLUETOOTH = 11;

    private ServiceDiscovery() {}

    public static byte[] buildResponse(String btMac) {
        return buildResponse(btMac, 220, 0, 2, 1);
    }

    public static int videoWidth(int res) {
        return res == 1 ? 800 : (res == 3 ? 1920 : 1280);
    }

    public static int videoHeight(int res) {
        return res == 1 ? 480 : (res == 3 ? 1080 : 720);
    }

    public static byte[] buildResponse(String btMac, int density, int driverPos, int res, int fps) {
        int dpi = density >= 120 && density <= 360 ? density : 220;
        int pos = driverPos == 1 ? 1 : 0;
        int r = (res >= 1 && res <= 3) ? res : 2;
        int f = (fps == 2) ? 2 : 1;
        ProtoWire.Writer root = new ProtoWire.Writer(1024);

        // 1: repeated Service services
        root.msgField(1, sensorService());
        root.msgField(1, videoService(dpi, r, f));
        root.msgField(1, inputService(videoWidth(r), videoHeight(r)));
        root.msgField(1, audioService(CH_AUDIO_MEDIA, 3 /* AUDIO_STREAM_MEDIA */, 48000, 16, 2));
        root.msgField(1, audioService(CH_AUDIO_GUIDANCE, 1 /* AUDIO_STREAM_GUIDANCE */, 16000, 16, 1));
        root.msgField(1, audioService(CH_AUDIO_SYSTEM, 2 /* AUDIO_STREAM_SYSTEM_AUDIO */, 16000, 16, 1));
        root.msgField(1, micService());
        root.msgField(1, navStatusService());
        root.msgField(1, emptyService(CH_MEDIA_STATUS, 9 /* media_playback_service */));
        root.msgField(1, emptyService(CH_PHONE_STATUS, 10 /* phone_status_service */));
        if (btMac != null && !btMac.isEmpty()) {
            root.msgField(1, bluetoothService(btMac));
        }

        // Head unit info
        root.stringField(2, "Peugeot");           // make
        root.stringField(3, "206 CC");            // model
        root.stringField(4, "2006");              // year
        root.stringField(5, "206-AA-01");         // vehicle_id
        root.varintField(6, pos);                 // driver_position = 0 LEFT, 1 RIGHT (controls dock side)
        root.stringField(7, "206 Home");          // head_unit_make
        root.stringField(8, "K2401");             // head_unit_model
        root.stringField(9, "1.0");               // sw_build
        root.stringField(10, "1.0");              // sw_version
        root.boolField(11, true);                 // can_play_native_media_during_vr
        root.boolField(12, false);                // hide_clock
        return root.toByteArray();
    }

    private static ProtoWire.Writer sensorService() {
        ProtoWire.Writer s = new ProtoWire.Writer(64);
        // SensorType: 13=DRIVING_STATUS_DATA, 10=NIGHT_MODE_DATA
        s.msgField(1, new ProtoWire.Writer(8).varintField(1, 13));
        s.msgField(1, new ProtoWire.Writer(8).varintField(1, 10));
        return new ProtoWire.Writer(80).varintField(1, CH_SENSOR).msgField(2, s);
    }

    private static ProtoWire.Writer videoService(int density, int res, int fps) {
        ProtoWire.Writer cfg1 = new ProtoWire.Writer(48)
                .varintField(1, res)  // 1=800x480, 2=1280x720, 3=1920x1080
                .varintField(2, fps)  // 1=60fps, 2=30fps
                .varintField(3, 0)    // width_margin = 0 (fullscreen)
                .varintField(4, 0)    // height_margin = 0 (fullscreen)
                .varintField(5, density)
                .varintField(6, 0);   // decoder_additional_depth
        ProtoWire.Writer sink = new ProtoWire.Writer(128)
                .varintField(1, 3)    // MEDIA_CODEC_VIDEO_H264_BP
                .msgField(4, cfg1)
                .boolField(5, true);  // available_while_in_call
        return new ProtoWire.Writer(144).varintField(1, CH_VIDEO).msgField(3, sink);
    }

    private static ProtoWire.Writer inputService(int width, int height) {
        ProtoWire.Writer ts = new ProtoWire.Writer(24)
                .varintField(1, width)
                .varintField(2, height)
                .varintField(3, 1);   // CAPACITIVE (1)
        ProtoWire.Writer in = new ProtoWire.Writer(80);
        int[] keys = {3, 4, 5, 6, 84, 85, 87, 88, 126, 127, 231, 0x10001, 0x10002, 0x10004};
        for (int k : keys) in.varintField(1, k);
        in.msgField(2, ts);
        return new ProtoWire.Writer(80).varintField(1, CH_INPUT).msgField(4, in);
    }

    private static ProtoWire.Writer audioService(int ch, int streamType, int rateHz, int bits, int channels) {
        ProtoWire.Writer cfg = new ProtoWire.Writer(24)
                .varintField(1, rateHz)
                .varintField(2, bits)
                .varintField(3, channels);
        ProtoWire.Writer sink = new ProtoWire.Writer(48)
                .varintField(1, 1) // MEDIA_CODEC_AUDIO_PCM
                .varintField(2, streamType)
                .msgField(3, cfg)
                .boolField(5, true);
        return new ProtoWire.Writer(64).varintField(1, ch).msgField(3, sink);
    }

    private static ProtoWire.Writer micService() {
        ProtoWire.Writer cfg = new ProtoWire.Writer(24)
                .varintField(1, 16000)
                .varintField(2, 16)
                .varintField(3, 1);
        ProtoWire.Writer src = new ProtoWire.Writer(32)
                .varintField(1, 1) // MEDIA_CODEC_AUDIO_PCM
                .msgField(2, cfg)
                .boolField(3, true);
        return new ProtoWire.Writer(48).varintField(1, CH_MIC).msgField(5, src);
    }

    private static ProtoWire.Writer navStatusService() {
        ProtoWire.Writer imgOpts = new ProtoWire.Writer(16)
                .varintField(1, 128) // width
                .varintField(2, 128) // height
                .varintField(3, 32); // colour_depth_bits
        ProtoWire.Writer nav = new ProtoWire.Writer(32)
                .varintField(1, 500) // minimum_interval_ms
                .varintField(2, 2)   // INSTRUMENT_CLUSTER_TYPE_ENUM (also triggers 0x8006/0x8007 in AAP 1.6+)
                .msgField(3, imgOpts);
        return new ProtoWire.Writer(48).varintField(1, CH_NAV_STATUS).msgField(8, nav);
    }

    private static ProtoWire.Writer bluetoothService(String btMac) {
        ProtoWire.Writer bt = new ProtoWire.Writer(32)
                .stringField(1, btMac)
                .varintField(2, 1)  // OOB
                .varintField(2, 2); // NUMERIC_COMPARISON
        return new ProtoWire.Writer(48).varintField(1, CH_BLUETOOTH).msgField(6, bt);
    }

    private static ProtoWire.Writer emptyService(int ch, int fieldNum) {
        return new ProtoWire.Writer(16)
                .varintField(1, ch)
                .msgField(fieldNum, new ProtoWire.Writer(4));
    }
}
