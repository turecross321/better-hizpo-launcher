package dev.hizpo.aa.protocol;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Hardware-accelerated H.264 decoder (OMX.allwinner.video.decoder.avc) rendering directly
 * onto ProjectionActivity's SurfaceView Surface for locked 60 fps.
 */
public final class VideoDecoder {
    private static final String TAG = "206VideoDec";

    private final Object codecLock = new Object();
    private MediaCodec codec;
    private volatile Surface surface;
    private byte[] lastConfig;
    private int width = 1280;
    private int height = 720;
    private volatile boolean running;
    private volatile boolean waitingForKeyframe = true;
    private Thread drainThread;
    private volatile Runnable onKeyframeNeeded;

    public void setOnKeyframeNeeded(Runnable cb) {
        this.onKeyframeNeeded = cb;
    }

    public synchronized void setSurface(Surface s) {
        this.surface = s;
        if (s == null) {
            stopCodecLocked();
        } else if (lastConfig != null) {
            startCodecLocked(s, lastConfig);
        }
    }

    public synchronized void onConfig(byte[] csd, int w, int h) {
        if (csd == null || csd.length == 0) return;
        this.width = w > 0 ? w : 1280;
        this.height = h > 0 ? h : 720;
        this.lastConfig = csd;
        if (surface != null) {
            if (codec == null) startCodecLocked(surface, csd);
            else feedBuffer(csd, 0, csd.length, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
        }
    }

    public void onFrame(byte[] nal, long ptsUs) {
        if (nal == null) return;
        onFrame(nal, 0, nal.length, ptsUs);
    }

    public void onFrame(byte[] nal, int off, int len, long ptsUs) {
        if (nal == null || len <= 0 || off + len > nal.length || codec == null) return;
        if (waitingForKeyframe) {
            if (!containsIdr(nal, off, len)) return;
            waitingForKeyframe = false;
        }
        feedBuffer(nal, off, len, ptsUs, 0);
    }

    private static boolean containsIdr(byte[] nal, int off, int len) {
        int limit = off + Math.min(len - 4, 128);
        for (int i = off; i <= limit; i++) {
            if (nal[i] == 0 && nal[i + 1] == 0) {
                int hdr = -1;
                if (nal[i + 2] == 1) hdr = nal[i + 3] & 0x1f;
                else if (nal[i + 2] == 0 && i + 4 < off + len && nal[i + 3] == 1) hdr = nal[i + 4] & 0x1f;
                if (hdr == 5) return true;
            }
        }
        return false;
    }

    public synchronized void release() {
        surface = null;
        stopCodecLocked();
    }

    private void startCodecLocked(Surface s, byte[] csd) {
        stopCodecLocked();
        waitingForKeyframe = true;
        try {
            MediaCodec mc;
            try {
                mc = MediaCodec.createByCodecName("OMX.allwinner.video.decoder.avc");
            } catch (Exception e) {
                mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            }
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            mc.configure(fmt, s, null, 0);
            mc.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            mc.start();
            codec = mc;
            running = true;
            final MediaCodec decoder = mc;
            drainThread = new Thread(() -> drainLoop(decoder), "206VideoDrain");
            drainThread.start();
            Log.i(TAG, "Hardware H.264 decoder started (" + width + "x" + height + ")");
        } catch (Exception e) {
            Log.w(TAG, "Failed to start H.264 decoder: " + e);
            stopCodecLocked();
        }
    }

    private void stopCodecLocked() {
        running = false;
        Thread dt = drainThread;
        drainThread = null;
        if (dt != null) {
            dt.interrupt();
            try { dt.join(200L); } catch (InterruptedException ignored) { }
        }
        synchronized (codecLock) {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
                codec = null;
            }
        }
    }

    private void feedBuffer(byte[] data, int off, int len, long ptsUs, int flags) {
        synchronized (codecLock) {
            MediaCodec mc = codec;
            if (mc == null) return;
            try {
                int idx = mc.dequeueInputBuffer(10_000L);
                if (idx < 0) {
                    if (flags == 0) {
                        waitingForKeyframe = true;
                        Runnable cb = onKeyframeNeeded;
                        if (cb != null) cb.run();
                    }
                    return;
                }
                ByteBuffer buf = mc.getInputBuffer(idx);
                if (buf == null) return;
                buf.clear();
                int putLen = Math.min(len, buf.remaining());
                buf.put(data, off, putLen);
                mc.queueInputBuffer(idx, 0, putLen, ptsUs, flags);
            } catch (IllegalStateException ignored) { }
        }
    }

    private void drainLoop(MediaCodec mc) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = mc.dequeueOutputBuffer(info, 16_000L);
                if (idx >= 0) {
                    mc.releaseOutputBuffer(idx, surface != null);
                }
            } catch (IllegalStateException e) {
                break;
            }
        }
    }
}
