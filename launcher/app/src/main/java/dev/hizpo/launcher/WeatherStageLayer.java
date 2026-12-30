package dev.hizpo.launcher;

import android.graphics.Bitmap;

import com.google.android.filament.Box;
import com.google.android.filament.Engine;
import com.google.android.filament.EntityManager;
import com.google.android.filament.IndexBuffer;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Scene;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.VertexBuffer;
import com.google.android.filament.android.TextureHelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 60-fps Filament 3D Weather FX layer surrounding the parked Peugeot 206 CC.
 *
 * <p>Uses the existing {@code fx_unlit.mat} shader in direct un-graded mask mode
 * ({@code hasTex = 2}, zero new {@code .filamat} assets) with pre-allocated triple-buffered
 * direct {@link ByteBuffer}s for zero per-frame heap allocations:
 * <ul>
 *   <li><b>Rain / Drizzle / Heavy Rain / Storm</b>: 120–220 angled falling rain-streak quads
 *       with wind tilt, smooth top/bottom fade, car-roof hull termination, 24–36 expanding
 *       ground splash ripples outside the car footprint, and tasteful distant sheet-lightning
 *       pulses during storms.</li>
 *   <li><b>Snow / Heavy Snow</b>: 150–220 soft drifting camera-facing snowflake quads with
 *       per-flake sinusoidal flutter and gentle wind drift.</li>
 *   <li><b>Fog / Mist</b>: 12 large, ultra-soft drifting low-lying translucent mist ribbons
 *       hugging the floor around the car without obscuring the 206 CC silhouette.</li>
 * </ul>
 * Smoothly fades out over ~400 ms when entering driving/navigation or reverse mode and removes
 * all entities from the Filament {@link Scene} when hidden ({@code 0%} idle/nav GPU cost).
 */
final class WeatherStageLayer {
    static final int MAX_PRECIP = 220;
    static final int MAX_SPLASHES = 36;
    static final int MAX_FOG = 12;
    static final int VERTS_PER_QUAD = 4;
    static final int FLOATS_PER_VERTEX = 5; // x, y, z, u, v
    static final int INDICES_PER_QUAD = 12; // double-sided (2 triangles front + 2 back)

    static final float BOUND_HALF_X = 4.5f;
    static final float BOUND_HALF_Z = 5.5f;
    static final float BOUND_TOP_Y = 5.5f;
    static final float SPLASH_Y = 0.008f;
    static final float SPLASH_CAR_CLEAR_X = 1.12f;
    static final float SPLASH_CAR_CLEAR_Z = 2.22f;

    static final float FADE_DURATION_S = 0.40f;
    static final float ROAD_SUPPRESS_THRESHOLD = 0.05f;

    private static final int BUFFER_SLOTS = 3;
    private static final int MODE_NONE = 0;
    private static final int MODE_RAIN = 1;
    private static final int MODE_SNOW = 2;
    private static final int MODE_FOG = 3;

    // Rain / snow texture strip has 4 horizontal opacity levels (dimmest -> brightest) for per-particle fade.
    private static final int STRIP_LEVELS = 4;
    // Splash ripple sprite sheet is 4 columns x 2 rows (8 smooth fade-out alpha frames).
    private static final int SPLASH_COLS = 4;
    private static final int SPLASH_ROWS = 2;

    private final Engine engine;
    private final Scene scene;

    private final Texture rainTex;
    private final Texture snowTex;
    private final Texture splashTex;
    private final Texture fogTex;

    private final VertexBuffer precipVb;
    private final IndexBuffer precipIb;
    private final ByteBuffer[] precipBytes = new ByteBuffer[BUFFER_SLOTS];
    private final FloatBuffer[] precipFloats = new FloatBuffer[BUFFER_SLOTS];
    private final float[] precipVerts = new float[MAX_PRECIP * VERTS_PER_QUAD * FLOATS_PER_VERTEX];
    private int precipEntity;
    private MaterialInstance precipMat;
    private boolean precipInScene;
    private int precipSlot;
    private int boundPrecipTexMode = MODE_NONE;

    private final VertexBuffer splashVb;
    private final IndexBuffer splashIb;
    private final ByteBuffer[] splashBytes = new ByteBuffer[BUFFER_SLOTS];
    private final FloatBuffer[] splashFloats = new FloatBuffer[BUFFER_SLOTS];
    private final float[] splashVerts = new float[MAX_SPLASHES * VERTS_PER_QUAD * FLOATS_PER_VERTEX];
    private int splashEntity;
    private MaterialInstance splashMat;
    private boolean splashInScene;
    private int splashSlot;

    private final VertexBuffer fogVb;
    private final IndexBuffer fogIb;
    private final ByteBuffer[] fogBytes = new ByteBuffer[BUFFER_SLOTS];
    private final FloatBuffer[] fogFloats = new FloatBuffer[BUFFER_SLOTS];
    private final float[] fogVerts = new float[MAX_FOG * VERTS_PER_QUAD * FLOATS_PER_VERTEX];
    private int fogEntity;
    private MaterialInstance fogMat;
    private boolean fogInScene;
    private int fogSlot;

    // Pre-allocated particle state arrays (zero per-frame allocations).
    private final float[] px = new float[MAX_PRECIP];
    private final float[] py = new float[MAX_PRECIP];
    private final float[] pz = new float[MAX_PRECIP];
    private final float[] pSpeed = new float[MAX_PRECIP];
    private final float[] pSize = new float[MAX_PRECIP];
    private final float[] pPhase = new float[MAX_PRECIP];
    private final float[] pFreq = new float[MAX_PRECIP];
    private final float[] pAmp = new float[MAX_PRECIP];

    private final float[] sx = new float[MAX_SPLASHES];
    private final float[] sz = new float[MAX_SPLASHES];
    private final float[] sAge = new float[MAX_SPLASHES];
    private final float[] sDur = new float[MAX_SPLASHES];
    private final float[] sMaxR = new float[MAX_SPLASHES];

    private final float[] fogAngle = new float[MAX_FOG];
    private final float[] fogRadius = new float[MAX_FOG];
    private final float[] fogY = new float[MAX_FOG];
    private final float[] fogHalfW = new float[MAX_FOG];
    private final float[] fogHalfH = new float[MAX_FOG];
    private final float[] fogSpeed = new float[MAX_FOG];
    private final float[] fogPhase = new float[MAX_FOG];

    // Pre-allocated scratch RGBA buffers.
    private final float[] rgbaBuf = new float[4];
    private final float[] splashRgbaBuf = new float[4];

    private final TextureSampler linearClamp;

    private WeatherState targetState = WeatherState.INACTIVE;
    private WeatherState renderState = WeatherState.INACTIVE;
    private int activeMode = MODE_NONE;
    private float presenceLinear;
    private float stagePresence;
    private float lastWantOpacity;
    private boolean pendingCheck;
    private float clockS;
    private float nextLightningS = 7.2f;
    private float lightningAgeS = -1f;
    private float lightningFlash;
    private int rngState = 0x5EED206C;

    WeatherStageLayer(Engine engine, Scene scene, Material fxUnlit) {
        this.engine = engine;
        this.scene = scene;
        initFogSlots();

        if (engine == null || scene == null || fxUnlit == null) {
            linearClamp = null;
            rainTex = null;
            snowTex = null;
            splashTex = null;
            fogTex = null;
            precipVb = null;
            precipIb = null;
            splashVb = null;
            splashIb = null;
            fogVb = null;
            fogIb = null;
            return;
        }

        linearClamp = new TextureSampler(
                TextureSampler.MinFilter.LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.CLAMP_TO_EDGE);

        rainTex = buildRainStripTexture(engine);
        snowTex = buildSnowStripTexture(engine);
        splashTex = buildSplashSheetTexture(engine);
        fogTex = buildFogTexture(engine);

        precipVb = createDynamicPosUvVb(engine, MAX_PRECIP * VERTS_PER_QUAD);
        precipIb = createDoubleSidedQuadIb(engine, MAX_PRECIP);
        for (int s = 0; s < BUFFER_SLOTS; s++) {
            ByteBuffer bb = ByteBuffer.allocateDirect(precipVerts.length * 4).order(ByteOrder.nativeOrder());
            precipBytes[s] = bb;
            precipFloats[s] = bb.asFloatBuffer();
        }
        precipMat = createMaskInstance(fxUnlit, rainTex, "weather_precip");
        boundPrecipTexMode = MODE_RAIN;
        precipEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 2.75f, 0f, 5.5f, 3.0f, 6.5f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, precipVb, precipIb)
                .material(0, precipMat)
                .priority(6)
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                .build(engine, precipEntity);

        splashVb = createDynamicPosUvVb(engine, MAX_SPLASHES * VERTS_PER_QUAD);
        splashIb = createDoubleSidedQuadIb(engine, MAX_SPLASHES);
        for (int s = 0; s < BUFFER_SLOTS; s++) {
            ByteBuffer bb = ByteBuffer.allocateDirect(splashVerts.length * 4).order(ByteOrder.nativeOrder());
            splashBytes[s] = bb;
            splashFloats[s] = bb.asFloatBuffer();
        }
        splashMat = createMaskInstance(fxUnlit, splashTex, "weather_splash");
        splashEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 0.02f, 0f, 5.0f, 0.1f, 6.0f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, splashVb, splashIb)
                .material(0, splashMat)
                .priority(4)
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                .build(engine, splashEntity);

        fogVb = createDynamicPosUvVb(engine, MAX_FOG * VERTS_PER_QUAD);
        fogIb = createDoubleSidedQuadIb(engine, MAX_FOG);
        for (int s = 0; s < BUFFER_SLOTS; s++) {
            ByteBuffer bb = ByteBuffer.allocateDirect(fogVerts.length * 4).order(ByteOrder.nativeOrder());
            fogBytes[s] = bb;
            fogFloats[s] = bb.asFloatBuffer();
        }
        fogMat = createMaskInstance(fxUnlit, fogTex, "weather_fog");
        fogEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 2.0f, 0f, 8.0f, 3.0f, 8.0f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, fogVb, fogIb)
                .material(0, fogMat)
                .priority(5)
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                .build(engine, fogEntity);
    }

    void setWeather(WeatherState state) {
        WeatherState clean = state != null ? state : WeatherState.INACTIVE;
        if (clean.equals(this.targetState)) return;
        this.targetState = clean;
        this.pendingCheck = true;
    }

    boolean isActive() {
        return targetState.hasStageEffect() || stagePresence > 0.001f || presenceLinear > 0.001f;
    }

    /** True only while weather particles are visible, fading, or awaiting mode check; false in clear weather or nav mode. */
    boolean needsAnimation() {
        return stagePresence > 0.001f || presenceLinear > 0.001f || lastWantOpacity > 0.001f || pendingCheck;
    }

    /** Package-private helper for tests & diagnostics. */
    float stagePresence() {
        return stagePresence;
    }

    boolean isAnyEntityInScene() {
        return precipInScene || splashInScene || fogInScene;
    }

    float lightningFlash() {
        return lightningFlash;
    }

    /**
     * Advances 3D weather simulation, smooth nav/driving suppression fade, and GPU vertex buffers.
     * Performs zero heap allocations per frame.
     */
    void update(float elapsedMs, float nightFactor, float road, boolean driving,
                boolean reverseOn, float camYaw, long nowNs) {
        float dt = Math.max(0f, Math.min(elapsedMs * 0.001f, 0.05f));
        float want = targetOpacity(targetState.kind, targetState.active, road, driving, reverseOn);
        lastWantOpacity = want;
        pendingCheck = false;
        int targetMode = modeForKind(targetState.kind, targetState.active);

        // If switching between distinct visual modes (e.g. rain <-> snow <-> fog), fade out cleanly first.
        boolean switchingMode = activeMode != MODE_NONE && targetMode != activeMode && presenceLinear > 0.001f;
        float fadeTarget = switchingMode ? 0f : want;

        if (fadeTarget > presenceLinear) {
            if (activeMode == MODE_NONE && targetMode != MODE_NONE) {
                switchToMode(targetState, targetMode);
            } else if (activeMode == targetMode) {
                renderState = targetState;
            }
            presenceLinear = Math.min(fadeTarget, presenceLinear + dt / FADE_DURATION_S);
        } else if (fadeTarget < presenceLinear) {
            presenceLinear = Math.max(fadeTarget, presenceLinear - dt / FADE_DURATION_S);
        } else if (activeMode == targetMode && targetMode != MODE_NONE) {
            renderState = targetState;
        }

        if (presenceLinear <= 0.0005f) {
            presenceLinear = 0f;
            stagePresence = 0f;
            lightningFlash = 0f;
            lightningAgeS = -1f;
            if (want > 0.001f && targetMode != MODE_NONE) {
                // Ready to immediately begin fading into the new weather mode on the next step.
                switchToMode(targetState, targetMode);
            } else {
                activeMode = MODE_NONE;
                renderState = WeatherState.INACTIVE;
                hideAll();
                return;
            }
        }

        stagePresence = presenceLinear * presenceLinear * (3f - 2f * presenceLinear);
        if (stagePresence <= 0.001f) {
            hideAll();
            return;
        }

        clockS += dt;
        float night = clamp01(nightFactor);
        float rightX = (float) Math.cos(camYaw);
        float rightZ = (float) -Math.sin(camYaw);

        // Subtle, tasteful sheet-lightning flash pulse during storms (every ~6.5..11 s).
        updateLightning(dt, renderState.isStormy());

        if (activeMode == MODE_RAIN) {
            stepRain(dt, rightX, rightZ, night);
            stepSplashes(dt, night);
            stepStormVeil(camYaw, night);
        } else if (activeMode == MODE_SNOW) {
            stepSnow(dt, rightX, rightZ, night);
            splashInScene = setInScene(splashEntity, false, splashInScene);
            fogInScene = setInScene(fogEntity, false, fogInScene);
        } else if (activeMode == MODE_FOG) {
            precipInScene = setInScene(precipEntity, false, precipInScene);
            splashInScene = setInScene(splashEntity, false, splashInScene);
            stepFog(dt, rightX, rightZ, night);
        } else {
            hideAll();
        }
    }

    /** Convenience overload using default camera yaw when caller doesn't pass one. */
    void update(float elapsedMs, float nightFactor, float road, boolean driving, boolean reverseOn, long nowNs) {
        update(elapsedMs, nightFactor, road, driving, reverseOn, 0.8f, nowNs);
    }

    void destroy() {
        destroyEntity(precipEntity, precipInScene);
        precipEntity = 0;
        precipInScene = false;
        destroyEntity(splashEntity, splashInScene);
        splashEntity = 0;
        splashInScene = false;
        destroyEntity(fogEntity, fogInScene);
        fogEntity = 0;
        fogInScene = false;
        if (engine != null) {
            if (precipMat != null) { engine.destroyMaterialInstance(precipMat); precipMat = null; }
            if (splashMat != null) { engine.destroyMaterialInstance(splashMat); splashMat = null; }
            if (fogMat != null) { engine.destroyMaterialInstance(fogMat); fogMat = null; }
            if (precipVb != null) engine.destroyVertexBuffer(precipVb);
            if (precipIb != null) engine.destroyIndexBuffer(precipIb);
            if (splashVb != null) engine.destroyVertexBuffer(splashVb);
            if (splashIb != null) engine.destroyIndexBuffer(splashIb);
            if (fogVb != null) engine.destroyVertexBuffer(fogVb);
            if (fogIb != null) engine.destroyIndexBuffer(fogIb);
            if (rainTex != null) engine.destroyTexture(rainTex);
            if (snowTex != null) engine.destroyTexture(snowTex);
            if (splashTex != null) engine.destroyTexture(splashTex);
            if (fogTex != null) engine.destroyTexture(fogTex);
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Java gating, counts, color contrast & geometry helpers (JVM-tested)
    // -------------------------------------------------------------------------

    /**
     * Returns target 3D weather opacity ({@code 0f} or {@code 1f}).
     * Suppresses weather effects whenever driving, reversing, entering navigation road view
     * ({@code road > 0.05f}), or when weather has no 3D stage effect.
     */
    static float targetOpacity(WeatherState.Kind kind, boolean active,
                               float road, boolean driving, boolean reverseOn) {
        if (!active || kind == null) return 0f;
        if (modeForKind(kind, true) == MODE_NONE) return 0f;
        if (driving || reverseOn || road > ROAD_SUPPRESS_THRESHOLD) return 0f;
        return 1f;
    }

    /** Overload accepting {@link WeatherState} directly. */
    static float targetOpacity(WeatherState state, float road, boolean driving, boolean reverseOn) {
        if (state == null) return 0f;
        return targetOpacity(state.kind, state.active, road, driving, reverseOn);
    }

    static int activePrecipCount(WeatherState.Kind kind) {
        if (kind == null) return 0;
        switch (kind) {
            case DRIZZLE: return 120;
            case RAIN: return 172;
            case HEAVY_RAIN: return 208;
            case STORM: return MAX_PRECIP;
            case SNOW: return 150;
            case HEAVY_SNOW: return MAX_PRECIP;
            default: return 0;
        }
    }

    static int activeSplashCount(WeatherState.Kind kind) {
        if (kind == null) return 0;
        switch (kind) {
            case DRIZZLE: return 24;
            case RAIN: return 30;
            case HEAVY_RAIN: return 34;
            case STORM: return MAX_SPLASHES;
            default: return 0;
        }
    }

    /**
     * Computes Day/Night readable sRGB particle color + alpha in {@code [0, 1]} for {@code fx_unlit}
     * mask mode ({@code hasTex = 2}).
     *
     * <p>Day mode ({@code #F2F2F7} light sky) uses cool darker slate-blue / glacial tones so drops
     * and flakes read crisply against white-grey sky; Night mode ({@code #0A0B0E} dark sky) uses
     * luminous cool ice-blue and crisp snow-white.
     */
    static void computeParticleColor(WeatherState.Kind kind, float nightFactor,
                                     float lightningFlash, float[] outRgba) {
        if (outRgba == null || outRgba.length < 4) return;
        float n = clamp01(nightFactor);
        float flash = clamp01(lightningFlash);

        if (kind == WeatherState.Kind.SNOW || kind == WeatherState.Kind.HEAVY_SNOW) {
            // Day: soft glacial blue-grey-white readable against #F2F2F7; Night: crisp snow-white.
            float r = lerp(0.50f, 0.94f, n);
            float g = lerp(0.59f, 0.97f, n);
            float b = lerp(0.70f, 1.00f, n);
            float baseA = kind == WeatherState.Kind.HEAVY_SNOW ? lerp(0.74f, 0.86f, n) : lerp(0.64f, 0.78f, n);
            outRgba[0] = r;
            outRgba[1] = g;
            outRgba[2] = b;
            outRgba[3] = baseA;
            return;
        }

        if (kind == WeatherState.Kind.FOG) {
            // Day: soft cool mist-grey; Night: moonlit cool silver-blue mist.
            outRgba[0] = lerp(0.66f, 0.54f, n);
            outRgba[1] = lerp(0.72f, 0.62f, n);
            outRgba[2] = lerp(0.80f, 0.74f, n);
            outRgba[3] = lerp(0.24f, 0.21f, n);
            return;
        }

        // Rain / Drizzle / Heavy Rain / Storm:
        // Day: rgba(70, 105, 145, alpha) -> readable cool slate-blue on #F2F2F7
        // Night: rgba(175, 210, 255, alpha) -> crisp silver-ice blue on #0A0B0E
        float r = lerp(70f / 255f, 175f / 255f, n);
        float g = lerp(105f / 255f, 210f / 255f, n);
        float b = lerp(145f / 255f, 255f / 255f, n);
        float intensity;
        if (kind == WeatherState.Kind.DRIZZLE) intensity = 0.48f;
        else if (kind == WeatherState.Kind.HEAVY_RAIN) intensity = 0.66f;
        else if (kind == WeatherState.Kind.STORM) intensity = 0.70f;
        else intensity = 0.58f;

        if (flash > 0.001f) {
            r = lerp(r, 0.92f, flash * 0.65f);
            g = lerp(g, 0.96f, flash * 0.65f);
            b = lerp(b, 1.00f, flash * 0.65f);
            intensity = clamp01(intensity + flash * 0.16f);
        }
        outRgba[0] = r;
        outRgba[1] = g;
        outRgba[2] = b;
        outRgba[3] = intensity;
    }

    /** Computes ground splash ripple color + alpha for Day/Night contrast. */
    static void computeSplashColor(WeatherState.Kind kind, float nightFactor,
                                   float lightningFlash, float[] outRgba) {
        if (outRgba == null || outRgba.length < 4) return;
        float n = clamp01(nightFactor);
        float flash = clamp01(lightningFlash);
        float r = lerp(76f / 255f, 166f / 255f, n);
        float g = lerp(112f / 255f, 204f / 255f, n);
        float b = lerp(154f / 255f, 250f / 255f, n);
        float a = kind == WeatherState.Kind.DRIZZLE ? 0.36f
                : (kind == WeatherState.Kind.HEAVY_RAIN || kind == WeatherState.Kind.STORM ? 0.52f : 0.44f);
        if (flash > 0.001f) {
            r = lerp(r, 0.90f, flash * 0.5f);
            g = lerp(g, 0.95f, flash * 0.5f);
            b = lerp(b, 1.00f, flash * 0.5f);
            a = clamp01(a + flash * 0.12f);
        }
        outRgba[0] = r;
        outRgba[1] = g;
        outRgba[2] = b;
        outRgba[3] = a;
    }

    /** True if ground point {@code (x, z)} is safely outside the 206 CC's footprint for splash ripples. */
    static boolean isOutsideCarFootprint(float x, float z) {
        return Math.abs(x) > SPLASH_CAR_CLEAR_X || Math.abs(z) > SPLASH_CAR_CLEAR_Z;
    }

    /**
     * Writes a single camera-facing quad (4 vertices * 5 floats = 20 floats) into {@code outVerts}
     * starting at {@code offset}. Returns the next write offset.
     */
    static int writeQuad(float[] outVerts, int offset,
                         float x0, float y0, float z0, float u0, float v0,
                         float x1, float y1, float z1, float u1, float v1,
                         float x2, float y2, float z2, float u2, float v2,
                         float x3, float y3, float z3, float u3, float v3) {
        outVerts[offset++] = x0; outVerts[offset++] = y0; outVerts[offset++] = z0; outVerts[offset++] = u0; outVerts[offset++] = v0;
        outVerts[offset++] = x1; outVerts[offset++] = y1; outVerts[offset++] = z1; outVerts[offset++] = u1; outVerts[offset++] = v1;
        outVerts[offset++] = x2; outVerts[offset++] = y2; outVerts[offset++] = z2; outVerts[offset++] = u2; outVerts[offset++] = v2;
        outVerts[offset++] = x3; outVerts[offset++] = y3; outVerts[offset++] = z3; outVerts[offset++] = u3; outVerts[offset++] = v3;
        return offset;
    }

    /** Collapses unused trailing quads to degenerate zero-area triangles so draw count stays fixed. */
    static int collapseRemainingQuads(float[] outVerts, int startQuad, int maxQuads) {
        int o = startQuad * VERTS_PER_QUAD * FLOATS_PER_VERTEX;
        int end = maxQuads * VERTS_PER_QUAD * FLOATS_PER_VERTEX;
        while (o < end) {
            outVerts[o++] = 0f;
        }
        return end;
    }

    /** Evaluates double-flicker sheet-lightning envelope in {@code [0, 1]} for pulse age {@code ageS}. */
    static float evaluateLightningEnvelope(float ageS) {
        if (ageS < 0f || ageS > 0.42f) return 0f;
        // Soft primary flash peaking at 0.045 s + gentler secondary shimmer peaking at 0.19 s.
        float p1 = (float) Math.exp(-Math.pow((ageS - 0.045f) / 0.042f, 2.0));
        float p2 = 0.62f * (float) Math.exp(-Math.pow((ageS - 0.19f) / 0.068f, 2.0));
        return clamp01(Math.max(p1, p2));
    }

    static int precipVertexBufferFloatCount() {
        return MAX_PRECIP * VERTS_PER_QUAD * FLOATS_PER_VERTEX;
    }

    static int splashVertexBufferFloatCount() {
        return MAX_SPLASHES * VERTS_PER_QUAD * FLOATS_PER_VERTEX;
    }

    static int fogVertexBufferFloatCount() {
        return MAX_FOG * VERTS_PER_QUAD * FLOATS_PER_VERTEX;
    }

    // -------------------------------------------------------------------------
    // Internal simulation & GPU upload helpers
    // -------------------------------------------------------------------------

    private static int modeForKind(WeatherState.Kind kind, boolean active) {
        if (!active || kind == null) return MODE_NONE;
        switch (kind) {
            case DRIZZLE:
            case RAIN:
            case HEAVY_RAIN:
            case STORM:
                return MODE_RAIN;
            case SNOW:
            case HEAVY_SNOW:
                return MODE_SNOW;
            case FOG:
                return MODE_FOG;
            default:
                return MODE_NONE;
        }
    }

    private void switchToMode(WeatherState nextState, int mode) {
        renderState = nextState;
        activeMode = mode;
        lightningFlash = 0f;
        lightningAgeS = -1f;
        nextLightningS = 5.5f + nextRand01() * 4.5f;

        if (mode == MODE_RAIN) {
            initRainParticles();
            initSplashes();
            if (engine != null && precipMat != null && boundPrecipTexMode != MODE_RAIN) {
                precipMat.setParameter("baseColorMap", rainTex, linearClamp);
                boundPrecipTexMode = MODE_RAIN;
            }
        } else if (mode == MODE_SNOW) {
            initSnowParticles();
            if (engine != null && precipMat != null && boundPrecipTexMode != MODE_SNOW) {
                precipMat.setParameter("baseColorMap", snowTex, linearClamp);
                boundPrecipTexMode = MODE_SNOW;
            }
        } else if (mode == MODE_FOG) {
            initFogSlots();
        }
    }

    private void initRainParticles() {
        for (int i = 0; i < MAX_PRECIP; i++) {
            px[i] = randRange(-BOUND_HALF_X, BOUND_HALF_X);
            py[i] = randRange(0.05f, BOUND_TOP_Y);
            pz[i] = randRange(-BOUND_HALF_Z, BOUND_HALF_Z);
            pSpeed[i] = randRange(0.82f, 1.24f); // multiplier around base rain speed
            pSize[i] = randRange(0.75f, 1.25f);  // multiplier around base streak length/width
            pPhase[i] = nextRand01();
            pFreq[i] = 0f;
            pAmp[i] = 0f;
        }
    }

    private void initSnowParticles() {
        for (int i = 0; i < MAX_PRECIP; i++) {
            px[i] = randRange(-BOUND_HALF_X, BOUND_HALF_X);
            py[i] = randRange(0.05f, BOUND_TOP_Y);
            pz[i] = randRange(-BOUND_HALF_Z, BOUND_HALF_Z);
            pSpeed[i] = randRange(0.58f, 1.18f); // m/s
            pSize[i] = randRange(0.022f, 0.046f); // flake half-size in meters
            pPhase[i] = randRange(0f, (float) (Math.PI * 2.0));
            pFreq[i] = randRange(1.2f, 2.5f);
            pAmp[i] = randRange(0.18f, 0.42f);
        }
    }

    private void initSplashes() {
        for (int i = 0; i < MAX_SPLASHES; i++) {
            respawnSplash(i);
            // Stagger initial phases so ripples appear continuously right from frame 1.
            sAge[i] = nextRand01() * sDur[i];
        }
    }

    private void respawnSplash(int i) {
        float x = 0f, z = 0f;
        for (int attempt = 0; attempt < 8; attempt++) {
            x = randRange(-BOUND_HALF_X + 0.35f, BOUND_HALF_X - 0.35f);
            z = randRange(-BOUND_HALF_Z + 0.45f, BOUND_HALF_Z - 0.45f);
            if (isOutsideCarFootprint(x, z)) break;
        }
        if (!isOutsideCarFootprint(x, z)) {
            x = (x >= 0f ? 1f : -1f) * (SPLASH_CAR_CLEAR_X + 0.35f + nextRand01() * 2.2f);
        }
        sx[i] = x;
        sz[i] = z;
        sAge[i] = 0f;
        sDur[i] = randRange(0.42f, 0.72f);
        sMaxR[i] = randRange(0.15f, 0.25f);
    }

    private void initFogSlots() {
        for (int i = 0; i < MAX_FOG; i++) {
            float baseAngle = (float) (i * (2.0 * Math.PI / MAX_FOG)) + randRange(-0.18f, 0.18f);
            fogAngle[i] = baseAngle;
            fogRadius[i] = randRange(2.65f, 5.25f);
            fogY[i] = randRange(0.38f, 1.28f);
            fogHalfW[i] = randRange(2.15f, 3.55f);
            fogHalfH[i] = randRange(0.42f, 0.74f);
            fogSpeed[i] = randRange(0.055f, 0.125f) * (i % 2 == 0 ? 1f : -1f);
            fogPhase[i] = randRange(0f, (float) (Math.PI * 2.0));
        }
    }

    private void updateLightning(float dt, boolean stormy) {
        if (!stormy) {
            lightningFlash = 0f;
            lightningAgeS = -1f;
            return;
        }
        if (lightningAgeS >= 0f) {
            lightningAgeS += dt;
            lightningFlash = evaluateLightningEnvelope(lightningAgeS);
            if (lightningAgeS > 0.44f) {
                lightningAgeS = -1f;
                lightningFlash = 0f;
                nextLightningS = 6.2f + nextRand01() * 5.0f;
            }
        } else {
            nextLightningS -= dt;
            lightningFlash = 0f;
            if (nextLightningS <= 0f) {
                lightningAgeS = 0f;
            }
        }
    }

    private void stepRain(float dt, float rightX, float rightZ, float night) {
        int count = activePrecipCount(renderState.kind);
        float intensity = renderState.precipitationIntensity();
        float baseSpeed = lerp(5.6f, 11.4f, intensity);
        float baseLen = lerp(0.24f, 0.46f, intensity);
        float baseHalfW = lerp(0.0085f, 0.0145f, intensity);

        float windClamped = Math.min(70f, renderState.windKmh);
        float windX = windClamped * 0.036f;
        float windZ = windX * 0.26f;

        int o = 0;
        for (int i = 0; i < count; i++) {
            float vy = baseSpeed * pSpeed[i];
            float y = py[i] - vy * dt;
            float x = px[i] + windX * dt;
            float z = pz[i] + windZ * dt;

            float floorY = carSurfaceFloorY(x, z);
            if (y < floorY - 0.15f) {
                y = BOUND_TOP_Y - nextRand01() * 0.6f;
                x = randRange(-BOUND_HALF_X, BOUND_HALF_X);
                z = randRange(-BOUND_HALF_Z, BOUND_HALF_Z);
                floorY = carSurfaceFloorY(x, z);
            }
            if (x > BOUND_HALF_X) x -= BOUND_HALF_X * 2f;
            else if (x < -BOUND_HALF_X) x += BOUND_HALF_X * 2f;
            if (z > BOUND_HALF_Z) z -= BOUND_HALF_Z * 2f;
            else if (z < -BOUND_HALF_Z) z += BOUND_HALF_Z * 2f;

            px[i] = x;
            py[i] = y;
            pz[i] = z;

            float topFade = smoothstep(BOUND_TOP_Y, BOUND_TOP_Y - 0.85f, y);
            float botFade = smoothstep(floorY - 0.05f, floorY + 0.35f, y);
            float localFade = topFade * botFade;

            float len = baseLen * pSize[i] * (0.45f + 0.55f * localFade);
            float hw = baseHalfW * pSize[i];

            // Align streak tail opposite to velocity vector (windX, -vy, windZ).
            float invV = 1f / (float) Math.sqrt(windX * windX + vy * vy + windZ * windZ);
            float dx = -windX * invV * len;
            float dy = vy * invV * len;
            float dz = -windZ * invV * len;

            float bx = x;
            float by = Math.max(floorY, y);
            float bz = z;
            float tx = bx + dx;
            float ty = by + dy;
            float tz = bz + dz;

            float sxOff = rightX * hw;
            float szOff = rightZ * hw;

            // Pick one of 4 opacity columns in rainTex strip for smooth entry/exit fade.
            float levelF = localFade * (0.55f + 0.45f * pPhase[i]);
            int col = Math.max(0, Math.min(STRIP_LEVELS - 1, (int) (levelF * STRIP_LEVELS)));
            float u0 = (col + 0.06f) / STRIP_LEVELS;
            float u1 = (col + 0.94f) / STRIP_LEVELS;

            o = writeQuad(precipVerts, o,
                    bx - sxOff, by, bz - szOff, u0, 0f,
                    bx + sxOff, by, bz + szOff, u1, 0f,
                    tx + sxOff, ty, tz + szOff, u1, 1f,
                    tx - sxOff, ty, tz - szOff, u0, 1f);
        }
        int totalFloats = collapseRemainingQuads(precipVerts, count, MAX_PRECIP);

        computeParticleColor(renderState.kind, night, lightningFlash, rgbaBuf);
        float alpha = clamp01(rgbaBuf[3] * stagePresence);
        if (engine != null) {
            precipInScene = setInScene(precipEntity, alpha > 0.002f, precipInScene);
            if (precipInScene) {
                uploadBuffer(precipVb, precipBytes, precipFloats, precipVerts, precipSlot, totalFloats);
                precipSlot = (precipSlot + 1) % BUFFER_SLOTS;
                precipMat.setParameter("baseColorFactor", rgbaBuf[0], rgbaBuf[1], rgbaBuf[2], alpha);
            }
        }
    }

    private void stepSplashes(float dt, float night) {
        int count = activeSplashCount(renderState.kind);
        int o = 0;
        for (int i = 0; i < count; i++) {
            float age = sAge[i] + dt;
            if (age >= sDur[i]) {
                respawnSplash(i);
                age = sAge[i];
            } else {
                sAge[i] = age;
            }
            float p = clamp01(age / sDur[i]);
            float eased = 1f - (1f - p) * (1f - p);
            float r = lerp(0.035f, sMaxR[i], eased);

            int frame = Math.min(SPLASH_COLS * SPLASH_ROWS - 1, (int) (p * (SPLASH_COLS * SPLASH_ROWS)));
            int col = frame % SPLASH_COLS;
            int row = frame / SPLASH_COLS;
            float u0 = (col + 0.03f) / SPLASH_COLS;
            float u1 = (col + 0.97f) / SPLASH_COLS;
            float v0 = (row + 0.03f) / SPLASH_ROWS;
            float v1 = (row + 0.97f) / SPLASH_ROWS;

            float cx = sx[i];
            float cz = sz[i];
            o = writeQuad(splashVerts, o,
                    cx - r, SPLASH_Y, cz - r, u0, v0,
                    cx + r, SPLASH_Y, cz - r, u1, v0,
                    cx + r, SPLASH_Y, cz + r, u1, v1,
                    cx - r, SPLASH_Y, cz + r, u0, v1);
        }
        int totalFloats = collapseRemainingQuads(splashVerts, count, MAX_SPLASHES);

        computeSplashColor(renderState.kind, night, lightningFlash, splashRgbaBuf);
        float alpha = clamp01(splashRgbaBuf[3] * stagePresence);
        if (engine != null) {
            splashInScene = setInScene(splashEntity, alpha > 0.002f, splashInScene);
            if (splashInScene) {
                uploadBuffer(splashVb, splashBytes, splashFloats, splashVerts, splashSlot, totalFloats);
                splashSlot = (splashSlot + 1) % BUFFER_SLOTS;
                splashMat.setParameter("baseColorFactor",
                        splashRgbaBuf[0], splashRgbaBuf[1], splashRgbaBuf[2], alpha);
            }
        }
    }

    private void stepSnow(float dt, float rightX, float rightZ, float night) {
        int count = activePrecipCount(renderState.kind);
        boolean heavy = renderState.kind == WeatherState.Kind.HEAVY_SNOW;
        float speedScale = heavy ? 1.18f : 0.92f;
        float windX = Math.min(55f, renderState.windKmh) * 0.016f;
        float windZ = windX * 0.25f;

        int o = 0;
        for (int i = 0; i < count; i++) {
            float y = py[i] - pSpeed[i] * speedScale * dt;
            float flutter = clockS * pFreq[i] + pPhase[i];
            float x = px[i] + (windX + (float) Math.sin(flutter) * pAmp[i]) * dt;
            float z = pz[i] + (windZ + (float) Math.cos(flutter * 0.83f) * pAmp[i] * 0.7f) * dt;

            if (y < 0.02f) {
                y = BOUND_TOP_Y - nextRand01() * 0.45f;
                x = randRange(-BOUND_HALF_X, BOUND_HALF_X);
                z = randRange(-BOUND_HALF_Z, BOUND_HALF_Z);
            }
            if (x > BOUND_HALF_X) x -= BOUND_HALF_X * 2f;
            else if (x < -BOUND_HALF_X) x += BOUND_HALF_X * 2f;
            if (z > BOUND_HALF_Z) z -= BOUND_HALF_Z * 2f;
            else if (z < -BOUND_HALF_Z) z += BOUND_HALF_Z * 2f;

            px[i] = x;
            py[i] = y;
            pz[i] = z;

            float topFade = smoothstep(BOUND_TOP_Y, BOUND_TOP_Y - 0.95f, y);
            float botFade = smoothstep(0.02f, 0.55f, y);
            float localFade = topFade * botFade;

            float r = pSize[i] * (heavy ? 1.15f : 1.0f) * (0.55f + 0.45f * localFade);
            float sxOff = rightX * r;
            float szOff = rightZ * r;

            int col = Math.max(0, Math.min(STRIP_LEVELS - 1, (int) (localFade * STRIP_LEVELS)));
            float u0 = (col + 0.04f) / STRIP_LEVELS;
            float u1 = (col + 0.96f) / STRIP_LEVELS;

            o = writeQuad(precipVerts, o,
                    x - sxOff, y - r, z - szOff, u0, 0f,
                    x + sxOff, y - r, z + szOff, u1, 0f,
                    x + sxOff, y + r, z + szOff, u1, 1f,
                    x - sxOff, y + r, z - szOff, u0, 1f);
        }
        int totalFloats = collapseRemainingQuads(precipVerts, count, MAX_PRECIP);

        computeParticleColor(renderState.kind, night, 0f, rgbaBuf);
        float alpha = clamp01(rgbaBuf[3] * stagePresence);
        if (engine != null) {
            precipInScene = setInScene(precipEntity, alpha > 0.002f, precipInScene);
            if (precipInScene) {
                uploadBuffer(precipVb, precipBytes, precipFloats, precipVerts, precipSlot, totalFloats);
                precipSlot = (precipSlot + 1) % BUFFER_SLOTS;
                precipMat.setParameter("baseColorFactor", rgbaBuf[0], rgbaBuf[1], rgbaBuf[2], alpha);
            }
        }
    }

    private void stepFog(float dt, float rightX, float rightZ, float night) {
        int o = 0;
        for (int i = 0; i < MAX_FOG; i++) {
            fogAngle[i] += fogSpeed[i] * dt;
            float ang = fogAngle[i];
            float rad = fogRadius[i] + 0.25f * (float) Math.sin(clockS * 0.35f + fogPhase[i]);
            float cx = (float) Math.sin(ang) * rad;
            float cz = (float) Math.cos(ang) * rad;
            float cy = fogY[i] + 0.14f * (float) Math.sin(clockS * 0.45f + fogPhase[i]);
            float hw = fogHalfW[i];
            float hh = fogHalfH[i];

            float sxOff = rightX * hw;
            float szOff = rightZ * hw;
            float y0 = Math.max(0.06f, cy - hh);
            float y1 = cy + hh;

            o = writeQuad(fogVerts, o,
                    cx - sxOff, y0, cz - szOff, 0f, 0f,
                    cx + sxOff, y0, cz + szOff, 1f, 0f,
                    cx + sxOff, y1, cz + szOff, 1f, 1f,
                    cx - sxOff, y1, cz - szOff, 0f, 1f);
        }
        int totalFloats = collapseRemainingQuads(fogVerts, MAX_FOG, MAX_FOG);

        computeParticleColor(WeatherState.Kind.FOG, night, 0f, rgbaBuf);
        float alpha = clamp01(rgbaBuf[3] * stagePresence);
        if (engine != null) {
            fogInScene = setInScene(fogEntity, alpha > 0.002f, fogInScene);
            if (fogInScene) {
                uploadBuffer(fogVb, fogBytes, fogFloats, fogVerts, fogSlot, totalFloats);
                fogSlot = (fogSlot + 1) % BUFFER_SLOTS;
                fogMat.setParameter("baseColorFactor", rgbaBuf[0], rgbaBuf[1], rgbaBuf[2], alpha);
            }
        }
    }

    /** Soft distant sheet-lightning glow behind the car during storms; hidden between flashes. */
    private void stepStormVeil(float camYaw, float night) {
        float alpha = clamp01(lightningFlash * lerp(0.18f, 0.28f, night) * stagePresence);
        if (alpha <= 0.004f) {
            fogInScene = setInScene(fogEntity, false, fogInScene);
            return;
        }
        float backAngle = camYaw + (float) Math.PI;
        float rightX = (float) Math.cos(camYaw);
        float rightZ = (float) -Math.sin(camYaw);
        int count = 4;
        int o = 0;
        for (int i = 0; i < count; i++) {
            float spread = (i - 1.5f) * 0.42f;
            float ang = backAngle + spread;
            float dist = 7.2f + (i % 2) * 1.4f;
            float cx = (float) Math.sin(ang) * dist;
            float cz = (float) Math.cos(ang) * dist;
            float cy = 2.6f + (i % 2) * 0.85f;
            float hw = 3.8f;
            float hh = 1.65f;
            o = writeQuad(fogVerts, o,
                    cx - rightX * hw, cy - hh, cz - rightZ * hw, 0f, 0f,
                    cx + rightX * hw, cy - hh, cz + rightZ * hw, 1f, 0f,
                    cx + rightX * hw, cy + hh, cz + rightZ * hw, 1f, 1f,
                    cx - rightX * hw, cy + hh, cz - rightZ * hw, 0f, 1f);
        }
        int totalFloats = collapseRemainingQuads(fogVerts, count, MAX_FOG);
        if (engine != null) {
            fogInScene = setInScene(fogEntity, true, fogInScene);
            uploadBuffer(fogVb, fogBytes, fogFloats, fogVerts, fogSlot, totalFloats);
            fogSlot = (fogSlot + 1) % BUFFER_SLOTS;
            fogMat.setParameter("baseColorFactor", 0.86f, 0.92f, 1.00f, alpha);
        }
    }

    /** Returns roof/hood height when {@code (x, z)} is above the 206 CC hull, else {@code 0f}. */
    private static float carSurfaceFloorY(float x, float z) {
        if (Math.abs(z) >= MusicVisualizerLayer.CAR_HALF_LEN_Z || Math.abs(x) >= 0.94f) return 0f;
        float profY = MusicVisualizerLayer.carProfileY(z);
        if (profY <= 0.05f) return 0f;
        float hw = MusicVisualizerLayer.carHalfWidthX(z, profY * 0.55f);
        return Math.abs(x) <= hw ? profY : 0f;
    }

    private void hideAll() {
        precipInScene = setInScene(precipEntity, false, precipInScene);
        splashInScene = setInScene(splashEntity, false, splashInScene);
        fogInScene = setInScene(fogEntity, false, fogInScene);
    }

    private boolean setInScene(int entity, boolean wanted, boolean current) {
        if (engine == null || scene == null || entity == 0 || wanted == current) {
            return engine == null ? wanted : current;
        }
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

    private void uploadBuffer(VertexBuffer vb, ByteBuffer[] bytes, FloatBuffer[] floats,
                              float[] src, int slot, int floatCount) {
        if (floatCount <= 0) return;
        FloatBuffer fb = floats[slot];
        fb.position(0);
        fb.put(src, 0, floatCount);
        ByteBuffer bb = bytes[slot];
        bb.position(0);
        vb.setBufferAt(engine, 0, bb);
    }

    private MaterialInstance createMaskInstance(Material fxUnlit, Texture tex, String name) {
        MaterialInstance mi = fxUnlit.createInstance(name);
        mi.setParameter("baseColorFactor", 0f, 0f, 0f, 0f);
        // hasTex = 2: direct un-graded color cut out by texture alpha (fast & accurate in Day/Night).
        mi.setParameter("hasTex", 2);
        mi.setParameter("dotBounds", 0f, 0f, 0f, 0f);
        mi.setParameter("baseColorMap", tex, linearClamp);
        return mi;
    }

    private static VertexBuffer createDynamicPosUvVb(Engine engine, int vertexCount) {
        return new VertexBuffer.Builder()
                .vertexCount(vertexCount)
                .bufferCount(1)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 20)
                .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 20)
                .build(engine);
    }

    private static IndexBuffer createDoubleSidedQuadIb(Engine engine, int quads) {
        short[] idx = new short[quads * INDICES_PER_QUAD];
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

    /** 4-column opacity-stepped rain streak alpha mask (64x64 RGBA8). */
    private static Texture buildRainStripTexture(Engine engine) {
        final int cellW = 16, h = 64, w = cellW * STRIP_LEVELS;
        final float[] levelAlpha = {0.28f, 0.56f, 0.82f, 1.00f};
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            float v = 1f - (y + 0.5f) / h; // 0 = droplet head (bottom), 1 = tapered tail (top)
            float head = smoothstep(0.00f, 0.14f, v);
            float tail = (float) Math.pow(Math.max(0f, 1f - v), 0.75);
            float vert = head * tail;
            for (int col = 0; col < STRIP_LEVELS; col++) {
                float colMul = levelAlpha[col];
                for (int cx = 0; cx < cellW; cx++) {
                    float u = (cx + 0.5f) / cellW;
                    float dx = Math.abs(u - 0.5f) * 2f;
                    float horiz = 1f - smoothstep(0.18f, 0.90f, dx);
                    float a = clamp01(vert * horiz * colMul);
                    px[y * w + col * cellW + cx] = packArgb(Math.round(a * 255f), 255, 255, 255);
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
    }

    /** 4-column opacity-stepped soft snowflake alpha mask (128x32 RGBA8). */
    private static Texture buildSnowStripTexture(Engine engine) {
        final int cell = 32, w = cell * STRIP_LEVELS, h = cell;
        final float[] levelAlpha = {0.26f, 0.54f, 0.80f, 1.00f};
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            float dy = ((y + 0.5f) / h) * 2f - 1f;
            for (int col = 0; col < STRIP_LEVELS; col++) {
                float colMul = levelAlpha[col];
                for (int cx = 0; cx < cell; cx++) {
                    float dx = ((cx + 0.5f) / cell) * 2f - 1f;
                    float r = (float) Math.hypot(dx, dy);
                    float angle = (float) Math.atan2(dy, dx);
                    float star = 0.88f + 0.12f * (float) Math.cos(6.0 * angle);
                    float core = 1f - smoothstep(0.15f, 0.86f * star, r);
                    float glow = (1f - smoothstep(0.0f, 0.94f, r)) * 0.45f;
                    float a = clamp01(Math.max(core, glow) * colMul);
                    px[y * w + col * cell + cx] = packArgb(Math.round(a * 255f), 255, 255, 255);
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
    }

    /** 4x2 (8-frame) ground splash ripple sprite sheet with smooth expansion & alpha fade-out. */
    private static Texture buildSplashSheetTexture(Engine engine) {
        final int cell = 64, w = cell * SPLASH_COLS, h = cell * SPLASH_ROWS;
        final float[] frameAlpha = {0.52f, 0.92f, 1.00f, 0.82f, 0.60f, 0.38f, 0.20f, 0.06f};
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        for (int row = 0; row < SPLASH_ROWS; row++) {
            for (int col = 0; col < SPLASH_COLS; col++) {
                int f = row * SPLASH_COLS + col;
                float fAlpha = frameAlpha[f];
                float ringPeak = lerp(0.42f, 0.84f, f / 7f);
                float ringWidth = lerp(0.14f, 0.075f, f / 7f);
                for (int cy = 0; cy < cell; cy++) {
                    float dy = ((cy + 0.5f) / cell) * 2f - 1f;
                    int pyIdx = (row * cell + cy) * w + col * cell;
                    for (int cx = 0; cx < cell; cx++) {
                        float dx = ((cx + 0.5f) / cell) * 2f - 1f;
                        float r = (float) Math.hypot(dx, dy);
                        float d = (r - ringPeak) / ringWidth;
                        float ring = (float) Math.exp(-d * d);
                        float edge = 1f - smoothstep(0.88f, 0.98f, r);
                        float a = clamp01(ring * edge * fAlpha);
                        px[pyIdx + cx] = packArgb(Math.round(a * 255f), 255, 255, 255);
                    }
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
    }

    /** Ultra-soft horizontal mist ribbon alpha mask (128x64 RGBA8). */
    private static Texture buildFogTexture(Engine engine) {
        final int w = 128, h = 64;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            float v = 1f - (y + 0.5f) / h; // 0 = bottom, 1 = top
            float dy = (v - 0.44f) / 0.46f;
            float vMask = (float) Math.exp(-dy * dy * 1.45) * smoothstep(0.02f, 0.22f, v) * (1f - smoothstep(0.74f, 0.98f, v));
            for (int x = 0; x < w; x++) {
                float u = (x + 0.5f) / w;
                float dx = (u - 0.5f) * 2f;
                float hMask = (float) Math.exp(-dx * dx * 2.1) * (1f - smoothstep(0.70f, 0.98f, Math.abs(dx)));
                // Soft billowing density undulation so mist looks organic rather than a flat rectangle.
                float billow = 0.84f + 0.16f * (float) Math.cos(dx * 3.14159f * 1.5f) * (float) Math.cos((v - 0.5f) * 3.14159f);
                float a = clamp01(vMask * hMask * billow);
                px[y * w + x] = packArgb(Math.round(a * 255f), 255, 255, 255);
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return uploadMaskTexture(engine, bmp);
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

    private float nextRand01() {
        int x = rngState;
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        rngState = x;
        return (x & 0x7FFFFFFF) / (float) 0x7FFFFFFF;
    }

    private float randRange(float min, float max) {
        return min + (max - min) * nextRand01();
    }

    private static int packArgb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp01(float v) {
        return v <= 0f ? 0f : Math.min(v, 1f);
    }
}
