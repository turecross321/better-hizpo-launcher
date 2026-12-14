package dev.hizpo.aa.protocol;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

/**
 * 16 kHz mono PCM16 AudioRecord capture for Android Auto Assistant / voice input (CH_MIC).
 */
public final class MicSource {
    private static final String TAG = "206MicSrc";

    public interface FrameSink {
        void onMicPcm(byte[] pcm, int len);
        default void onMicLevel(float level) {}
    }

    private AudioRecord activeRecord;
    private volatile Thread thread;

    public synchronized void start(FrameSink sink) {
        if (thread != null) return;
        thread = new Thread(() -> captureLoop(sink), "206MicCapture");
        thread.start();
    }

    public synchronized void stop() {
        AudioRecord rec = activeRecord;
        activeRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (IllegalStateException ignored) { }
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void captureLoop(FrameSink sink) {
        Thread owner = Thread.currentThread();
        AudioRecord rec = null;
        try {
            int bufSize = Math.max(AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 2048);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                try { rec.release(); } catch (IllegalStateException ignored) { }
                rec = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            }
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord init failed");
                return;
            }
            synchronized (this) {
                if (thread != owner) return;
                activeRecord = rec;
                rec.startRecording();
            }
            byte[] buf = new byte[1024];
            long lastLevelMs = 0L;
            while (thread == owner) {
                int n = rec.read(buf, 0, buf.length);
                if (thread != owner || n < 0) break;
                if (n > 0) {
                    sink.onMicPcm(buf, n);
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastLevelMs >= 50L) {
                        lastLevelMs = now;
                        double sumSq = 0.0;
                        int samples = n / 2;
                        for (int i = 0; i + 1 < n; i += 2) {
                            short s = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                            sumSq += (double) s * s;
                        }
                        float rms = samples > 0 ? (float) Math.sqrt(sumSq / samples) / 12000f : 0f;
                        sink.onMicLevel(Math.max(0f, Math.min(1f, rms)));
                    }
                }
            }
        } catch (SecurityException | IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "Microphone capture failed: " + e.getMessage());
        } finally {
            synchronized (this) {
                if (thread == owner) {
                    activeRecord = null;
                    thread = null;
                }
            }
            if (rec != null) {
                try { rec.stop(); } catch (IllegalStateException ignored) { }
                try { rec.release(); } catch (IllegalStateException ignored) { }
            }
        }
    }
}
