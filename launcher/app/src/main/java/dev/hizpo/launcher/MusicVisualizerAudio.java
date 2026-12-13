package dev.hizpo.launcher;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.audiofx.Visualizer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

/**
 * Thread-safe, zero-allocation audio spectrum analyzer driving {@link MusicVisualizerLayer}.
 *
 * <p>Captures live FFT frames from Android's global output mix (audio session 0) via
 * {@link Visualizer} when permitted and active. Once {@code Visualizer(0)} is attached and
 * delivering live callbacks (or has produced live signal in the current playback session), quiet
 * passages stay genuinely quiet instead of blending into synthetic fallback. When {@code Visualizer(0)}
 * is unavailable or has never delivered callbacks, it detects silent FFT after
 * {@value #SILENT_FALLBACK_DELAY_S} s and blends into a gentle, beat-free procedural spectrum.
 */
final class MusicVisualizerAudio {
    private static final String TAG = "206VisualizerAudio";

    static final int BANDS = 16;
    static final float SILENT_FALLBACK_DELAY_S = 0.6f;
    private static final int DEFAULT_SAMPLE_RATE_HZ = 48_000;
    private static final int TARGET_CAPTURE_SIZE = 1024;
    private static final float VISUALIZER_RETRY_INTERVAL_S = 3.0f;

    // Live FFT conditioning: absolute noise gate, adaptive gain control, contrast shaping.
    private static final float LIVE_NOISE_GATE = 0.06f;
    private static final float LIVE_SIGNAL_MIN = 0.08f;
    private static final float AGC_MIN_PEAK = 0.28f;
    private static final float LOUDNESS_GATE_LOW = 0.06f;
    private static final float LOUDNESS_GATE_HIGH = 0.24f;
    private static final float SYNTHETIC_GENTLE_SCALE = 0.48f;
    private static final float AGC_ATTACK_S = 0.12f;
    private static final float AGC_RELEASE_S = 3.5f;
    private static final float CONTRAST_GATE = 0.05f;
    private static final float CONTRAST_EXPONENT = 1.3f;

    // Band smoothing: crisp attack/decay so transients pop without twitching.
    private static final float BAND_ATTACK_S = 0.014f;
    private static final float BAND_DECAY_S = 0.110f;
    private static final float SPECTRUM_RISE_TAU_S = 0.025f;
    private static final float SPECTRUM_FALL_TAU_S = 0.115f;

    // Spectral-flux beat detector.
    private static final float BEAT_AVG_TAU_S = 0.35f;
    private static final float BEAT_DECAY_TAU_S = 0.19f;
    private static final float BEAT_BASS_COOLDOWN_S = 0.18f;
    private static final float BEAT_MID_COOLDOWN_S = 0.16f;

    // Lightweight Music vs. Speech confidence tracker & BPM estimator (zero allocations).
    private static final float SPEECH_FALL_TAU_S = 1.6f;
    private static final float SPEECH_RISE_TAU_S = 2.0f;
    private static final int TEMPO_HISTORY = 12;
    private static final float TEMPO_WINDOW_S = 6.5f;
    private static final float MIN_ONSET_GAP_S = 0.24f;
    private static final float MAX_IOI_S = 1.25f;
    private static final int VOCAL_MOD_HISTORY = 32;
    private static final float VOCAL_MOD_SAMPLE_INTERVAL_S = 0.05f;
    private static final int LINEAR_FEAT_COUNT = 5;

    private static final int MODE_NONE = 0;
    private static final int MODE_LIVE = 1;
    private static final int MODE_SYNTHETIC = 2;

    /** Reusable per-frame output snapshot; mutate in place via {@link #step} with zero allocations. */
    static final class Snapshot {
        final float[] bands = new float[BANDS];
        float bass;
        float mid;
        float treble;
        float energy;
        float beat;
        float musicConfidence = 1f;
        public float bpm = 120f;
        public float tempoFactor = 0.625f;
        public boolean audioSignalAvailable;
        public float liveMusicConfidence = -1f;
        boolean active;
        boolean usingSynthetic;

        boolean isSpeechLikely() {
            return audioSignalAvailable && liveMusicConfidence >= 0f && liveMusicConfidence <= 0.32f;
        }

        boolean isMusicLikely() {
            return audioSignalAvailable && liveMusicConfidence >= 0.62f;
        }

        void reset() {
            for (int i = 0; i < BANDS; i++) bands[i] = 0f;
            bass = 0f;
            mid = 0f;
            treble = 0f;
            energy = 0f;
            beat = 0f;
            musicConfidence = 1f;
            bpm = 120f;
            tempoFactor = 0.625f;
            audioSignalAvailable = false;
            liveMusicConfidence = -1f;
            active = false;
            usingSynthetic = false;
        }
    }

    private final Context context;
    private final Object fftLock = new Object();

    // Written on Visualizer callback thread, read on render thread under fftLock (0 allocations).
    private final float[] liveScratch = new float[BANDS];
    private final float[] liveBands = new float[BANDS];
    private final float[] liveFeatScratch = new float[LINEAR_FEAT_COUNT];
    private final float[] liveFeat = new float[LINEAR_FEAT_COUNT];
    private final float[] currFeat = new float[LINEAR_FEAT_COUNT];
    private long lastLiveEnergyElapsedMs;
    private float lastLiveEnergy;
    private int liveCallbackCount;
    private boolean testFftFed;

    // Render-thread smoothing & state (zero allocations).
    private final float[] targetBands = new float[BANDS];
    private final float[] synthBands = new float[BANDS];
    private final float[] smoothBands = new float[BANDS];
    private float smoothBass;
    private float smoothMid;
    private float smoothTreble;
    private float smoothEnergy;

    private Visualizer visualizer;
    private boolean liveAttached;
    private boolean everSawLiveSignal;
    private volatile boolean enabled;
    private HandlerThread vizThread;
    private Handler vizHandler;
    private volatile boolean vizReleaseQueued;
    private boolean wasPlaying;
    private float retryTimerS;
    private float silentFftTimeS;
    private float syntheticMix;
    private float synthTimeS;

    // Adaptive gain control: rolling peak of the (noise-gated) live bands.
    private float agcPeak = AGC_MIN_PEAK;

    // Beat detector state (positive spectral flux on bass and snare/mid vs a fast local average).
    private float bassAvg;
    private float midAvg;
    private float beatEnv;
    private float bassCooldownS;
    private float midCooldownS;

    // Tempo / BPM estimator & Music vs. Speech classifier state (zero allocations).
    private final float[] tempoOnsetTimes = new float[TEMPO_HISTORY];
    private final float[] percOnsetTimes = new float[TEMPO_HISTORY];
    private final float[] ioiScratch = new float[TEMPO_HISTORY];
    private final float[] devScratch = new float[TEMPO_HISTORY];
    private final float[] ioiStats = new float[4];
    private int tempoOnsetHead;
    private int tempoOnsetCount;
    private float lastTempoOnsetTimeS = -10f;
    private float tempoFluxAvg;
    private float estimatedBpm = 96f;
    private int lastTrackSeed;
    private boolean hasTrackSeed;
    private float trackChangeFastTimerS;

    private int percOnsetHead;
    private int percOnsetCount;
    private float lastPercOnsetTimeS = -10f;
    private float percAvg;
    private float percFluxAvg;
    private float percCooldownS;

    private final float[] vocalHistory = new float[VOCAL_MOD_HISTORY];
    private int vocalHistHead;
    private int vocalHistCount;
    private float vocalSampleTimerS;
    private float bandExtremesAvg = 0.5f;
    private float sustainScore = 0.5f;
    private int prevPeakBin = -1;
    private float lastSustainFrameTimeS = -1f;
    private int lastProcessedCallbackCount;

    private float classifierTimeS;
    private float sinceLastLiveSignalS = 10f;
    private float musicConfidence = 1f;

    // Diagnostics.
    private int lastLoggedMode = MODE_NONE;
    private boolean permissionWarned;

    MusicVisualizerAudio() {
        this(null);
    }

    MusicVisualizerAudio(Context context) {
        this.context = context != null ? context.getApplicationContext() : null;
    }

    private Handler ensureVizHandler() {
        if (vizHandler != null) return vizHandler;
        vizThread = new HandlerThread("206VizAudio", Process.THREAD_PRIORITY_BACKGROUND);
        vizThread.start();
        vizHandler = new Handler(vizThread.getLooper());
        return vizHandler;
    }

    /** Enables or disables live audio capture; safe to call from any thread. */
    void setEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        if (!enabled) {
            if (vizHandler != null) {
                vizReleaseQueued = true;
                vizHandler.post(this::releaseVisualizer);
            } else {
                releaseVisualizer();
            }
        }
    }

    /** Releases the native {@link Visualizer} if held. */
    void release() {
        enabled = false;
        Handler h = vizHandler;
        HandlerThread t = vizThread;
        vizHandler = null;
        vizThread = null;
        if (h != null) {
            h.post(() -> {
                releaseVisualizer();
                if (t != null) t.quitSafely();
            });
        } else {
            releaseVisualizer();
        }
    }

    /** Feeds an 8-band spectrum directly from AudioSink PCM (zero allocations). */
    void setExternalSpectrum(float[] bands) {
        if (bands == null) return;
        float peak = 0f;
        long nowMs = hasAndroidClock() ? SystemClock.elapsedRealtime() : 0L;
        synchronized (fftLock) {
            int n = Math.min(BANDS, bands.length);
            for (int i = 0; i < n; i++) {
                float v = Math.max(0f, Math.min(1f, bands[i]));
                liveBands[i] = v;
                if (v > peak) peak = v;
            }
            for (int i = n; i < BANDS; i++) liveBands[i] = 0f;
            lastLiveEnergy = peak;
            lastLiveEnergyElapsedMs = nowMs;
            liveCallbackCount++;
            testFftFed = true;
        }
    }

    /**
     * Advances the analyzer by {@code dt} seconds and writes the smoothed spectrum into {@code out}.
     * Performs zero heap allocations.
     */
    void step(float dt, boolean playing, int trackSeed, Snapshot out) {
        if (out == null) return;
        float clampedDt = Math.max(0f, Math.min(dt, 0.1f));

        if (!hasTrackSeed || trackSeed != lastTrackSeed) {
            hasTrackSeed = true;
            lastTrackSeed = trackSeed;
            tempoOnsetHead = 0;
            tempoOnsetCount = 0;
            lastTempoOnsetTimeS = -10f;
            percOnsetHead = 0;
            percOnsetCount = 0;
            lastPercOnsetTimeS = -10f;
            vocalHistHead = 0;
            vocalHistCount = 0;
            vocalSampleTimerS = 0f;
            prevPeakBin = -1;
            trackChangeFastTimerS = 2.5f;
        }
        trackChangeFastTimerS = Math.max(0f, trackChangeFastTimerS - clampedDt);

        if (context != null) {
            if (enabled && playing) {
                if (!wasPlaying) retryTimerS = 0f;
                retryTimerS -= clampedDt;
                if (visualizer == null && retryTimerS <= 0f) {
                    retryTimerS = VISUALIZER_RETRY_INTERVAL_S;
                    ensureVizHandler().post(this::initVisualizer);
                }
            } else if (!enabled && visualizer != null && !vizReleaseQueued) {
                vizReleaseQueued = true;
                if (vizHandler != null) vizHandler.post(this::releaseVisualizer);
                else releaseVisualizer();
            }
        }
        wasPlaying = playing;

        // Read latest live FFT snapshot without allocating.
        float livePeakEnergy;
        boolean callbacksReceived;
        int callbackSeq;
        boolean liveInputSource;
        long nowMs = hasAndroidClock() ? SystemClock.elapsedRealtime() : 0L;
        synchronized (fftLock) {
            for (int i = 0; i < BANDS; i++) targetBands[i] = liveBands[i];
            for (int i = 0; i < LINEAR_FEAT_COUNT; i++) currFeat[i] = liveFeat[i];
            livePeakEnergy = lastLiveEnergy;
            if (nowMs > 0L && nowMs - lastLiveEnergyElapsedMs > 450L) {
                livePeakEnergy = 0f;
                for (int i = 0; i < BANDS; i++) targetBands[i] = 0f;
                for (int i = 0; i < LINEAR_FEAT_COUNT; i++) currFeat[i] = 0f;
            }
            callbackSeq = liveCallbackCount;
            callbacksReceived = callbackSeq > 0;
            liveInputSource = liveAttached || testFftFed;
        }

        boolean hasLiveSignal = livePeakEnergy > LIVE_SIGNAL_MIN;
        if (playing && hasLiveSignal) {
            everSawLiveSignal = true;
            sinceLastLiveSignalS = 0f;
        } else if (!playing) {
            everSawLiveSignal = false;
            sinceLastLiveSignalS = 10f;
        } else {
            sinceLastLiveSignalS += clampedDt;
        }
        boolean trustLiveAudio = liveAttached && (callbacksReceived || everSawLiveSignal);
        float loudnessGate = (playing && hasLiveSignal)
                ? smoothstep(LOUDNESS_GATE_LOW, LOUDNESS_GATE_HIGH, livePeakEnergy)
                : 0f;

        if (playing && hasLiveSignal) {
            applyAgc(clampedDt, loudnessGate);
        } else {
            for (int i = 0; i < BANDS; i++) targetBands[i] = 0f;
            agcPeak = Math.max(AGC_MIN_PEAK, moveExp(agcPeak, AGC_MIN_PEAK, clampedDt, AGC_RELEASE_S));
        }
        if (playing) {
            synthTimeS += clampedDt;
            if (hasLiveSignal || trustLiveAudio) {
                silentFftTimeS = 0f;
                syntheticMix = moveExp(syntheticMix, 0f, clampedDt, 0.15f);
            } else {
                silentFftTimeS += clampedDt;
                if (silentFftTimeS > SILENT_FALLBACK_DELAY_S) {
                    syntheticMix = moveExp(syntheticMix, 1f, clampedDt, 0.35f);
                }
            }

            if (syntheticMix > 0.002f) {
                fillSyntheticBands(synthTimeS, trackSeed, synthBands);
                for (int i = 0; i < BANDS; i++) {
                    float synthVal = synthBands[i] * SYNTHETIC_GENTLE_SCALE;
                    targetBands[i] = targetBands[i] + (synthVal - targetBands[i]) * syntheticMix;
                }
            }
        } else {
            silentFftTimeS = 0f;
            syntheticMix = moveExp(syntheticMix, 0f, clampedDt, 0.25f);
            for (int i = 0; i < BANDS; i++) targetBands[i] = 0f;
        }

        // Crisp attack, quick decay per band.
        float maxBand = 0f;
        for (int i = 0; i < BANDS; i++) {
            float target = clamp01(targetBands[i]);
            float cur = smoothBands[i];
            float tau = !playing ? 0.22f : (target > cur ? BAND_ATTACK_S : BAND_DECAY_S);
            cur = moveExp(cur, target, clampedDt, tau);
            if (!playing && cur < 0.002f) cur = 0f;
            smoothBands[i] = cur;
            out.bands[i] = cur;
            if (cur > maxBand) maxBand = cur;
        }

        float rawBass = bandRangeEnergy(smoothBands, 0, 4);
        float rawMid = bandRangeEnergy(smoothBands, 4, 10);
        float rawTreble = bandRangeEnergy(smoothBands, 10, BANDS);
        float rawEnergy = clamp01(0.45f * rawBass + 0.35f * rawMid + 0.20f * rawTreble);

        smoothBass = moveExp(smoothBass, rawBass, clampedDt,
                !playing ? SPECTRUM_FALL_TAU_S : (rawBass > smoothBass ? SPECTRUM_RISE_TAU_S : SPECTRUM_FALL_TAU_S));
        smoothMid = moveExp(smoothMid, rawMid, clampedDt,
                !playing ? SPECTRUM_FALL_TAU_S : (rawMid > smoothMid ? SPECTRUM_RISE_TAU_S : SPECTRUM_FALL_TAU_S));
        smoothTreble = moveExp(smoothTreble, rawTreble, clampedDt,
                !playing ? SPECTRUM_FALL_TAU_S : (rawTreble > smoothTreble ? SPECTRUM_RISE_TAU_S : SPECTRUM_FALL_TAU_S));
        smoothEnergy = moveExp(smoothEnergy, rawEnergy, clampedDt,
                !playing ? SPECTRUM_FALL_TAU_S : (rawEnergy > smoothEnergy ? SPECTRUM_RISE_TAU_S : SPECTRUM_FALL_TAU_S));
        if (!playing) {
            if (smoothBass < 0.002f) smoothBass = 0f;
            if (smoothMid < 0.002f) smoothMid = 0f;
            if (smoothTreble < 0.002f) smoothTreble = 0f;
            if (smoothEnergy < 0.002f) smoothEnergy = 0f;
        }

        boolean audioSignalAvailable = playing && liveInputSource && syntheticMix < 0.25f
                && (hasLiveSignal || (everSawLiveSignal && sinceLastLiveSignalS < 0.8f));

        // Beat / onset detector: positive spectral flux on live bass and snare/mid (un-smoothed targets)
        // against a fast-tracking local average, gated by absolute loudness so quiet passages stay calm.
        bassCooldownS = Math.max(0f, bassCooldownS - clampedDt);
        midCooldownS = Math.max(0f, midCooldownS - clampedDt);
        percCooldownS = Math.max(0f, percCooldownS - clampedDt);
        if (playing) {
            classifierTimeS += clampedDt;
        }
        if (playing && hasLiveSignal && syntheticMix < 0.25f) {
            float bassLevel = bandRangeEnergy(targetBands, 0, 4);
            float midLevel = bandRangeEnergy(targetBands, 4, 9);
            float bassFlux = bassLevel - bassAvg;
            float midFlux = midLevel - midAvg;
            float maxFlux = Math.max(0f, Math.max(bassFlux, midFlux));
            tempoFluxAvg = moveExp(tempoFluxAvg, maxFlux, clampedDt, 1.2f);

            if (bassCooldownS <= 0f && bassLevel > 0.28f && bassFlux > 0.16f + 0.18f * bassAvg) {
                float strength = clamp01(0.55f + bassFlux * 0.70f) * loudnessGate;
                if (strength > beatEnv) beatEnv = strength;
                bassCooldownS = BEAT_BASS_COOLDOWN_S;
            }
            if (midCooldownS <= 0f && midLevel > 0.30f && midFlux > 0.18f + 0.18f * midAvg) {
                float strength = clamp01(0.50f + midFlux * 0.70f) * loudnessGate;
                if (strength > beatEnv) beatEnv = strength;
                midCooldownS = BEAT_MID_COOLDOWN_S;
            }
            if ((bassFlux > 0.11f || midFlux > 0.14f)
                    && maxFlux > tempoFluxAvg * 1.55f + 0.06f
                    && loudnessGate > 0.20f
                    && classifierTimeS - lastTempoOnsetTimeS >= MIN_ONSET_GAP_S) {
                recordTempoOnset(classifierTimeS);
            }
            bassAvg = moveExp(bassAvg, bassLevel, clampedDt, BEAT_AVG_TAU_S);
            midAvg = moveExp(midAvg, midLevel, clampedDt, BEAT_AVG_TAU_S);

            // Percussive-only flux (< 100 Hz sub-bass + > 4 kHz hi-hat/cymbals, never vocal midrange).
            float linPerc = currFeat[3];
            float percFlux = Math.max(0f, linPerc - percAvg);
            percAvg = moveExp(percAvg, linPerc, clampedDt, BEAT_AVG_TAU_S);
            percFluxAvg = moveExp(percFluxAvg, percFlux, clampedDt, 1.2f);
            if (percCooldownS <= 0f
                    && linPerc > 0.04f
                    && percFlux > Math.max(0.025f, percFluxAvg * 1.45f + 0.015f)
                    && classifierTimeS - lastPercOnsetTimeS >= MIN_ONSET_GAP_S) {
                recordPercOnset(classifierTimeS);
                percCooldownS = MIN_ONSET_GAP_S;
            }
        } else {
            bassAvg = moveExp(bassAvg, 0f, clampedDt, 0.25f);
            midAvg = moveExp(midAvg, 0f, clampedDt, 0.25f);
            percAvg = moveExp(percAvg, 0f, clampedDt, 0.25f);
            percFluxAvg = moveExp(percFluxAvg, 0f, clampedDt, 0.5f);
            tempoFluxAvg = moveExp(tempoFluxAvg, 0f, clampedDt, 0.5f);
        }
        beatEnv *= (float) Math.exp(-clampedDt / BEAT_DECAY_TAU_S);
        if (beatEnv < 0.001f) beatEnv = 0f;

        updateTempoEstimate(clampedDt, playing, trackSeed);
        updateMusicConfidence(clampedDt, playing, hasLiveSignal, audioSignalAvailable, livePeakEnergy, callbackSeq);

        float tempoFactor = clamp01((estimatedBpm - 60f) / 96f);
        float energyScale = 0.25f + 0.75f * musicConfidence;
        float dampedEnergy = clamp01(smoothEnergy * energyScale);
        float dampedBeat = clamp01(beatEnv * musicConfidence);

        int mode = !playing ? MODE_NONE : (syntheticMix > 0.5f ? MODE_SYNTHETIC : (hasLiveSignal ? MODE_LIVE : MODE_NONE));
        if (mode != MODE_NONE && mode != lastLoggedMode) {
            lastLoggedMode = mode;
            logInfo(mode == MODE_LIVE ? "Mode: live FFT" : "Mode: synthetic fallback");
        }

        out.bass = smoothBass;
        out.mid = smoothMid;
        out.treble = smoothTreble;
        out.energy = dampedEnergy;
        out.beat = dampedBeat;
        out.musicConfidence = musicConfidence;
        out.bpm = estimatedBpm;
        out.tempoFactor = tempoFactor;
        out.audioSignalAvailable = audioSignalAvailable;
        out.liveMusicConfidence = audioSignalAvailable ? musicConfidence : -1f;
        out.usingSynthetic = playing && syntheticMix > 0.5f;
        out.active = playing || dampedEnergy > 0.002f || dampedBeat > 0.002f || maxBand > 0.002f;
    }

    /** Test helper: simulates whether {@link Visualizer}(0) is attached. */
    void setLiveAttachedForTest(boolean attached) {
        liveAttached = attached;
        if (!attached) {
            everSawLiveSignal = false;
            synchronized (fftLock) {
                liveCallbackCount = 0;
                testFftFed = false;
            }
        }
    }

    /** Test helper: injects a live FFT frame directly without needing Android audio hardware. */
    void feedFftForTest(byte[] fft, int sampleRateHz) {
        processFftBytes(fft, sampleRateHz, liveScratch, liveFeatScratch);
        float max = 0f;
        synchronized (fftLock) {
            for (int i = 0; i < BANDS; i++) {
                liveBands[i] = liveScratch[i];
                if (liveScratch[i] > max) max = liveScratch[i];
            }
            for (int i = 0; i < LINEAR_FEAT_COUNT; i++) {
                liveFeat[i] = liveFeatScratch[i];
            }
            lastLiveEnergy = max;
            lastLiveEnergyElapsedMs = 0L; // JVM tests run without SystemClock
            testFftFed = true;
            liveCallbackCount++;
        }
    }

    /**
     * Parses Android {@link Visualizer} FFT bytes into {@value #BANDS} logarithmic frequency bands
     * normalized to {@code [0, 1]} at the default 48 kHz sample rate. Zero allocations.
     */
    static void processFftBytes(byte[] fft, float[] outBands) {
        processFftBytes(fft, DEFAULT_SAMPLE_RATE_HZ, outBands, null);
    }

    /**
     * Parses Android {@link Visualizer} FFT bytes into {@value #BANDS} logarithmic frequency bands
     * normalized to {@code [0, 1]}. Zero allocations.
     */
    static void processFftBytes(byte[] fft, int sampleRateHz, float[] outBands) {
        processFftBytes(fft, sampleRateHz, outBands, null);
    }

    /**
     * Parses Android {@link Visualizer} FFT bytes into {@value #BANDS} logarithmic bands and optional
     * linear-domain acoustic features ({@code [0]=linSub, [1]=linVocal, [2]=linHigh, [3]=linPerc,
     * [4]=tonalPeakBin}). Zero allocations.
     */
    private static void processFftBytes(byte[] fft, int sampleRateHz, float[] outBands, float[] outLinearFeat) {
        if (outBands == null || outBands.length == 0) return;
        int bands = outBands.length;
        if (fft == null || fft.length < 4) {
            for (int i = 0; i < bands; i++) outBands[i] = 0f;
            if (outLinearFeat != null && outLinearFeat.length >= LINEAR_FEAT_COUNT) {
                for (int i = 0; i < LINEAR_FEAT_COUNT; i++) outLinearFeat[i] = 0f;
                outLinearFeat[4] = -1f;
            }
            return;
        }
        int rate = sampleRateHz <= 0 ? DEFAULT_SAMPLE_RATE_HZ : sampleRateHz;
        int numBins = fft.length / 2;
        if (numBins <= 1) {
            for (int i = 0; i < bands; i++) outBands[i] = 0f;
            if (outLinearFeat != null && outLinearFeat.length >= LINEAR_FEAT_COUNT) {
                for (int i = 0; i < LINEAR_FEAT_COUNT; i++) outLinearFeat[i] = 0f;
                outLinearFeat[4] = -1f;
            }
            return;
        }

        float fMin = Math.max(40f, rate / (float) fft.length);
        float fMax = Math.max(fMin * 2f, rate * 0.49f);
        double logRatio = Math.log(fMax / fMin);
        double normDenom = Math.log1p(128.0 * 0.25);

        for (int b = 0; b < bands; b++) {
            double fLow = fMin * Math.exp(logRatio * b / bands);
            double fHigh = fMin * Math.exp(logRatio * (b + 1) / bands);
            int binStart = clampInt((int) Math.floor(fLow * fft.length / rate), 1, numBins - 1);
            int binEnd = clampInt((int) Math.ceil(fHigh * fft.length / rate), binStart, numBins - 1);

            float sumSq = 0f;
            float peak = 0f;
            int count = binEnd - binStart + 1;
            for (int k = binStart; k <= binEnd; k++) {
                float re = fft[2 * k];
                float im = fft[2 * k + 1];
                float mag = (float) Math.hypot(re, im);
                sumSq += mag * mag;
                if (mag > peak) peak = mag;
            }
            float rms = (float) Math.sqrt(sumSq / Math.max(1, count));
            float agg = 0.30f * rms + 0.70f * peak;
            float tilt = 0.94f + 0.22f * (bands > 1 ? b / (float) (bands - 1) : 0f);
            float norm = agg <= 0.5f ? 0f : (float) (Math.log1p(agg * 0.25) / normDenom) * tilt;
            outBands[b] = clamp01(norm);
        }

        if (outLinearFeat != null && outLinearFeat.length >= LINEAR_FEAT_COUNT) {
            // Linear-domain RMS bands BEFORE log1p compression (1/128 normalized).
            int subStart = clampInt((int) Math.floor(40f * fft.length / rate), 1, numBins - 1);
            int subEnd = clampInt((int) Math.floor(85f * fft.length / rate), subStart, numBins - 1);
            int percSubEnd = clampInt((int) Math.floor(100f * fft.length / rate), subStart, numBins - 1);
            int vocStart = clampInt(Math.round(250f * fft.length / rate), 1, numBins - 1);
            int vocEnd = clampInt(Math.round(3200f * fft.length / rate), vocStart, numBins - 1);
            int highStart = clampInt(Math.round(5000f * fft.length / rate), 1, numBins - 1);
            int highEnd = clampInt(Math.round(14000f * fft.length / rate), highStart, numBins - 1);
            int percHighStart = clampInt(Math.round(4000f * fft.length / rate), 1, numBins - 1);
            int susStart = clampInt(Math.round(100f * fft.length / rate), 1, numBins - 1);
            int susEnd = clampInt(Math.round(4000f * fft.length / rate), susStart, numBins - 1);

            float subRms = binRangeLinearRms(fft, subStart, subEnd);
            float vocRms = binRangeLinearRms(fft, vocStart, vocEnd);
            float highRms = binRangeLinearRms(fft, highStart, highEnd);
            float percSubRms = binRangeLinearRms(fft, subStart, percSubEnd);
            float percHighRms = binRangeLinearRms(fft, percHighStart, highEnd);

            float bestMag = 0f;
            int bestBin = -1;
            for (int k = susStart; k <= susEnd; k++) {
                float mag = (float) Math.hypot(fft[2 * k], fft[2 * k + 1]);
                if (mag > bestMag) {
                    bestMag = mag;
                    bestBin = k;
                }
            }

            outLinearFeat[0] = subRms;
            outLinearFeat[1] = vocRms;
            outLinearFeat[2] = highRms;
            outLinearFeat[3] = 0.65f * percSubRms + 0.55f * percHighRms;
            outLinearFeat[4] = bestMag > 1.5f ? bestBin : -1f;
        }
    }

    private static float binRangeLinearRms(byte[] fft, int startBin, int endBin) {
        float sumSq = 0f;
        int count = Math.max(1, endBin - startBin + 1);
        for (int k = startBin; k <= endBin; k++) {
            float re = fft[2 * k] / 128f;
            float im = fft[2 * k + 1] / 128f;
            sumSq += re * re + im * im;
        }
        return (float) Math.sqrt(sumSq / count);
    }

    static float syntheticBpmForSeed(int trackSeed) {
        int h = mixSeed(trackSeed);
        return 94f + (h & 0x3F) * (38f / 63f); // 94..132 BPM
    }

    /**
     * Generates an organic, musical 16-band spectrum driven by {@code timeS} and {@code trackSeed}
     * for head-unit sources whose audio bypasses Android's software mixer.
     */
    static void fillSyntheticBands(float timeS, int trackSeed, float[] outBands) {
        if (outBands == null || outBands.length == 0) return;
        int h = mixSeed(trackSeed);
        float bpm = syntheticBpmForSeed(trackSeed);
        float beatFreq = bpm / 60f;
        float phase = ((h >>> 6) & 0xFF) / 255f;
        float beatPos = timeS * beatFreq + phase;
        float beatFrac = beatPos - (float) Math.floor(beatPos);
        int barBeat = ((int) Math.floor(beatPos)) & 3;

        // Kick on 1 & 3 (+ occasional syncopated ghost kick from seed).
        boolean ghost = ((h >>> 14) & 1) == 1 && barBeat == 3;
        float kick = (barBeat == 0 || barBeat == 2)
                ? (float) Math.exp(-beatFrac * 6.8f)
                : (ghost && beatFrac > 0.5f ? (float) Math.exp(-(beatFrac - 0.5f) * 9.0f) * 0.65f : 0f);

        // Snare / clap on 2 & 4.
        float snare = (barBeat == 1 || barBeat == 3)
                ? (float) Math.exp(-beatFrac * 7.5f) * 0.85f
                : 0f;

        // Hi-hat / shimmer 8th-note groove with slow phrase breathing.
        float eighthFrac = (beatPos * 2f) - (float) Math.floor(beatPos * 2f);
        float hat = (float) Math.exp(-eighthFrac * 10.5f) * (0.45f + 0.35f * (float) Math.sin(timeS * 1.1f + phase));
        float phrase = 0.72f + 0.28f * (float) Math.sin(timeS * 0.42f + ((h >>> 15) & 0xF));
        float warmth = 0.85f + 0.25f * (((h >>> 19) & 0x7) / 7f);

        int n = outBands.length;
        for (int i = 0; i < n; i++) {
            float u = n > 1 ? i / (float) (n - 1) : 0f;
            float bassWeight = (float) Math.exp(-Math.pow(u / 0.26f, 2.0));
            float midWeight = (float) Math.exp(-Math.pow((u - 0.48f) / 0.24f, 2.0));
            float highWeight = (float) Math.exp(-Math.pow((u - 0.86f) / 0.22f, 2.0));

            float harmonic = 0.5f + 0.5f * (float) Math.sin(timeS * (1.7f + u * 2.9f) + i * 0.85f + phase * 6.283f);
            float ripple = 0.5f + 0.5f * (float) Math.cos(beatPos * 3.14159f + i * 0.55f);

            float v = kick * bassWeight * 0.92f * warmth
                    + snare * midWeight * 0.82f
                    + hat * highWeight * 0.78f
                    + (0.12f + 0.22f * harmonic * ripple) * phrase;
            outBands[i] = clamp01(v);
        }
    }

    /**
     * Normalizes {@link #targetBands} (raw live FFT bands) in place: absolute noise gate, rolling-peak
     * adaptive gain (fast attack, slow release, floored at {@link #AGC_MIN_PEAK}), contrast curve, and
     * absolute {@code loudnessGate} scaling so quiet passages stay calm while normal/loud tracks use
     * the full 0..1 range. Zero allocations.
     */
    private void applyAgc(float dt, float loudnessGate) {
        float liveMax = 0f;
        for (int i = 0; i < BANDS; i++) {
            float g = targetBands[i] - LIVE_NOISE_GATE;
            if (g < 0f) g = 0f;
            targetBands[i] = g;
            if (g > liveMax) liveMax = g;
        }
        if (liveMax > agcPeak) {
            agcPeak = moveExp(agcPeak, liveMax, dt, AGC_ATTACK_S);
        } else {
            agcPeak = moveExp(agcPeak, liveMax, dt, AGC_RELEASE_S);
        }
        if (agcPeak < AGC_MIN_PEAK) agcPeak = AGC_MIN_PEAK;
        float inv = 1f / agcPeak;
        float span = 1f - CONTRAST_GATE;
        for (int i = 0; i < BANDS; i++) {
            float n = clamp01(targetBands[i] * inv);
            n = (n - CONTRAST_GATE) / span;
            float shaped = n <= 0f ? 0f : (n >= 1f ? 1f : (float) Math.pow(n, CONTRAST_EXPONENT));
            targetBands[i] = shaped * loudnessGate;
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (RuntimeException ignored) {
            // Plain-JVM unit tests: android.util.Log is not mocked.
        }
    }

    private void initVisualizer() {
        if (context == null || !enabled || visualizer != null) return;
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                if (!permissionWarned) {
                    permissionWarned = true;
                    Log.w(TAG, "RECORD_AUDIO not granted; Visualizer(0) unavailable, using synthetic fallback");
                }
                return;
            }
            Visualizer v = new Visualizer(0);
            int[] range = Visualizer.getCaptureSizeRange();
            int size = TARGET_CAPTURE_SIZE;
            if (range != null && range.length >= 2) {
                size = Math.max(range[0], Math.min(range[1], TARGET_CAPTURE_SIZE));
            }
            v.setEnabled(false);
            v.setCaptureSize(size);
            int rateMHz = Visualizer.getMaxCaptureRate();
            v.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer vis, byte[] waveform, int samplingRate) {
                    // Unused; FFT mode only.
                }

                @Override
                public void onFftDataCapture(Visualizer vis, byte[] fft, int samplingRate) {
                    int hz = samplingRate > 200_000 ? samplingRate / 1000 : samplingRate;
                    processFftBytes(fft, hz, liveScratch, liveFeatScratch);
                    float max = 0f;
                    long ts = SystemClock.elapsedRealtime();
                    synchronized (fftLock) {
                        for (int i = 0; i < BANDS; i++) {
                            liveBands[i] = liveScratch[i];
                            if (liveScratch[i] > max) max = liveScratch[i];
                        }
                        for (int i = 0; i < LINEAR_FEAT_COUNT; i++) {
                            liveFeat[i] = liveFeatScratch[i];
                        }
                        lastLiveEnergy = max;
                        lastLiveEnergyElapsedMs = ts;
                        liveCallbackCount++;
                    }
                }
            }, rateMHz, false, true);
            v.setEnabled(true);
            visualizer = v;
            liveAttached = true;
            Log.i(TAG, "Live Visualizer(0) attached, rate=" + rateMHz);
        } catch (RuntimeException e) {
            Log.w(TAG, "Visualizer unavailable on session 0, using reactive fallback", e);
            releaseVisualizer();
        }
    }

    private void releaseVisualizer() {
        vizReleaseQueued = false;
        Visualizer v = visualizer;
        visualizer = null;
        liveAttached = false;
        everSawLiveSignal = false;
        if (v != null) {
            try {
                v.setEnabled(false);
            } catch (RuntimeException ignored) { }
            try {
                v.release();
            } catch (RuntimeException ignored) { }
        }
        synchronized (fftLock) {
            for (int i = 0; i < BANDS; i++) liveBands[i] = 0f;
            for (int i = 0; i < LINEAR_FEAT_COUNT; i++) liveFeat[i] = 0f;
            liveFeat[4] = -1f;
            lastLiveEnergy = 0f;
            lastLiveEnergyElapsedMs = 0L;
            liveCallbackCount = 0;
            testFftFed = false;
        }
    }

    private void updateTempoEstimate(float dt, boolean playing, int trackSeed) {
        if (!playing) {
            if (beatEnv <= 0f) {
                estimatedBpm = moveExp(estimatedBpm, 96f, dt, 3.0f);
            }
            return;
        }

        float targetBpm;
        if (syntheticMix > 0.5f) {
            targetBpm = syntheticBpmForSeed(trackSeed);
        } else {
            computeIoiStats(tempoOnsetTimes, tempoOnsetHead, tempoOnsetCount, classifierTimeS, TEMPO_WINDOW_S, ioiStats);
            int n = Math.round(ioiStats[0]);
            float medIoi = ioiStats[1];
            float madIoi = ioiStats[2];
            int recentOnsets = Math.round(ioiStats[3]);

            float onsetDensity = clamp01(recentOnsets / 8f);
            float fallbackBpm = 62f + 26f * clamp01(smoothEnergy * 1.1f + onsetDensity * 0.35f);

            if (n >= 3 && medIoi > 0f) {
                float instBpm = 60f / Math.max(0.20f, medIoi);
                // Conservative octave folding: fold extreme outliers only; ballads (60-85 BPM) stay slow.
                if (instBpm < 54f) instBpm *= 2f;
                else if (instBpm > 172f) instBpm *= 0.5f;
                instBpm = Math.max(55f, Math.min(175f, instBpm));

                float bpmConfidence = clamp01((n - 2) / 5f)
                        * (1f - clamp01(madIoi / Math.max(1e-4f, medIoi * 0.45f)));
                if (bpmConfidence < 0.25f) {
                    bpmConfidence = 0f;
                }
                targetBpm = fallbackBpm + (instBpm - fallbackBpm) * bpmConfidence;
            } else {
                targetBpm = fallbackBpm;
            }
        }

        float tau = trackChangeFastTimerS > 0f ? 0.6f : (targetBpm > estimatedBpm ? 1.6f : 2.4f);
        estimatedBpm = Math.max(55f, Math.min(175f, moveExp(estimatedBpm, targetBpm, dt, tau)));
    }

    private void updateMusicConfidence(float dt, boolean playing, boolean hasLiveSignal,
            boolean audioSignalAvailable, float livePeakEnergy, int callbackSeq) {
        if (!playing) {
            // Keep confidence frozen while beatEnv decays so paused beats always decay monotonically.
            if (beatEnv <= 0f) {
                musicConfidence = moveExp(musicConfidence, 1f, dt, 2.0f);
                bandExtremesAvg = moveExp(bandExtremesAvg, 0.5f, dt, 1.5f);
                sustainScore = moveExp(sustainScore, 0.5f, dt, 1.5f);
            }
            return;
        }

        if (syntheticMix > 0.65f) {
            musicConfidence = moveExp(musicConfidence, 1f, dt, 0.65f);
            return;
        }

        if (!audioSignalAvailable) {
            // Keep visualizer responsive when no live signal is available, while Snapshot exposes
            // audioSignalAvailable=false and liveMusicConfidence=-1f to speech/radio detectors.
            musicConfidence = moveExp(musicConfidence, 1f, dt, 1.5f);
            return;
        }

        float linSub = currFeat[0];
        float linVocal = currFeat[1];
        float linHigh = currFeat[2];
        int peakBin = Math.round(currFeat[4]);

        // Ignore ultra-quiet sub-speech noise floors when no vocal history has been observed yet,
        // while still allowing brief speech pauses (< 0.8 s) after active vocal frames to count as valleys.
        boolean inSpeechGap = !hasLiveSignal && vocalHistCount > 0;
        if (!inSpeechGap && livePeakEnergy < 0.15f && linVocal < 0.01f && linSub < 0.01f && linHigh < 0.01f) {
            return;
        }

        if (hasLiveSignal) {
            // Feature 1: True Sub-Bass (40-85 Hz) & High-Shimmer (5-14 kHz) vs. Vocal Formants (250-3200 Hz).
            float subRatio = linSub / (linVocal + 1e-4f);
            float highRatio = linHigh / (linVocal + 1e-4f);
            float subScore = clamp01((subRatio - 0.06f) / 0.24f);
            float highScore = clamp01((highRatio - 0.04f) / 0.16f);
            float bandExtremesInst = 0.60f * subScore + 0.40f * highScore;
            bandExtremesAvg = moveExp(bandExtremesAvg, bandExtremesInst, dt, 2.5f);
        }

        // Feature 2: 4 Hz Syllabic Modulation Energy (sampled at ~20 Hz over a ~1.6 s window).
        vocalSampleTimerS += dt;
        if (vocalSampleTimerS >= VOCAL_MOD_SAMPLE_INTERVAL_S) {
            vocalSampleTimerS -= VOCAL_MOD_SAMPLE_INTERVAL_S;
            if (vocalSampleTimerS > VOCAL_MOD_SAMPLE_INTERVAL_S) vocalSampleTimerS = 0f;
            vocalHistory[vocalHistHead] = hasLiveSignal ? linVocal : 0f;
            vocalHistHead = (vocalHistHead + 1) % VOCAL_MOD_HISTORY;
            if (vocalHistCount < VOCAL_MOD_HISTORY) vocalHistCount++;
        }
        float steadinessScore = computeSteadinessScore();

        // Feature 3: Percussive-only beat regularity (< 100 Hz + > 4 kHz).
        float rhythmScore = computePercussiveRhythmScore(classifierTimeS);

        // Feature 4: Harmonic sustain in 100-4000 Hz across consecutive FFT frames.
        if (inSpeechGap) {
            sustainScore = moveExp(sustainScore, 0f, dt, 0.25f);
            prevPeakBin = -1;
        } else if (callbackSeq != lastProcessedCallbackCount) {
            lastProcessedCallbackCount = callbackSeq;
            float frameDt = lastSustainFrameTimeS >= 0f
                    ? Math.max(0.016f, Math.min(0.25f, classifierTimeS - lastSustainFrameTimeS))
                    : 0.05f;
            lastSustainFrameTimeS = classifierTimeS;
            boolean sustainedPeak = peakBin > 0 && prevPeakBin > 0
                    && Math.abs(peakBin - prevPeakBin) <= 1 && linVocal > 0.008f;
            sustainScore = moveExp(sustainScore, sustainedPeak ? 1f : 0f, frameDt, sustainedPeak ? 0.35f : 0.25f);
            prevPeakBin = peakBin;
        }

        float rawMusicScore = 0.35f * bandExtremesAvg
                + 0.30f * steadinessScore
                + 0.25f * rhythmScore
                + 0.10f * sustainScore;
        float targetConf = clamp01((rawMusicScore - 0.28f) / 0.40f);
        float tau = targetConf < musicConfidence ? SPEECH_FALL_TAU_S : SPEECH_RISE_TAU_S;
        musicConfidence = clamp01(moveExp(musicConfidence, targetConf, dt, tau));
    }

    private float computeSteadinessScore() {
        if (vocalHistCount < 8) return 0.5f;
        float sum = 0f;
        for (int i = 0; i < vocalHistCount; i++) {
            sum += vocalHistory[i];
        }
        float mean = sum / vocalHistCount;
        if (mean < 1e-4f) return 0.5f;

        float thresh = 0.50f * mean;
        int lowCount = 0;
        float varSum = 0f;
        for (int i = 0; i < vocalHistCount; i++) {
            float v = vocalHistory[i];
            if (v < thresh) lowCount++;
            float d = v - mean;
            varSum += d * d;
        }
        float lowEnergyFrac = lowCount / (float) vocalHistCount;
        float stdDev = (float) Math.sqrt(varSum / vocalHistCount);
        float modDepth = stdDev / (mean + 1e-4f);
        return clamp01(1f
                - clamp01((lowEnergyFrac - 0.10f) / 0.28f) * 0.55f
                - clamp01((modDepth - 0.35f) / 0.55f) * 0.45f);
    }

    private void recordTempoOnset(float timeS) {
        tempoOnsetTimes[tempoOnsetHead] = timeS;
        tempoOnsetHead = (tempoOnsetHead + 1) % TEMPO_HISTORY;
        if (tempoOnsetCount < TEMPO_HISTORY) tempoOnsetCount++;
        lastTempoOnsetTimeS = timeS;
    }

    private void recordPercOnset(float timeS) {
        percOnsetTimes[percOnsetHead] = timeS;
        percOnsetHead = (percOnsetHead + 1) % TEMPO_HISTORY;
        if (percOnsetCount < TEMPO_HISTORY) percOnsetCount++;
        lastPercOnsetTimeS = timeS;
    }

    private float computePercussiveRhythmScore(float nowS) {
        computeIoiStats(percOnsetTimes, percOnsetHead, percOnsetCount, nowS, TEMPO_WINDOW_S, ioiStats);
        int n = Math.round(ioiStats[0]);
        if (n < 3) return 0f;
        float medIoi = ioiStats[1];
        float madIoi = ioiStats[2];
        float regularity = clamp01(1f - madIoi / Math.max(1e-4f, 0.35f * medIoi));
        float density = clamp01(n / 5f);
        return regularity * (0.45f + 0.55f * density);
    }

    /**
     * Collects consecutive valid IOIs inside {@code windowS} of {@code nowS} and writes
     * {@code [0]=n, [1]=trimmedMedianIoi, [2]=madIoi, [3]=recentOnsets} into {@code outStats}.
     * Zero heap allocations.
     */
    private void computeIoiStats(float[] ring, int head, int count, float nowS, float windowS, float[] outStats) {
        int cap = ring.length;
        int n = 0;
        int recentOnsets = 0;
        float prevT = -1f;
        for (int i = 0; i < count; i++) {
            int idx = (head - count + i + cap) % cap;
            float t = ring[idx];
            if (nowS - t > windowS) continue;
            recentOnsets++;
            if (prevT >= 0f) {
                float ioi = t - prevT;
                if (ioi >= MIN_ONSET_GAP_S && ioi <= MAX_IOI_S) {
                    ioiScratch[n++] = ioi;
                }
            }
            prevT = t;
        }
        outStats[0] = n;
        outStats[3] = recentOnsets;
        if (n == 0) {
            outStats[1] = 0f;
            outStats[2] = 0f;
            return;
        }

        insertionSort(ioiScratch, n);
        float medIoi = (n & 1) == 1 ? ioiScratch[n / 2] : 0.5f * (ioiScratch[n / 2 - 1] + ioiScratch[n / 2]);
        int trim = n >= 4 ? n / 4 : 0;
        float sumTrim = 0f;
        int trimCount = 0;
        for (int i = trim; i < n - trim; i++) {
            sumTrim += ioiScratch[i];
            trimCount++;
        }
        float trimmedIoi = trimCount > 0 ? sumTrim / trimCount : medIoi;

        for (int i = 0; i < n; i++) {
            devScratch[i] = Math.abs(ioiScratch[i] - medIoi);
        }
        insertionSort(devScratch, n);
        float madIoi = (n & 1) == 1 ? devScratch[n / 2] : 0.5f * (devScratch[n / 2 - 1] + devScratch[n / 2]);

        outStats[1] = trimmedIoi;
        outStats[2] = madIoi;
    }

    private static void insertionSort(float[] arr, int n) {
        for (int i = 1; i < n; i++) {
            float key = arr[i];
            int j = i - 1;
            while (j >= 0 && arr[j] > key) {
                arr[j + 1] = arr[j];
                j--;
            }
            arr[j + 1] = key;
        }
    }

    private static float bandRangeEnergy(float[] bands, int from, int to) {
        float sum = 0f;
        float peak = 0f;
        int count = Math.max(1, to - from);
        for (int i = from; i < to; i++) {
            float v = bands[i];
            sum += v;
            if (v > peak) peak = v;
        }
        return clamp01(0.65f * (sum / count) + 0.35f * peak);
    }

    private static boolean hasAndroidClock() {
        try {
            return SystemClock.elapsedRealtime() > 0L;
        } catch (Throwable t) {
            return false;
        }
    }

    private static float moveExp(float cur, float target, float dt, float tau) {
        if (tau <= 0f) return target;
        float k = 1f - (float) Math.exp(-dt / tau);
        return cur + (target - cur) * k;
    }

    private static int mixSeed(int s) {
        int x = s ^ 0x9E3779B9;
        x = (x ^ (x >>> 16)) * 0x85EBCA6B;
        x = (x ^ (x >>> 13)) * 0xC2B2AE35;
        return x ^ (x >>> 16);
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (Math.min(v, max));
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static float clamp01(float v) {
        return v <= 0f ? 0f : (Math.min(v, 1f));
    }
}
