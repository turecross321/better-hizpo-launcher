package dev.hizpo.launcher;

import android.graphics.Bitmap;
import android.opengl.Matrix;

import com.google.android.filament.Box;
import com.google.android.filament.Engine;
import com.google.android.filament.EntityManager;
import com.google.android.filament.IndexBuffer;
import com.google.android.filament.LightManager;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Scene;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.TransformManager;
import com.google.android.filament.VertexBuffer;
import com.google.android.filament.android.TextureHelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 60-fps Filament 3D Music Visualizer layered around the Peugeot 206 CC.
 *
 * <p>Uses {@code fx_unlit.mat} (transparent, depthWrite disabled, low-quality fast shader, ACES
 * HDR-gain scaling for Day jewel-tones vs. Night neon) plus 1 shadowless night-only
 * {@link LightManager.Type#POINT} accent light and zero per-frame allocations:
 * <ul>
 *   <li><b>Background 24-Bar Spectrum Arc</b>: A camera-relative semicircular equalizer arc
 *       positioned behind the car ({@code camYaw + pi}, radius {@code 4.25 m}), symmetric
 *       center-out from bass to treble, rendered in a single dynamic mesh draw call.</li>
 *   <li><b>Underbody Bass Pool + 3 Elliptical Shockwaves</b>: Sculpted {@code 128x256} underbody
 *       glow quad ({@code 2.76 m x 4.90 m}) hollow under the center floorpan with 4 wheel-arch
 *       hotspots, plus 3 body-conforming elliptical contour shockwaves booming outward on bass
 *       beats.</li>
 *   <li><b>Night-Mode Cabin Light + Bass Suspension Bounce</b>: Lightweight shadowless cabin
 *       point light at night, plus spring-damped subwoofer suspension bounce
 *       ({@link #bassBounceY()}, {@link #bassBouncePitchDeg()}, {@link #bassBounceRollDeg()}).</li>
 * </ul>
 * Supports Radio Mode (warm harmonic RF aura) and Speech/Podcast Mode (calm vocal contour).
 */
final class MusicVisualizerLayer {
    static final int BAND_COUNT = MusicVisualizerAudio.BANDS;
    static final int RING_COUNT = 3;

    // Background 96-bar 360-degree spectrum ring on the floor (radius 5.5 m, y = 0.03 m)
    // tiled into 4 x 24-band sectors; bars directly between camera and car are collapsed off-screen,
    // and bars driven over by the car duck under the chassis with a bow-wave surge around it.
    static final int SPECTRUM_BAR_COUNT = BAND_COUNT * 4;
    static final int SPECTRUM_SECTORS = 4;
    static final float SPECTRUM_WORLD_CENTER_YAW = 0.8f;
    static final float SPECTRUM_ARC_RADIUS_M = 5.5f;
    static final float SPECTRUM_BAR_HALF_WIDTH_M = 0.125f;
    static final float SPECTRUM_BASE_Y_M = 0.03f;
    static final float SPECTRUM_MIN_HEIGHT_M = 0.08f;
    static final float SPECTRUM_MAX_HEIGHT_M = 1.95f;
    private static final float SPECTRUM_CAM_HIDE_RAD = (float) Math.toRadians(26.0);
    private static final float SPECTRUM_CAM_SHOW_RAD = (float) Math.toRadians(36.0);
    private static final float SPECTRUM_COS_HIDE = (float) Math.cos(SPECTRUM_CAM_HIDE_RAD);
    private static final float SPECTRUM_COS_SHOW = (float) Math.cos(SPECTRUM_CAM_SHOW_RAD);
    private static final float[] BAR_SIN = new float[SPECTRUM_BAR_COUNT];
    private static final float[] BAR_COS = new float[SPECTRUM_BAR_COUNT];
    private static final float[] BAR_CX = new float[SPECTRUM_BAR_COUNT];
    private static final float[] BAR_CZ = new float[SPECTRUM_BAR_COUNT];
    private static final float[] BAR_TX = new float[SPECTRUM_BAR_COUNT];
    private static final float[] BAR_TZ = new float[SPECTRUM_BAR_COUNT];
    private static final float PARKED_CAR_EFFECT;
    static {
        float centerAngle = SPECTRUM_WORLD_CENTER_YAW + (float) Math.PI;
        float sectorOffset = (float) (Math.PI / SPECTRUM_SECTORS);
        float stepRad = (float) (2.0 * Math.PI / SPECTRUM_BAR_COUNT);
        for (int i = 0; i < SPECTRUM_BAR_COUNT; i++) {
            float theta = centerAngle + sectorOffset - i * stepRad;
            float sinT = (float) Math.sin(theta);
            float cosT = (float) Math.cos(theta);
            BAR_SIN[i] = sinT;
            BAR_COS[i] = cosT;
            BAR_CX[i] = SPECTRUM_ARC_RADIUS_M * sinT;
            BAR_CZ[i] = SPECTRUM_ARC_RADIUS_M * cosT;
            BAR_TX[i] = cosT * SPECTRUM_BAR_HALF_WIDTH_M;
            BAR_TZ[i] = -sinT * SPECTRUM_BAR_HALF_WIDTH_M;
        }
        float parkedDiff = SPECTRUM_ARC_RADIUS_M - 2.35f;
        float parkedCrest = (float) Math.exp(-(parkedDiff * parkedDiff) / (2f * 0.65f * 0.65f));
        PARKED_CAR_EFFECT = 1f * (1f + 0.65f * parkedCrest);
    }
    static final int SPECTRUM_VERTS_PER_BAR = 4;
    static final int SPECTRUM_FLOATS_PER_VERTEX = 5;
    private static final int SPECTRUM_BUFFER_SLOTS = 3;
    private static final int SPECTRUM_TEX_W = 32;
    private static final int SPECTRUM_TEX_H = 128;

    // True Peugeot 206 CC silhouette dimensions (meters, +Z front, -Z rear, +X port).
    static final float CAR_HALF_LEN_Z = 1.96f;
    static final float CAR_BELT_HALF_X = 0.88f;
    static final float CAR_ROOF_DOME_Y = 1.42f;

    // Underbody bass pool & body-conforming elliptical shockwaves.
    static final float UNDERBODY_WIDTH_M = 2.76f;
    static final float UNDERBODY_LEN_M = 4.90f;
    static final float RING_MIN_HALF_X_M = 0.98f;
    static final float RING_MAX_HALF_X_M = 3.60f;
    static final float RING_MIN_HALF_Z_M = 1.92f;
    static final float RING_MAX_HALF_Z_M = 4.80f;
    private static final float RING_DURATION_S = 1.05f;
    private static final float RING_TEXTURE_PEAK_UV = 0.84f;

    private static final float[] RADIO_COLOR_PRIMARY = {1.00f, 0.62f, 0.14f};
    private static final float[] RADIO_COLOR_SECONDARY = {1.00f, 0.42f, 0.08f};
    private static final float[] ZERO_BANDS = new float[BAND_COUNT];

    private final Engine engine;
    private final Scene scene;

    private final Texture underbodyTex;
    private final Texture ringTex;
    private final Texture spectrumTex;

    private final VertexBuffer ringVb;
    private final IndexBuffer ringIb;

    private final VertexBuffer spectrumVb;
    private final IndexBuffer spectrumIb;
    private final ByteBuffer[] spectrumBytes = new ByteBuffer[SPECTRUM_BUFFER_SLOTS];
    private final FloatBuffer[] spectrumFloats = new FloatBuffer[SPECTRUM_BUFFER_SLOTS];
    private final float[] spectrumVerts = new float[SPECTRUM_BAR_COUNT * SPECTRUM_VERTS_PER_BAR * SPECTRUM_FLOATS_PER_VERTEX];
    private final float[] barHeights = new float[SPECTRUM_BAR_COUNT];
    private int spectrumEntity;
    private MaterialInstance spectrumMat;
    private boolean spectrumInScene;
    private int spectrumSlot;
    private int spectrumUploadFrame;

    private int underbodyEntity;
    private MaterialInstance underbodyMat;
    private boolean underbodyInScene;

    private final int[] ringEntities = new int[RING_COUNT];
    private final MaterialInstance[] ringMats = new MaterialInstance[RING_COUNT];
    private final boolean[] ringInScene = new boolean[RING_COUNT];
    private final float[] ringProgress = new float[RING_COUNT];
    private final float[] ringStrength = new float[RING_COUNT];
    private final boolean[] ringActive = new boolean[RING_COUNT];
    private float ringCooldownS;
    private float ambientRingTimerS;

    // 1 shadowless night-only dynamic point light inside the cabin.
    private int accentLight;
    private boolean accentLightInScene;

    // Pre-allocated scratch buffers so step() performs zero heap allocations.
    private final float[] m = new float[16];
    private final float[] colorRgb = new float[3];
    private final float[] underRgb = new float[3];
    private final float[] tintRgb = new float[3];

    private float masterFade;
    private float nightSmooth;
    private float accentTargetR, accentTargetG, accentTargetB, accentTargetMix;
    private float accentR, accentG, accentB, accentMix;
    private boolean anyActive;
    private float animClockS;
    private float carX, carY, carZ, carH;

    // Smoothed audio state.
    private float smoothBass;
    private float smoothEnergy;
    private float smoothBeat;

    // Radio & Speech / Podcast ambient state.
    private boolean radioMode;
    private float radioMix;
    private float musicDrive = 1f;
    private float smoothTempo = 0.625f;

    // Spring-damped subwoofer suspension bounce state.
    private float bassKick;
    private float bounceY;
    private float bounceVelY;
    private float bouncePitchDeg;
    private float bouncePitchVel;
    private float bounceRollDeg;
    private float bounceRollVel;
    private float bounceBeatPhase;

    MusicVisualizerLayer(Engine engine, Scene scene, Material fxUnlit) {
        this.engine = engine;
        this.scene = scene;

        if (engine == null || scene == null || fxUnlit == null) {
            underbodyTex = null;
            ringTex = null;
            spectrumTex = null;
            ringVb = null;
            ringIb = null;
            spectrumVb = null;
            spectrumIb = null;
            return;
        }

        underbodyTex = buildUnderbodyTexture(engine);
        ringTex = buildRingTexture(engine);
        spectrumTex = buildSpectrumBarTexture(engine);

        ringVb = createGroundQuadVb(engine);
        ringIb = createQuadIb(engine);

        TransformManager tm = engine.getTransformManager();

        // Background 24-bar curved spectrum arc (single draw call, triple-buffered VB, double-sided IB).
        int specVertCount = SPECTRUM_BAR_COUNT * SPECTRUM_VERTS_PER_BAR;
        spectrumVb = createPosUvDynamicVb(engine, specVertCount);
        spectrumIb = createDoubleSidedQuadIb(engine, SPECTRUM_BAR_COUNT);
        for (int s = 0; s < SPECTRUM_BUFFER_SLOTS; s++) {
            ByteBuffer bb = ByteBuffer.allocateDirect(specVertCount * SPECTRUM_FLOATS_PER_VERTEX * 4)
                    .order(ByteOrder.nativeOrder());
            spectrumBytes[s] = bb;
            spectrumFloats[s] = bb.asFloatBuffer();
        }
        int initFloats = fillSpectrumVertices(0.8f, barHeights, spectrumVerts);
        uploadSpectrum(0, initFloats);

        spectrumMat = createFxInstance(fxUnlit, spectrumTex);
        spectrumEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 1.0f, 0f, 6.5f, 1.5f, 6.5f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, spectrumVb, spectrumIb)
                .material(0, spectrumMat)
                .priority(4)
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                .build(engine, spectrumEntity);

        // Underbody bass pool quad (2.76 m x 4.90 m at y = 0.008 m).
        underbodyMat = createFxInstance(fxUnlit, underbodyTex);
        underbodyEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 0f, 0f, 1.5f, 0.05f, 2.6f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, ringVb, ringIb)
                .material(0, underbodyMat)
                .priority(3)
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                .build(engine, underbodyEntity);
        tm.create(underbodyEntity);

        for (int i = 0; i < RING_COUNT; i++) {
            MaterialInstance mi = createFxInstance(fxUnlit, ringTex);
            int entity = EntityManager.get().create();
            new RenderableManager.Builder(1)
                    .boundingBox(new Box(0f, 0f, 0f, 1.1f, 0.05f, 1.1f))
                    .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, ringVb, ringIb)
                    .material(0, mi)
                    .priority(4)
                    .culling(false)
                    .castShadows(false)
                    .receiveShadows(false)
                    .build(engine, entity);
            tm.create(entity);
            ringMats[i] = mi;
            ringEntities[i] = entity;
        }

        // 1 lightweight shadowless night-only dynamic point light inside the cabin.
        accentLight = EntityManager.get().create();
        new LightManager.Builder(LightManager.Type.POINT)
                .color(0.00f, 0.92f, 1.00f)
                .intensity(0f)
                .falloff(6.0f)
                .position(0f, 1.45f, 2.15f)
                .castShadows(false)
                .build(engine, accentLight);
    }

    /** Optional tint from current track album art or theme; pass {@code 0} to use default palette. */
    void setAccentColor(int argb) {
        int a = (argb >>> 24) & 0xFF;
        if ((argb & 0x00FFFFFF) == 0 && a == 0) {
            accentTargetMix = 0f;
            return;
        }
        accentTargetR = ((argb >>> 16) & 0xFF) / 255f;
        accentTargetG = ((argb >>> 8) & 0xFF) / 255f;
        accentTargetB = (argb & 0xFF) / 255f;
        accentTargetMix = 0.55f;
    }

    /** Enables or disables warm harmonic RF Radio Mode (for analog FM/AM radio playback). */
    void setRadioMode(boolean radio) {
        this.radioMode = radio;
    }

    /** Returns true while the visualizer has visible geometry or is fading in/out at 60 fps. */
    boolean busy() {
        return anyActive || masterFade > 0.003f;
    }

    /** Vertical subwoofer suspension hop/compression in meters ({@code [0, 0.026]}). Zero allocations. */
    float bassBounceY() {
        return bounceY;
    }

    /** Subwoofer suspension front/rear hood nod in degrees ({@code [-0.85, +0.85]}). Zero allocations. */
    float bassBouncePitchDeg() {
        return bouncePitchDeg;
    }

    /** Subwoofer suspension side-to-side roll in degrees ({@code [-0.55, +0.55]}). Zero allocations. */
    float bassBounceRollDeg() {
        return bounceRollDeg;
    }

    /** Package-private diagnostics for JVM unit tests. */
    float musicDrive() {
        return musicDrive;
    }

    float radioMix() {
        return radioMix;
    }

    int activeRingCount() {
        int count = 0;
        for (int i = 0; i < RING_COUNT; i++) {
            if (ringActive[i]) count++;
        }
        return count;
    }

    boolean arePointLightsInScene() {
        return accentLightInScene;
    }

    float smoothTempo() {
        return smoothTempo;
    }

    float spectrumBarHeight(int index) {
        return (index >= 0 && index < SPECTRUM_BAR_COUNT) ? barHeights[index] : 0f;
    }

    boolean isSpectrumInScene() {
        return spectrumInScene;
    }

    /** Updates the car's world-space pose so the visualizer follows stunts cleanly. */
    void setCarPose(float x, float y, float z, float headingRad) {
        carX = x;
        carY = y;
        carZ = z;
        carH = headingRad;
    }

    /** Immediately hides all visualizer geometry and clears animation state (e.g. on entrance replay). */
    void reset() {
        masterFade = 0f;
        smoothBass = 0f;
        smoothEnergy = 0f;
        smoothBeat = 0f;
        bassKick = 0f;
        ringCooldownS = 0f;
        ambientRingTimerS = 0f;
        for (int i = 0; i < RING_COUNT; i++) {
            ringActive[i] = false;
            ringProgress[i] = 0f;
        }
        for (int i = 0; i < SPECTRUM_BAR_COUNT; i++) {
            barHeights[i] = 0f;
        }
        anyActive = false;
        carX = carY = carZ = carH = 0f;
        hideAll();
        decayBounceToZero(0f, true);
    }

    /** Backwards-compatible 5-arg overload defaulting {@code camYaw} to {@code 0.8f}. */
    void step(float dt, MusicVisualizerAudio.Snapshot audio, boolean enabled, float drivingFactor, float nightFactor) {
        step(dt, audio, enabled, drivingFactor, nightFactor, 0.8f);
    }

    /** Convenience overload accepting boolean {@code night}. */
    void step(float dtS, MusicVisualizerAudio.Snapshot audio, boolean active,
              float drivingFactor, boolean night, float camYaw) {
        step(dtS, audio, active, drivingFactor, night ? 1f : 0f, camYaw);
    }

    /**
     * Advances animations, background spectrum arc, transforms, material parameters, night-only
     * point light, and bass suspension bounce. Zero heap allocations per frame.
     */
    void step(float dtS, MusicVisualizerAudio.Snapshot audio, boolean active,
              float drivingFactor, float nightFactor, float camYaw) {
        float drivingAtten = computeDrivingAttenuation(drivingFactor);
        boolean audioActive = audio != null && audio.active;
        boolean wantActive = active && (audioActive || radioMode) && drivingAtten > 0.005f;

        if (!wantActive && !anyActive && masterFade == 0f
                && bounceY == 0f && bounceVelY == 0f
                && bouncePitchDeg == 0f && bouncePitchVel == 0f
                && bounceRollDeg == 0f && bounceRollVel == 0f
                && !radioMode && radioMix < 1e-4f) {
            nightSmooth = clamp01(nightFactor);
            radioMix = 0f;
            return;
        }

        float clampedDt = Math.max(0f, Math.min(dtS, 0.033f));
        animClockS += clampedDt;

        float nightTarget = clamp01(nightFactor);
        nightSmooth = moveExp(nightSmooth, nightTarget, clampedDt, 0.20f);
        accentR = moveExp(accentR, accentTargetR, clampedDt, 0.45f);
        accentG = moveExp(accentG, accentTargetG, clampedDt, 0.45f);
        accentB = moveExp(accentB, accentTargetB, clampedDt, 0.45f);
        accentMix = moveExp(accentMix, accentTargetMix, clampedDt, 0.45f);
        radioMix = moveExp(radioMix, radioMode ? 1f : 0f, clampedDt, 0.35f);

        float conf = audio != null ? clamp01(audio.musicConfidence) : 1f;
        float driveTarget = radioMode ? 0f : smoothstep(0.25f, 0.68f, conf);
        musicDrive = moveExp(musicDrive, driveTarget, clampedDt, 0.45f);
        float tempoTarget = audio != null ? clamp01(audio.tempoFactor) : 0.625f;
        smoothTempo = moveExp(smoothTempo, tempoTarget, clampedDt, 0.55f);

        if (wantActive) {
            masterFade = Math.min(1f, masterFade + clampedDt / 0.85f);
        } else {
            masterFade = Math.max(0f, masterFade - clampedDt / 0.45f);
        }
        float fadeCurve = masterFade * masterFade * (3f - 2f * masterFade);

        float vis = fadeCurve * drivingAtten;
        if (vis <= 0.003f) {
            hideAll();
            decayBounceToZero(clampedDt, true);
            smoothBass = 0f;
            smoothEnergy = 0f;
            smoothBeat = 0f;
            bassKick = 0f;
            spectrumUploadFrame = 0;
            if (anyActive) {
                for (int i = 0; i < SPECTRUM_BAR_COUNT; i++) {
                    barHeights[i] = 0f;
                }
                anyActive = false;
            }
            return;
        }

        float rawBass = audio != null ? clamp01(audio.bass) : 0f;
        float rawEnergy = audio != null ? clamp01(audio.energy) : 0f;
        float rawBeat = audio != null ? clamp01(audio.beat) : 0f;
        float[] bandsNow = audio != null ? audio.bands : ZERO_BANDS;

        smoothBass = moveExp(smoothBass, rawBass, clampedDt, rawBass > smoothBass ? 0.08f : 0.18f);
        smoothEnergy = moveExp(smoothEnergy, rawEnergy, clampedDt, rawEnergy > smoothEnergy ? 0.08f : 0.18f);
        smoothBeat = moveExp(smoothBeat, rawBeat, clampedDt, rawBeat > smoothBeat ? 0.08f : 0.18f);

        boolean hasLiveAudio = audio != null && audio.audioSignalAvailable && !audio.usingSynthetic && !radioMode;
        float energyDrive = radioMode ? 1f : smoothstep(0.03f, 0.16f, Math.max(smoothEnergy, smoothBeat * 0.65f));

        // 0. Background 96-Bar 360-Degree Spectrum Ring at 13.5 m radius (6 x 16-band sectors).
        // Only shown when real live FFT audio is available — never fake-waved in Radio or synthetic mode.
        float maxBarH = 0f;
        int sectorBars = Math.max(1, SPECTRUM_BAR_COUNT / SPECTRUM_SECTORS);
        for (int i = 0; i < SPECTRUM_BAR_COUNT; i++) {
            float targetH = 0f;
            if (hasLiveAudio) {
                int bandIdx = i % sectorBars;
                float t = sectorBars > 1 ? bandIdx / (float) (sectorBars - 1) : 0.5f;
                float bandVal = clamp01(sampleBand(bandsNow, t));
                // Pink-noise tilt compensation (~+4 dB/oct): tames sub-bass boom and lifts mids/highs.
                float tiltComp = lerp(0.84f, 1.48f, t);
                float shaped = (float) Math.pow(clamp01(bandVal * tiltComp), 1.05);
                float musicLevel = clamp01(shaped * (0.75f + 0.25f * smoothEnergy));
                float speechLevel = 0.04f + 0.22f * bandVal;
                float level = lerp(speechLevel, musicLevel, musicDrive);
                targetH = (SPECTRUM_MIN_HEIGHT_M + level * SPECTRUM_MAX_HEIGHT_M) * vis;
            }
            float tau = targetH > barHeights[i] ? 0.008f : 0.065f;
            barHeights[i] = moveExp(barHeights[i], targetH, clampedDt, tau);
            if (!hasLiveAudio && barHeights[i] < 0.004f) barHeights[i] = 0f;
            if (barHeights[i] > maxBarH) maxBarH = barHeights[i];
        }

        computeBandColor(1, smoothBass, smoothEnergy, nightSmooth, accentR, accentG, accentB, accentMix, tintRgb);
        applyRadioTint(tintRgb, radioMix, false);
        float specPulse = Math.max(smoothEnergy, rawBeat * musicDrive);
        float specDrive = hasLiveAudio ? energyDrive : 1f;
        float specAlpha = (!radioMode && maxBarH > 0.005f)
                ? clamp01(vis * specDrive * lerp(0.64f, 0.88f, nightSmooth) * (0.68f + 0.32f * specPulse))
                : 0f;
        float specGain = lerp(0.85f + 0.35f * rawBeat * musicDrive, 2.00f + 0.85f * rawBeat * musicDrive, nightSmooth);
        boolean showSpectrum = maxBarH > 0.005f && specAlpha > 0.008f;
        spectrumUploadFrame++;
        if (engine != null) {
            spectrumInScene = setInScene(spectrumEntity, showSpectrum, spectrumInScene);
            if (showSpectrum) {
                int floats = fillSpectrumVertices(camYaw, carX, carZ, barHeights, spectrumVerts);
                uploadSpectrum(spectrumSlot, floats);
                spectrumSlot = (spectrumSlot + 1) % SPECTRUM_BUFFER_SLOTS;
                spectrumMat.setParameter("baseColorFactor",
                        tintRgb[0] * specGain * specAlpha,
                        tintRgb[1] * specGain * specAlpha,
                        tintRgb[2] * specGain * specAlpha,
                        specAlpha);
            }
        }
        anyActive = true;

        float heightAtten = (float) Math.pow(Math.max(0f, 1f - Math.max(0f, carY) / 3.5f), 1.4);

        // 1. Underbody Bass Pool (2.76 m x 4.90 m hollow center + 4 wheel-arch hotspots).
        computeBandColor(1, smoothBass, smoothEnergy, nightSmooth, accentR, accentG, accentB, accentMix, underRgb);
        applyRadioTint(underRgb, radioMix, false);
        float underBreath = 0.24f + 0.10f * (float) Math.sin(animClockS * 1.9f);
        float underPulse = lerp(underBreath, 0.32f + 0.44f * smoothBass + 0.24f * smoothBeat, musicDrive) * energyDrive;
        float underAlpha = clamp01(vis * underPulse * (0.80f + 0.20f * nightSmooth) * heightAtten);
        float underGain = lerp(0.42f, 2.40f + 0.65f * smoothBeat * musicDrive, nightSmooth);
        if (engine != null) {
            underbodyInScene = setInScene(underbodyEntity, underAlpha > 0.004f, underbodyInScene);
            if (underbodyInScene) {
                float uScale = (1f + 0.03f * smoothBass * musicDrive) * (1f + Math.max(0f, carY) * 0.06f);
                Matrix.setIdentityM(m, 0);
                Matrix.translateM(m, 0, carX, 0.008f, carZ);
                Matrix.rotateM(m, 0, (float) Math.toDegrees(carH), 0f, 1f, 0f);
                Matrix.scaleM(m, 0, (UNDERBODY_WIDTH_M * 0.5f) * uScale, 1f, (UNDERBODY_LEN_M * 0.5f) * uScale);
                engine.getTransformManager().setTransform(engine.getTransformManager().getInstance(underbodyEntity), m);
                underbodyMat.setParameter("baseColorFactor",
                        underRgb[0] * underGain * underAlpha,
                        underRgb[1] * underGain * underAlpha,
                        underRgb[2] * underGain * underAlpha,
                        underAlpha);
            }
        }

        // 2. Body-Conforming Elliptical Contour Shockwaves (0.98x1.92 m -> 3.6x4.8 m).
        ringCooldownS = Math.max(0f, ringCooldownS - clampedDt);
        ambientRingTimerS += clampedDt;
        if (wantActive && fadeCurve > 0.35f) {
            if (!radioMode && rawBeat > 0.34f && musicDrive > 0.45f && ringCooldownS <= 0f) {
                spawnRing(Math.max(0.52f, rawBeat));
                ringCooldownS = 0.20f;
                ambientRingTimerS = 0f;
            } else if (radioMode && ambientRingTimerS > 1.85f) {
                spawnRing(0.28f);
                ambientRingTimerS = 0f;
            } else if (!radioMode && musicDrive > 0.45f && ambientRingTimerS > 1.35f && smoothEnergy > 0.16f) {
                spawnRing(0.30f + 0.28f * smoothBass);
                ambientRingTimerS = 0f;
            }
        }

        float ringGate = radioMode ? 0.52f : smoothstep(0.22f, 0.48f, musicDrive);
        for (int i = 0; i < RING_COUNT; i++) {
            if (ringActive[i]) {
                ringProgress[i] += clampedDt / (radioMode ? RING_DURATION_S * 1.45f : RING_DURATION_S);
                if (ringProgress[i] >= 1f) {
                    ringActive[i] = false;
                    ringProgress[i] = 1f;
                }
            }
            float alpha = ringActive[i] ? computeRingAlpha(ringProgress[i], ringStrength[i]) * vis * ringGate * heightAtten : 0f;
            boolean showRing = ringActive[i] && alpha > 0.004f;
            if (engine != null) {
                ringInScene[i] = setInScene(ringEntities[i], showRing, ringInScene[i]);
                if (showRing) {
                    float rx = computeRingHalfX(ringProgress[i]);
                    float rz = computeRingHalfZ(ringProgress[i]);
                    Matrix.setIdentityM(m, 0);
                    float ringLift = 0.03f + 0.42f * ringProgress[i] * (1f - ringProgress[i]);
                    Matrix.translateM(m, 0, carX, ringLift + i * 0.004f, carZ);
                    Matrix.rotateM(m, 0, (float) Math.toDegrees(carH), 0f, 1f, 0f);
                    Matrix.translateM(m, 0, 0f, 0f, 0.20f);
                    Matrix.scaleM(m, 0, rx / RING_TEXTURE_PEAK_UV, 1f, rz / RING_TEXTURE_PEAK_UV);
                    engine.getTransformManager().setTransform(engine.getTransformManager().getInstance(ringEntities[i]), m);

                    computeBandColor(1, smoothBass, smoothEnergy, nightSmooth, accentR, accentG, accentB, accentMix, colorRgb);
                    applyRadioTint(colorRgb, radioMix, true);
                    float a = clamp01(alpha * (0.76f + 0.24f * nightSmooth));
                    float ringGain = lerp(0.40f, 2.30f, nightSmooth);
                    ringMats[i].setParameter("baseColorFactor",
                            colorRgb[0] * ringGain * a,
                            colorRgb[1] * ringGain * a,
                            colorRgb[2] * ringGain * a,
                            a);
                }
            }
        }

        // 3. Lightweight Night-Mode Cabin Point Light (pulses inside the 206 CC cabin).
        boolean lightsWanted = nightSmooth > 0.08f && vis * energyDrive > 0.02f;
        if (lightsWanted && engine != null) {
            float lightWeight = smoothstep(0.08f, 0.35f, nightSmooth) * vis * energyDrive;
            LightManager lm = engine.getLightManager();

            computeBandColor(1, smoothBass, smoothEnergy, nightSmooth, accentR, accentG, accentB, accentMix, colorRgb);
            applyRadioTint(colorRgb, radioMix, false);
            int inst0 = lm.getInstance(accentLight);
            float sinH = (float) Math.sin(carH);
            float cosH = (float) Math.cos(carH);
            lm.setPosition(inst0, carX + sinH * 0.20f, carY + 1.46f + 0.06f * smoothBeat * musicDrive, carZ + cosH * 0.20f);
            lm.setColor(inst0, colorRgb[0], colorRgb[1], colorRgb[2]);
            lm.setIntensity(inst0, (11000f + 16000f * smoothEnergy * musicDrive + 12000f * smoothBeat * musicDrive) * lightWeight);
        }
        accentLightInScene = setInSceneIfEngine(accentLight, lightsWanted, accentLightInScene);

        // 4. Spring-damped Subwoofer Suspension Bounce.
        stepBassBounce(clampedDt, wantActive, fadeCurve, drivingFactor, smoothBass, smoothBeat);
    }

    /** Releases all Filament entities, material instances, buffers, textures, and point light. */
    void destroy() {
        destroyEntity(accentLight, accentLightInScene);
        accentLight = 0;
        accentLightInScene = false;
        destroyEntity(spectrumEntity, spectrumInScene);
        spectrumEntity = 0;
        spectrumInScene = false;
        if (engine != null && spectrumMat != null) {
            engine.destroyMaterialInstance(spectrumMat);
            spectrumMat = null;
        }
        destroyEntity(underbodyEntity, underbodyInScene);
        underbodyEntity = 0;
        underbodyInScene = false;
        if (engine != null && underbodyMat != null) {
            engine.destroyMaterialInstance(underbodyMat);
            underbodyMat = null;
        }
        for (int i = 0; i < RING_COUNT; i++) {
            destroyEntity(ringEntities[i], ringInScene[i]);
            ringEntities[i] = 0;
            ringInScene[i] = false;
            if (engine != null && ringMats[i] != null) {
                engine.destroyMaterialInstance(ringMats[i]);
                ringMats[i] = null;
            }
        }
        if (engine != null) {
            if (spectrumVb != null) engine.destroyVertexBuffer(spectrumVb);
            if (spectrumIb != null) engine.destroyIndexBuffer(spectrumIb);
            if (ringVb != null) engine.destroyVertexBuffer(ringVb);
            if (ringIb != null) engine.destroyIndexBuffer(ringIb);
            if (spectrumTex != null) engine.destroyTexture(spectrumTex);
            if (underbodyTex != null) engine.destroyTexture(underbodyTex);
            if (ringTex != null) engine.destroyTexture(ringTex);
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Java 206 CC silhouette, spectrum arc & math helpers (unit-tested on JVM)
    // -------------------------------------------------------------------------

    /**
     * Builds the 16-bar curved spectrum arc vertices in {@code outVerts} (5 floats per vertex:
     * {@code x, y, z, u, v}). The arc is anchored in 3D world space behind {@link #SPECTRUM_WORLD_CENTER_YAW}
     * so orbiting the camera moves around it naturally.
     */
    static int fillSpectrumVertices(float camYaw, float[] barHeights, float[] outVerts) {
        return fillSpectrumVertices(camYaw, 0f, 0f, barHeights, outVerts);
    }

    static int fillSpectrumVertices(float camYaw, float carX, float carZ, float[] barHeights, float[] outVerts) {
        if (barHeights == null || outVerts == null) return 0;
        int count = Math.min(SPECTRUM_BAR_COUNT, barHeights.length);
        int needed = count * SPECTRUM_VERTS_PER_BAR * SPECTRUM_FLOATS_PER_VERTEX;
        if (outVerts.length < needed) return 0;

        boolean useLut = count == SPECTRUM_BAR_COUNT;
        boolean carAtOrigin = carX == 0f && carZ == 0f;
        float sinCam = (float) Math.sin(camYaw);
        float cosCam = (float) Math.cos(camYaw);
        float centerAngle = SPECTRUM_WORLD_CENTER_YAW + (float) Math.PI;
        float sectorOffset = (float) (Math.PI / SPECTRUM_SECTORS);
        float stepRad = (float) (2.0 * Math.PI / count);
        int o = 0;
        for (int i = 0; i < count; i++) {
            float sinT, cosT, cx, cz, tx, tz;
            if (useLut) {
                sinT = BAR_SIN[i];
                cosT = BAR_COS[i];
                cx = BAR_CX[i];
                cz = BAR_CZ[i];
                tx = BAR_TX[i];
                tz = BAR_TZ[i];
            } else {
                float theta = centerAngle + sectorOffset - i * stepRad;
                sinT = (float) Math.sin(theta);
                cosT = (float) Math.cos(theta);
                cx = SPECTRUM_ARC_RADIUS_M * sinT;
                cz = SPECTRUM_ARC_RADIUS_M * cosT;
                tx = cosT * SPECTRUM_BAR_HALF_WIDTH_M;
                tz = -sinT * SPECTRUM_BAR_HALF_WIDTH_M;
            }

            float cosDiff = sinT * sinCam + cosT * cosCam;
            float camVis;
            if (cosDiff <= SPECTRUM_COS_SHOW) {
                camVis = 1f;
            } else if (cosDiff >= SPECTRUM_COS_HIDE) {
                camVis = 0f;
            } else {
                float camDiff = (float) Math.acos(Math.max(-1f, Math.min(1f, cosDiff)));
                camVis = smoothstep(SPECTRUM_CAM_HIDE_RAD, SPECTRUM_CAM_SHOW_RAD, camDiff);
            }

            float carEffect;
            if (carAtOrigin) {
                carEffect = PARKED_CAR_EFFECT;
            } else {
                float carDist = (float) Math.hypot(cx - carX, cz - carZ);
                float duck = smoothstep(1.15f, 1.95f, carDist);
                float crestDiff = carDist - 2.35f;
                float crest = (float) Math.exp(-(crestDiff * crestDiff) / (2f * 0.65f * 0.65f));
                carEffect = duck * (1f + 0.65f * crest);
            }

            float y0 = SPECTRUM_BASE_Y_M;
            float y1 = SPECTRUM_BASE_Y_M + Math.max(0f, barHeights[i]) * camVis * carEffect;

            outVerts[o++] = cx - tx; outVerts[o++] = y0; outVerts[o++] = cz - tz; outVerts[o++] = 0f; outVerts[o++] = 0f;
            outVerts[o++] = cx + tx; outVerts[o++] = y0; outVerts[o++] = cz + tz; outVerts[o++] = 1f; outVerts[o++] = 0f;
            outVerts[o++] = cx + tx; outVerts[o++] = y1; outVerts[o++] = cz + tz; outVerts[o++] = 1f; outVerts[o++] = 1f;
            outVerts[o++] = cx - tx; outVerts[o++] = y1; outVerts[o++] = cz - tz; outVerts[o++] = 0f; outVerts[o++] = 1f;
        }
        return o;
    }

    /**
     * True Peugeot 206 CC silhouette roof/hood/boot profile height {@code y(z)} in meters for
     * longitudinal coordinate {@code z} ({@code +Z} front nose, {@code -Z} rear tail).
     * Continuous for all {@code z}; {@code 0} outside {@code [-CAR_HALF_LEN_Z, +CAR_HALF_LEN_Z]}.
     */
    static float carProfileY(float z) {
        if (z >= CAR_HALF_LEN_Z || z <= -CAR_HALF_LEN_Z) return 0f;
        if (z > 1.82f) {
            return 0.62f * smoothstep(CAR_HALF_LEN_Z, 1.82f, z);
        }
        if (z > 0.76f) {
            return lerp(0.90f, 0.62f, (z - 0.76f) / (1.82f - 0.76f));
        }
        if (z > 0.18f) {
            return lerp(1.40f, 0.90f, smoothstep(0.18f, 0.76f, z));
        }
        if (z > -0.55f) {
            float u = (z + 0.185f) / 0.365f;
            return CAR_ROOF_DOME_Y - 0.02f * u * u;
        }
        if (z > -1.02f) {
            return lerp(0.95f, 1.40f, smoothstep(-1.02f, -0.55f, z));
        }
        if (z >= -1.80f) {
            return lerp(0.90f, 0.95f, (z + 1.80f) / (-1.02f + 1.80f));
        }
        return 0.90f * smoothstep(-CAR_HALF_LEN_Z, -1.80f, z);
    }

    /**
     * Sculpted half-width {@code x(z, y)} in meters of the Peugeot 206 CC body including planform
     * bumper rounding, lower sill tuck-in, greenhouse tumblehome, and wing mirrors ({@code z ≈ +0.56 m}).
     * Continuous in {@code (z, y)}; returns {@code 0} outside the body.
     */
    static float carHalfWidthX(float z, float y) {
        float profY = carProfileY(z);
        if (profY <= 1e-4f || y < 0f) return 0f;
        float topFade = smoothstep(profY + 0.10f, profY, y);
        if (topFade <= 0f) return 0f;

        float endT = Math.max(0f, (Math.abs(z) - 1.40f) / (CAR_HALF_LEN_Z - 1.40f));
        float planScale = endT >= 1f ? 0f : (1f - endT * endT);

        float yClamped = Math.min(y, profY);
        float sillScale = lerp(0.88f, 1.00f, smoothstep(0f, 0.22f, yClamped));
        float tumbleScale = lerp(1.00f, 0.66f, smoothstep(0.85f, CAR_ROOF_DOME_Y, yClamped));

        float mz = (z - 0.56f) / 0.14f;
        float my = (yClamped - 0.94f) / 0.11f;
        float mirrorBump = 0.14f * (float) Math.exp(-(mz * mz + my * my));

        return ((CAR_BELT_HALF_X * sillScale * tumbleScale) + mirrorBump) * planScale * topFade;
    }

    /**
     * Order-6 superellipsoid push-out keeping point {@code p = (x, y, z)} at least {@code margin}
     * meters clear of the sculpted 206 CC silhouette. Continuous in {@code (x, y, z)}; zero allocations.
     */
    static void applyCarHullClearance(float[] p, float margin) {
        if (p == null || p.length < 3) return;
        float m = Math.max(0f, margin);
        float z = p[2];
        float y = p[1];
        float x = p[0];

        float maxZ = CAR_HALF_LEN_Z + m;
        if (Math.abs(z) >= maxZ) return;

        float profY = carProfileY(Math.max(-CAR_HALF_LEN_Z + 0.01f, Math.min(CAR_HALF_LEN_Z - 0.01f, z)));
        float maxY = profY + m;
        float halfW = carHalfWidthX(Math.max(-CAR_HALF_LEN_Z + 0.01f, Math.min(CAR_HALF_LEN_Z - 0.01f, z)), Math.min(y, profY));
        float maxX = Math.max(0.28f, halfW) + m;

        float nx = Math.abs(x) / maxX;
        float ny = Math.max(0f, y) / Math.max(0.25f, maxY);
        float nz = Math.abs(z) / maxZ;

        float nx2 = nx * nx;
        float ny2 = ny * ny;
        float nz2 = nz * nz;
        float s6 = nx2 * nx2 * nx2 + ny2 * ny2 * ny2 + nz2 * nz2 * nz2;
        if (s6 >= 1f) return;

        float r = (float) Math.pow(Math.max(1e-6f, s6), 1.0 / 6.0);
        float invR = 1f / r;
        float pushX = x * invR;
        float pushY = Math.max(0.08f, y * invR);
        float pushZ = z * invR;
        if (Math.abs(x) < 1e-4f && y < maxY) {
            pushY = maxY;
        }
        p[0] = pushX;
        p[1] = pushY;
        p[2] = pushZ;
    }

    /** Legacy 1-arg wrapper delegating to {@link #applyCarHullClearance(float[], float)}. */
    static void applyCarClearance(float[] p) {
        applyCarHullClearance(p, 0.22f);
    }

    /** Computes elliptical shockwave semi-axis along X in meters for {@code progress} in {@code [0, 1]}. */
    static float computeRingHalfX(float progress) {
        float p = clamp01(progress);
        float eased = 1f - (float) Math.pow(1f - p, 1.6);
        return lerp(RING_MIN_HALF_X_M, RING_MAX_HALF_X_M, eased);
    }

    /** Computes elliptical shockwave semi-axis along Z in meters for {@code progress} in {@code [0, 1]}. */
    static float computeRingHalfZ(float progress) {
        float p = clamp01(progress);
        float eased = 1f - (float) Math.pow(1f - p, 1.6);
        return lerp(RING_MIN_HALF_Z_M, RING_MAX_HALF_Z_M, eased);
    }

    /** Computes elliptical shockwave alpha for {@code progress} in {@code [0, 1]} and beat {@code strength}. */
    static float computeRingAlpha(float progress, float strength) {
        float p = clamp01(progress);
        float s = clamp01(strength);
        float fadeIn = smoothstep(0f, 0.06f, p);
        float fadeOut = (float) Math.pow(1f - p, 1.55);
        return clamp01(s * 0.90f * fadeIn * fadeOut);
    }

    /** Attenuates showcase visualizer smoothly to 0 as {@code drivingFactor} approaches 1. */
    static float computeDrivingAttenuation(float drivingFactor) {
        float t = clamp01(drivingFactor);
        float lin = Math.max(0f, 1f - t * 1.35f);
        return lin * lin;
    }

    /**
     * Computes theme-aware RGB color in {@code [0, 1]} for band {@code index}, blending day
     * cobalt/indigo-violet with night neon cyan/violet/magenta and optional album-art accent tint.
     */
    static void computeBandColor(int index, float bandValue, float energy, float nightFactor,
                                 float accentR, float accentG, float accentB, float accentMix,
                                 float[] outRgb) {
        if (outRgb == null || outRgb.length < 3) return;
        float u = BAND_COUNT > 1 ? clamp01(index / (float) (BAND_COUNT - 1)) : 0.5f;
        float n = clamp01(nightFactor);
        float b = clamp01(bandValue);
        float e = clamp01(energy);

        float dayR = u < 0.5f ? lerp(0.00f, 0.34f, u * 2f) : lerp(0.34f, 0.68f, (u - 0.5f) * 2f);
        float dayG = u < 0.5f ? lerp(0.54f, 0.34f, u * 2f) : lerp(0.34f, 0.32f, (u - 0.5f) * 2f);
        float dayB = u < 0.5f ? lerp(1.00f, 0.92f, u * 2f) : lerp(0.92f, 0.96f, (u - 0.5f) * 2f);

        float nightR = u < 0.5f ? lerp(0.00f, 0.55f, u * 2f) : lerp(0.55f, 1.00f, (u - 0.5f) * 2f);
        float nightG = u < 0.5f ? lerp(0.90f, 0.36f, u * 2f) : lerp(0.36f, 0.18f, (u - 0.5f) * 2f);
        float nightB = u < 0.5f ? lerp(1.00f, 0.98f, u * 2f) : lerp(0.98f, 0.62f, (u - 0.5f) * 2f);

        float r = lerp(dayR, nightR, n);
        float g = lerp(dayG, nightG, n);
        float bl = lerp(dayB, nightB, n);

        float tint = clamp01(accentMix) * (1f - 0.35f * u);
        if (tint > 0f) {
            r = lerp(r, clamp01(accentR), tint);
            g = lerp(g, clamp01(accentG), tint);
            bl = lerp(bl, clamp01(accentB), tint);
        }

        float hot = clamp01((b * 0.65f + e * 0.35f) * (0.14f + 0.18f * n));
        outRgb[0] = lerp(r, 1f, hot);
        outRgb[1] = lerp(g, 1f, hot);
        outRgb[2] = lerp(bl, 1f, hot);
    }

    /** Linearly interpolates the {@code bands} spectrum at normalized position {@code t} in {@code [0, 1]}. */
    static float sampleBand(float[] bands, float t) {
        if (bands == null || bands.length == 0) return 0f;
        int n = bands.length;
        float p = clamp01(t) * (n - 1);
        int i0 = (int) p;
        if (i0 >= n - 1) return clamp01(bands[n - 1]);
        float frac = p - i0;
        return lerp(clamp01(bands[i0]), clamp01(bands[i0 + 1]), frac);
    }

    /**
     * Computes ACES HDR gain multiplier for {@code fx_unlit.mat}:
     * Day produces saturated jewel tones ({@code 0.28..0.44}); Night drives HDR saturation.
     */
    static float computeRibbonGain(float nightFactor, float beat, boolean isCore) {
        float n = clamp01(nightFactor);
        float k = clamp01(beat);
        float dayGain = isCore ? lerp(0.36f, 0.44f, k) : lerp(0.28f, 0.34f, k);
        float nightGain = isCore ? lerp(3.10f, 3.80f, k) : lerp(1.35f, 1.85f, k);
        return lerp(dayGain, nightGain, n);
    }

    /**
     * Uniform normalized RGB tint in {@code [0, 1]} blending day jewel depth, night luminance,
     * album-art accent, beat flash, and warm Radio RF amber.
     */
    static void computeRibbonTint(float nightFactor, float accentR, float accentG, float accentB,
                                  float accentMix, float beat, float radioMix, float[] outRgb) {
        if (outRgb == null || outRgb.length < 3) return;
        float n = clamp01(nightFactor);
        float mix = 0.55f * clamp01(accentMix);
        float level = lerp(0.76f, 1.0f, n);
        float flash = 0.20f * clamp01(beat);
        outRgb[0] = clamp01(lerp(lerp(1f, clamp01(accentR), mix) * level, 1f, flash));
        outRgb[1] = clamp01(lerp(lerp(1f, clamp01(accentG), mix) * level, 1f, flash));
        outRgb[2] = clamp01(lerp(lerp(1f, clamp01(accentB), mix) * level, 1f, flash));
        applyRadioTint(outRgb, radioMix, false);
    }

    /** Backwards-compatible 7-arg {@code computeRibbonTint} overload. */
    static void computeRibbonTint(float nightFactor, float accentR, float accentG, float accentB,
                                  float accentMix, float beat, float[] outRgb) {
        computeRibbonTint(nightFactor, accentR, accentG, accentB, accentMix, beat, 0f, outRgb);
    }

    private static void applyRadioTint(float[] rgb, float radioMix, boolean secondary) {
        float rMix = clamp01(radioMix);
        if (rMix <= 0.001f) return;
        float[] target = secondary ? RADIO_COLOR_SECONDARY : RADIO_COLOR_PRIMARY;
        rgb[0] = lerp(rgb[0], target[0], rMix);
        rgb[1] = lerp(rgb[1], target[1], rMix);
        rgb[2] = lerp(rgb[2], target[2], rMix);
    }

    // -------------------------------------------------------------------------
    // Internal scene, bass bounce & Filament helpers
    // -------------------------------------------------------------------------

    private void stepBassBounce(float dt, boolean wantActive, float fadeCurve, float drivingFactor, float bass, float beat) {
        boolean allowed = wantActive && !radioMode && musicDrive > 0.55f && drivingFactor < 0.05f;
        if (!allowed) {
            bassKick = 0f;
            decayBounceToZero(dt, true);
            return;
        }

        float raw = bass * 0.65f + beat * 0.50f;
        float targetKick = clamp01((raw - 0.28f) / 0.72f) * smoothstep(0.55f, 0.75f, musicDrive) * fadeCurve;
        bassKick = moveExp(bassKick, targetKick, dt, targetKick > bassKick ? 0.06f : 0.16f);
        if (bassKick < 0.002f && targetKick <= 0.001f) {
            bassKick = 0f;
            decayBounceToZero(dt, false);
            return;
        }

        float grooveRate = 2.6f + 1.8f * bassKick;
        bounceBeatPhase += dt * grooveRate;
        if (bounceBeatPhase > 628.3185f) bounceBeatPhase -= 628.3185f;

        float targetY = Math.min(0.026f, bassKick * 0.024f);
        float targetPitch = Math.max(-0.85f, Math.min(0.85f, bassKick * 0.78f * (float) Math.cos(bounceBeatPhase)));
        float targetRoll = Math.max(-0.55f, Math.min(0.55f, bassKick * 0.50f * (float) Math.sin(bounceBeatPhase * 0.73f)));

        int steps = dt > 0.018f ? 2 : 1;
        float h = dt / steps;
        float omega = 9.0f;
        float zeta = 0.72f;
        float k = omega * omega;
        float c = 2f * zeta * omega;
        for (int s = 0; s < steps; s++) {
            float ay = Math.max(-1.8f, Math.min(1.8f, k * (targetY - bounceY) - c * bounceVelY));
            bounceVelY += ay * h;
            bounceY += bounceVelY * h;
            if (bounceY < 0f) {
                bounceY = 0f;
                if (bounceVelY < 0f) bounceVelY = 0f;
            } else if (bounceY > 0.026f) {
                bounceY = 0.026f;
                if (bounceVelY > 0f) bounceVelY = 0f;
            }

            float ap = Math.max(-60f, Math.min(60f, k * (targetPitch - bouncePitchDeg) - c * bouncePitchVel));
            bouncePitchVel += ap * h;
            bouncePitchDeg += bouncePitchVel * h;
            if (bouncePitchDeg < -0.85f) {
                bouncePitchDeg = -0.85f;
                if (bouncePitchVel < 0f) bouncePitchVel = 0f;
            } else if (bouncePitchDeg > 0.85f) {
                bouncePitchDeg = 0.85f;
                if (bouncePitchVel > 0f) bouncePitchVel = 0f;
            }

            float ar = Math.max(-40f, Math.min(40f, k * (targetRoll - bounceRollDeg) - c * bounceRollVel));
            bounceRollVel += ar * h;
            bounceRollDeg += bounceRollVel * h;
            if (bounceRollDeg < -0.55f) {
                bounceRollDeg = -0.55f;
                if (bounceRollVel < 0f) bounceRollVel = 0f;
            } else if (bounceRollDeg > 0.55f) {
                bounceRollDeg = 0.55f;
                if (bounceRollVel > 0f) bounceRollVel = 0f;
            }
        }
    }

    private void decayBounceToZero(float dt, boolean hardGate) {
        if (hardGate) {
            bounceY = 0f;
            bounceVelY = 0f;
            bouncePitchDeg = 0f;
            bouncePitchVel = 0f;
            bounceRollDeg = 0f;
            bounceRollVel = 0f;
            return;
        }
        bounceY = moveExp(bounceY, 0f, dt, 0.08f);
        bounceVelY = moveExp(bounceVelY, 0f, dt, 0.06f);
        bouncePitchDeg = moveExp(bouncePitchDeg, 0f, dt, 0.08f);
        bouncePitchVel = moveExp(bouncePitchVel, 0f, dt, 0.06f);
        bounceRollDeg = moveExp(bounceRollDeg, 0f, dt, 0.08f);
        bounceRollVel = moveExp(bounceRollVel, 0f, dt, 0.06f);
        if (bounceY < 1e-4f) { bounceY = 0f; bounceVelY = 0f; }
        if (Math.abs(bouncePitchDeg) < 1e-3f) { bouncePitchDeg = 0f; bouncePitchVel = 0f; }
        if (Math.abs(bounceRollDeg) < 1e-3f) { bounceRollDeg = 0f; bounceRollVel = 0f; }
    }

    private void spawnRing(float strength) {
        int slot = 0;
        float maxProg = -1f;
        for (int i = 0; i < RING_COUNT; i++) {
            if (!ringActive[i]) {
                slot = i;
                break;
            }
            if (ringProgress[i] > maxProg) {
                maxProg = ringProgress[i];
                slot = i;
            }
        }
        ringActive[slot] = true;
        ringProgress[slot] = 0f;
        ringStrength[slot] = clamp01(strength);
    }

    private void hideAll() {
        spectrumInScene = setInSceneIfEngine(spectrumEntity, false, spectrumInScene);
        underbodyInScene = setInSceneIfEngine(underbodyEntity, false, underbodyInScene);
        for (int i = 0; i < RING_COUNT; i++) {
            ringInScene[i] = setInSceneIfEngine(ringEntities[i], false, ringInScene[i]);
            ringActive[i] = false;
        }
        accentLightInScene = setInSceneIfEngine(accentLight, false, accentLightInScene);
    }

    private boolean setInSceneIfEngine(int entity, boolean wanted, boolean current) {
        if (engine == null || scene == null) return wanted;
        return setInScene(entity, wanted, current);
    }

    private boolean setInScene(int entity, boolean wanted, boolean current) {
        if (entity == 0 || wanted == current) return current;
        if (wanted) scene.addEntity(entity);
        else scene.removeEntity(entity);
        return wanted;
    }

    private void destroyEntity(int entity, boolean inScene) {
        if (engine == null || entity == 0) return;
        if (inScene && scene != null) scene.removeEntity(entity);
        engine.destroyEntity(entity);
        EntityManager.get().destroy(entity);
    }

    private void uploadSpectrum(int slot, int floatCount) {
        if (floatCount <= 0) return;
        FloatBuffer fb = spectrumFloats[slot];
        fb.position(0);
        fb.put(spectrumVerts, 0, floatCount);
        ByteBuffer bb = spectrumBytes[slot];
        bb.position(0);
        spectrumVb.setBufferAt(engine, 0, bb);
    }

    private static MaterialInstance createFxInstance(Material fxUnlit, Texture tex) {
        MaterialInstance mi = fxUnlit.createInstance("vis_fx");
        mi.setParameter("baseColorFactor", 0f, 0f, 0f, 0f);
        mi.setParameter("hasTex", 1);
        mi.setParameter("dotBounds", 0f, 0f, 0f, 0f);
        mi.setParameter("baseColorMap", tex, new TextureSampler(
                TextureSampler.MinFilter.LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.CLAMP_TO_EDGE));
        return mi;
    }

    private static VertexBuffer createPosUvDynamicVb(Engine engine, int vertexCount) {
        return new VertexBuffer.Builder()
                .vertexCount(vertexCount)
                .bufferCount(1)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 20)
                .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 20)
                .build(engine);
    }

    /** Soft-pill spectrum bar mask texture (rounded sides & top cap, gentle vertical gradient). */
    private static Texture buildSpectrumBarTexture(Engine engine) {
        final int w = SPECTRUM_TEX_W, h = SPECTRUM_TEX_H;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            float v = 1f - (y + 0.5f) / h; // 0 = base, 1 = top tip
            float baseFade = smoothstep(0.00f, 0.08f, v);
            float topCap = 1f - smoothstep(0.84f, 0.99f, v);
            float vertGrad = lerp(0.72f, 0.96f, v);
            for (int x = 0; x < w; x++) {
                float u = (x + 0.5f) / w;
                float dx = Math.abs(u - 0.5f) * 2f; // 0 = center, 1 = edge
                float sideMask = 1f - smoothstep(0.58f, 0.98f, dx);
                float a = clamp01(baseFade * topCap * sideMask * vertGrad);
                px[y * w + x] = packArgb(Math.round(a * 255f), 255, 255, 255);
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
    }

    /**
     * Sculpted 128x256 underbody bass pool texture (covers 2.76 m x 4.90 m around the 206 CC):
     * hollow under the center floorpan with sill/splitter spill and 4 brighter wheel-arch hotspots
     * at {@code (±0.72, ±1.22)} m.
     */
    private static Texture buildUnderbodyTexture(Engine engine) {
        final int w = 128, h = 256;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        float halfX = UNDERBODY_WIDTH_M * 0.5f;
        float halfZ = UNDERBODY_LEN_M * 0.5f;
        for (int y = 0; y < h; y++) {
            float v = (y + 0.5f) / h;
            float wz = (v * 2f - 1f) * halfZ;
            float edgeZ = 1f - smoothstep(0.82f, 0.99f, Math.abs(v * 2f - 1f));
            for (int x = 0; x < w; x++) {
                float u = (x + 0.5f) / w;
                float wx = (u * 2f - 1f) * halfX;
                float edgeX = 1f - smoothstep(0.82f, 0.99f, Math.abs(u * 2f - 1f));

                float qx = Math.abs(wx) / 0.90f;
                float qz = Math.abs(wz) / 1.90f;
                float r = (float) Math.sqrt(Math.sqrt(qx * qx * qx * qx + qz * qz * qz * qz));

                float hollowMask = smoothstep(0.56f, 0.94f, r);
                float sillDiff = (r - 1.04f) / 0.24f;
                float sillGlow = hollowMask * (float) Math.exp(-sillDiff * sillDiff);

                float wheelGlow = 0f;
                for (int sx = -1; sx <= 1; sx += 2) {
                    for (int sz = -1; sz <= 1; sz += 2) {
                        float dx = (wx - sx * 0.72f) / 0.26f;
                        float dz = (wz - sz * 1.22f) / 0.34f;
                        float g = (float) Math.exp(-(dx * dx + dz * dz));
                        if (g > wheelGlow) wheelGlow = g;
                    }
                }

                float a = clamp01((0.66f * sillGlow + 0.76f * wheelGlow) * edgeX * edgeZ);
                px[y * w + x] = packArgb(Math.round(a * 255f), 255, 255, 255);
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
    }

    private static Texture buildRingTexture(Engine engine) {
        final int size = 128;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        int[] px = new int[size * size];
        for (int y = 0; y < size; y++) {
            float dy = (y + 0.5f) / size * 2f - 1f;
            for (int x = 0; x < size; x++) {
                float dx = (x + 0.5f) / size * 2f - 1f;
                float r = (float) Math.hypot(dx, dy);
                float rim = (r - RING_TEXTURE_PEAK_UV) / 0.044f;
                float outerRing = (float) Math.exp(-rim * rim);
                float trailDist = (r - 0.74f) / 0.11f;
                float innerTrail = r < RING_TEXTURE_PEAK_UV ? 0.44f * (float) Math.exp(-trailDist * trailDist) : 0f;
                float edge = 1f - smoothstep(0.90f, 0.98f, r);
                float a = clamp01((outerRing + innerTrail) * edge);
                px[y * size + x] = packArgb(Math.round(a * 255f), 255, 255, 255);
            }
        }
        bmp.setPixels(px, 0, size, 0, 0, size, size);
        return uploadMaskTexture(engine, bmp);
    }

    private static VertexBuffer createGroundQuadVb(Engine engine) {
        float[] verts = {
                -1f, 0f, -1f, 0f, 0f,
                 1f, 0f, -1f, 1f, 0f,
                 1f, 0f,  1f, 1f, 1f,
                -1f, 0f,  1f, 0f, 1f
        };
        return buildPosUvVb(engine, verts, 4);
    }

    private static VertexBuffer buildPosUvVb(Engine engine, float[] verts, int vertexCount) {
        ByteBuffer vbData = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder());
        vbData.asFloatBuffer().put(verts);
        vbData.rewind();
        VertexBuffer vb = new VertexBuffer.Builder()
                .vertexCount(vertexCount)
                .bufferCount(1)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 20)
                .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 20)
                .build(engine);
        vb.setBufferAt(engine, 0, vbData);
        return vb;
    }

    private static IndexBuffer createQuadIb(Engine engine) {
        return createCrossedIb(engine, 6);
    }

    /** Double-sided index buffer so spectrum bars are visible regardless of camera/material culling. */
    private static IndexBuffer createDoubleSidedQuadIb(Engine engine, int quads) {
        short[] idx = new short[quads * 12];
        for (int q = 0; q < quads; q++) {
            int v = q * 4;
            int o = q * 12;
            idx[o] = (short) v;
            idx[o + 1] = (short) (v + 1);
            idx[o + 2] = (short) (v + 2);
            idx[o + 3] = (short) v;
            idx[o + 4] = (short) (v + 2);
            idx[o + 5] = (short) (v + 3);
            idx[o + 6] = (short) v;
            idx[o + 7] = (short) (v + 2);
            idx[o + 8] = (short) (v + 1);
            idx[o + 9] = (short) v;
            idx[o + 10] = (short) (v + 3);
            idx[o + 11] = (short) (v + 2);
        }
        ByteBuffer ibData = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.nativeOrder());
        ibData.asShortBuffer().put(idx);
        ibData.rewind();
        IndexBuffer ib = new IndexBuffer.Builder()
                .indexCount(idx.length)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT)
                .build(engine);
        ib.setBuffer(engine, ibData);
        return ib;
    }

    private static IndexBuffer createCrossedIb(Engine engine, int indexCount) {
        int quads = indexCount / 6;
        short[] idx = new short[indexCount];
        for (int q = 0; q < quads; q++) {
            int v = q * 4;
            int o = q * 6;
            idx[o] = (short) v;
            idx[o + 1] = (short) (v + 1);
            idx[o + 2] = (short) (v + 2);
            idx[o + 3] = (short) v;
            idx[o + 4] = (short) (v + 2);
            idx[o + 5] = (short) (v + 3);
        }
        ByteBuffer ibData = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.nativeOrder());
        ibData.asShortBuffer().put(idx);
        ibData.rewind();
        IndexBuffer ib = new IndexBuffer.Builder()
                .indexCount(idx.length)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT)
                .build(engine);
        ib.setBuffer(engine, ibData);
        return ib;
    }

    private static Texture uploadMaskTexture(Engine engine, Bitmap bmp) {
        Texture tex = new Texture.Builder()
                .width(bmp.getWidth())
                .height(bmp.getHeight())
                .levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.RGBA8)
                .build(engine);
        TextureHelper.setBitmap(engine, tex, 0, bmp);
        bmp.recycle();
        return tex;
    }

    private static int packArgb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static float moveExp(float cur, float target, float dt, float tau) {
        if (tau <= 0f) return target;
        float k = 1f - (float) Math.exp(-dt / tau);
        return cur + (target - cur) * k;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp01(float v) {
        return v <= 0f ? 0f : (Math.min(v, 1f));
    }
}
