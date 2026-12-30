package dev.hizpo.aa.protocol;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Hardware-accelerated H.264 decoder (OMX.allwinner.video.decoder.avc with platform fallback)
 * rendering directly onto the projection Surface for locked 60 fps.
 */
public final class VideoDecoder {
    private static final String TAG = "206VideoDec";
    private static final long KEYFRAME_WAIT_BEFORE_REQ_MS = 300L;
    private static final long KEYFRAME_REQ_COOLDOWN_MS = 1500L;
    private static final int INPUT_QUEUE_CAPACITY = 32;

    private static final class VideoPacket {
        final boolean isConfig;
        final byte[] data;
        final int off;
        final int len;
        final int w;
        final int h;
        final long ptsUs;

        private VideoPacket(boolean isConfig, byte[] data, int off, int len, int w, int h, long ptsUs) {
            this.isConfig = isConfig;
            this.data = data;
            this.off = off;
            this.len = len;
            this.w = w;
            this.h = h;
            this.ptsUs = ptsUs;
        }

        static VideoPacket config(byte[] csd, int w, int h) {
            return new VideoPacket(true, csd, 0, csd.length, w, h, 0L);
        }

        static VideoPacket frame(byte[] data, int off, int len, long ptsUs) {
            return new VideoPacket(false, data, off, len, 0, 0, ptsUs);
        }
    }

    private final Object codecLock = new Object();
    private final Object feedThreadLock = new Object();
    private final ArrayBlockingQueue<VideoPacket> inputQueue = new ArrayBlockingQueue<>(INPUT_QUEUE_CAPACITY);
    private MediaCodec codec;
    private volatile Surface surface;
    private boolean ownedSurface;
    private byte[] lastConfig;
    private byte[] lastSps;
    private byte[] lastPps;
    private int width = 1280;
    private int height = 720;
    private volatile boolean running;
    private volatile boolean released;
    private volatile boolean waitingForKeyframe = true;
    private volatile long waitingKeyframeSinceMs;
    private volatile long lastKeyframeReqMs;
    private volatile boolean firstFrameLogged;
    private Thread drainThread;
    private volatile Thread feedThread;
    private volatile Runnable onKeyframeNeeded;

    public void setOnKeyframeNeeded(Runnable cb) {
        this.onKeyframeNeeded = cb;
    }

    public synchronized void setSurface(Surface s) {
        setSurface(s, false);
    }

    public synchronized void setSurface(Surface s, boolean takeOwnership) {
        if (s != null && !s.isValid()) {
            Log.w(TAG, "Ignoring invalid Surface");
            if (takeOwnership) {
                try { s.release(); } catch (Exception ignored) { }
            }
            s = null;
            takeOwnership = false;
        }
        if (s != null && s == this.surface && codec != null) {
            return;
        }
        Surface prevSurface = this.surface;
        boolean prevOwned = this.ownedSurface;
        this.surface = s;
        this.ownedSurface = takeOwnership;
        if (s == null) {
            inputQueue.clear();
            stopCodecLocked();
            releaseOwnedSurface(prevSurface, prevOwned);
            return;
        }
        if (codec != null) {
            boolean switched = false;
            synchronized (codecLock) {
                if (codec != null) {
                    try {
                        codec.setOutputSurface(s);
                        switched = true;
                        Log.i(TAG, "Switched H.264 decoder output Surface in place");
                    } catch (Exception e) {
                        Log.w(TAG, "setOutputSurface failed, restarting decoder: " + e);
                    }
                }
            }
            if (switched) {
                releaseOwnedSurface(prevSurface, prevOwned);
                return;
            }
        }
        if (lastConfig != null) {
            startCodecLocked(s, lastConfig);
        } else {
            stopCodecLocked();
        }
        releaseOwnedSurface(prevSurface, prevOwned);
    }

    private static void releaseOwnedSurface(Surface s, boolean owned) {
        if (owned && s != null) {
            try { s.release(); } catch (Exception ignored) { }
        }
    }

    public void onStreamStopped() {
        inputQueue.clear();
        waitingForKeyframe = true;
        waitingKeyframeSinceMs = 0L;
    }

    public void onConfig(byte[] csd, int w, int h) {
        if (released || csd == null || csd.length == 0) return;
        ensureFeederStarted();
        VideoPacket pkt = VideoPacket.config(Arrays.copyOf(csd, csd.length), w, h);
        if (!inputQueue.offer(pkt)) {
            // Drop stale non-config frames so config always enters
            while (!inputQueue.offer(pkt)) {
                VideoPacket head = inputQueue.peek();
                if (head == null) break;
                if (!head.isConfig) {
                    inputQueue.poll();
                } else {
                    inputQueue.clear();
                }
            }
        }
    }

    public void onFrame(byte[] nal, long ptsUs) {
        if (nal == null) return;
        onFrame(nal, 0, nal.length, ptsUs);
    }

    public void onFrame(byte[] nal, int off, int len, long ptsUs) {
        if (released || nal == null || off < 0 || len <= 0 || off + len > nal.length) return;
        Surface s = this.surface;
        if (s == null || !s.isValid()) return;
        ensureFeederStarted();
        byte[] copy = Arrays.copyOfRange(nal, off, off + len);
        enqueueFramePacket(VideoPacket.frame(copy, 0, copy.length, ptsUs));
    }

    /**
     * Zero-copy enqueue for callers that hand over exclusive ownership of {@code nal}
     * (e.g., freshly decrypted AAP frame payload from {@link AaSession}).
     */
    public void onFrameOwned(byte[] nal, int off, int len, long ptsUs) {
        if (released || nal == null || off < 0 || len <= 0 || off + len > nal.length) return;
        Surface s = this.surface;
        if (s == null || !s.isValid()) return;
        ensureFeederStarted();
        enqueueFramePacket(VideoPacket.frame(nal, off, len, ptsUs));
    }

    private void enqueueFramePacket(VideoPacket pkt) {
        if (!inputQueue.offer(pkt)) {
            waitingForKeyframe = true;
            if (this.surface != null) {
                maybeRequestKeyframe();
            }
        }
    }

    private void ensureFeederStarted() {
        if (feedThread != null || released) return;
        synchronized (feedThreadLock) {
            if (feedThread == null && !released) {
                feedThread = new Thread(this::feedLoop, "206VideoFeed");
                feedThread.start();
            }
        }
    }

    private void feedLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) { }
        while (!released) {
            try {
                VideoPacket pkt = inputQueue.take();
                if (released) break;
                if (pkt.isConfig) {
                    synchronized (this) {
                        if (!released) {
                            applyConfigLocked(pkt.data, pkt.w, pkt.h);
                        }
                    }
                } else {
                    applyFrame(pkt.data, pkt.off, pkt.len, pkt.ptsUs);
                }
            } catch (InterruptedException e) {
                if (released) break;
            }
        }
    }

    private void applyConfigLocked(byte[] csd, int w, int h) {
        int nextW = w > 0 ? w : 1280;
        int nextH = h > 0 ? h : 720;
        boolean dimsChanged = (nextW != this.width || nextH != this.height);
        this.width = nextW;
        this.height = nextH;

        byte[] sps = extractNalUnit(csd, 0, csd.length, 7);
        byte[] pps = extractNalUnit(csd, 0, csd.length, 8);
        if (sps != null) this.lastSps = sps;
        if (pps != null) this.lastPps = pps;
        if (this.lastSps != null && this.lastPps != null) {
            this.lastConfig = concat(this.lastSps, this.lastPps);
        } else {
            this.lastConfig = Arrays.copyOf(csd, csd.length);
        }

        Surface s = this.surface;
        if (s != null && s.isValid()) {
            if (codec == null || dimsChanged) {
                startCodecLocked(s, this.lastConfig);
            } else {
                feedBuffer(csd, 0, csd.length, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
            }
        }
    }

    private void applyFrame(byte[] nal, int off, int len, long ptsUs) {
        if (codec == null) {
            Surface s = this.surface;
            if (s != null && s.isValid()) {
                byte[] inlineSps = extractNalUnit(nal, off, len, 7);
                byte[] inlinePps = extractNalUnit(nal, off, len, 8);
                if (inlineSps != null && inlinePps != null) {
                    synchronized (this) {
                        if (!released) {
                            applyConfigLocked(concat(inlineSps, inlinePps), width, height);
                        }
                    }
                } else if (lastConfig != null) {
                    synchronized (this) {
                        if (!released && codec == null && this.surface != null && this.surface.isValid() && lastConfig != null) {
                            startCodecLocked(this.surface, lastConfig);
                        }
                    }
                }
            }
            if (codec == null) return;
        }
        if (this.surface == null) return;
        if (waitingForKeyframe) {
            if (!containsIdr(nal, off, len)) {
                maybeRequestKeyframe();
                return;
            }
            waitingForKeyframe = false;
            waitingKeyframeSinceMs = 0L;
        }
        feedBuffer(nal, off, len, ptsUs, 0);
    }

    private void maybeRequestKeyframe() {
        long now = elapsedMs();
        if (waitingKeyframeSinceMs == 0L) {
            waitingKeyframeSinceMs = now;
            return;
        }
        if (now - waitingKeyframeSinceMs < KEYFRAME_WAIT_BEFORE_REQ_MS) return;
        if (now - lastKeyframeReqMs < KEYFRAME_REQ_COOLDOWN_MS) return;
        lastKeyframeReqMs = now;
        Log.i(TAG, "Waiting for IDR keyframe; requesting focus refresh");
        Runnable cb = onKeyframeNeeded;
        if (cb != null) cb.run();
    }

    static boolean containsIdr(byte[] nal, int off, int len) {
        if (nal == null || off < 0 || len < 4 || off + len > nal.length) return false;
        int end = off + len;
        int limit = end - 4;
        for (int i = off; i <= limit; i++) {
            if (nal[i] == 0 && nal[i + 1] == 0) {
                int hdr = -1;
                if (nal[i + 2] == 1) {
                    hdr = nal[i + 3] & 0x1f;
                } else if (nal[i + 2] == 0 && i + 4 < end && nal[i + 3] == 1) {
                    hdr = nal[i + 4] & 0x1f;
                }
                if (hdr == 5) return true;
            }
        }
        return false;
    }

    /**
     * Extracts the first Annex-B NAL unit of {@code targetType} (including its start code), or null.
     */
    static byte[] extractNalUnit(byte[] data, int off, int len, int targetType) {
        if (data == null || off < 0 || len < 4 || off + len > data.length) return null;
        int end = off + len;
        int i = off;
        while (i <= end - 4) {
            int scLen = startCodeLen(data, i, end);
            if (scLen > 0) {
                int nalType = data[i + scLen] & 0x1f;
                int next = findNextStartCode(data, i + scLen, end);
                if (nalType == targetType) {
                    return Arrays.copyOfRange(data, i, next);
                }
                i = next;
            } else {
                i++;
            }
        }
        return null;
    }

    private static int startCodeLen(byte[] data, int pos, int end) {
        if (pos + 3 < end && data[pos] == 0 && data[pos + 1] == 0) {
            if (data[pos + 2] == 1) return 3;
            if (pos + 4 < end && data[pos + 2] == 0 && data[pos + 3] == 1) return 4;
        }
        return 0;
    }

    private static int findNextStartCode(byte[] data, int from, int end) {
        for (int i = from; i <= end - 3; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) return i;
                if (i + 3 < end && data[i + 2] == 0 && data[i + 3] == 1) return i;
            }
        }
        return end;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    public synchronized void resetSession() {
        inputQueue.clear();
        stopCodecLocked();
        lastConfig = null;
        lastSps = null;
        lastPps = null;
        waitingForKeyframe = true;
        waitingKeyframeSinceMs = 0L;
        lastKeyframeReqMs = 0L;
        firstFrameLogged = false;
    }

    public synchronized void release() {
        released = true;
        Thread ft;
        synchronized (feedThreadLock) {
            ft = feedThread;
            feedThread = null;
        }
        if (ft != null) {
            ft.interrupt();
            try { ft.join(250L); } catch (InterruptedException ignored) { }
        }
        inputQueue.clear();
        Surface prev = surface;
        boolean prevOwned = ownedSurface;
        surface = null;
        ownedSurface = false;
        resetSession();
        releaseOwnedSurface(prev, prevOwned);
    }

    private MediaFormat buildFormat(byte[] csd) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        if (lastSps != null && lastPps != null) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(lastSps));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(lastPps));
        } else if (csd != null && csd.length > 0) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
        }
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(width * height, 512 * 1024));
        return fmt;
    }

    private MediaCodec createAndStartCodec(Surface s, byte[] csd, boolean preferAllwinner) throws Exception {
        MediaCodec mc = preferAllwinner
                ? MediaCodec.createByCodecName("OMX.allwinner.video.decoder.avc")
                : MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            mc.configure(buildFormat(csd), s, null, 0);
            mc.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            mc.start();
            return mc;
        } catch (Exception e) {
            try { mc.release(); } catch (Exception ignored) { }
            throw e;
        }
    }

    private void startCodecLocked(Surface s, byte[] csd) {
        stopCodecLocked();
        waitingForKeyframe = true;
        waitingKeyframeSinceMs = elapsedMs();
        firstFrameLogged = false;
        try {
            MediaCodec mc;
            String codecTag;
            try {
                mc = createAndStartCodec(s, csd, true);
                codecTag = "OMX.allwinner.video.decoder.avc";
            } catch (Exception hwErr) {
                Log.w(TAG, "Allwinner H.264 decoder failed, falling back to default AVC: " + hwErr);
                mc = createAndStartCodec(s, csd, false);
                codecTag = "default AVC";
            }
            codec = mc;
            running = true;
            final MediaCodec decoder = mc;
            drainThread = new Thread(() -> drainLoop(decoder), "206VideoDrain");
            drainThread.start();
            Log.i(TAG, "H.264 decoder started (" + codecTag + ", " + width + "x" + height + ")");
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
            try { dt.join(250L); } catch (InterruptedException ignored) { }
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
                        waitingKeyframeSinceMs = elapsedMs();
                        long now = elapsedMs();
                        if (now - lastKeyframeReqMs >= KEYFRAME_REQ_COOLDOWN_MS) {
                            lastKeyframeReqMs = now;
                            Runnable cb = onKeyframeNeeded;
                            if (cb != null) cb.run();
                        }
                    }
                    return;
                }
                ByteBuffer buf = mc.getInputBuffer(idx);
                if (buf == null) return;
                buf.clear();
                if (len > buf.remaining()) {
                    Log.w(TAG, "Dropping oversized H.264 buffer (" + len + " > " + buf.remaining() + ")");
                    mc.queueInputBuffer(idx, 0, 0, 0L, 0);
                    if (flags == 0) {
                        waitingForKeyframe = true;
                        waitingKeyframeSinceMs = elapsedMs();
                    }
                    return;
                }
                buf.put(data, off, len);
                mc.queueInputBuffer(idx, 0, len, ptsUs, flags);
            } catch (IllegalStateException e) {
                Log.w(TAG, "feedBuffer codec error, will restart: " + e);
                invalidateDeadCodec(mc);
            }
        }
    }

    private void drainLoop(MediaCodec mc) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = mc.dequeueOutputBuffer(info, 16_000L);
                if (idx >= 0) {
                    boolean render = surface != null;
                    mc.releaseOutputBuffer(idx, render);
                    if (render && !firstFrameLogged) {
                        firstFrameLogged = true;
                        Log.i(TAG, "First H.264 frame rendered (" + width + "x" + height + ")");
                    }
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try {
                        Log.i(TAG, "Decoder output format: " + mc.getOutputFormat());
                    } catch (IllegalStateException ignored) { }
                }
            } catch (IllegalStateException e) {
                Log.w(TAG, "drainLoop codec error, marking for restart: " + e);
                invalidateDeadCodec(mc);
                break;
            }
        }
    }

    private void invalidateDeadCodec(MediaCodec mc) {
        synchronized (codecLock) {
            if (codec == mc) {
                codec = null;
                waitingForKeyframe = true;
                waitingKeyframeSinceMs = elapsedMs();
                try { mc.release(); } catch (Exception ignored) { }
            }
        }
    }

    private static long elapsedMs() {
        long t = SystemClock.elapsedRealtime();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }
}
