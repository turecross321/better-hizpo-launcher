package dev.hizpo.launcher;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.opengl.Matrix;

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
import com.google.android.filament.TransformManager;
import com.google.android.filament.VertexBuffer;
import com.google.android.filament.android.TextureHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * Puts the real road map and the glowing arrow wall into {@link CarStageView}'s Filament scene. All of it is
 * driven from the render thread, and nothing here allocates per frame: the meshes arrive finished from the map
 * thread ({@link MapMesh}), a frame only moves them to the car (one transform each) and slides the chevrons
 * (one float in the wall's material).
 *
 * <p>Layers to come (search results, closed roads, warnings) follow the same pattern: a {@link MapMesh} built
 * off-thread, a {@code Layer} here with its own material and priority.
 */
final class MapStageLayer {
    static final float WALL_HEIGHT_M = 2.6f;
    static final float BLOCKER_HEIGHT_M = 2.7f;
    static final float CHEVRON_PERIOD_M = 4.2f; // passed via nfs_wall.mat `period`
    static final float GUARD_CHEVRON_PERIOD_M = 2.8f;
    private static final float WALL_ANCHOR_KEEP_S = 1.5f;
    private static final float WALL_SAME_DIST_M = 14.0f;
    private static final float WALL_SAME_DIR_DEG = 35.0f;
    private static final float CHEVRON_SPEED = 0.55f; // periods per second: about 7 km/h of arrows, calm
    private static final float BUILDING_ALPHA = 0.90f;
    private static final float BUILDING_FADE_NEAR_M = 10f;
    private static final float SPAWN_DURATION_S = 0.32f;
    private static final float HIDE_DURATION_S = 0.24f;
    private static final float HIDE_GRACE_S = 0.30f;

    // Display-space sRGB colors for the road-surface navigation route highlight (Day, Night, Icy Day, Icy Night)
    private static final float[] ROUTE_FILL_DAY = {0.180f, 0.545f, 1.000f, 0.86f};
    private static final float[] ROUTE_EDGE_DAY = {0.043f, 0.388f, 0.839f, 0.94f};
    private static final float[] ROUTE_FILL_NIGHT = {0.106f, 0.337f, 0.659f, 0.84f};
    private static final float[] ROUTE_EDGE_NIGHT = {0.220f, 0.573f, 1.000f, 0.92f};
    private static final float[] ROUTE_FILL_ICY_DAY = {0.102f, 0.459f, 0.941f, 0.88f};
    private static final float[] ROUTE_EDGE_ICY_DAY = {0.031f, 0.310f, 0.722f, 0.95f};
    private static final float[] ROUTE_FILL_ICY_NIGHT = {0.082f, 0.278f, 0.627f, 0.86f};
    private static final float[] ROUTE_EDGE_ICY_NIGHT = {0.298f, 0.639f, 1.000f, 0.94f};

    // water, outline, major outline, minor, mid, major, building roof, wall in light, wall in shade, country border, construction road
    private static final int[] PALETTE_DAY = {
            0xFFB6D6EC, 0xFFC5CBD6, 0xFFD3A24A, 0xFFFFFFFF, 0xFFFDFDFE, 0xFFFFE08F, 0xFFB9C0CC, 0xFFA7AEBB, 0xFF8E96A6, 0xFFD93870, 0xFFE87A14
    };
    private static final int[] PALETTE_NIGHT = {
            0xFF0F2030, 0xFF1D232D, 0xFF4B3C1C, 0xFF343C49, 0xFF3B4453, 0xFF675230, 0xFF2B3342, 0xFF252C3A, 0xFF1A202B, 0xFFFF5C93, 0xFFFF9826
    };

    // The same palettes on an icy road: water, buildings and walls as they are, the roads in frosty glacier blue with cool slate casings
    private static final int[] PALETTE_ICY_DAY = {
            0xFFB6D6EC, 0xFF8AA8C4, 0xFF6E93B8, 0xFFE6F3FC, 0xFFDCEEFB, 0xFFC3E1F7, 0xFFB9C0CC, 0xFFA7AEBB, 0xFF8E96A6, 0xFFD93870, 0xFFE87A14
    };
    private static final int[] PALETTE_ICY_NIGHT = {
            0xFF0F2030, 0xFF1B2A3B, 0xFF2F5A7C, 0xFF3A5672, 0xFF43627F, 0xFF5A86A8, 0xFF2B3342, 0xFF252C3A, 0xFF1A202B, 0xFFFF5C93, 0xFFFF9826
    };

    /** Below this outside temperature (°C) the roads start to turn icy; at 0 °C and below they are fully frosty. */
    static final float ICY_START_C = 4f;

    /** 0 when the temperature is unknown or {@code ICY_START_C} and above, rising linearly to 1 at 0 °C and below. */
    static float icyFactor(float tempC) {
        if (Float.isNaN(tempC) || tempC >= ICY_START_C) return 0f;
        if (tempC <= 0f) return 1f;
        return (ICY_START_C - tempC) / ICY_START_C;
    }

    /**
     * The outside temperature in °C from a status frame as hex (2E 01 len, 13 data bytes, checksum; data byte 9 is the
     * temperature, signed like {@link HomeState} reads it), {@code NaN} when it is not one.
     */
    static float outsideTempFromFrame(String hex) {
        if (hex == null || hex.length() < 34 || !hex.regionMatches(true, 0, "2E01", 0, 4)) return Float.NaN;
        try {
            int b = Integer.parseInt(hex.substring(24, 26), 16);
            return b > 127 ? b - 256 : b;
        } catch (NumberFormatException e) {
            return Float.NaN;
        }
    }

    private static final class Retired {
        final VertexBuffer vb;
        final IndexBuffer ib;
        int framesLeft;

        Retired(VertexBuffer vb, IndexBuffer ib, int framesLeft) {
            this.vb = vb;
            this.ib = ib;
            this.framesLeft = framesLeft;
        }
    }

    private static final class Slot {
        int entity;
        VertexBuffer vb;
        IndexBuffer ib;
        double originXm, originYm, cosLat;
        double worldStartXm, worldStartYm, worldMidXm, worldMidYm, worldEndXm, worldEndYm;
        boolean has, fresh, inScene;
        float lengthM;
        int indexCount;
        float[] routeXy, routeCumS;
        float routeEndFadeM;
    }

    static final class WallAnchor {
        double startXm, startYm, midXm, midYm, endXm, endYm, cosLat;
        boolean valid;

        void setFrom(Slot s) {
            startXm = s.worldStartXm;
            startYm = s.worldStartYm;
            midXm = s.worldMidXm;
            midYm = s.worldMidYm;
            endXm = s.worldEndXm;
            endYm = s.worldEndYm;
            cosLat = s.cosLat;
            valid = s.has;
        }
    }

    /** One mesh in the scene: double-buffered active/staging slots so swaps into Filament are atomic and off-scene. */
    private final class Layer {
        final int priority;
        final boolean hasAge;
        final boolean hasWallLength;
        final boolean keepLastOnEmpty;
        final int staggerFrames;
        final MaterialInstance material;
        Slot active = new Slot();
        Slot staging = new Slot();
        boolean stagingPending;
        boolean pendingClear;
        int stagingDelayFrames;
        float ageS = 100f; // seconds since the mesh was swapped in (map_roads.mat grows the new parts in)
        float lastAge = 100f;

        Layer(MaterialInstance material, int priority, boolean hasAge, boolean hasWallLength,
              boolean keepLastOnEmpty, int staggerFrames) {
            this.material = material;
            this.priority = priority;
            this.hasAge = hasAge;
            this.hasWallLength = hasWallLength;
            this.keepLastOnEmpty = keepLastOnEmpty;
            this.staggerFrames = staggerFrames;
        }

        void set(MapMesh mesh) {
            if (mesh == null || mesh.indexCount == 0) {
                if (keepLastOnEmpty && active.has) return;
                pendingClear = false;
                stagingPending = false;
                staging.has = false;
                active.has = false;
                show(false);
                return;
            }
            pendingClear = false;
            VertexBuffer nvb = new VertexBuffer.Builder().vertexCount(mesh.vertexCount).bufferCount(1)
                    .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, MapMesh.STRIDE)
                    .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, MapMesh.STRIDE)
                    .build(engine);
            IndexBuffer nib = new IndexBuffer.Builder().indexCount(mesh.indexCount)
                    .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine);
            mesh.vertices.rewind();
            mesh.indices.rewind();
            nvb.setBufferAt(engine, 0, mesh.vertices);
            nib.setBuffer(engine, mesh.indices);
            if (staging.entity == 0) {
                staging.entity = EntityManager.get().create();
                new RenderableManager.Builder(1)
                        .boundingBox(new Box(0f, 0f, 0f, 1000f, 100f, 1000f))
                        .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, nvb, nib, 0, mesh.indexCount)
                        .material(0, material)
                        .priority(priority)
                        .culling(false).castShadows(false).receiveShadows(false)
                        .build(engine, staging.entity);
            } else {
                RenderableManager rm = engine.getRenderableManager();
                int inst = rm.getInstance(staging.entity);
                rm.setGeometryAt(inst, 0, RenderableManager.PrimitiveType.TRIANGLES, nvb, nib, 0, mesh.indexCount);
                rm.setMaterialInstanceAt(inst, 0, material);
                retire(staging.vb, staging.ib);
            }
            staging.vb = nvb;
            staging.ib = nib;
            staging.originXm = mesh.originXm;
            staging.originYm = mesh.originYm;
            staging.cosLat = mesh.cosLat;
            staging.worldStartXm = mesh.worldStartXm;
            staging.worldStartYm = mesh.worldStartYm;
            staging.worldMidXm = mesh.worldMidXm;
            staging.worldMidYm = mesh.worldMidYm;
            staging.worldEndXm = mesh.worldEndXm;
            staging.worldEndYm = mesh.worldEndYm;
            staging.fresh = mesh.fresh;
            staging.lengthM = mesh.lengthM;
            staging.indexCount = mesh.indexCount;
            staging.routeXy = mesh.routeXy;
            staging.routeCumS = mesh.routeCumS;
            staging.routeEndFadeM = mesh.routeEndFadeM;
            staging.has = true;
            stagingPending = true;
            stagingDelayFrames = active.has ? staggerFrames : 0;
        }

        void tickStaging() {
            if (stagingPending && stagingDelayFrames > 0) stagingDelayFrames--;
        }

        boolean commitIfReady() {
            if (!stagingPending || stagingDelayFrames > 0) return false;
            Slot tmp = active;
            active = staging;
            staging = tmp;
            stagingPending = false;
            if (staging.inScene) {
                scene.removeEntity(staging.entity);
                staging.inScene = false;
            }
            // only a mesh with arriving roads grows; a plain rebuild is simply shown. Each vertex carries its own true age (v), so
            // buildings that were already there stay at full height across a swap and only the new tile's buildings rise. Buildings a
            // rebuild adds at the radius edge are past the shader's fade-out (MapMesh.BUILDING_RADIUS_M), so showing them at once is invisible.
            if (hasAge) {
                ageS = DriveOptions.get(DriveOptions.ANIMATE) && active.fresh ? 0f : 100f;
                if (ageS != lastAge) {
                    lastAge = ageS;
                    material.setParameter("age", ageS);
                }
            }
            if (hasWallLength) {
                material.setParameter("wallLength", active.lengthM);
            }
            return true;
        }

        void stepAge(float elapsedMs) {
            if (!hasAge || ageS >= 2.5f) return;
            if (!DriveOptions.get(DriveOptions.ANIMATE)) {
                ageS = 100f;
            } else {
                ageS += elapsedMs / 1000f;
                if (ageS >= 2.5f) ageS = 100f;
            }
            if (ageS != lastAge) {
                lastAge = ageS;
                material.setParameter("age", ageS);
            }
        }

        void show(boolean on) {
            if (active.entity == 0 || on == active.inScene) return;
            if (on) scene.addEntity(active.entity);
            else scene.removeEntity(active.entity);
            active.inScene = on;
        }

        private void destroySlot(Slot s) {
            if (s.entity != 0) {
                if (s.inScene) scene.removeEntity(s.entity);
                engine.destroyEntity(s.entity);
                EntityManager.get().destroy(s.entity);
                s.entity = 0;
                s.inScene = false;
            }
            if (s.vb != null) {
                engine.destroyVertexBuffer(s.vb);
                s.vb = null;
            }
            if (s.ib != null) {
                engine.destroyIndexBuffer(s.ib);
                s.ib = null;
            }
            s.has = false;
        }

        void requestClear() {
            stagingPending = false;
            staging.has = false;
            if (active.has) {
                pendingClear = true;
            } else {
                pendingClear = false;
                show(false);
            }
        }

        void finishPendingClear() {
            if (!pendingClear) return;
            pendingClear = false;
            stagingPending = false;
            staging.has = false;
            active.has = false;
            show(false);
        }

        void destroy() {
            stagingPending = false;
            pendingClear = false;
            destroySlot(active);
            destroySlot(staging);
        }
    }

    private final Engine engine;
    private final Scene scene;
    private final Material roadsMaterial, buildingsMaterial, wallMaterial, routeMaterial;
    private final Layer roads, route, wall, blockers, buildings;
    private final Texture paletteTex, chevronTex;
    private final Bitmap paletteBmp;
    private boolean buildingsOn = true;
    private final float[] m = new float[16];
    private final float[] routeFillBuf = new float[4], routeEdgeBuf = new float[4];
    private final List<Retired> retired = new ArrayList<>(4);
    private float lastNight = -1f, lastIcy = -1f;
    private float lastBgNight = -1f;
    private float lastRoadsAlpha = -1f, lastBuildingsAlpha = -1f;
    private float lastRouteNight = -1f, lastRouteIcy = -1f;
    private float lastCarAlong = Float.NaN;
    private float chevronPhase;
    private float wallVis, blockerVis, routeVis; // 0..1 visibility ramp (+dt/0.32s in, -dt/0.24s out)
    private float wallHideDelay, blockerHideDelay, routeHideDelay;
    private boolean wallWantVisible, blockerWantVisible, routeWantVisible;
    private final WallAnchor prevWallAnchor = new WallAnchor();
    private float prevWallLostS;

    MapStageLayer(Engine engine, Scene scene, Material roadsMaterial, Material buildingsMaterial, Material wallMaterial) {
        this(engine, scene, roadsMaterial, buildingsMaterial, wallMaterial, null);
    }

    MapStageLayer(Engine engine, Scene scene, Material roadsMaterial, Material buildingsMaterial, Material wallMaterial, Material routeMaterial) {
        this.engine = engine;
        this.scene = scene;
        this.roadsMaterial = roadsMaterial;
        this.buildingsMaterial = buildingsMaterial;
        this.wallMaterial = wallMaterial;
        this.routeMaterial = routeMaterial;

        paletteBmp = Bitmap.createBitmap(16, 1, Bitmap.Config.ARGB_8888);
        paletteTex = new Texture.Builder().width(16).height(1).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.RGBA8).build(engine);
        uploadPalette(0f, 0f);
        MaterialInstance roadsMi = roadsMaterial.createInstance();
        roadsMi.setParameter("alpha", 1f);
        roadsMi.setParameter("age", 100f);
        roadsMi.setParameter("bg", 0xf2 / 255f, 0xf2 / 255f, 0xf7 / 255f);
        roadsMi.setParameter("palette", paletteTex, new TextureSampler(
                TextureSampler.MinFilter.NEAREST, TextureSampler.MagFilter.NEAREST, TextureSampler.WrapMode.CLAMP_TO_EDGE));
        roads = new Layer(roadsMi, 1, true, false, true, 1);
        // the low buildings: same palette, raised from the ground, drawn after the opaque roads (depth-tested against them)
        // and before skids, shadows, and guidance walls
        MaterialInstance bMi = buildingsMaterial.createInstance();
        bMi.setParameter("alpha", BUILDING_ALPHA);
        bMi.setParameter("age", 100f);
        bMi.setParameter("grow", 1f);
        bMi.setParameter("fadeNear", BUILDING_FADE_NEAR_M);
        bMi.setParameter("palette", paletteTex, new TextureSampler(
                TextureSampler.MinFilter.NEAREST, TextureSampler.MagFilter.NEAREST, TextureSampler.WrapMode.CLAMP_TO_EDGE));
        buildings = new Layer(bMi, 2, true, false, false, 2);

        Bitmap bmp = chevronBitmap();
        int levels = 1 + (int) (Math.log(Math.max(bmp.getWidth(), bmp.getHeight())) / Math.log(2));
        chevronTex = new Texture.Builder().width(bmp.getWidth()).height(bmp.getHeight()).levels(levels)
                .usage(Texture.Usage.DEFAULT | Texture.Usage.GEN_MIPMAPPABLE)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.RGBA8).build(engine);
        TextureHelper.setBitmap(engine, chevronTex, 0, bmp);
        chevronTex.generateMipmaps(engine);
        bmp.recycle();
        TextureSampler wallSampler = new TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
                TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.REPEAT,
                TextureSampler.WrapMode.CLAMP_TO_EDGE,
                TextureSampler.WrapMode.CLAMP_TO_EDGE);
        wallSampler.setAnisotropy(4.0f);

        MaterialInstance wallMi = wallMaterial.createInstance();
        wallMi.setParameter("scroll", 0f);
        wallMi.setParameter("alpha", 0f);
        wallMi.setParameter("wallLength", 100f);
        wallMi.setParameter("endFade", MapMesh.WALL_END_FADE_M);
        wallMi.setParameter("period", CHEVRON_PERIOD_M);
        wallMi.setParameter("chevrons", chevronTex, wallSampler);
        wall = new Layer(wallMi, 7, false, true, false, 1);

        // Side-road guards use the same animated blue chevrons as the route wall, drawn below the main wall priority.
        MaterialInstance blockMi = wallMaterial.createInstance();
        blockMi.setParameter("scroll", 0f);
        blockMi.setParameter("alpha", 0f);
        blockMi.setParameter("wallLength", 8f);
        blockMi.setParameter("endFade", MapMesh.GUARD_END_FADE_M);
        blockMi.setParameter("period", GUARD_CHEVRON_PERIOD_M);
        blockMi.setParameter("chevrons", chevronTex, wallSampler);
        blockers = new Layer(blockMi, 6, false, true, false, 1);

        if (routeMaterial != null) {
            MaterialInstance routeMi = routeMaterial.createInstance();
            routeMi.setParameter("alpha", 0f);
            routeMi.setParameter("carAlong", 0f);
            routeMi.setParameter("routeLength", 100f);
            routeMi.setParameter("endFade", 14f);
            routeMi.setParameter("fillColor", ROUTE_FILL_DAY[0], ROUTE_FILL_DAY[1], ROUTE_FILL_DAY[2], ROUTE_FILL_DAY[3]);
            routeMi.setParameter("edgeColor", ROUTE_EDGE_DAY[0], ROUTE_EDGE_DAY[1], ROUTE_EDGE_DAY[2], ROUTE_EDGE_DAY[3]);
            route = new Layer(routeMi, 1, false, false, false, 1);
        } else {
            route = null;
        }
    }

    /** Debug/perf switch: the low buildings on or off. */
    void setBuildingsOn(boolean on) {
        buildingsOn = on;
        if (!on) buildings.set(null);
    }

    void setBuildings(MapMesh mesh) {
        buildings.set(mesh);
    }

    /** The roads or the buildings are still growing in, or waiting a staggered frame to swap in: keep drawing frames. */
    boolean animating() {
        return roads.active.has && roads.ageS < 2.2f
                || buildings.active.has && buildings.ageS < 2.2f
                || roads.stagingPending
                || buildings.stagingPending
                || (route != null && ((routeWantVisible && routeVis < 0.999f)
                        || (!routeWantVisible && routeVis > 0.001f)
                        || route.stagingPending));
    }

    boolean hasRoads() {
        return roads.active.has || (roads.stagingPending && roads.stagingDelayFrames <= 0);
    }

    boolean wallActive() {
        return wall.active.has || wall.stagingPending || wallVis > 0.001f
                || blockers.active.has || blockers.stagingPending || blockerVis > 0.001f;
    }

    /** True if any layer is currently visible in the scene, fading, or has a pending staging swap to commit/hide. */
    boolean needsStepWhenHidden() {
        return roads.active.inScene || buildings.active.inScene
                || wall.active.inScene || blockers.active.inScene
                || (route != null && route.active.inScene)
                || wallVis > 0f || blockerVis > 0f || routeVis > 0f
                || roads.stagingPending || buildings.stagingPending
                || wall.stagingPending || blockers.stagingPending
                || (route != null && route.stagingPending);
    }

    /** New road mesh from the map thread. */
    void setRoads(MapMesh mesh) {
        roads.set(mesh);
    }

    /** New arrow wall and guards (null for none). When currently visible, empty meshes fade and sink out instead of popping. */
    void setWall(MapMesh mesh, MapMesh blockerMesh) {
        setWall(mesh);
        setBlockers(blockerMesh);
    }

    /** New arrow wall (null for none), independent of side-road guards. */
    void setWall(MapMesh mesh) {
        if (mesh == null || mesh.indexCount == 0) {
            wallWantVisible = false;
            if (wallVis > 0.02f && wall.active.has) {
                wall.requestClear();
            } else {
                wall.set(null);
                wallVis = 0f;
            }
        } else {
            wallWantVisible = true;
            wall.set(mesh);
        }
    }

    /** New road-surface navigation route highlight (null for none). */
    void setRoute(MapMesh mesh) {
        if (route == null) return;
        if (mesh == null || mesh.indexCount == 0) {
            routeWantVisible = false;
            if (routeVis > 0.02f && route.active.has) {
                route.requestClear();
            } else {
                route.set(null);
                routeVis = 0f;
            }
        } else {
            routeWantVisible = true;
            route.set(mesh);
        }
    }

    /** New side-road guards (null for none), independent of the main arrow wall. */
    void setBlockers(MapMesh blockerMesh) {
        if (blockerMesh == null || blockerMesh.indexCount == 0) {
            blockerWantVisible = false;
            if (blockerVis > 0.02f && blockers.active.has) {
                blockers.requestClear();
            } else {
                blockers.set(null);
                blockerVis = 0f;
            }
        } else {
            blockerWantVisible = true;
            blockers.set(blockerMesh);
        }
    }

    /** Called by CarStageView right after renderer.endFrame() when a frame actually rendered. */
    void onFrameRendered() {
        // buffers the swapped-out meshes had are freed a few rendered frames later, when the GPU is done with them
        for (int i = retired.size() - 1; i >= 0; i--) {
            Retired r = retired.get(i);
            if (--r.framesLeft <= 0) {
                engine.destroyVertexBuffer(r.vb);
                engine.destroyIndexBuffer(r.ib);
                retired.remove(i);
            }
        }
        roads.tickStaging();
        buildings.tickStaging();
        if (route != null) route.tickStaging();
        wall.tickStaging();
        blockers.tickStaging();
    }

    /**
     * Frame update. {@code carXm/carYm} are the car's web-mercator metres, {@code headingDeg} clockwise from north,
     * {@code alpha} the fade of the whole map (0 hides it), {@code night} 0..1.
     */
    void step(float elapsedMs, double carXm, double carYm, float headingDeg, float alpha, float night, boolean wallAllowed, boolean blockersAllowed, float wallLift) {
        step(elapsedMs, carXm, carYm, headingDeg, alpha, night, 0f, wallAllowed, blockersAllowed, wallLift, false);
    }

    /** As above, with {@code icy} 0..1 the frost on the roads (see {@link #icyFactor}). */
    void step(float elapsedMs, double carXm, double carYm, float headingDeg, float alpha, float night, float icy, boolean wallAllowed, boolean blockersAllowed, float wallLift) {
        step(elapsedMs, carXm, carYm, headingDeg, alpha, night, icy, wallAllowed, blockersAllowed, wallLift, false);
    }

    /** As above, also controlling {@code routeAllowed} for the road-surface route highlight. */
    void step(float elapsedMs, double carXm, double carYm, float headingDeg, float alpha, float night, float icy,
              boolean wallAllowed, boolean blockersAllowed, float wallLift, boolean routeAllowed) {
        float dt = Math.max(0f, elapsedMs) / 1000f;
        roads.commitIfReady();
        buildings.commitIfReady();
        boolean routeCommitted = route != null && route.commitIfReady();
        if (routeCommitted && route.active.has) {
            route.material.setParameter("routeLength", route.active.lengthM);
            route.material.setParameter("endFade", route.active.routeEndFadeM);
            lastCarAlong = Float.NaN;
        }
        boolean wallCommitted = wall.commitIfReady();
        blockers.commitIfReady();

        if (wallCommitted && wall.active.has) {
            if (wallVis <= 0.02f || !prevWallAnchor.valid || !samePhysicalWall(prevWallAnchor, wall.active)) {
                wallVis = 0f;
            }
            prevWallAnchor.setFrom(wall.active);
            prevWallLostS = 0f;
        }

        float nightClamped = Math.max(0f, Math.min(1f, night));
        boolean showRoads = roads.active.has && alpha > 0.01f && !Float.isNaN(headingDeg);
        if (showRoads) {
            uploadPalette(nightClamped, Math.max(0f, Math.min(1f, icy)));
            if (lastBgNight < 0f || Math.abs(nightClamped - lastBgNight) >= 0.002f) {
                lastBgNight = nightClamped;
                roads.material.setParameter("bg",
                        (0xf2 + (0x0a - 0xf2) * nightClamped) / 255f,
                        (0xf2 + (0x0b - 0xf2) * nightClamped) / 255f,
                        (0xf7 + (0x0e - 0xf7) * nightClamped) / 255f);
            }
            if (alpha != lastRoadsAlpha) {
                lastRoadsAlpha = alpha;
                roads.material.setParameter("alpha", alpha);
            }
            roads.stepAge(elapsedMs);
            place(roads, carXm, carYm, headingDeg);
        }
        roads.show(showRoads);
        boolean showBuildings = showRoads && buildingsOn && buildings.active.has;
        if (showBuildings) {
            float bAlpha = alpha * BUILDING_ALPHA;
            if (bAlpha != lastBuildingsAlpha) {
                lastBuildingsAlpha = bAlpha;
                buildings.material.setParameter("alpha", bAlpha);
            }
            buildings.stepAge(elapsedMs);
            place(buildings, carXm, carYm, headingDeg);
        }
        buildings.show(showBuildings);

        if (!showRoads) {
            wallVis = 0f;
            blockerVis = 0f;
            routeVis = 0f;
            wallHideDelay = 0f;
            blockerHideDelay = 0f;
            routeHideDelay = 0f;
            lastCarAlong = Float.NaN;
            wall.show(false);
            blockers.show(false);
            if (route != null) {
                route.show(false);
                route.finishPendingClear();
            }
            wall.finishPendingClear();
            blockers.finishPendingClear();
            expireWallAnchor(dt);
            return;
        }

        // Wait HIDE_GRACE_S (220 ms) before sinking/fading out so 1-12 frame rebuild/gate blips never cause a visible dip.
        boolean wantWall = wall.active.has && !wall.pendingClear && wallWantVisible && wallAllowed;
        if (wantWall) {
            wallHideDelay = 0f;
            wallVis = Math.min(1f, wallVis + dt / SPAWN_DURATION_S);
        } else if (wallVis > 0f) {
            wallHideDelay += dt;
            if (wallHideDelay >= HIDE_GRACE_S) {
                wallVis = Math.max(0f, wallVis - dt / HIDE_DURATION_S);
            }
        }
        boolean showWall = wall.active.entity != 0 && wallVis > 0.001f;
        if (showWall) {
            float wt = 1f - wallVis;
            float wallEase = 1f - wt * wt * wt;
            chevronPhase = (chevronPhase + dt * CHEVRON_SPEED) % 1f;
            wall.material.setParameter("scroll", chevronPhase);
            wall.material.setParameter("alpha", wallEase * alpha * (0.88f + 0.12f * (float) Math.sin(chevronPhase * 2 * Math.PI)));
            place(wall, carXm, carYm, headingDeg, 1f + 2.2f * wallLift, wallEase);
            wall.show(true);
            if (wall.active.has && wallVis > 0.02f) {
                prevWallAnchor.setFrom(wall.active);
                prevWallLostS = 0f;
            } else {
                expireWallAnchor(dt);
            }
        } else {
            wallVis = 0f;
            wallHideDelay = 0f;
            wall.show(false);
            wall.finishPendingClear();
            expireWallAnchor(dt);
        }

        boolean wantBlockers = blockers.active.has && !blockers.pendingClear && blockerWantVisible && blockersAllowed;
        if (wantBlockers) {
            blockerHideDelay = 0f;
            blockerVis = Math.min(1f, blockerVis + dt / SPAWN_DURATION_S);
        } else if (blockerVis > 0f) {
            blockerHideDelay += dt;
            if (blockerHideDelay >= HIDE_GRACE_S) {
                blockerVis = Math.max(0f, blockerVis - dt / HIDE_DURATION_S);
            }
        }
        boolean showBlockers = blockers.active.entity != 0 && blockerVis > 0.001f;
        if (showBlockers) {
            float bt = 1f - blockerVis;
            float blockerEase = 1f - bt * bt * bt;
            if (!showWall) chevronPhase = (chevronPhase + dt * CHEVRON_SPEED) % 1f;
            blockers.material.setParameter("scroll", chevronPhase);
            float guardTone = 0.92f - 0.14f * nightClamped; // strong against day maps, calm against night maps so the main wall stays dominant
            blockers.material.setParameter("alpha", blockerEase * alpha * guardTone);
            place(blockers, carXm, carYm, headingDeg, 1f + 1.4f * wallLift, blockerEase);
            blockers.show(true);
        } else {
            blockerVis = 0f;
            blockerHideDelay = 0f;
            blockers.show(false);
            blockers.finishPendingClear();
        }

        if (route != null) {
            boolean wantRoute = route.active.has && !route.pendingClear && routeWantVisible && routeAllowed;
            if (wantRoute) {
                routeHideDelay = 0f;
                routeVis = Math.min(1f, routeVis + dt / SPAWN_DURATION_S);
            } else if (routeVis > 0f) {
                routeHideDelay += dt;
                if (routeHideDelay >= HIDE_GRACE_S) {
                    routeVis = Math.max(0f, routeVis - dt / HIDE_DURATION_S);
                }
            }
            boolean showRoute = route.active.entity != 0 && routeVis > 0.001f;
            if (showRoute) {
                float icyClamped = Math.max(0f, Math.min(1f, icy));
                if (lastRouteNight < 0f || Math.abs(nightClamped - lastRouteNight) > 0.005f
                        || Math.abs(icyClamped - lastRouteIcy) > 0.005f) {
                    lastRouteNight = nightClamped;
                    lastRouteIcy = icyClamped;
                    lerpColor4(ROUTE_FILL_DAY, ROUTE_FILL_NIGHT, ROUTE_FILL_ICY_DAY, ROUTE_FILL_ICY_NIGHT,
                            nightClamped, icyClamped, routeFillBuf);
                    lerpColor4(ROUTE_EDGE_DAY, ROUTE_EDGE_NIGHT, ROUTE_EDGE_ICY_DAY, ROUTE_EDGE_ICY_NIGHT,
                            nightClamped, icyClamped, routeEdgeBuf);
                    route.material.setParameter("fillColor", routeFillBuf[0], routeFillBuf[1], routeFillBuf[2], routeFillBuf[3]);
                    route.material.setParameter("edgeColor", routeEdgeBuf[0], routeEdgeBuf[1], routeEdgeBuf[2], routeEdgeBuf[3]);
                }
                float carAlong = projectAlongRoute(route.active.routeXy, route.active.routeCumS,
                        route.active.originXm, route.active.originYm, route.active.cosLat,
                        carXm, carYm, lastCarAlong);
                lastCarAlong = carAlong;
                float rt = 1f - routeVis;
                float routeEase = 1f - rt * rt * rt;
                route.material.setParameter("carAlong", carAlong);
                route.material.setParameter("alpha", routeEase * alpha);
                place(route, carXm, carYm, headingDeg);
                route.show(true);
            } else {
                routeVis = 0f;
                routeHideDelay = 0f;
                route.show(false);
                route.finishPendingClear();
                lastCarAlong = Float.NaN;
            }
        }
    }

    /** Zero-allocation arc-length projection onto the active route polyline; prefers segments near {@code lastCarAlong} so hairpins/roundabouts advance monotonically. */
    static float projectAlongRoute(float[] xy, float[] cumS, double originXm, double originYm, double cosLat,
                                   double carXm, double carYm, float lastCarAlong) {
        if (xy == null || cumS == null || xy.length < 4 || cumS.length < 2) return 0f;
        float ce = (float) ((carXm - originXm) * cosLat);
        float cn = (float) ((carYm - originYm) * cosLat);
        boolean havePrev = !Float.isNaN(lastCarAlong);
        float bestWinD2 = Float.MAX_VALUE, bestWinAlong = 0f;
        float bestGlobD2 = Float.MAX_VALUE, bestGlobAlong = 0f;
        int n = Math.min(xy.length / 2, cumS.length);
        for (int i = 0; i < n - 1; i++) {
            float ax = xy[i * 2], ay = xy[i * 2 + 1];
            float bx = xy[(i + 1) * 2], by = xy[(i + 1) * 2 + 1];
            float vx = bx - ax, vy = by - ay;
            float l2 = vx * vx + vy * vy;
            float t = l2 < 1e-6f ? 0f : Math.max(0f, Math.min(1f, ((ce - ax) * vx + (cn - ay) * vy) / l2));
            float dx = ce - (ax + t * vx), dy = cn - (ay + t * vy);
            float d2 = dx * dx + dy * dy;
            float sProj = cumS[i] + t * (cumS[i + 1] - cumS[i]);
            if (d2 < bestGlobD2) {
                bestGlobD2 = d2;
                bestGlobAlong = sProj;
            }
            if (havePrev && sProj >= lastCarAlong - 6f && sProj <= lastCarAlong + 25f && d2 <= 100f && d2 < bestWinD2) {
                bestWinD2 = d2;
                bestWinAlong = sProj;
            }
        }
        return bestWinD2 < Float.MAX_VALUE ? bestWinAlong : bestGlobAlong;
    }

    private static void lerpColor4(float[] day, float[] night, float[] icyDay, float[] icyNight,
                                   float tNight, float tIcy, float[] out) {
        for (int i = 0; i < 4; i++) {
            float dry = day[i] + (night[i] - day[i]) * tNight;
            float icy = icyDay[i] + (icyNight[i] - icyDay[i]) * tNight;
            out[i] = dry + (icy - dry) * tIcy;
        }
    }

    private void expireWallAnchor(float dt) {
        if (prevWallAnchor.valid) {
            prevWallLostS += dt;
            if (prevWallLostS > WALL_ANCHOR_KEEP_S) {
                prevWallAnchor.valid = false;
                prevWallLostS = 0f;
            }
        }
    }

    static boolean samePhysicalWall(WallAnchor a, Slot b) {
        if (a == null || !a.valid || b == null || !b.has) return false;
        return samePhysicalWall(a.startXm, a.startYm, a.midXm, a.midYm, a.endXm, a.endYm, a.cosLat,
                b.worldStartXm, b.worldStartYm, b.worldMidXm, b.worldMidYm, b.worldEndXm, b.worldEndYm, b.cosLat);
    }

    static boolean samePhysicalWall(double aStartXm, double aStartYm, double aMidXm, double aMidYm, double aEndXm, double aEndYm, double aCosLat,
                                    double bStartXm, double bStartYm, double bMidXm, double bMidYm, double bEndXm, double bEndYm, double bCosLat) {
        double cos = aCosLat > 0.05 ? aCosLat : bCosLat;
        double midDist = Math.hypot((aMidXm - bMidXm) * cos, (aMidYm - bMidYm) * cos);
        double startDist = Math.hypot((aStartXm - bStartXm) * cos, (aStartYm - bStartYm) * cos);
        double endDist = Math.hypot((aEndXm - bEndXm) * cos, (aEndYm - bEndYm) * cos);
        if (startDist <= WALL_SAME_DIST_M && endDist <= WALL_SAME_DIST_M) return true;
        if (midDist > WALL_SAME_DIST_M) return false;
        double adx = (aEndXm - aStartXm) * cos, ady = (aEndYm - aStartYm) * cos;
        double bdx = (bEndXm - bStartXm) * cos, bdy = (bEndYm - bStartYm) * cos;
        if (Math.hypot(adx, ady) <= 0.5 || Math.hypot(bdx, bdy) <= 0.5) return true;
        float aDeg = (float) Math.toDegrees(Math.atan2(adx, ady));
        float bDeg = (float) Math.toDegrees(Math.atan2(bdx, bdy));
        return Math.abs(RoadGraph.angleDiff(aDeg, bDeg)) <= WALL_SAME_DIR_DEG;
    }

    /**
     * Mesh space has the snapshot origin at (0,0,0), +Z north, +X west. In the stage the car is at the origin facing
     * +Z: translate by where the origin is relative to the car, then turn by the heading.
     */
    private void place(Layer l, double carXm, double carYm, float headingDeg) {
        place(l, carXm, carYm, headingDeg, 1f, 1f);
    }

    /**
     * {@code scaleY} stretches a wall upwards (the overview camera is high: the arrows must stay readable from there).
     * {@code spawnEase} (0..1) grows the 3D arrow ribbon smoothly out of the asphalt at {@code y = 0}.
     */
    private void place(Layer l, double carXm, double carYm, float headingDeg, float scaleY, float spawnEase) {
        double east = (l.active.originXm - carXm) * l.active.cosLat, north = (l.active.originYm - carYm) * l.active.cosLat;
        double h = Math.toRadians(headingDeg);
        float sin = (float) Math.sin(h), cos = (float) Math.cos(h);
        float tx = (float) (-east * cos + north * sin);
        float tz = (float) (east * sin + north * cos);
        Matrix.setIdentityM(m, 0);
        Matrix.translateM(m, 0, tx, 0f, tz);
        Matrix.rotateM(m, 0, headingDeg, 0f, 1f, 0f);
        if (scaleY != 1f) Matrix.scaleM(m, 0, 1f, scaleY, 1f);
        if (spawnEase < 1f) m[5] *= 0.15f + 0.85f * spawnEase;
        TransformManager tm = engine.getTransformManager();
        tm.setTransform(tm.getInstance(l.active.entity), m);
    }

    private void retire(VertexBuffer vb, IndexBuffer ib) {
        if (vb != null && ib != null) retired.add(new Retired(vb, ib, 4));
    }

    // ---------------------------------------------------------------------------------------------------------------

    private void uploadPalette(float night, float icy) {
        if (lastNight >= 0f && Math.abs(night - lastNight) <= 0.005f && Math.abs(icy - lastIcy) <= 0.005f) return;
        lastNight = night;
        lastIcy = icy;
        for (int i = 0; i < 16; i++) {
            int s = Math.min(i, PALETTE_DAY.length - 1);
            int c = lerp(PALETTE_DAY[s], PALETTE_NIGHT[s], night);
            if (icy > 0f) c = lerp(c, lerp(PALETTE_ICY_DAY[s], PALETTE_ICY_NIGHT[s], night), icy);
            paletteBmp.setPixel(i, 0, c);
        }
        TextureHelper.setBitmap(engine, paletteTex, 0, paletteBmp);
    }

    private static int lerp(int a, int b, float t) {
        return Color.argb(255,
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    static final int CHEVRON_TEX_SIZE = 256;
    static final int CHEVRON_ZONE_A_END_Y = 194; // Zone A: rows 0..193 (side chevron panel + foot glow)
    static final int CHEVRON_FIN_START_Y = 194;  // Zone B: rows 194..213 (3D volumetric cross-fins)
    static final int CHEVRON_TOP_START_Y = 214;  // Zone C: rows 214..233 (luminous top crest rail cap)
    static final int CHEVRON_APRON_START_Y = 234;// Zone D: rows 234..255 (feathered ground base apron)

    /**
     * Pure-Java pixel generator for the 3D structural texture bands (rows {@link #CHEVRON_FIN_START_Y}..255) in
     * {@link #chevronBitmap()}, returning un-premultiplied ARGB so Day (white/cream roads) and Night (dark roads)
     * both get rich cobalt-blue outer contrast with a bright electric-cyan/white luminous core and a gentle
     * periodic forward-traveling energy pulse synced with the scrolling chevrons.
     */
    static int wallStructuralBandArgb(int x, int y, int size) {
        double phase = 2.0 * Math.PI * (x - 165.0) / size;
        float pulse = 0.5f + 0.5f * (float) Math.cos(phase);
        int a, r, g, b;
        if (y < CHEVRON_TOP_START_Y) {
            // Zone B (194..213): 3D cross-fin vertical gradient (soft translucent top -> luminous foot)
            float t = Math.max(0f, Math.min(1f, (y - 195.5f) / 15.0f));
            float wave = 0.84f + 0.16f * pulse;
            a = Math.round((68f + 78f * t) * wave);
            r = Math.round(10f + 55f * t * t + 30f * pulse * t);
            g = Math.round(145f + 65f * t + 22f * pulse);
            b = 255;
        } else if (y < CHEVRON_APRON_START_Y) {
            // Zone C (214..233): luminous top crest rail cap (cobalt-blue edges -> neon ice-cyan spine)
            float d = Math.max(0f, Math.min(1f, Math.abs(y - 223.5f) / 8.0f));
            float core = 1f - d;
            float core2 = core * core;
            float wave = 0.88f + 0.12f * pulse;
            a = Math.round((128f + 108f * core2) * wave);
            r = Math.round((145f + 20f * pulse) * core2);
            g = Math.round(128f + (108f + 12f * pulse) * core);
            b = Math.round(240f + 15f * core);
        } else {
            // Zone D (234..255): ground base apron (smooth zero-alpha feathered outer edges -> bright centerline core)
            float d = Math.max(0f, Math.min(1f, Math.abs(y - 244.5f) / 9.5f));
            float edgeFade = 1f - d * d * (3f - 2f * d);
            float spine = Math.max(0f, 1f - d / 0.42f);
            spine *= spine;
            float wave = 0.90f + 0.10f * pulse;
            a = Math.round(245f * edgeFade * wave);
            r = Math.round((155f + 20f * pulse) * spine);
            g = Math.round(138f + (102f + 10f * pulse) * spine + 22f * edgeFade * (1f - spine));
            b = Math.round(242f + 13f * edgeFade);
        }
        a = Math.max(0, Math.min(255, a));
        r = Math.max(0, Math.min(255, r));
        g = Math.max(0, Math.min(255, g));
        b = Math.max(0, Math.min(255, b));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * Power-of-two (256x256) wall atlas for clean mipmaps without cross-band bleed:
     * <ul>
     *   <li>Zone A (v in [0.00..0.75]): scrolling glowing cyan chevron on a frosted holographic panel with cobalt
     *       Day-contrast halo and bright neon foot bar.</li>
     *   <li>Zone B (v in [0.76..0.83]): luminous 3D cross-fin gradient for 75°–90° side-on solidity.</li>
     *   <li>Zone C (v in [0.84..0.91]): crisp luminous top crest rail cap.</li>
     *   <li>Zone D (v in [0.91..1.00]): soft-feathered ground base apron track.</li>
     * </ul>
     */
    private static Bitmap chevronBitmap() {
        final int w = CHEVRON_TEX_SIZE, h = CHEVRON_TEX_SIZE;
        final int zoneH = CHEVRON_ZONE_A_END_Y;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        // Zone A: frosted holographic glass curtain (clipped strictly above Zone B so blur never bleeds)
        c.save();
        c.clipRect(0, 0, w, zoneH);
        Paint panel = new Paint(Paint.ANTI_ALIAS_FLAG);
        panel.setShader(new android.graphics.LinearGradient(0, 0, 0, zoneH,
                new int[]{
                        Color.argb(0, 0, 145, 240),
                        Color.argb(42, 0, 165, 250),
                        Color.argb(62, 0, 180, 255),
                        Color.argb(115, 0, 195, 255)
                },
                new float[]{0f, 0.22f, 0.62f, 1f}, android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, zoneH, panel);

        // Subtle luminous upper rim inside Zone A so side faces meet the top crest rail seamlessly
        Paint topRim = new Paint(Paint.ANTI_ALIAS_FLAG);
        topRim.setColor(Color.argb(72, 0, 170, 250));
        topRim.setMaskFilter(new BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL));
        c.drawRect(-10, zoneH * 0.14f, w + 10, zoneH * 0.21f, topRim);

        // High-contrast chevron (>): cobalt outer halo for white Day roads + bright electric cyan/white neon core
        Path p = new Path();
        float x0 = 50f, x1 = 114f, x2 = 206f, top = zoneH * 0.22f, bot = zoneH * 0.80f, mid = (top + bot) / 2f;
        p.moveTo(x0, top);
        p.lineTo(x1, top);
        p.lineTo(x2, mid);
        p.lineTo(x1, bot);
        p.lineTo(x0, bot);
        p.lineTo(x0 + 92f, mid);
        p.close();
        Paint contrastHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
        contrastHalo.setStyle(Paint.Style.STROKE);
        contrastHalo.setStrokeWidth(18f);
        contrastHalo.setStrokeJoin(Paint.Join.ROUND);
        contrastHalo.setColor(Color.argb(185, 0, 110, 225));
        contrastHalo.setMaskFilter(new BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL));
        c.drawPath(p, contrastHalo);
        Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(12f);
        glow.setStrokeJoin(Paint.Join.ROUND);
        glow.setColor(Color.argb(230, 0, 185, 255));
        glow.setMaskFilter(new BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL));
        c.drawPath(p, glow);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(Color.argb(175, 0, 195, 255));
        c.drawPath(p, fill);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(8f);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(Color.argb(255, 0, 218, 255));
        c.drawPath(p, line);
        Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
        core.setStyle(Paint.Style.STROKE);
        core.setStrokeWidth(3.0f);
        core.setStrokeJoin(Paint.Join.ROUND);
        core.setColor(Color.argb(255, 235, 253, 255));
        c.drawPath(p, core);

        // Crisp neon foot glow strip along the bottom of Zone A (seamless across tile)
        Paint foot = new Paint(Paint.ANTI_ALIAS_FLAG);
        foot.setColor(Color.argb(235, 0, 195, 255));
        foot.setMaskFilter(new BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL));
        c.drawRect(-10, zoneH - 22, w + 10, zoneH, foot);
        Paint footCore = new Paint();
        footCore.setColor(Color.argb(255, 185, 248, 255));
        c.drawRect(0, zoneH - 8, w, zoneH, footCore);
        c.restore();

        // Zones B, C, D: pixel-exact structural bands (cross-fins, top crest rail, ground base apron)
        int bandH = h - CHEVRON_FIN_START_Y;
        int[] bandPx = new int[w * bandH];
        for (int row = 0; row < bandH; row++) {
            int y = CHEVRON_FIN_START_Y + row;
            int rowOff = row * w;
            for (int x = 0; x < w; x++) {
                bandPx[rowOff + x] = wallStructuralBandArgb(x, y, w);
            }
        }
        bmp.setPixels(bandPx, 0, w, 0, CHEVRON_FIN_START_Y, w, bandH);
        return bmp;
    }

    void destroy() {
        wallVis = 0f;
        blockerVis = 0f;
        routeVis = 0f;
        wallWantVisible = false;
        blockerWantVisible = false;
        routeWantVisible = false;
        roads.destroy();
        if (route != null) route.destroy();
        wall.destroy();
        blockers.destroy();
        buildings.destroy();
        for (Retired r : retired) {
            engine.destroyVertexBuffer(r.vb);
            engine.destroyIndexBuffer(r.ib);
        }
        retired.clear();
        paletteBmp.recycle();
        engine.destroyMaterialInstance(roads.material);
        engine.destroyMaterialInstance(buildings.material);
        engine.destroyMaterialInstance(wall.material);
        engine.destroyMaterialInstance(blockers.material);
        if (route != null) engine.destroyMaterialInstance(route.material);
        engine.destroyTexture(paletteTex);
        engine.destroyTexture(chevronTex);
        engine.destroyMaterial(roadsMaterial);
        engine.destroyMaterial(buildingsMaterial);
        engine.destroyMaterial(wallMaterial);
        if (routeMaterial != null) engine.destroyMaterial(routeMaterial);
    }
}
