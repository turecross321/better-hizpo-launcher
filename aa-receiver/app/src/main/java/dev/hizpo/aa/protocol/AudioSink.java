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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Buffered PCM AudioTrack sinks for AA Media (48 kHz stereo), Guidance (16 kHz mono),
 * and System (16 kHz mono) on dedicated writer threads, plus CARPLAY_NAVI_STATUS ducking over FM radio.
 */
public final class AudioSink {
    private static final String TAG = "206AaAudio";
    private static final int MEDIA_PREBUF_BYTES = 28800; // ~150 ms at 48 kHz stereo 16-bit
    private static final int MEDIA_REBUF_BYTES = 23040;  // ~120 ms at 48 kHz stereo 16-bit
    private static final long MEDIA_PREBUF_TIMEOUT_MS = 200L;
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
    private final BlockingQueue<PcmChunk> mediaQueue = new LinkedBlockingQueue<>(256);
    private final BlockingQueue<PcmChunk> auxQueue = new LinkedBlockingQueue<>(128);
    private final Object mediaLock = new Object();
    private final Object auxLock = new Object();
    private final Thread mediaThread;
    private final Thread auxThread;
    private final ExecutorService spectrumExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206AaSpectrum");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean spectrumPending = new AtomicBoolean(false);

    private AudioTrack mediaTrack;
    private AudioTrack guidanceTrack;
    private AudioTrack systemTrack;
    private AudioFocusRequest mediaFocus;
    private AudioFocusRequest guidanceFocus;
    private volatile boolean hasMediaFocus;
    private boolean guidanceActive;
    private final float[] spectrumBands = new float[8];
    private long lastSpectrumMs;
    private volatile boolean released;

    // Media pre-buffering & underrun recovery state (guarded by mediaLock)
    private boolean mediaPrebuffering = true;
    private int mediaPrebufBytes;
    private int mediaPrebufTargetBytes = MEDIA_PREBUF_BYTES;
    private long mediaPrebufStartMs;
    private long lastPlayStartMs;
    private int lastUnderrunCount;
    private long lastRebufferMs;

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
        byte[] copy = Arrays.copyOfRange(data, off, off + len);
        BlockingQueue<PcmChunk> q = (ch == ServiceDiscovery.CH_AUDIO_MEDIA) ? mediaQueue : auxQueue;
        PcmChunk chunk = new PcmChunk(ch, copy, false);
        if (!q.offer(chunk)) {
            q.poll();
            q.offer(chunk);
        }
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
        mediaThread.interrupt();
        auxThread.interrupt();
        mediaQueue.clear();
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
        while (!released) {
            try {
                PcmChunk c = mediaQueue.take();
                if (released) break;
                synchronized (mediaLock) {
                    if (released) break;
                    if (c.stop) {
                        stopChannelLocked(c.ch);
                    } else {
                        AudioTrack t = ensureTrack(c.ch);
                        if (t != null) {
                            long now = elapsedMs();
                            if (mediaPrebuffering) {
                                if (mediaPrebufBytes == 0) {
                                    requestMediaFocus();
                                    mediaPrebufStartMs = now;
                                }
                                t.write(c.data, 0, c.data.length);
                                mediaPrebufBytes += c.data.length;
                                if (mediaPrebufBytes >= mediaPrebufTargetBytes
                                        || (now - mediaPrebufStartMs >= MEDIA_PREBUF_TIMEOUT_MS)) {
                                    t.play();
                                    mediaPrebuffering = false;
                                    lastPlayStartMs = now;
                                    lastUnderrunCount = t.getUnderrunCount();
                                }
                            } else {
                                if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                                    requestMediaFocus();
                                    t.play();
                                }
                                t.write(c.data, 0, c.data.length);
                                int ur = t.getUnderrunCount();
                                if (ur > lastUnderrunCount) {
                                    lastUnderrunCount = ur;
                                    Log.w(TAG, "Media AudioTrack underrun count=" + ur + " queue=" + mediaQueue.size());
                                    if (now - lastPlayStartMs > 1000L
                                            && now - lastRebufferMs > 5000L
                                            && mediaQueue.isEmpty()) {
                                        try { t.pause(); } catch (IllegalStateException ignored) { }
                                        mediaPrebuffering = true;
                                        mediaPrebufBytes = 0;
                                        mediaPrebufTargetBytes = MEDIA_REBUF_BYTES;
                                        mediaPrebufStartMs = 0L;
                                        lastRebufferMs = now;
                                    }
                                }
                            }
                            if (focusLossListener != null) {
                                if (now - lastSpectrumMs >= 33L && spectrumPending.compareAndSet(false, true)) {
                                    lastSpectrumMs = now;
                                    final byte[] pcm = c.data;
                                    try {
                                        spectrumExec.execute(() -> {
                                            try {
                                                if (!released) {
                                                    computeBands(pcm, spectrumBands);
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
                        }
                    }
                }
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void drainAuxLoop() {
        setThreadPriorityQuiet(Process.THREAD_PRIORITY_AUDIO);
        while (!released) {
            try {
                PcmChunk c = auxQueue.take();
                if (released) break;
                synchronized (auxLock) {
                    if (released) break;
                    if (c.stop) {
                        stopChannelLocked(c.ch);
                    } else {
                        AudioTrack t = ensureTrack(c.ch);
                        if (t != null) {
                            t.write(c.data, 0, c.data.length);
                            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                                if (c.ch == ServiceDiscovery.CH_AUDIO_GUIDANCE) setGuidanceActive(true);
                                t.play();
                            }
                        }
                    }
                }
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private static void computeBands(byte[] pcm, float[] out) {
        Arrays.fill(out, 0f);
        int frames = pcm.length / 4; // stereo 16-bit
        if (frames <= 8) return;
        int stride = Math.max(1, frames / 64);
        int prev = 0, prev2 = 0, count = 0;
        double eLow = 0, eMid = 0, eHigh = 0;
        for (int f = 0; f < frames; f += stride) {
            int off = f * 4;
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

    private void stopChannelLocked(int ch) {
        if (ch == ServiceDiscovery.CH_AUDIO_MEDIA) {
            if (mediaTrack != null) {
                try { mediaTrack.pause(); mediaTrack.flush(); } catch (IllegalStateException ignored) { }
                abandonMediaFocus();
            }
            mediaPrebuffering = true;
            mediaPrebufBytes = 0;
            mediaPrebufTargetBytes = MEDIA_PREBUF_BYTES;
            mediaPrebufStartMs = 0L;
        } else if (ch == ServiceDiscovery.CH_AUDIO_GUIDANCE && guidanceTrack != null) {
            try { guidanceTrack.pause(); guidanceTrack.flush(); } catch (IllegalStateException ignored) { }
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
                .setBufferSizeInBytes(rateHz >= 44100 ? Math.max(minBuf * 8, 96000) : Math.max(minBuf * 4, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    }

    public void onChannelStop(int ch) {
        if (released) return;
        BlockingQueue<PcmChunk> q = (ch == ServiceDiscovery.CH_AUDIO_MEDIA) ? mediaQueue : auxQueue;
        offerControlChunk(q, new PcmChunk(ch, null, true));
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
