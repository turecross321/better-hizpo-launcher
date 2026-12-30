package dev.hizpo.launcher;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight optional {@link TextToSpeech} speaker for road-hazard voice alerts.
 * Initializes lazily off the main thread on the first spoken alert, requests transient ducking
 * audio focus while speaking, and deduplicates identical strings within 30 seconds.
 */
final class RoadRiskSpeaker {
    private static final String TAG = "RoadRiskSpeaker";
    static final long DEDUP_WINDOW_MS = 30_000L;

    private final Context appContext;
    private final AudioManager audioManager;
    private final ExecutorService initExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206RiskTts");
        t.setDaemon(true);
        return t;
    });

    private TextToSpeech tts;
    private boolean initializing;
    private boolean ready;
    private boolean shutdown;
    private String pendingUtterance;
    private AudioFocusRequest focusRequest;
    private long utteranceCounter;

    private String lastSpokenText = "";
    private long lastSpokenAtMs = -1L;

    RoadRiskSpeaker(Context context) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.audioManager = appContext != null
                ? (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE)
                : null;
    }

    /** Pure deduplication check: rejects blank strings and repeats within 30 seconds. */
    synchronized boolean shouldSpeak(String text, long nowMs) {
        if (text == null) return false;
        String clean = text.trim();
        if (clean.isEmpty()) return false;
        if (clean.equals(lastSpokenText) && lastSpokenAtMs >= 0L
                && nowMs >= lastSpokenAtMs && (nowMs - lastSpokenAtMs) < DEDUP_WINDOW_MS) {
            return false;
        }
        lastSpokenText = clean;
        lastSpokenAtMs = nowMs;
        return true;
    }

    /** Speaks {@code text} if voice alerts are enabled and it is not a duplicate within 30 s. */
    void speak(String text) {
        if (appContext == null || !DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE)) return;
        synchronized (this) {
            if (shutdown || !shouldSpeak(text, SystemClock.elapsedRealtime())) return;
            String clean = text.trim();
            if (tts != null && ready) {
                speakNowLocked(clean);
                return;
            }
            pendingUtterance = clean;
            if (!initializing) {
                initializing = true;
                initExec.execute(this::initTtsOnBackground);
            }
        }
    }

    private void initTtsOnBackground() {
        if (appContext == null) return;
        synchronized (this) {
            if (shutdown) {
                initializing = false;
                return;
            }
        }
        try {
            final TextToSpeech[] holder = new TextToSpeech[1];
            holder[0] = new TextToSpeech(appContext, status -> onTtsInitialized(holder[0], status));
            synchronized (this) {
                if (shutdown) {
                    holder[0].shutdown();
                    initializing = false;
                } else {
                    tts = holder[0];
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "TTS unavailable: " + t.getMessage());
            synchronized (this) {
                initializing = false;
                pendingUtterance = null;
            }
        }
    }

    private void onTtsInitialized(TextToSpeech engine, int status) {
        String toSpeak = null;
        synchronized (this) {
            initializing = false;
            if (shutdown || engine == null || status != TextToSpeech.SUCCESS) {
                if (engine != null) {
                    try { engine.shutdown(); } catch (Throwable ignored) { }
                }
                if (tts == engine) tts = null;
                ready = false;
                pendingUtterance = null;
                return;
            }
            tts = engine;
            ready = true;
            try {
                Locale loc = Locale.getDefault();
                int langRes = engine.isLanguageAvailable(loc);
                if (langRes >= TextToSpeech.LANG_AVAILABLE) {
                    engine.setLanguage(loc);
                } else {
                    engine.setLanguage(Locale.US);
                }
                engine.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                engine.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) { }
                    @Override public void onDone(String utteranceId) { abandonFocus(); }
                    @Override public void onError(String utteranceId) { abandonFocus(); }
                    @Override public void onError(String utteranceId, int errorCode) { abandonFocus(); }
                    @Override public void onStop(String utteranceId, boolean interrupted) { abandonFocus(); }
                });
            } catch (Throwable ignored) { }
            if (pendingUtterance != null && DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE)) {
                toSpeak = pendingUtterance;
                pendingUtterance = null;
                speakNowLocked(toSpeak);
            } else {
                pendingUtterance = null;
            }
        }
    }

    private void speakNowLocked(String clean) {
        if (tts == null || !ready || shutdown) return;
        requestDuckFocus();
        String id = "risk-" + (++utteranceCounter);
        try {
            tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id);
        } catch (Throwable t) {
            Log.d(TAG, "TTS speak failed: " + t.getMessage());
            abandonFocus();
        }
    }

    private void requestDuckFocus() {
        if (audioManager == null) return;
        try {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setOnAudioFocusChangeListener(fc -> { })
                        .build();
            }
            audioManager.requestAudioFocus(focusRequest);
        } catch (Throwable ignored) { }
    }

    private void abandonFocus() {
        if (audioManager == null || focusRequest == null) return;
        try {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } catch (Throwable ignored) { }
    }

    synchronized void shutdown() {
        shutdown = true;
        ready = false;
        initializing = false;
        pendingUtterance = null;
        abandonFocus();
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Throwable ignored) { }
            tts = null;
        }
        initExec.shutdownNow();
    }
}
