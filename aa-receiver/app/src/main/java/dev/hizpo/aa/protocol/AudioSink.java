package dev.hizpo.aa.protocol;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Buffered PCM AudioTrack sinks for AA Media (48 kHz stereo), Guidance (16 kHz mono),
 * and System (16 kHz mono) on dedicated writer threads, plus CARPLAY_NAVI_STATUS ducking over FM radio.
 *
 * Media audio uses a pre-allocated frame-aligned {@link PcmRingBuffer} (zero per-packet heap
 * allocations on the hot path), adaptive prebuffer watermark, click-free fade-in on start/rebuffer,
 * and idle-drain detection to prevent first-note stutter on pause/resume without 0x8002 stop.
 */
public final class AudioSink {
    private static final String TAG = "206AaAudio";

    static final int MEDIA_FRAME_BYTES = 4;                  // 48 kHz stereo 16-bit PCM
    static final int MEDIA_BYTES_PER_MS = 192;               // 48000 * 4 / 1000
    static final int MEDIA_RING_CAPACITY_BYTES = 196_608;    // ~1024 ms ring capacity (multiple of 4)
    static final int MEDIA_CHUNK_BYTES = 4096;               // ~21.3 ms per AudioTrack write
    static final int MEDIA_TRACK_MIN_BUF_BYTES = 131_072;    // ~682 ms AudioTrack FIFO
    static final int AUX_TRACK_MIN_BUF_BYTES = 16_384;       // 512 ms at 16 kHz mono 16-bit

    static final int MEDIA_INITIAL_PREBUF_BYTES = 42_240;    // 220 ms initial cushion
    static final int MEDIA_MAX_REBUF_BYTES = 69_120;         // 360 ms adaptive ceiling
    static final int MEDIA_REBUF_STEP_BYTES = 11_520;        // +60 ms per underrun event
    static final int MEDIA_REBUF_DECAY_STEP_BYTES = 5_760;   // -30 ms after sustained clean playback
    static final int MEDIA_LOW_CUSHION_BYTES = 11_520;       // 60 ms threshold for triggering rebuffer
    static final int MEDIA_PREFILL_BURST_CAP = 81_920;       // ~426 ms max non-blocking prefill burst
    static final int MEDIA_FADE_IN_FRAMES = 240;             // 5 ms smooth ramp at 48 kHz

    static final long MEDIA_PREBUF_TIMEOUT_MS = 450L;        // allows 220-360 ms real-time arrival + jitter
    static final long MEDIA_PREBUF_IDLE_FLUSH_MS = 120L;     // flush short clips that stop arriving
    static final long MEDIA_IDLE_PAUSE_MS = 280L;            // silence before checking track drain
    static final long MEDIA_DRAIN_TAIL_GUARD_MS = 100L;      // guard past estimated track drain end
    static final long MEDIA_REBUF_MIN_PLAY_MS = 400L;
    static final long MEDIA_REBUF_COOLDOWN_MS = 3_000L;
    static final long MEDIA_CLEAN_DECAY_INTERVAL_MS = 45_000L;

    static final int GUIDANCE_PREBUF_BYTES = 1_920;          // 60 ms at 16 kHz mono 16-bit
    static final long GUIDANCE_PREBUF_TIMEOUT_MS = 85L;
    private static final int SPECTRUM_COPY_BYTES = 1024;     // 256 stereo frames for computeBands

    private static final class PcmChunk {
        final int ch;
        final byte[] data;
        final boolean stop;

        PcmChunk(int ch, byte[] data, boolean stop) {
            this.ch = ch;
            this.data = data;
            this.stop = stop;
        }
    }

    public interface FocusLossListener {
        void onMediaFocusLost();
        default void onAudioSpectrum(float[] bands) {}
    }

    private final Context app;
    private final AudioManager am;
    private final FocusLossListener focusLossListener;

    // Media ring buffer state (guarded by ringLock; never held during AudioTrack.write)
    private final Object ringLock = new Object();
    private final PcmRingBuffer mediaRing = new PcmRingBuffer(MEDIA_RING_CAPACITY_BYTES, MEDIA_FRAME_BYTES);
    private long mediaGeneration;
    private long mediaLastWriteMs;
    private boolean mediaAbandonFocusPending;

    // Aux channels (guidance / system)
    private final BlockingQueue<PcmChunk> auxQueue = new LinkedBlockingQueue<>(128);

    private final Object mediaLock = new Object();
    private final Object auxLock = new Object();
    private final Thread mediaThread;
    private final Thread auxThread;
    private final ExecutorService spectrumExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            setThreadPriorityQuiet(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "206AaSpectrum");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean spectrumPending = new AtomicBoolean(false);
    private final byte[] spectrumScratch = new byte[SPECTRUM_COPY_BYTES];
    private final float[] spectrumBands = new float[8];

    private AudioTrack mediaTrack;
    private AudioTrack guidanceTrack;
    private AudioTrack systemTrack;
    private AudioFocusRequest mediaFocus;
    private AudioFocusRequest guidanceFocus;
    private volatile boolean hasMediaFocus;
    private boolean guidanceActive;
    private long lastSpectrumMs;
    private volatile boolean released;

    // Media playback & adaptive prebuffer state (used on mediaThread / guarded by mediaLock)
    private long activeMediaGen;
    private boolean mediaPrebuffering = true;
    private int mediaPrebufTargetBytes = MEDIA_INITIAL_PREBUF_BYTES;
    private long mediaPrebufStartMs;
    private boolean mediaFocusRequestedForBurst;
    private long lastPlayStartMs;
    private long estimatedDrainEndMs;
    private int lastUnderrunCount;
    private long lastRebufferMs;
    private long lastCleanDecayMs;

    // Aux guidance prebuffer state (used on auxThread / guarded by auxLock)
    private int guidancePrebufBytes;
    private long guidancePrebufStartMs;

    public AudioSink(Context context, FocusLossListener focusLossListener) {
        this.app = context.getApplicationContext();
        this.am = app.getSystemService(AudioManager.class);
        this.focusLossListener = focusLossListener;
        this.mediaThread = new Thread(this::drainMediaLoop, "206AaAudioMedia");
        this.auxThread = new Thread(this::drainAuxLoop, "206AaAudioAux");
        this.mediaThread.start();
        this.auxThread.start();
    }

    public void writePcm(int ch, byte[] data, int off, int len) {
        if (released || data == null || len <= 0) return;
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) {
            synchronized (ringLock) {
                if (released) return;
                mediaRing.write(data, off, len);
                mediaLastWriteMs = elapsedMs();
                mediaAbandonFocusPending = false;
                ringLock.notifyAll();
            }
            return;
        }
        byte[] copy = Arrays.copyOfRange(data, off, off + len);
        PcmChunk chunk = new PcmChunk(ch, copy, false);
        if (!auxQueue.offer(chunk)) {
            auxQueue.poll();
            auxQueue.offer(chunk);
        }
    }

    public void onChannelStart(int ch) {
        if (released) return;
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) {
            synchronized (ringLock) {
                mediaAbandonFocusPending = false;
            }
        }
    }

    public void onChannelStop(int ch) {
        if (released) return;
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) {
            synchronized (ringLock) {
                if (released) return;
                mediaRing.clear();
                mediaGeneration++;
                mediaAbandonFocusPending = true;
                ringLock.notifyAll();
            }
            return;
        }
        offerControlChunk(auxQueue, new PcmChunk(ch, null, true));
    }

    public void onAudioFocusRelease() {
        if (released) return;
        offerControlChunk(auxQueue, new PcmChunk(ServiceDiscovery.CH_AUDIO_GUIDANCE, null, true));
    }

    private static void offerControlChunk(BlockingQueue<PcmChunk> q, PcmChunk chunk) {
        if (q.offer(chunk)) return;
        while (!q.offer(chunk)) {
            if (q.poll() == null) break;
        }
    }

    public void release() {
        released = true;
        synchronized (ringLock) {
            mediaRing.clear();
            ringLock.notifyAll();
        }
        mediaThread.interrupt();
        auxThread.interrupt();
        auxQueue.clear();
        spectrumExec.shutdownNow();
        synchronized (mediaLock) {
            abandonMediaFocus();
            releaseTrack(mediaTrack);
            mediaTrack = null;
        }
        synchronized (auxLock) {
            setGuidanceActive(false);
            releaseTrack(guidanceTrack);
            guidanceTrack = null;
            releaseTrack(systemTrack);
            systemTrack = null;
        }
    }

    static boolean shouldStartPlaybackFromPrebuf(int bufferedBytes, int targetBytes,
                                                 long prebufStartMs, long lastWriteMs, long nowMs) {
        if (bufferedBytes < MEDIA_FRAME_BYTES) return false;
        if (bufferedBytes >= targetBytes) return true;
        if (prebufStartMs > 0L && (nowMs - prebufStartMs) >= MEDIA_PREBUF_TIMEOUT_MS) return true;
        return lastWriteMs > 0L && (nowMs - lastWriteMs) >= MEDIA_PREBUF_IDLE_FLUSH_MS;
    }

    static boolean shouldTriggerRebuffer(int remainingCushionBytes,
                                         long lastPlayStartMs, long lastRebufferMs, long nowMs) {
        return remainingCushionBytes < MEDIA_LOW_CUSHION_BYTES
                && (nowMs - lastPlayStartMs) >= MEDIA_REBUF_MIN_PLAY_MS
                && (nowMs - lastRebufferMs) >= MEDIA_REBUF_COOLDOWN_MS;
    }

    static int nextAdaptiveTargetBytes(int currentTargetBytes, boolean underrun) {
        if (underrun) {
            int base = Math.max(currentTargetBytes, MEDIA_INITIAL_PREBUF_BYTES);
            return Math.min(MEDIA_MAX_REBUF_BYTES, base + MEDIA_REBUF_STEP_BYTES);
        }
        return Math.max(MEDIA_INITIAL_PREBUF_BYTES, currentTargetBytes - MEDIA_REBUF_DECAY_STEP_BYTES);
    }

    static boolean shouldIdlePauseMedia(int ringAvailableBytes, long lastWriteMs,
                                        long estimatedDrainEndMs, long nowMs) {
        return ringAvailableBytes == 0
                && lastWriteMs > 0L
                && (nowMs - lastWriteMs) >= MEDIA_IDLE_PAUSE_MS
                && nowMs >= (estimatedDrainEndMs + MEDIA_DRAIN_TAIL_GUARD_MS);
    }

    static int computeTrackBufferBytes(int rateHz, int minBufBytes) {
        if (rateHz >= 44100) {
            int raw = Math.max(minBufBytes > 0 ? minBufBytes * 8 : 0, MEDIA_TRACK_MIN_BUF_BYTES);
            return (raw / MEDIA_FRAME_BYTES) * MEDIA_FRAME_BYTES;
        }
        int raw = Math.max(minBufBytes > 0 ? minBufBytes * 4 : 0, AUX_TRACK_MIN_BUF_BYTES);
        return (raw / 2) * 2;
    }

    /**
     * Applies a short linear fade-in over {@code fadeFrames} stereo 16-bit LE PCM frames
     * to eliminate step clicks/pops when playback starts or resumes after rebuffering.
     */
    static void applyFadeInStereo16(byte[] pcm, int off, int len, int fadeFrames) {
        if (pcm == null || len < MEDIA_FRAME_BYTES || fadeFrames <= 1) return;
        int frames = Math.min(len / MEDIA_FRAME_BYTES, fadeFrames);
        for (int f = 0; f < frames; f++) {
            int p = off + f * MEDIA_FRAME_BYTES;
            int l = (short) ((pcm[p] & 0xff) | (pcm[p + 1] << 8));
            int r = (short) ((pcm[p + 2] & 0xff) | (pcm[p + 3] << 8));
            int sl = (l * f) / fadeFrames;
            int sr = (r * f) / fadeFrames;
            pcm[p] = (byte) (sl & 0xff);
            pcm[p + 1] = (byte) ((sl >>> 8) & 0xff);
            pcm[p + 2] = (byte) (sr & 0xff);
            pcm[p + 3] = (byte) ((sr >>> 8) & 0xff);
        }
    }

    private static void setThreadPriorityQuiet(int priority) {
        try {
            Process.setThreadPriority(priority);
        } catch (Throwable ignored) { }
    }

    private static long elapsedMs() {
        long t = SystemClock.uptimeMillis();
        return t > 0L ? t : (System.nanoTime() / 1_000_000L);
    }

    private void drainMediaLoop() {
        setThreadPriorityQuiet(Process.THREAD_PRIORITY_URGENT_AUDIO);
        final byte[] writeScratch = new byte[MEDIA_CHUNK_BYTES];
        while (!released) {
            try {
                boolean doStop = false;
                boolean abandonFocusOnStop = false;
                boolean doPrefillStart = false;
                boolean doIdlePause = false;
                boolean requestFocusEarly = false;
                int chunkLen = 0;

                synchronized (ringLock) {
                    if (released) break;
                    if (mediaGeneration != activeMediaGen) {
                        activeMediaGen = mediaGeneration;
                        abandonFocusOnStop = mediaAbandonFocusPending && mediaRing.available() == 0;
                        mediaAbandonFocusPending = false;
                        doStop = true;
                    } else if (mediaPrebuffering) {
                        int avail = mediaRing.availableFramesBytes();
                        if (avail < MEDIA_FRAME_BYTES) {
                            mediaPrebufStartMs = 0L;
                            mediaFocusRequestedForBurst = false;
                            ringLock.wait();
                            continue;
                        }
                        long now = elapsedMs();
                        if (mediaPrebufStartMs == 0L) {
                            mediaPrebufStartMs = now;
                        }
                        if (!mediaFocusRequestedForBurst) {
                            mediaFocusRequestedForBurst = true;
                            requestFocusEarly = true;
                        }
                        if (shouldStartPlaybackFromPrebuf(avail, mediaPrebufTargetBytes,
                                mediaPrebufStartMs, mediaLastWriteMs, now)) {
                            doPrefillStart = true;
                        } else if (!requestFocusEarly) {
                            long toTimeout = Math.max(1L, MEDIA_PREBUF_TIMEOUT_MS - (now - mediaPrebufStartMs));
                            long toIdle = Math.max(1L, MEDIA_PREBUF_IDLE_FLUSH_MS - (now - mediaLastWriteMs));
                            ringLock.wait(Math.min(Math.min(toTimeout, toIdle), 40L));
                            continue;
                        }
                    } else {
                        chunkLen = mediaRing.readAligned(writeScratch, 0, writeScratch.length);
                        if (chunkLen == 0) {
                            long now = elapsedMs();
                            if (shouldIdlePauseMedia(0, mediaLastWriteMs, estimatedDrainEndMs, now)) {
                                doIdlePause = true;
                            } else {
                                long toIdle = Math.max(5L, MEDIA_IDLE_PAUSE_MS - (now - mediaLastWriteMs));
                                long toDrain = Math.max(5L, (estimatedDrainEndMs + MEDIA_DRAIN_TAIL_GUARD_MS) - now);
                                ringLock.wait(Math.min(Math.max(toIdle, toDrain), 80L));
                                continue;
                            }
                        }
                    }
                }

                if (released) break;

                if (requestFocusEarly) {
                    synchronized (mediaLock) {
                        if (!released) requestMediaFocus();
                    }
                    if (!doPrefillStart) continue;
                }

                if (doStop) {
                    synchronized (mediaLock) {
                        if (released) break;
                        stopMediaTrackLocked(abandonFocusOnStop);
                    }
                    continue;
                }

                if (doIdlePause) {
                    synchronized (mediaLock) {
                        if (released) break;
                        // Stream paused/ended without 0x8002: pause+flush AudioTrack cleanly while
                        // keeping audio focus so the next note resumes with a full prebuffer.
                        stopMediaTrackLocked(false);
                    }
                    continue;
                }

                if (doPrefillStart) {
                    prefillAndStartMedia(writeScratch);
                    continue;
                }

                if (chunkLen > 0) {
                    writeMediaPlayingChunk(writeScratch, chunkLen);
                }
            } catch (InterruptedException e) {
                if (released) break;
            }
        }
    }

    private void prefillAndStartMedia(byte[] writeScratch) {
        synchronized (mediaLock) {
            if (released) return;
            AudioTrack t = ensureTrack(ServiceDiscovery.CH_AUDIO_MEDIA);
            if (t == null) return;
            if (t.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                try { t.pause(); t.flush(); } catch (IllegalStateException ignored) { }
            }
            requestMediaFocus();

            int prefilled = 0;
            int lastChunkLen = 0;
            boolean firstChunk = true;
            boolean abortedByStop = false;
            while (!released && prefilled < MEDIA_PREFILL_BURST_CAP) {
                int n;
                synchronized (ringLock) {
                    if (mediaGeneration != activeMediaGen) {
                        abortedByStop = true;
                        break;
                    }
                    int want = Math.min(writeScratch.length, MEDIA_PREFILL_BURST_CAP - prefilled);
                    n = mediaRing.readAligned(writeScratch, 0, want);
                }
                if (n <= 0) break;
                if (firstChunk) {
                    applyFadeInStereo16(writeScratch, 0, n, MEDIA_FADE_IN_FRAMES);
                    firstChunk = false;
                }
                int written = t.write(writeScratch, 0, n);
                if (written <= 0) break;
                prefilled += written;
                lastChunkLen = n;
            }

            if (abortedByStop || released || prefilled <= 0) {
                try { t.pause(); t.flush(); } catch (IllegalStateException ignored) { }
                mediaPrebufStartMs = 0L;
                mediaFocusRequestedForBurst = false;
                return;
            }

            t.play();
            long playNow = elapsedMs();
            mediaPrebuffering = false;
            mediaPrebufStartMs = 0L;
            mediaFocusRequestedForBurst = false;
            lastPlayStartMs = playNow;
            lastUnderrunCount = t.getUnderrunCount();
            if (lastCleanDecayMs == 0L) lastCleanDecayMs = playNow;
            estimatedDrainEndMs = playNow + (prefilled / MEDIA_BYTES_PER_MS);
            maybeDispatchSpectrum(writeScratch, lastChunkLen, playNow);
        }
    }

    private void writeMediaPlayingChunk(byte[] writeScratch, int chunkLen) {
        synchronized (mediaLock) {
            if (released) return;
            AudioTrack t = ensureTrack(ServiceDiscovery.CH_AUDIO_MEDIA);
            if (t == null) return;
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                requestMediaFocus();
                t.play();
            }
            int written = t.write(writeScratch, 0, chunkLen);
            long now = elapsedMs();
            if (written > 0) {
                estimatedDrainEndMs = Math.max(now, estimatedDrainEndMs) + (written / MEDIA_BYTES_PER_MS);
            }
            int ur = t.getUnderrunCount();
            if (ur > lastUnderrunCount) {
                lastUnderrunCount = ur;
                int ringBytes;
                synchronized (ringLock) {
                    ringBytes = mediaRing.available();
                }
                int cushionBytes = ringBytes + Math.max(0, written);
                Log.w(TAG, "Media AudioTrack underrun count=" + ur
                        + " ringBytes=" + ringBytes
                        + " targetMs=" + (mediaPrebufTargetBytes / MEDIA_BYTES_PER_MS));
                if (shouldTriggerRebuffer(cushionBytes, lastPlayStartMs, lastRebufferMs, now)) {
                    try { t.pause(); t.flush(); } catch (IllegalStateException ignored) { }
                    mediaPrebufTargetBytes = nextAdaptiveTargetBytes(mediaPrebufTargetBytes, true);
                    mediaPrebuffering = true;
                    mediaPrebufStartMs = 0L;
                    mediaFocusRequestedForBurst = false;
                    estimatedDrainEndMs = 0L;
                    lastRebufferMs = now;
                    lastCleanDecayMs = now;
                    Log.i(TAG, "Adaptive media rebuffer armed targetMs="
                            + (mediaPrebufTargetBytes / MEDIA_BYTES_PER_MS));
                }
            } else if (mediaPrebufTargetBytes > MEDIA_INITIAL_PREBUF_BYTES
                    && (now - lastCleanDecayMs) >= MEDIA_CLEAN_DECAY_INTERVAL_MS) {
                lastCleanDecayMs = now;
                mediaPrebufTargetBytes = nextAdaptiveTargetBytes(mediaPrebufTargetBytes, false);
            }
            maybeDispatchSpectrum(writeScratch, chunkLen, now);
        }
    }

    private void maybeDispatchSpectrum(byte[] pcm, int len, long now) {
        if (focusLossListener == null || len < MEDIA_FRAME_BYTES) return;
        if (now - lastSpectrumMs >= 33L && spectrumPending.compareAndSet(false, true)) {
            lastSpectrumMs = now;
            final int copyLen = Math.min(len, SPECTRUM_COPY_BYTES);
            System.arraycopy(pcm, 0, spectrumScratch, 0, copyLen);
            try {
                spectrumExec.execute(() -> {
                    try {
                        if (!released) {
                            computeBands(spectrumScratch, copyLen, spectrumBands);
                            focusLossListener.onAudioSpectrum(spectrumBands);
                        }
                    } finally {
                        spectrumPending.set(false);
                    }
                });
            } catch (Exception e) {
                spectrumPending.set(false);
            }
        }
    }

    private void stopMediaTrackLocked(boolean abandonFocus) {
        if (mediaTrack != null) {
            try { mediaTrack.pause(); mediaTrack.flush(); } catch (IllegalStateException ignored) { }
            if (abandonFocus) {
                abandonMediaFocus();
            }
        } else if (abandonFocus) {
            abandonMediaFocus();
        }
        mediaPrebuffering = true;
        mediaPrebufStartMs = 0L;
        mediaFocusRequestedForBurst = false;
        estimatedDrainEndMs = 0L;
    }

    private void drainAuxLoop() {
        setThreadPriorityQuiet(Process.THREAD_PRIORITY_AUDIO);
        while (!released) {
            try {
                boolean guidanceWaiting = guidancePrebufBytes > 0 && guidancePrebufStartMs > 0L;
                PcmChunk c = guidanceWaiting
                        ? auxQueue.poll(30L, TimeUnit.MILLISECONDS)
                        : auxQueue.take();
                if (released) break;
                synchronized (auxLock) {
                    if (released) break;
                    if (c == null) {
                        if (guidancePrebufBytes > 0 && guidanceTrack != null
                                && (elapsedMs() - guidancePrebufStartMs >= GUIDANCE_PREBUF_TIMEOUT_MS)) {
                            setGuidanceActive(true);
                            guidanceTrack.play();
                            guidancePrebufBytes = 0;
                            guidancePrebufStartMs = 0L;
                        }
                        continue;
                    }
                    if (c.stop) {
                        stopAuxChannelLocked(c.ch);
                    } else {
                        AudioTrack t = ensureTrack(c.ch);
                        if (t != null) {
                            if (c.ch == ServiceDiscovery.CH_AUDIO_GUIDANCE
                                    && t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                                long now = elapsedMs();
                                if (guidancePrebufBytes == 0) {
                                    guidancePrebufStartMs = now;
                                    setGuidanceActive(true);
                                }
                                t.write(c.data, 0, c.data.length);
                                guidancePrebufBytes += c.data.length;
                                if (guidancePrebufBytes >= GUIDANCE_PREBUF_BYTES
                                        || (now - guidancePrebufStartMs >= GUIDANCE_PREBUF_TIMEOUT_MS)) {
                                    t.play();
                                    guidancePrebufBytes = 0;
                                    guidancePrebufStartMs = 0L;
                                }
                            } else {
                                t.write(c.data, 0, c.data.length);
                                if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                                    if (c.ch == ServiceDiscovery.CH_AUDIO_GUIDANCE) setGuidanceActive(true);
                                    t.play();
                                }
                            }
                        }
                    }
                }
            } catch (InterruptedException e) {
                if (released) break;
            }
        }
    }

    private static void computeBands(byte[] pcm, int len, float[] out) {
        Arrays.fill(out, 0f);
        int frames = len / MEDIA_FRAME_BYTES; // stereo 16-bit
        if (frames <= 8) return;
        int stride = Math.max(1, frames / 64);
        int prev = 0, prev2 = 0, count = 0;
        double eLow = 0, eMid = 0, eHigh = 0;
        for (int f = 0; f < frames; f += stride) {
            int off = f * MEDIA_FRAME_BYTES;
            int l = (short) ((pcm[off] & 0xff) | (pcm[off + 1] << 8));
            int r = (short) ((pcm[off + 2] & 0xff) | (pcm[off + 3] << 8));
            int m = (l + r) >> 1;
            int hp = m - prev;
            int lp = (m + prev + prev2) / 3;
            int bp = m - lp - (hp >> 1);
            eLow += (double) lp * lp;
            eMid += (double) bp * bp;
            eHigh += (double) hp * hp;
            prev2 = prev;
            prev = m;
            count++;
        }
        if (count == 0) return;
        float low = Math.min(1f, (float) Math.sqrt(eLow / count) / 14000f);
        float mid = Math.min(1f, (float) Math.sqrt(eMid / count) / 10000f);
        float high = Math.min(1f, (float) Math.sqrt(eHigh / count) / 8000f);
        out[0] = low;
        out[1] = low * 0.85f + mid * 0.15f;
        out[2] = low * 0.45f + mid * 0.55f;
        out[3] = mid;
        out[4] = mid * 0.70f + high * 0.30f;
        out[5] = mid * 0.30f + high * 0.70f;
        out[6] = high * 0.85f;
        out[7] = high * 0.65f;
    }

    private void stopAuxChannelLocked(int ch) {
        if (ch == ServiceDiscovery.CH_AUDIO_GUIDANCE) {
            guidancePrebufBytes = 0;
            guidancePrebufStartMs = 0L;
            if (guidanceTrack != null) {
                try { guidanceTrack.pause(); guidanceTrack.flush(); } catch (IllegalStateException ignored) { }
            }
            setGuidanceActive(false);
        } else if (ch == ServiceDiscovery.CH_AUDIO_SYSTEM && systemTrack != null) {
            try { systemTrack.pause(); systemTrack.flush(); } catch (IllegalStateException ignored) { }
        }
    }

    private AudioTrack ensureTrack(int ch) {
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) {
            if (mediaTrack == null) {
                mediaTrack = buildTrack(48000, AudioFormat.CHANNEL_OUT_STEREO,
                        AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC);
            }
            return mediaTrack;
        }
        if (ch == ServiceDiscovery.CH_AUDIO_GUIDANCE) {
            if (guidanceTrack == null) {
                guidanceTrack = buildTrack(16000, AudioFormat.CHANNEL_OUT_MONO,
                        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.CONTENT_TYPE_SPEECH);
            }
            return guidanceTrack;
        }
        if (ch == ServiceDiscovery.CH_AUDIO_SYSTEM) {
            if (systemTrack == null) {
                systemTrack = buildTrack(16000, AudioFormat.CHANNEL_OUT_MONO,
                        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION);
            }
            return systemTrack;
        }
        return null;
    }

    private static AudioTrack buildTrack(int rateHz, int channelMask, int usage, int contentType) {
        int minBuf = AudioTrack.getMinBufferSize(rateHz, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rateHz)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(computeTrackBufferBytes(rateHz, minBuf))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    }

    private void requestMediaFocus() {
        if (hasMediaFocus) return;
        hasMediaFocus = true;
        app.sendBroadcast(new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE")
                .putExtra("extra_source_id", (byte) 0));
        if (am == null) return;
        if (mediaFocus == null) {
            mediaFocus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setOnAudioFocusChangeListener(focusChange -> {
                        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                            hasMediaFocus = false;
                            if (focusLossListener != null) {
                                focusLossListener.onMediaFocusLost();
                            }
                        }
                    })
                    .build();
        }
        am.requestAudioFocus(mediaFocus);
    }

    private void abandonMediaFocus() {
        hasMediaFocus = false;
        if (am != null && mediaFocus != null) {
            am.abandonAudioFocusRequest(mediaFocus);
        }
    }

    private void setGuidanceActive(boolean on) {
        if (guidanceActive == on) return;
        guidanceActive = on;
        if (am != null) {
            if (on) {
                if (guidanceFocus == null) {
                    guidanceFocus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .build();
                }
                am.requestAudioFocus(guidanceFocus);
            } else if (guidanceFocus != null) {
                am.abandonAudioFocusRequest(guidanceFocus);
            }
        }
        app.sendBroadcast(new Intent("CARPLAY_NAVI_STATUS")
                .putExtra("type", "Navi")
                .putExtra("status", on ? 1 : 0));
    }

    private static void releaseTrack(AudioTrack t) {
        if (t == null) return;
        try { t.stop(); } catch (IllegalStateException ignored) { }
        try { t.release(); } catch (IllegalStateException ignored) { }
    }
}
