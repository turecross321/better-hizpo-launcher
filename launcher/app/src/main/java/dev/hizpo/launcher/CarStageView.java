package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceView;

import com.google.android.filament.Box;
import com.google.android.filament.Camera;
import com.google.android.filament.Engine;
import com.google.android.filament.EntityManager;
import com.google.android.filament.Fence;
import com.google.android.filament.Filament;
import com.google.android.filament.IndexBuffer;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Renderer;
import com.google.android.filament.Scene;
import com.google.android.filament.SwapChain;
import com.google.android.filament.SwapChainFlags;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.TransformManager;
import com.google.android.filament.VertexBuffer;
import com.google.android.filament.View;
import com.google.android.filament.Viewport;
import com.google.android.filament.android.TextureHelper;
import com.google.android.filament.android.UiHelper;
import com.google.android.filament.gltfio.Animator;
import com.google.android.filament.gltfio.AssetLoader;
import com.google.android.filament.gltfio.FilamentAsset;
import com.google.android.filament.gltfio.Gltfio;
import com.google.android.filament.gltfio.MaterialProvider;
import com.google.android.filament.gltfio.ResourceLoader;
import com.google.android.filament.utils.Utils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.Random;

/**
 * Native Google Filament 3D renderer on a SurfaceView (4x MSAA, 60 fps on PowerVR GE8300,
 * render-on-demand with 0 fps idle). Replaces WebGL/Three.js on the head unit.
 */
final class CarStageView implements Choreographer.FrameCallback {
    private static final String TAG = "206Home3D";
    private static final float DOCK = 0f;
    private static final float RAIL = 88f;
    private static final float SPRUNG = 0.45f;
    private static final float PARKED_YAW = 0.8f;
    private static final float SWING = 2.6f;

    private static final Object FILAMENT_INIT_LOCK = new Object();
    private static volatile boolean filamentInitialized;

    /** Loads Filament's native libraries once on the render thread so Activity.onCreate never stalls on dlopen. */
    private static void ensureFilamentInitialized() {
        if (filamentInitialized) return;
        synchronized (FILAMENT_INIT_LOCK) {
            if (filamentInitialized) return;
            Filament.init();
            Gltfio.init();
            Utils.INSTANCE.init();
            filamentInitialized = true;
        }
    }

    private final Context context;
    private final SurfaceView surfaceView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper()); // only for telling the app things
    // Everything of Filament's, and every frame, happens on this thread: the app's own thread is busy with
    // the page, the camera and the system, and a frame is lost each time it is late
    private final HandlerThread glThread = new HandlerThread("206Render", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler gl;
    private Choreographer glChoreographer;
    private final UiHelper uiHelper;

    private Engine engine;
    Renderer renderer;
    private Scene scene;
    View view;
    private Camera camera;
    SwapChain swapChain;
    private AssetLoader assetLoader;
    private ResourceLoader resourceLoader;
    private FastMaterialProvider materialProvider;
    private FilamentAsset asset;
    private Animator animator;
    private Texture iblReflectionsTex;
    private Texture whiteDummyTex;
    private Bench bench;

    // Asset nodes
    private int rootEntity, chassisEntity;
    private int steerFL, steerFR, wheelFL, wheelFR, wheelRL, wheelRR;
    private float warp; // see CarArrivals.Sample
    private final float[] wheelSpin = new float[4];

    // Animations: door_left, door_right, bonnet, boot, window_left, window_right, quarter_left, quarter_right, roof
    private static final String[] DOOR_KEYS = {
            "frontLeft", "frontRight", "bonnet", "boot",
            "windowLeft", "windowRight", "quarterLeft", "quarterRight", "roof"
    };
    private static final String[] CLIP_NAMES = {
            "open_door_left", "open_door_right", "open_bonnet", "open_boot",
            "open_window_left", "open_window_right", "open_quarter_left", "open_quarter_right", "open_roof"
    };
    private final int[] clipIdx = new int[DOOR_KEYS.length];
    private final float[] clipDur = new float[DOOR_KEYS.length];
    private final float[] opened = new float[DOOR_KEYS.length];
    private final float[] lastAppliedOpened = new float[DOOR_KEYS.length];

    // Lamps & plate
    private final Map<String, List<MaterialInstance>> lampMats = new HashMap<>();
    private final Map<String, float[]> lampColors = new HashMap<>();
    private final List<MaterialInstance> indLeftOpaque = new ArrayList<>();
    private final List<MaterialInstance> indRightOpaque = new ArrayList<>();
    private final List<MaterialInstance> plateMats = new ArrayList<>();
    private Texture plateTex;
    private final java.util.concurrent.ExecutorService plateWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "206Plate"));
    private volatile String currentPlate;
    private static final float BULB_RISE_TAU_S = 0.048f;
    private static final float BULB_FALL_TAU_S = 0.135f;
    private float bulbIndL, bulbIndR, bulbBrake, bulbRev, bulbHead, bulbTail, bulbFogF, bulbFogR, bulbAuxHella;
    private CarAccessories.State accessories = CarAccessories.State.DEFAULT;
    private boolean lampHighBeam;

    // Ground shadow & headlight beams
    private int shadowEntity, beamLeftEntity, beamRightEntity;
    private MaterialInstance shadowMat, beamLeftMat, beamRightMat;
    private Texture shadowTex, beamTex;

    // Rubber left by sliding tyres during a stunt: one mesh, filled quad by quad
    private static final int MARKS = 1200;
    private int skidEntity, skidCount, skidNext, skidSample;
    private float skidShown;
    private MaterialInstance skidMat;
    private Texture skidTex;
    private VertexBuffer skidVb;
    private FloatBuffer skidBuf;
    private final float[][] skidEnd = new float[4][2];
    private final boolean[] skidding = new boolean[4];
    private boolean stunt;
    private int rampEntity;
    private MaterialInstance rampMat;
    private Texture rampTex;
    private float rampUp, rampSide;
    private boolean rampWanted, rampShown;
    private float skidAgeMs;
    private float panX, panZ, panAimX, panAimZ, debugPanX; // the camera follows a stunt part of the way

    // Road dots
    private static final int COLS = 3, ROWS = 24;
    private static final float DOT_GAP = 1.6f, DOT_ACROSS = 1.8f, DOT_NEAR = -12f;
    private static final float DOT_FAR = DOT_NEAR + ROWS * DOT_GAP;
    private int dotsEntity;
    private MaterialInstance dotsMat;
    private final float[] dotZ = new float[ROWS];
    private VertexBuffer dotVb;
    private FloatBuffer dotBuf;

    // Real GPS map and the arrow walls (MapTileStore does the work off this thread)
    private MapTileStore mapStore;
    private MapStageLayer mapLayer;
    private MapMesh pendingRoads, pendingWall, pendingBlockers, pendingBuildings, pendingRoute;
    private boolean pendingWallSet, pendingBlockersSet, pendingRouteSet;
    private NavFeed.NavInfo navInfo = NavFeed.NavInfo.INACTIVE;
    private long navElapsedMs, navAliveElapsedMs;
    private boolean hasGpsFix, hasSmoothPos, debugMap;
    private double targetCarXm, targetCarYm, targetCosLat = 1.0;
    private double smoothCarXm, smoothCarYm;
    private final CarTrack track = new CarTrack(); // the car drawn on a road, see CarTrack
    private boolean lastBuildingsOpt = true;
    private final DriveCam driveCam = new DriveCam(); // where the driving camera looks, see DriveCam
    private final WallGate wallGate = new WallGate();
    private final WallGate blockerGate = new WallGate(0.15f);
    private final WallGate routeGate = new WallGate(0.20f);
    private NavMatcher.GuidanceWall wallInfo;          // the wall on show, for checking it against the car's road
    private double wallStartXm, wallStartYm;
    private float wallOffPath = 999f;
    private long wallCheckMs;
    private double[] blockerAnchors = new double[0];   // web-mercator x,y of the junction each barrier belongs to
    private float blockerOffPath = 999f;
    private static final float BLOCKER_MAX_OFF_PATH_M = WallGate.MAX_OFF_PATH_M;
    private long blockerCheckMs;
    private NavMatcher.NavRoute routeInfo;
    private float routeOffPath = 999f;
    private long routeCheckMs;
    private int uncertainMask, hiddenFirst = -1, hiddenLast;
    private int onWallFrames, hiddenOnWallFrames, hiddenUncertain, hiddenOffPath;
    private static final float MAX_STEER_RAD = (float) Math.toRadians(28.0);
    private static final float MAX_ROLL_RAD = (float) Math.toRadians(3.5);
    private float rollA, rollV, lastSteer;             // body roll (rad) from sideways acceleration, and its spring
    private float prevSmoothHeadingDeg = Float.NaN, smoothYawRateDegS;
    private volatile double debugTruthXm = Double.NaN, debugTruthYm; // test drives: where the car really is, as of debugTruthMs
    private volatile float debugTruthBearing, debugTruthSpeed;
    private volatile long debugTruthMs;
    private long trackLogMs;
    private double lastDrawnXm = Double.NaN, lastDrawnYm;
    private float stepMin = 9f, stepMax;
    private double errSum, errMax;
    private int errN;
    private float roadMax;
    private float targetHeadingDeg = Float.NaN, smoothHeadingDeg = Float.NaN;
    private float gpsAccuracyM = 999f, gpsSpeedMps = -1f;
    private long gpsFixElapsedMs, headingElapsedMs;

    // Car state
    private final boolean[] doors = new boolean[DOOR_KEYS.length];
    private boolean lightsOn, reverseOn;
    private volatile boolean driving;
    private float standMs;
    private boolean moveBrake, moveReverse; // what the entrance or stunt in progress asks of the lamps (CarArrivals.Sample)
    private boolean stuntHazards = true;
    private boolean lampBrake, lampFogF, lampFogR, lampIndL, lampIndR;
    private float speedKmh = 0f;
    private volatile float continuousSpeedMps = -1f;

    /**
     * Pure camera/driving state rules with zero Android/Filament dependencies so unit tests can exercise
     * the exact parked-vs-driving transition logic directly.
     */
    static final class CameraLogic {
        static final float PARKED_YAW = 0.8f;

        static boolean followDriving(boolean wasDriving, float speedKmh, boolean nextRev, boolean prevRev, boolean doorAjar) {
            boolean standing = speedKmh < 2f;
            if (nextRev || (standing && doorAjar)) return false;
            if (speedKmh >= 3f || (prevRev && !nextRev)) return true;
            return wasDriving;
        }

        static boolean followDriving(boolean wasDriving, float speedKmh, boolean nextRev, boolean prevRev,
                                     boolean doorAjar, boolean driveModeAllowed) {
            if (!driveModeAllowed) return false;
            return followDriving(wasDriving, speedKmh, nextRev, prevRev, doorAjar);
        }

        static boolean shouldScheduleStop(boolean driving, float speedKmh) {
            return driving && speedKmh < 2f;
        }

        static boolean canStartStunt(boolean hasAsset, boolean arrived, boolean hasMove,
                                     boolean driving, boolean reverseOn, float speedKmh) {
            return hasAsset && arrived && !hasMove && !driving && !reverseOn && speedKmh <= 0f;
        }

        static boolean isShowingDoors(boolean facing, boolean reverseOn, boolean driving, boolean doorAjar) {
            return isShowingDoors(facing, false, reverseOn, driving, doorAjar);
        }

        static boolean isShowingDoors(boolean facing, boolean stunt, boolean reverseOn, boolean driving, boolean doorAjar) {
            return facing && !stunt && !reverseOn && !driving && doorAjar;
        }

        static boolean isShowingBothDoors(boolean facing, boolean stunt, boolean reverseOn, boolean driving,
                                          boolean leftOpen, boolean rightOpen) {
            return facing && !stunt && !reverseOn && !driving && leftOpen && rightOpen;
        }

        static boolean isOpeningAllowed(boolean arrived, boolean hasMove, float arrivalMs, float moveDurationMs) {
            return arrived || (hasMove && arrivalMs > moveDurationMs - 1500f);
        }

        private static final float[] DOOR_LOOK_AT = {1.2f, -1.2f, 0.4f, 2.7f};

        static float openYaw(boolean leftDoor, boolean rightDoor, boolean bonnet, boolean boot) {
            if (!leftDoor && !rightDoor && !bonnet && !boot) return PARKED_YAW;
            float best = PARKED_YAW, score = -Float.MAX_VALUE;
            for (int i = 0; i < 72; i++) {
                float at = (float) (i / 72.0 * Math.PI * 2.0);
                float seen = Float.MAX_VALUE;
                if (leftDoor) seen = Math.min(seen, (float) Math.cos(at - DOOR_LOOK_AT[0]));
                if (rightDoor) seen = Math.min(seen, (float) Math.cos(at - DOOR_LOOK_AT[1]));
                if (bonnet) seen = Math.min(seen, (float) Math.cos(at - DOOR_LOOK_AT[2]));
                if (boot) seen = Math.min(seen, (float) Math.cos(at - DOOR_LOOK_AT[3]));
                seen += 0.001f * (float) Math.cos(at - PARKED_YAW);
                if (seen > score) {
                    score = seen;
                    best = at;
                }
            }
            return best;
        }

        static float homeYaw(boolean reverseOn, boolean driving, boolean showingDoors, float openYaw,
                             boolean facing, boolean hasMove, float moveView) {
            if (reverseOn) return (float) Math.PI;
            if (driving) return (float) Math.PI;
            if (showingDoors) return openYaw;
            if (facing) return PARKED_YAW;
            return hasMove && !Float.isNaN(moveView) ? moveView : PARKED_YAW;
        }

        static float homeLift(boolean reverseOn) {
            return reverseOn ? 1.05f : 0f;
        }

        static boolean shouldReplayArrival(boolean hasAsset, boolean reverseOn, boolean driving, float speedKmh) {
            return hasAsset && !reverseOn && !driving && speedKmh < 3f;
        }

        static boolean shouldSelfHealCamera(boolean hasMove, boolean looking, boolean isDragging,
                                            float spin, float pendingYaw, float catchSpin) {
            return !hasMove && !looking && !isDragging && spin == 0f && pendingYaw == 0f && catchSpin == 0f;
        }

        static boolean shouldWakeForContinuousSpeed(boolean flipped, boolean retargeted, boolean driving,
                                                    boolean prevDriving, boolean speedChanged, float speedKmh) {
            return flipped || retargeted || driving || prevDriving || speedKmh > 0f;
        }

        static float wheelSpinKmh(boolean hasSpeed, float speedKmh, boolean drive, float trackSpeedMps) {
            float eff = hasSpeed ? speedKmh : (drive ? trackSpeedMps * 3.6f : 0f);
            return eff >= 3f ? eff : 0f;
        }
    }

    /**
     * Pure-Java synchronized Day<->Night curve evaluator shared with {@link HomeActivity}'s master clock.
     * Supports smooth mid-flight retargeting and immediate snap ({@code durationNs <= 0}).
     */
    static final class NightTransition {
        float value;
        float from;
        float to;
        long startNs;
        long durationNs;
        boolean active;

        void snap(float target) {
            float clamped = Math.max(0f, Math.min(1f, Float.isNaN(target) ? 0f : target));
            value = from = to = clamped;
            startNs = 0L;
            durationNs = 0L;
            active = false;
        }

        void start(float fromFrac, float toFrac, long startNs, long durationNs) {
            float f = Math.max(0f, Math.min(1f, Float.isNaN(fromFrac) ? 0f : fromFrac));
            float t = Math.max(0f, Math.min(1f, Float.isNaN(toFrac) ? 0f : toFrac));
            if (durationNs <= 0L || Math.abs(t - f) < 1e-4f) {
                snap(t);
                return;
            }
            this.from = f;
            this.to = t;
            this.startNs = startNs;
            this.durationNs = durationNs;
            this.value = f;
            this.active = true;
        }

        float sampleAt(long nowNs) {
            if (!active) return value;
            long elapsed = nowNs - startNs;
            if (elapsed <= 0L) return from;
            if (elapsed >= durationNs) return to;
            float u = (float) elapsed / (float) durationNs;
            return from + (to - from) * Theme.ease(u);
        }

        /** Advances to {@code nowNs} (same monotonic clock as {@code startNs}); returns true while still in flight. */
        boolean step(long nowNs) {
            if (!active) return false;
            long elapsed = nowNs - startNs;
            if (elapsed <= 0L) {
                value = from;
                return true;
            }
            if (elapsed >= durationNs) {
                value = to;
                from = to;
                active = false;
                return false;
            }
            float u = (float) elapsed / (float) durationNs;
            value = from + (to - from) * Theme.ease(u);
            return true;
        }
    }

    void setContinuousSpeedMps(float mps) {
        continuousSpeedMps = mps;
        final float kmh = mps >= 0f ? mps * 3.6f : 0f;
        onGl(() -> {
            boolean prevDriving = driving;
            float nextKmh = kmh < 3f ? 0f : kmh;
            boolean speedChanged = !hasSpeed || Math.abs(nextKmh - speedKmh) >= 0.25f;
            speedKmh = nextKmh;
            hasSpeed = true;
            boolean flipped = follow(speedKmh, reverseOn, doors);
            boolean needsHeal = driving && !reverseOn
                    && CameraLogic.shouldSelfHealCamera(move != null, looking, isDragging, spin, pendingYaw, catchSpin)
                    && (targetYaw != homeYaw() || targetLift != homeLift());
            if (flipped || needsHeal) {
                retarget();
            }
            if (CameraLogic.shouldWakeForContinuousSpeed(flipped, needsHeal, driving, prevDriving, speedChanged, speedKmh)) {
                wake();
            }
        });
    }
    private float outsideTempC = Float.NaN; // from the status frame, NaN until the car has said
    private boolean hasSpeed = false;
    private int rideFrontMm = -45, rideRearMm = -45;
    private String pendingPlate = "206 CC";

    // Entrance & camera state
    private CarArrivals.Move move;
    private final CarArrivals.Sample arrivalPose = new CarArrivals.Sample();
    private int arrivalHoldFrames;
    private boolean freshWakeFrame;
    private float arrivalMs = 0f;
    private boolean arrived = false, facing = false, cut = false, reversingAtStart = false;
    private float cutMs = 0f;
    private float yaw = PARKED_YAW, targetYaw = PARKED_YAW, turning = 0f;
    private float lift = 0f, targetLift = 0f, spin = 0f;
    private float pendingYaw; // what the finger has turned the view by that is not yet shown
    private float catchSpin; // the view's speed when a finger came down on it, which dies away under the finger
    private float lookBlend; // 0 framing the stunt, 1 pivoting about the car, while the view is turned
    private float stand = 1f, standAim = 1f, low = 0f, road = 0f, night = 0f, high = 0f, climb = 0f, atEase = 1f;
    private final NightTransition nightTransition = new NightTransition();
    private boolean nightDrivenByTheme;
    private float dockOffset = DOCK, asideWidth = 360f, lit = 1f;
    private float beamX, carY, beamZ, beamHeading, beamReach; // where the car stands, for its pools of light & visualizer
    private float smoothSpeed = -1f, accelPitch = 0f, accelPitchVel = 0f;
    private boolean looking = false;
    private final float[] framed = new float[2]; // where a stunt has the camera look

    // The page's outline of the parked car, drawn behind this one until it stands there
    private Texture ghostTex;
    private MaterialInstance ghostMat;
    private int ghostEntity;
    private float ghostShown = 1f;

    // Touch drag
    private float dragX, dragY;
    private boolean isDragging = false;
    private float downX, downY, shownFov = 30f;
    private long downAtMs;
    private boolean caughtSpin, strayed;
    private int antennaEntity;
    private final float[] antennaRest = new float[16];
    private float antennaMs = -1f; // how long it has been swinging, or not at all
    private boolean antennaHeld, antennaPulled;
    private float antennaBend; // degrees it was let go at after a drag; 0 for a swing from a tap
    private final float[] bendAxis = new float[3], antennaFoot = new float[2];
    private float grabAngle;
    private int lastStunt = -1;
    private long movedAtMs = 0;

    // Loop & timers
    private boolean running = false;
    private boolean firstCarFrameRendered = false;
    private boolean warmedUp = false;
    private boolean hudShown = false;
    private ByteBuffer modelBytes;
    private CarArrivals.Move startupArrival, startupReverse;
    private Fence warming;
    private long warmStartNs;
    private volatile Consumer<Boolean> onCarReady;
    private volatile Consumer<Boolean> onSurfaceReady;
    private int surfaceGen; // main thread only: bumped on every surface attach/detach
    private boolean surfaceReadyMain; // main thread only: last state delivered to onSurfaceReady
    private int swapChainGen = -1; // GL thread only: surfaceGen owning swapChain
    private boolean surfaceRendered; // GL thread only: true once renderer.endFrame() succeeds on swapChain
    private volatile Runnable onArrivalFinished;
    private boolean arrivalFinishedNotified;
    private boolean ghostDrawn; // whether the car's own ghost is on screen, for the page's to give way to
    private boolean animDirty = true;
    private boolean lightsDirty = true;
    private float lastClearNight = -1f;
    private float lastDotRoad = -1f;
    private float lastShadowAlpha = Float.NaN;
    private float lastBeamAlpha = Float.NaN;
    private float lastGhostAlpha = Float.NaN;
    private float lastGhostNight = Float.NaN;
    private boolean beamsTransformDirty = true;
    private boolean skidInScene, beamsInScene, dotsInScene; // only what can be seen is in the scene
    // Coalesced zero-allocation ACTION_MOVE pointer forwarding (UI thread -> 206Render)
    private final Object pointerLock = new Object();
    private float pendingMoveX, pendingMoveY;
    private boolean movePosted;
    private final Runnable drainMoveTask = this::drainPendingMoveOnGl;
    // Cached camera projection & lookAt parameters to skip redundant JNI calls per frame
    private float lastProjFov = Float.NaN, lastProjAside = Float.NaN, lastProjDock = Float.NaN;
    private int lastProjW = -1, lastProjH = -1;
    private boolean camCacheValid;
    private double lastCamCx, lastCamCy, lastCamCz, lastCamTx, lastCamTy, lastCamTz;
    private long lastFrameNs = 0;
    private long fpsWindowStartNs = 0;
    private int fpsFrames = 0;
    private int fpsLate = 0;
    private final Runnable returnTask = () -> {
        targetYaw = homeYaw();
        targetLift = homeLift();
        looking = false;
        notifyCameraOverride();
        wake();
    };
    private boolean stopPending;
    private final Runnable stopTask = () -> {
        stopPending = false;
        if (driving) {
            driving = false;
            notifyDriving();
        }
        retarget();
    };

    // Scratch matrices & reusable Filament structs (zero per-frame GL allocations)
    private final float[] mTmp = new float[16], mTmp2 = new float[16];
    private final float[] mPivot = {0f, SPRUNG, 0f, 1f}, mRotPivot = new float[4];
    private final float[] clearColorBuf = new float[4];
    private final float[] matGlobalBuf = new float[4];
    private final View.MultiSampleAntiAliasingOptions msaaOpts = new View.MultiSampleAntiAliasingOptions();
    private final Renderer.ClearOptions clearOpts = new Renderer.ClearOptions();
    private int viewW = 1024, viewH = 600;

    CarStageView(Context context, Consumer<Bitmap> onGhost) {
        this.context = context.getApplicationContext();
        this.surfaceView = new SurfaceView(context);
        this.uiHelper = new UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK);
        glThread.start();
        gl = new Handler(glThread.getLooper());
        mapStore = new MapTileStore(this.context, new MapTileStore.Listener() {
            @Override public void onGraph(MapTileStore.Snapshot snap) {
                onGl(() -> track.setGraph(snap.graph, snap.originXm, snap.originYm, snap.cosLat));
            }

            @Override public void onRoads(MapMesh roads) {
                onGl(() -> {
                    if (mapLayer != null) mapLayer.setRoads(roads);
                    else pendingRoads = roads;
                    wake();
                });
            }

            @Override public void onBuildings(MapMesh buildings) {
                onGl(() -> {
                    if (mapLayer != null) mapLayer.setBuildings(buildings);
                    else pendingBuildings = buildings;
                    wake();
                });
            }

            @Override public void onWall(MapMesh wall, boolean updateWall, MapMesh blockers, boolean updateBlockers, NavMatcher.GuidanceWall info) {
                onGl(() -> {
                    if (updateWall) {
                        wallInfo = info;
                        wallCheckMs = 0L;
                        if (info != null && info.xy.length >= 2) {
                            wallStartXm = info.originXm + info.xy[0] / info.cosLat;
                            wallStartYm = info.originYm + info.xy[1] / info.cosLat;
                        }
                        if (info != null && info.graph != null && info.graph == track.graph()) {
                            track.setNavHint(info.exitEdge, info.routeEdges);
                        } else if (info == null && (!navInfo.active || !wallAllowedNow)) {
                            track.setNavHint(null, null);
                        }
                    }
                    if (updateBlockers) {
                        blockerCheckMs = 0L;
                        if (blockers != null && blockers.anchors != null) {
                            blockerAnchors = new double[blockers.anchors.length];
                            for (int i = 0; i + 1 < blockerAnchors.length; i += 2) {
                                blockerAnchors[i] = blockers.originXm + blockers.anchors[i] / blockers.cosLat;
                                blockerAnchors[i + 1] = blockers.originYm + blockers.anchors[i + 1] / blockers.cosLat;
                            }
                        } else {
                            blockerAnchors = new double[0];
                        }
                    }
                    if (mapLayer != null) {
                        if (updateWall) mapLayer.setWall(wall);
                        if (updateBlockers) mapLayer.setBlockers(blockers);
                    } else {
                        if (updateWall) { pendingWall = wall; pendingWallSet = true; }
                        if (updateBlockers) { pendingBlockers = blockers; pendingBlockersSet = true; }
                    }
                    wake();
                });
            }

            @Override public void onRoute(MapMesh route, NavMatcher.NavRoute info) {
                onGl(() -> {
                    routeInfo = info;
                    routeCheckMs = 0L;
                    if (mapLayer != null) mapLayer.setRoute(null);
                    else { pendingRoute = null; pendingRouteSet = true; }
                    wake();
                });
            }
        });
        gl.post(this::initFilament);
        loadModelAsync(onGhost); // while the engine starts
        attachSurface();
        mainHandler.postDelayed(this::hudShown, 6000); // in case the page never says
    }

    private static final int AA_SAMPLES_STILL = 4;
    private static final int AA_SAMPLES_DRIVING = 2;
    private static final int STILL_SETTLE_FRAMES = 12;
    private static final long BUSY_DEBOUNCE_NS = 80_000_000L;
    private int aaSamples = -1;
    private int settledFrames;

    /**
     * Hardware MSAA: 4x while still for crisp edges, 2x while driving (cheap on TBDR PowerVR GE8300) to keep
     * distant road edges smooth, and off during parked animations. Post-processing stays off (no ACES).
     */
    private volatile boolean phoneLinked;

    void setPhoneLinked(boolean linked) {
        if (phoneLinked == linked) return;
        phoneLinked = linked;
        onGl(() -> {
            if (view != null) {
                if (linked) setAaSamples(0);
            }
            if (follow(speedKmh, reverseOn, doors)) retarget();
            wake();
        });
    }

    void refreshDrivingMode() {
        onGl(() -> {
            if (follow(speedKmh, reverseOn, doors)) retarget();
            wake();
        });
    }

    private void setAaSamples(int samples) {
        if (aaSamples == samples || view == null) return;
        aaSamples = samples;
        msaaOpts.enabled = samples > 1;
        msaaOpts.sampleCount = samples > 1 ? samples : 1;
        view.setMultiSampleAntiAliasingOptions(msaaOpts);
    }

    private boolean onGlThread() {
        return Looper.myLooper() == glThread.getLooper();
    }

    /** Runs now if already on the render thread, else there as soon as it can. */
    private void onGl(Runnable r) {
        if (onGlThread()) r.run();
        else gl.post(r);
    }

    /**
     * The page has finished arriving. Loading the car stalls everything for seconds, so it waits for
     * this; otherwise the page's entrance is not drawn and it just pops up.
     */
    void hudShown() {
        onGl(this::hudShownOnGl);
    }

    private void hudShownOnGl() {
        if (hudShown || engine == null) return;
        hudShown = true;
        loadWhenShown();
        wake();
    }

    private void loadWhenShown() {
        if (!hudShown || modelBytes == null) return;
        ByteBuffer bytes = modelBytes;
        modelBytes = null;
        onModelBytesLoaded(bytes);
        startupArrival = startupReverse = null;
    }

    /** Told (on the render thread) when the car has been animating for a moment, and when it stops. */
    void setOnBusy(Consumer<Boolean> onBusy) {
        this.onBusy = onBusy;
    }

    /** Told (on the render thread) while the user is actively dragging, flinging, or moving the car camera. */
    void setOnInteracting(Consumer<Boolean> onInteracting) {
        this.onInteracting = onInteracting;
    }

    private volatile Consumer<Boolean> onBusy;
    private volatile Consumer<Boolean> onInteracting;
    private long busyFromNs;
    private boolean busyReported;
    private boolean interactingReported;

    private void reportBusy(boolean busy, long nowNs) {
        boolean interacting = busy && (isDragging || move != null || spin != 0f
                || pendingYaw != 0f || catchSpin != 0f || turning != 0f
                || Math.abs(targetLift - lift) >= 0.002f
                || antennaHeld || antennaMs >= 0f);
        Consumer<Boolean> tellInteract = onInteracting;
        if (interacting != interactingReported) {
            interactingReported = interacting;
            if (tellInteract != null) tellInteract.accept(interacting);
        }
        Consumer<Boolean> tell = onBusy;
        if (tell == null) return;
        if (busy) {
            boolean immediate = interacting;
            if (busyFromNs == 0) busyFromNs = nowNs;
            if (!busyReported && (immediate || nowNs - busyFromNs > BUSY_DEBOUNCE_NS)) {
                busyReported = true;
                tell.accept(true);
            }
        } else {
            busyFromNs = 0;
            if (busyReported) {
                busyReported = false;
                tell.accept(false);
            }
        }
    }

    /** Told on the app's thread, when the car has drawn its first frame, whether its own ghost is in it. */
    void setOnCarReady(Consumer<Boolean> onCarReady) {
        this.onCarReady = onCarReady;
    }

    /**
     * Told on the main thread when the active SwapChain loses its surface (synchronously with {@code false}
     * inside {@code onDetachedFromSurface}/{@code onNativeWindowChanged} so the UI cover appears on the
     * exact same frame) and when the first themed frame finishes rendering onto that SwapChain (posted with
     * {@code true} right after {@code renderer.endFrame()}).
     */
    void setOnSurfaceReady(Consumer<Boolean> cb) {
        this.onSurfaceReady = cb;
        if (cb != null) cb.accept(surfaceReadyMain);
    }

    private void notifySurfaceReadyMain(boolean ready) {
        surfaceReadyMain = ready;
        Consumer<Boolean> cb = onSurfaceReady;
        if (cb != null) cb.accept(ready);
    }

    /**
     * Drives the 3D scene's {@code night} factor in exact lockstep with {@link HomeActivity}'s UI crossfade
     * using a shared {@code SystemClock.elapsedRealtimeNanos()} start timestamp and {@link Theme#ease}.
     * Pass {@code durationNs <= 0} to snap immediately.
     */
    void setNightTransition(float from, float to, long startNs, long durationNs) {
        onGl(() -> {
            nightDrivenByTheme = true;
            float prev = night;
            nightTransition.start(from, to, startNs, durationNs);
            if (!firstCarFrameRendered || durationNs <= 0L) {
                nightTransition.snap(to);
            }
            night = nightTransition.value;
            if (engine != null && night != lastClearNight) {
                updateClearColor();
                lastClearNight = night;
            }
            // If paused behind an opaque panel when theme flips, mark the old-theme frame stale so
            // returning to Home keeps the cover up until the first new-theme frame renders.
            if (suspended && (Math.abs(to - prev) > 1e-3f || Math.abs(night - prev) > 1e-3f)) {
                dirtyWhileSuspended = true;
                if (surfaceRendered && swapChainGen >= 0) {
                    surfaceRendered = false;
                    final int staleGen = swapChainGen;
                    mainHandler.post(() -> {
                        if (staleGen == surfaceGen) notifySurfaceReadyMain(false);
                    });
                }
            }
            wake();
        });
    }

    /** Told on the app's thread once the initial drive-in entrance finishes so deferred startup work never collides with it. */
    void setOnArrivalFinished(Runnable onArrivalFinished) {
        this.onArrivalFinished = onArrivalFinished;
    }

    /** Told on the app's thread whenever Driving Mode starts or ends. */
    void setOnDrivingChanged(Consumer<Boolean> onDrivingChanged) {
        this.onDrivingChanged = onDrivingChanged;
        final boolean d = driving;
        if (onDrivingChanged != null && d) mainHandler.post(() -> onDrivingChanged.accept(true));
    }

    private volatile Consumer<Boolean> onDrivingChanged;
    private volatile Consumer<Boolean> onCameraOverrideChanged;
    private boolean lastCameraOverridden;

    private void notifyDriving() {
        Consumer<Boolean> cb = onDrivingChanged;
        if (cb != null) {
            final boolean d = driving;
            mainHandler.post(() -> cb.accept(d));
        }
    }

    /** Told on the app's thread whenever manual camera rotation overrides (or stops overriding) driving mode. */
    void setOnCameraOverrideChanged(Consumer<Boolean> cb) {
        this.onCameraOverrideChanged = cb;
        onGl(() -> {
            boolean active = isCameraOverridden();
            lastCameraOverridden = active;
            if (cb != null && active) mainHandler.post(() -> cb.accept(true));
        });
    }

    /** Immediately clears any manual camera override so the driving/nav camera glides back into place. */
    void resetCamera() {
        onGl(() -> {
            gl.removeCallbacks(returnTask);
            pendingYaw = 0f;
            catchSpin = 0f;
            spin = 0f;
            isDragging = false;
            retarget();
        });
    }

    private boolean isCameraOverridden() {
        return driving && !reverseOn && (looking || spin != 0f);
    }

    private void notifyCameraOverride() {
        boolean active = isCameraOverridden();
        if (active == lastCameraOverridden) return;
        lastCameraOverridden = active;
        Consumer<Boolean> cb = onCameraOverrideChanged;
        if (cb != null) mainHandler.post(() -> cb.accept(active));
    }

    SurfaceView view() {
        return surfaceView;
    }

    private void initFilament() {
        HomeActivity.mark("car: init begins");
        glChoreographer = Choreographer.getInstance();
        ensureFilamentInitialized();
        Engine.Config cfg = new Engine.Config();
        // Keep 2x/4x MSAA renderbuffers cached across still/motion switches (default age=1 evicts & reallocates!)
        cfg.resourceAllocatorCacheMaxAge = 300L;
        engine = new Engine.Builder().config(cfg).build();
        HomeActivity.mark("car: engine created");
        renderer = engine.createRenderer();
        Renderer.DisplayInfo displayInfo = new Renderer.DisplayInfo();
        displayInfo.refreshRate = 60f;
        renderer.setDisplayInfo(displayInfo);
        scene = engine.createScene();
        view = engine.createView();
        camera = engine.createCamera(engine.getEntityManager().create());
        camera.setExposure(16f, 1f / 125f, 100f);

        view.setScene(scene);
        view.setCamera(camera);
        view.setAntiAliasing(View.AntiAliasing.NONE);
        View.DynamicResolutionOptions dro = new View.DynamicResolutionOptions();
        dro.enabled = false;
        view.setDynamicResolutionOptions(dro);
        setAaSamples(AA_SAMPLES_DRIVING);
        // One pass straight to the screen; the shaders grade their own colours (launcher/materials)
        view.setPostProcessingEnabled(false);
        view.setDithering(View.Dithering.NONE);
        view.setShadowingEnabled(false);
        view.setScreenSpaceRefractionEnabled(false);
        view.setStencilBufferEnabled(false);
        View.RenderQuality rq = view.getRenderQuality();
        rq.hdrColorBuffer = View.QualityLevel.LOW;
        view.setRenderQuality(rq);
        View.AmbientOcclusionOptions ao = view.getAmbientOcclusionOptions();
        ao.enabled = false;
        view.setAmbientOcclusionOptions(ao);
        View.BloomOptions bloom = view.getBloomOptions();
        bloom.enabled = false;
        view.setBloomOptions(bloom);
        View.FogOptions fog = view.getFogOptions();
        fog.enabled = false;
        view.setFogOptions(fog);
        View.VignetteOptions vig = view.getVignetteOptions();
        vig.enabled = false;
        view.setVignetteOptions(vig);
        View.DepthOfFieldOptions dof = view.getDepthOfFieldOptions();
        dof.enabled = false;
        view.setDepthOfFieldOptions(dof);
        View.ScreenSpaceReflectionsOptions ssr = view.getScreenSpaceReflectionsOptions();
        ssr.enabled = false;
        view.setScreenSpaceReflectionsOptions(ssr);
        View.GuardBandOptions gb = view.getGuardBandOptions();
        gb.enabled = false;
        view.setGuardBandOptions(gb);

        // What the car reflects. The rest of its lighting is part of its shaders, see launcher/materials
        long iblStart = System.nanoTime();
        iblReflectionsTex = loadStudio();
        Log.i(TAG, "reflections " + (System.nanoTime() - iblStart) / 1_000_000 + " ms");
        HomeActivity.mark("car: reflections built " + iblReflectionsTex.getWidth(0) + "x" + iblReflectionsTex.getHeight(0) + " levels " + iblReflectionsTex.getLevels() + " fmt " + iblReflectionsTex.getFormat());

        FastMaterialProvider fastProvider = new FastMaterialProvider(engine, context, iblReflectionsTex);
        materialProvider = fastProvider;
        assetLoader = new AssetLoader(engine, materialProvider, EntityManager.get());
        resourceLoader = new ResourceLoader(engine);

        ByteBuffer wb = ByteBuffer.allocateDirect(4).put(new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255});
        wb.rewind();
        whiteDummyTex = new Texture.Builder().width(1).height(1).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.RGBA8).build(engine);
        whiteDummyTex.setImage(engine, 0, new Texture.PixelBufferDescriptor(wb, Texture.Format.RGBA, Texture.Type.UBYTE));

        HomeActivity.mark("car: materials loaded");
        buildEffects();
        HomeActivity.mark("car: init done");

        clearOpts.clear = true;
        if (!nightDrivenByTheme) {
            night = lightsOn ? 1f : 0f;
            nightTransition.snap(night);
        } else {
            night = nightTransition.value;
        }
        lastClearNight = night;
        updateClearColor();

    }

    /** On the app's thread, where the surface is made; what follows from it happens on the render thread. */
    private void attachSurface() {
        uiHelper.setRenderCallback(new UiHelper.RendererCallback() {
            @Override public void onNativeWindowChanged(Surface surface) {
                final int gen = ++surfaceGen;
                notifySurfaceReadyMain(false);
                gl.post(() -> {
                    if (engine == null) return;
                    if (swapChain != null) engine.destroySwapChain(swapChain);
                    swapChain = engine.createSwapChain(surface, 0);
                    swapChainGen = gen;
                    surfaceRendered = false;
                    dirtyWhileSuspended = true;
                    lateRun = 0;
                    freshWakeFrame = true;
                    if (move != null && arrivalMs == 0f) {
                        arrivalHoldFrames = Math.max(arrivalHoldFrames, 2);
                    }
                    wake();
                });
            }
            @Override public void onDetachedFromSurface() {
                ++surfaceGen;
                notifySurfaceReadyMain(false);
                CountDownLatch done = new CountDownLatch(1);
                gl.post(() -> {
                    if (swapChain != null && engine != null) {
                        engine.destroySwapChain(swapChain);
                        swapChain = null;
                    }
                    swapChainGen = -1;
                    surfaceRendered = false;
                    done.countDown();
                });
                try {
                    done.await(1, TimeUnit.SECONDS); // the surface must not be drawn to once we return
                } catch (InterruptedException ignored) { }
            }
            @Override public void onResized(int width, int height) {
                gl.post(() -> {
                    viewW = Math.max(1, width);
                    viewH = Math.max(1, height);
                    vpX = -1; // the viewport is set along with the projection
                    lastProjW = -1;
                    dirtyWhileSuspended = true;
                    if (engine == null) return;
                    updateCameraProjection();
                    wake();
                });
            }
        });
        uiHelper.attachTo(surfaceView);
    }

    /**
     * The studio the car reflects, baked by tools/gen_env.py: a cubemap of 5 levels, each blurred for a
     * rougher surface. Building it here with Filament's own prefilter took 1.3 s of the car's start.
     */
    private Texture loadStudio() {
        final int size = 128, levels = 5;
        ByteBuffer all;
        try (InputStream in = context.getAssets().open("env/studio.bin")) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(786_000);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
            all = ByteBuffer.allocateDirect(baos.size()).order(ByteOrder.nativeOrder());
            all.put(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException("Failed to load studio.bin", e);
        }
        Texture cube = new Texture.Builder().width(size).height(size).levels(levels)
                .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
                .format(Texture.InternalFormat.R11F_G11F_B10F)
                .build(engine);
        int at = 0;
        for (int level = 0; level < levels; level++) {
            int side = size >> level, face = side * side * 6; // bytes of a face: 3 half floats a texel
            all.limit(at + face * 6).position(at);
            ByteBuffer part = all.slice().order(ByteOrder.nativeOrder());
            int[] offsets = new int[6];
            for (int f = 0; f < 6; f++) offsets[f] = f * face;
            cube.setImage(engine, level, new Texture.PixelBufferDescriptor(part, Texture.Format.RGB, Texture.Type.HALF), offsets);
            at += face * 6;
        }
        return cube;
    }

    private MaterialInstance createUnlitBlendMat(Texture tex, float r, float g, float b, float a) {
        MaterialInstance mat = ((FastMaterialProvider) materialProvider).fxUnlit().createInstance("fx");
        mat.setParameter("baseColorFactor", r, g, b, a);
        mat.setParameter("hasTex", tex != null ? 1 : 0);
        Texture t = tex != null ? tex : whiteDummyTex;
        mat.setParameter("baseColorMap", t, new TextureSampler(
                tex != null ? TextureSampler.MinFilter.LINEAR : TextureSampler.MinFilter.NEAREST,
                tex != null ? TextureSampler.MagFilter.LINEAR : TextureSampler.MagFilter.NEAREST,
                TextureSampler.WrapMode.CLAMP_TO_EDGE));
        return mat;
    }

    private int createQuad(float w, float d, MaterialInstance mat, int priority) {
        float hw = w * 0.5f, hd = d * 0.5f;
        float[] verts = {
                -hw, 0f, -hd, 0f, 0f, 1f, 1f, 1f, 1f,
                 hw, 0f, -hd, 1f, 0f, 1f, 1f, 1f, 1f,
                 hw, 0f,  hd, 1f, 1f, 1f, 1f, 1f, 1f,
                -hw, 0f,  hd, 0f, 1f, 1f, 1f, 1f, 1f
        };
        short[] idx = {0, 2, 1, 0, 3, 2};
        ByteBuffer vbData = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder());
        vbData.asFloatBuffer().put(verts);
        vbData.rewind();
        VertexBuffer vb = new VertexBuffer.Builder()
                .vertexCount(4).bufferCount(1)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 36)
                .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 36)
                .attribute(VertexBuffer.VertexAttribute.UV1, 0, VertexBuffer.AttributeType.FLOAT2, 12, 36)
                .attribute(VertexBuffer.VertexAttribute.COLOR, 0, VertexBuffer.AttributeType.FLOAT4, 20, 36)
                .build(engine);
        vb.setBufferAt(engine, 0, vbData);

        ByteBuffer ibData = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.nativeOrder());
        ibData.asShortBuffer().put(idx);
        ibData.rewind();
        IndexBuffer ib = new IndexBuffer.Builder().indexCount(6).bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine);
        ib.setBuffer(engine, ibData);

        int e = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 0f, 0f, hw, 0.1f, hd))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vb, ib)
                .material(0, mat)
                .priority(priority)
                .culling(false)
                .castShadows(false).receiveShadows(false)
                .build(engine, e);
        scene.addEntity(e);
        return e;
    }

    // Decode once on the model loader. The UI gets the alpha mask, and only
    // Filament texture creation and upload need to run on the render thread.
    private void prepareGhost(Consumer<Bitmap> onGhost) {
        try (InputStream in = context.getAssets().open("ghost.png")) {
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inScaled = false;
            Bitmap png = android.graphics.BitmapFactory.decodeStream(in, null, opts);
            if (png == null) return;
            Bitmap mask = png.extractAlpha();
            mainHandler.post(() -> onGhost.accept(mask));
            Bitmap flipped = Bitmap.createBitmap(png.getWidth(), png.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(flipped);
            canvas.scale(1f, -1f, 0f, png.getHeight() / 2f);
            canvas.drawBitmap(png, 0f, 0f, null);
            png.recycle();
            gl.post(() -> buildGhost(flipped));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "No placeholder", e);
        }
    }

    private void buildGhost(Bitmap flipped) {
        if (engine == null) {
            flipped.recycle();
            return;
        }
        ghostTex = new Texture.Builder().width(flipped.getWidth()).height(flipped.getHeight()).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine);
        TextureHelper.setBitmap(engine, ghostTex, 0, flipped);
        flipped.recycle();
        ghostMat = createUnlitBlendMat(ghostTex, 0f, 0f, 0f, 0f);
        ghostMat.setParameter("hasTex", 2);
        ghostEntity = createQuad(1f, 1f, ghostMat, 0); // first, so shadow and glass go over it
    }

    /**
     * Keeps the outline where the page had it (#ghost in style.css) whatever the camera does, and far
     * enough off that the car is always in front. It goes once the car has parked on it.
     */
    private boolean stepGhost(float elapsedMs) {
        if (ghostEntity == 0) return false;
        boolean away = driving || reverseOn || looking || cut; // no car is going to stand there
        boolean parked = move == null && arrived && Math.abs(stand - 1f) < 0.01f
                && Math.abs(Math.atan2(Math.sin(targetYaw - yaw), Math.cos(targetYaw - yaw))) < 0.01;
        // Until the surface is on show, only hide it: the page still has its own, and may want it back
        if (firstCarFrameRendered && (away || parked)) ghostShown -= elapsedMs / (away ? 200f : 600f);
        if (ghostShown <= 0f) {
            scene.removeEntity(ghostEntity);
            engine.destroyEntity(ghostEntity);
            EntityManager.get().destroy(ghostEntity);
            ghostEntity = 0;
            return true;
        }

        float far = 60f;
        float tall = (float) Math.tan(Math.toRadians(shownFov / 2f)) * far; // half the view, that far off
        float wide = tall * viewW / Math.max(1f, viewH);
        float sx = viewW / 1024f;
        float vx = (vpX >= 0 ? vpX : 0) / sx, vw = (vpW > 0 ? vpW : viewW) / sx;
        float x = ((88f + 570f / 2f) - (vx + vw / 2f)) / 512f * wide;
        float y = (1f - (138f + 360f / 2f) / 300f - dockOffset / 600f) * tall;
        camera.getModelMatrix(mTmp);
        Matrix.translateM(mTmp, 0, x, y, -far);
        Matrix.rotateM(mTmp, 0, 90f, 1f, 0f, 0f); // the quad lies flat; stand it up facing the camera
        Matrix.scaleM(mTmp, 0, 570f / 512f * wide, 1f, 360f / 300f * tall);
        TransformManager tm = engine.getTransformManager();
        if (!tm.hasComponent(ghostEntity)) tm.create(ghostEntity);
        tm.setTransform(tm.getInstance(ghostEntity), mTmp);

        // The page's ghost colour and strength (StageGhostView)
        ghostDrawn = firstCarFrameRendered || !away;
        float gAlpha = ghostDrawn ? StageGhostView.ALPHA * (1f + 0.35f * night) * ghostShown : 0f;
        if (gAlpha != lastGhostAlpha || night != lastGhostNight) {
            lastGhostAlpha = gAlpha;
            lastGhostNight = night;
            int dayGhost = Theme.DAY.ghost, nightGhost = Theme.NIGHT.ghost;
            float gr = (Color.red(dayGhost) + (Color.red(nightGhost) - Color.red(dayGhost)) * night) / 255f;
            float gg = (Color.green(dayGhost) + (Color.green(nightGhost) - Color.green(dayGhost)) * night) / 255f;
            float gb = (Color.blue(dayGhost) + (Color.blue(nightGhost) - Color.blue(dayGhost)) * night) / 255f;
            ghostMat.setParameter("baseColorFactor", gr, gg, gb, gAlpha);
        }
        return firstCarFrameRendered && (away || parked);
    }

    private void buildEffects() {
        // Ground shadow texture
        Bitmap sb = Bitmap.createBitmap(224, 400, Bitmap.Config.ARGB_8888);
        Canvas sc = new Canvas(sb);
        Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
        sp.setMaskFilter(new BlurMaskFilter(18f, BlurMaskFilter.Blur.NORMAL));
        sp.setColor(Color.argb(115, 0, 0, 0));
        sc.drawRoundRect(new RectF(34, 34, 190, 366), 54, 54, sp);
        sp.setMaskFilter(new BlurMaskFilter(10f, BlurMaskFilter.Blur.NORMAL));
        sp.setColor(Color.argb(145, 0, 0, 0));
        for (float[] w : new float[][]{{56, 108}, {168, 108}, {56, 292}, {168, 292}}) {
            sc.drawOval(new RectF(w[0] - 12, w[1] - 24, w[0] + 12, w[1] + 24), sp);
        }
        shadowTex = new Texture.Builder().width(224).height(400).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine);
        TextureHelper.setBitmap(engine, shadowTex, 0, sb);
        sb.recycle();
        shadowMat = createUnlitBlendMat(shadowTex, 1f, 1f, 1f, 1f);
        shadowEntity = createQuad(2.8f, 5.0f, shadowMat, 2); // after ghost (0) and skids (1), before visualizer (3-4)

        buildSkids();
        buildRamp();

        // Headlight beams texture
        Bitmap bb = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888);
        Canvas bc = new Canvas(bb);
        Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
        bp.setShader(new RadialGradient(64, 64, 64, Color.argb(175, 255, 236, 190), Color.TRANSPARENT, Shader.TileMode.CLAMP));
        bc.drawRect(0, 0, 128, 128, bp);
        beamTex = new Texture.Builder().width(128).height(128).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine);
        TextureHelper.setBitmap(engine, beamTex, 0, bb);
        bb.recycle();
        beamLeftMat = createUnlitBlendMat(beamTex, 1f, 1f, 1f, 0f);
        beamRightMat = createUnlitBlendMat(beamTex, 1f, 1f, 1f, 0f);
        beamLeftEntity = createQuad(1.5f, 2.8f, beamLeftMat, 5);
        beamRightEntity = createQuad(1.5f, 2.8f, beamRightMat, 5);
        scene.removeEntity(beamLeftEntity); // back in while the lights are on
        scene.removeEntity(beamRightEntity);

        // Road dots (3 columns x 24 rows as tiny quads)
        for (int r = 0; r < ROWS; r++) dotZ[r] = DOT_NEAR + r * DOT_GAP;
        int nDots = COLS * ROWS;
        dotBuf = ByteBuffer.allocateDirect(nDots * 4 * 12).order(ByteOrder.nativeOrder()).asFloatBuffer();
        short[] dotIdx = new short[nDots * 6];
        for (int i = 0; i < nDots; i++) {
            int v = i * 4, o = i * 6;
            dotIdx[o] = (short) v; dotIdx[o + 1] = (short) (v + 2); dotIdx[o + 2] = (short) (v + 1);
            dotIdx[o + 3] = (short) v; dotIdx[o + 4] = (short) (v + 3); dotIdx[o + 5] = (short) (v + 2);
        }
        ByteBuffer dib = ByteBuffer.allocateDirect(dotIdx.length * 2).order(ByteOrder.nativeOrder());
        dib.asShortBuffer().put(dotIdx);
        dib.rewind();
        dotVb = new VertexBuffer.Builder().vertexCount(nDots * 4).bufferCount(2)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
                .attribute(VertexBuffer.VertexAttribute.UV0, 1, VertexBuffer.AttributeType.FLOAT2, 0, 24)
                .attribute(VertexBuffer.VertexAttribute.UV1, 1, VertexBuffer.AttributeType.FLOAT2, 0, 24)
                .attribute(VertexBuffer.VertexAttribute.COLOR, 1, VertexBuffer.AttributeType.FLOAT4, 8, 24)
                .build(engine);
        ByteBuffer dotAttrBuf = ByteBuffer.allocateDirect(nDots * 4 * 24).order(ByteOrder.nativeOrder());
        java.nio.FloatBuffer daf = dotAttrBuf.asFloatBuffer();
        for (int i = 0; i < nDots * 4; i++) {
            daf.put(0f).put(0f).put(1f).put(1f).put(1f).put(1f);
        }
        dotAttrBuf.rewind();
        dotVb.setBufferAt(engine, 1, dotAttrBuf);
        IndexBuffer dotIb = new IndexBuffer.Builder().indexCount(dotIdx.length)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine);
        dotIb.setBuffer(engine, dib);
        dotsMat = createUnlitBlendMat(null, 0.55f, 0.58f, 0.64f, 0f);
        dotsEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 0f, 0f, 10f, 1f, 40f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, dotVb, dotIb)
                .material(0, dotsMat)
                .priority(6)
                .culling(false).castShadows(false).receiveShadows(false)
                .build(engine, dotsEntity); // in the scene only on the road, see updateDotsMesh
        updateDotsMesh(0f);

        FastMaterialProvider fast = (FastMaterialProvider) materialProvider;
        mapLayer = new MapStageLayer(engine, scene, fast.loadMaterial(context, "mat/map_roads.filamat"), fast.loadMaterial(context, "mat/map_buildings.filamat"),
                fast.loadMaterial(context, "mat/nfs_wall.filamat"), fast.loadMaterial(context, "mat/route_surface.filamat"));
        musicAudio = new MusicVisualizerAudio(context);
        musicLayer = new MusicVisualizerLayer(engine, scene, fast.fxUnlit());
        musicLayer.setRadioMode(vizRadioMode);
        weatherLayer = new WeatherStageLayer(engine, scene, fast.fxUnlit());
        if (pendingWeather != null) weatherLayer.setWeather(pendingWeather);
        if (pendingRoads != null) mapLayer.setRoads(pendingRoads);
        if (pendingWallSet) mapLayer.setWall(pendingWall);
        if (pendingBlockersSet) mapLayer.setBlockers(pendingBlockers);
        if (pendingRouteSet) mapLayer.setRoute(pendingRoute);
        if (pendingBuildings != null) mapLayer.setBuildings(pendingBuildings);
        pendingWallSet = pendingBlockersSet = pendingRouteSet = false;
        pendingRoads = pendingWall = pendingBlockers = pendingBuildings = pendingRoute = null;
    }

    private MusicVisualizerAudio musicAudio;
    private final MusicVisualizerAudio.Snapshot musicSnapshot = new MusicVisualizerAudio.Snapshot();
    private MusicVisualizerLayer musicLayer;
    private WeatherStageLayer weatherLayer;
    private WeatherState pendingWeather = WeatherState.INACTIVE;
    private boolean roadRiskIcy;
    private float roadRiskIcyFrac;
    private volatile boolean musicPlaying;
    private volatile int musicTrackSeed;
    private volatile int musicAccentColor;
    private boolean vizRadioMode;
    private boolean lastHasBounce;
    private float visBounceY, visBouncePitch, visBounceRoll;

    /** Called from the UI thread when Now Playing changes so the 3D music visualizer tracks playback. */
    void setMusicPlayback(boolean playing, int trackSeed, int accentArgb) {
        boolean changed = musicPlaying != playing;
        musicPlaying = playing;
        musicTrackSeed = trackSeed;
        musicAccentColor = accentArgb;
        if (changed && DriveOptions.get(DriveOptions.VISUALIZER)) wake();
    }

    void setAaSpectrum(float[] bands) {
        if (musicAudio != null) musicAudio.setExternalSpectrum(bands);
    }

    /** Updates current weather conditions for the 3D parked-stage weather effects layer. */
    void setWeather(WeatherState state) {
        final WeatherState clean = state != null ? state : WeatherState.INACTIVE;
        onGl(() -> {
            pendingWeather = clean;
            if (weatherLayer != null) {
                weatherLayer.setWeather(clean);
                if (weatherLayer.isActive() || weatherLayer.needsAnimation()) wake();
            } else if (clean.hasStageEffect()) {
                wake();
            }
        });
    }

    /** Enables or disables icy road tinting on the 3D driving map from confirmed ice road hazards. */
    void setRoadRiskIcy(boolean icy) {
        onGl(() -> {
            if (roadRiskIcy == icy) return;
            roadRiskIcy = icy;
            wake();
        });
    }

    /** Enables or disables warm harmonic RF Radio Mode on the 3D music visualizer. */
    void setVisualizerRadioMode(boolean radio) {
        onGl(() -> {
            vizRadioMode = radio;
            if (musicLayer != null) musicLayer.setRadioMode(radio);
            if (radio && musicAudio != null) musicAudio.setEnabled(false);
            if (radio && DriveOptions.get(DriveOptions.VISUALIZER)) wake();
        });
    }

    /** A wedge with hazard stripes up its slope, rising towards +z. Hidden until a stunt wants it. */
    private void buildRamp() {
        Bitmap rb = Bitmap.createBitmap(128, 1, Bitmap.Config.ARGB_8888); // stripes, then the sides' shades
        for (int x = 0; x < 128; x++) {
            rb.setPixel(x, 0, x < 64 ? (x / 8 % 2 == 0 ? 0xffffc414 : 0xff26282b) : x < 96 ? 0xffc08a10 : 0xff80600c);
        }
        rampTex = new Texture.Builder().width(128).height(1).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine);
        TextureHelper.setBitmap(engine, rampTex, 0, rb);
        rb.recycle();
        rampMat = createUnlitBlendMat(rampTex, 1f, 1f, 1f, 1f);

        float w = 0.17f, l = CarArrivals.RAMP_LENGTH, h = CarArrivals.RAMP_HEIGHT, side = 0.62f, back = 0.87f;
        float[][] corners = { // x, y, z, u; each triangle anticlockwise seen from outside
                {-w, 0, 0, 0}, {w, h, l, 0.49f}, {w, 0, 0, 0}, {-w, 0, 0, 0}, {-w, h, l, 0.49f}, {w, h, l, 0.49f},
                {w, 0, 0, side}, {w, h, l, side}, {w, 0, l, side},
                {-w, 0, 0, side}, {-w, 0, l, side}, {-w, h, l, side},
                {w, 0, l, back}, {w, h, l, back}, {-w, h, l, back}, {w, 0, l, back}, {-w, h, l, back}, {-w, 0, l, back}};
        ByteBuffer data = ByteBuffer.allocateDirect(corners.length * 36).order(ByteOrder.nativeOrder());
        FloatBuffer f = data.asFloatBuffer();
        ByteBuffer order = ByteBuffer.allocateDirect(corners.length * 2).order(ByteOrder.nativeOrder());
        for (int i = 0; i < corners.length; i++) {
            float[] c = corners[i];
            f.put(c[0]).put(c[1]).put(c[2]).put(c[3]).put(0.5f).put(1f).put(1f).put(1f).put(1f);
            order.putShort((short) i);
        }
        order.rewind();
        VertexBuffer vb = new VertexBuffer.Builder().vertexCount(corners.length).bufferCount(1)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 36)
                .attribute(VertexBuffer.VertexAttribute.UV0, 0, VertexBuffer.AttributeType.FLOAT2, 12, 36)
                .attribute(VertexBuffer.VertexAttribute.UV1, 0, VertexBuffer.AttributeType.FLOAT2, 12, 36)
                .attribute(VertexBuffer.VertexAttribute.COLOR, 0, VertexBuffer.AttributeType.FLOAT4, 20, 36)
                .build(engine);
        vb.setBufferAt(engine, 0, data);
        IndexBuffer ib = new IndexBuffer.Builder().indexCount(corners.length)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine);
        ib.setBuffer(engine, order);
        rampEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, h / 2, l / 2, w, h / 2, l / 2))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vb, ib)
                .material(0, rampMat)
                // After the shadow and skid marks: neither writes depth, and sorted by distance the
                // shadow was painted over the ramp on one side of the car
                .priority(7)
                .culling(false).castShadows(false).receiveShadows(false)
                .build(engine, rampEntity);
    }

    /** The ramp fades in as it rises out of the floor for its stunt, and goes the same way. */
    private boolean moveRamp(float elapsedMs) {
        float target = rampWanted ? 1f : 0f;
        if (rampUp == target) return false;
        rampUp += Math.signum(target - rampUp) * Math.min(Math.abs(target - rampUp), elapsedMs / 600f);
        if (rampUp > 0f != rampShown) {
            rampShown = rampUp > 0f;
            if (rampShown) scene.addEntity(rampEntity);
            else scene.removeEntity(rampEntity);
        }
        TransformManager tm = engine.getTransformManager();
        Matrix.setIdentityM(mTmp, 0);
        Matrix.translateM(mTmp, 0, rampSide * 0.72f, 0.004f, CarArrivals.RAMP_FROM);
        float up = rampUp * rampUp * (3f - 2f * rampUp);
        Matrix.scaleM(mTmp, 0, 1f, Math.max(0.001f, up), 1f);
        rampMat.setParameter("baseColorFactor", up, up, up, up); // premultiplied: all four fade together
        tm.setTransform(tm.getInstance(rampEntity), mTmp);
        return true;
    }

    private void buildSkids() {
        Bitmap kb = Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888); // across a mark: soft sides, tread
        for (int x = 0; x < 32; x++) {
            float side = Math.min(1f, Math.min(x, 31 - x) / 6f);
            kb.setPixel(x, 0, Color.argb(Math.round(255 * side * (x % 8 < 2 ? 0.7f : 1f)), 255, 255, 255));
        }
        skidTex = new Texture.Builder().width(32).height(1).levels(1)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.SRGB8_A8).build(engine);
        TextureHelper.setBitmap(engine, skidTex, 0, kb);
        kb.recycle();
        skidMat = createUnlitBlendMat(skidTex, 0f, 0f, 0f, 0f);

        ByteBuffer attributes = ByteBuffer.allocateDirect(MARKS * 4 * 24).order(ByteOrder.nativeOrder());
        FloatBuffer af = attributes.asFloatBuffer();
        ByteBuffer indices = ByteBuffer.allocateDirect(MARKS * 6 * 2).order(ByteOrder.nativeOrder());
        ShortBuffer ix = indices.asShortBuffer();
        for (int i = 0; i < MARKS; i++) {
            for (int c = 0; c < 4; c++) af.put(c == 1 || c == 2 ? 1f : 0f).put(0.5f).put(1f).put(1f).put(1f).put(1f);
            int v = i * 4;
            ix.put((short) v).put((short) (v + 2)).put((short) (v + 1)).put((short) v).put((short) (v + 3)).put((short) (v + 2));
        }
        skidVb = new VertexBuffer.Builder().vertexCount(MARKS * 4).bufferCount(2)
                .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
                .attribute(VertexBuffer.VertexAttribute.UV0, 1, VertexBuffer.AttributeType.FLOAT2, 0, 24)
                .attribute(VertexBuffer.VertexAttribute.UV1, 1, VertexBuffer.AttributeType.FLOAT2, 0, 24)
                .attribute(VertexBuffer.VertexAttribute.COLOR, 1, VertexBuffer.AttributeType.FLOAT4, 8, 24)
                .build(engine);
        skidVb.setBufferAt(engine, 1, attributes);
        skidBuf = ByteBuffer.allocateDirect(MARKS * 4 * 12).order(ByteOrder.nativeOrder()).asFloatBuffer();
        skidVb.setBufferAt(engine, 0, skidBuf); // all quads empty
        IndexBuffer ib = new IndexBuffer.Builder().indexCount(MARKS * 6)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine);
        ib.setBuffer(engine, indices);
        skidEntity = EntityManager.get().create();
        new RenderableManager.Builder(1)
                .boundingBox(new Box(0f, 0f, 0f, 30f, 1f, 30f))
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, skidVb, ib)
                .material(0, skidMat)
                .priority(1)
                .culling(false).castShadows(false).receiveShadows(false)
                .build(engine, skidEntity); // joins the scene with its first mark
    }

    /** Puts an entity in the scene or takes it out, so that nothing unseen is walked over and drawn each frame. */
    private boolean inScene(int entity, boolean wanted, boolean now) {
        if (entity == 0 || wanted == now) return now;
        if (wanted) scene.addEntity(entity);
        else scene.removeEntity(entity);
        return wanted;
    }

    private void clearSkids() {
        skidInScene = inScene(skidEntity, false, skidInScene);
        for (int i = 0; i < MARKS * 12; i++) skidBuf.put(i, 0f);
        skidBuf.position(0);
        skidVb.setBufferAt(engine, 0, skidBuf);
        skidCount = skidNext = 0;
        skidAgeMs = skidShown = 0f;
    }

    /** Draws on the floor where the sliding tyres have been, up to the given sample of the move. */
    private void laySkids(int upTo) {
        boolean added = false;
        for (; skidSample <= upTo; skidSample++) {
            CarArrivals.Sample p = move.samples.get(skidSample);
            float sin = (float) Math.sin(p.h), cos = (float) Math.cos(p.h);
            for (int w = 0; w < 4; w++) {
                if (!(w < 2 ? p.slideFront : p.slideRear)) {
                    skidding[w] = false;
                    continue;
                }
                float across = w % 2 == 0 ? 0.72f : -0.72f, along = w < 2 ? 1.221f : -1.221f;
                float x = p.x + across * cos + along * sin, z = p.z - across * sin + along * cos;
                float dx = x - skidEnd[w][0], dz = z - skidEnd[w][1], length = (float) Math.hypot(dx, dz);
                if (skidding[w]) {
                    if (length < 0.06f) continue;
                    float sx = 0.095f * dz / length, sz = -0.095f * dx / length, fromX = skidEnd[w][0], fromZ = skidEnd[w][1];
                    int base = skidNext * 12;
                    skidBuf.put(base, fromX - sx);
                    skidBuf.put(base + 1, 0.003f);
                    skidBuf.put(base + 2, fromZ - sz);
                    skidBuf.put(base + 3, fromX + sx);
                    skidBuf.put(base + 4, 0.003f);
                    skidBuf.put(base + 5, fromZ + sz);
                    skidBuf.put(base + 6, x + sx);
                    skidBuf.put(base + 7, 0.003f);
                    skidBuf.put(base + 8, z + sz);
                    skidBuf.put(base + 9, x - sx);
                    skidBuf.put(base + 10, 0.003f);
                    skidBuf.put(base + 11, z - sz);
                    skidNext = (skidNext + 1) % MARKS; // when full, the oldest make way
                    skidCount = Math.min(skidCount + 1, MARKS);
                    added = true;
                }
                skidding[w] = true;
                skidEnd[w][0] = x;
                skidEnd[w][1] = z;
            }
        }
        if (added) {
            skidBuf.position(0);
            skidVb.setBufferAt(engine, 0, skidBuf);
            skidInScene = inScene(skidEntity, true, skidInScene);
        }
    }

    private String findModelAsset() throws java.io.IOException {
        String[] files = context.getAssets().list("model");
        if (files == null) return null;
        java.util.Arrays.sort(files);
        String fallback = null;
        for (String name : files) {
            if (!name.toLowerCase(java.util.Locale.US).endsWith(".glb")) continue;
            if ("car.glb".equalsIgnoreCase(name)) return "model/" + name;
            if (fallback == null) fallback = "model/" + name;
        }
        return fallback;
    }

    private void loadModelAsync(Consumer<Bitmap> onGhost) {
        new Thread(() -> {
            prepareGhost(onGhost);
            try {
                String assetPath = findModelAsset();
                if (assetPath == null) {
                    Log.w(TAG, "No .glb model found in assets/model/");
                    return;
                }
                try (InputStream in = context.getAssets().open(assetPath)) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                    byte[] bytes = baos.toByteArray();
                    ByteBuffer bb = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
                    bb.put(bytes);
                    bb.rewind();
                    HomeActivity.mark("car: GLB read");
                    // The gear can change while Filament loads. Prepare both entrances
                    // here so the render thread never simulates physics or reads prefs.
                    String name = CarArrivals.pickMove(context);
                    CarArrivals.Move arrival = CarArrivals.build(name);
                    CarArrivals.Move reverse = "roll".equals(name) ? arrival : CarArrivals.build("roll");
                    gl.post(() -> {
                        startupArrival = arrival;
                        startupReverse = reverse;
                        modelBytes = bb;
                        loadWhenShown();
                    });
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to load GLB", e);
            }
        }, "GlbLoader").start();
    }

    private void onModelBytesLoaded(ByteBuffer bb) {
        if (engine == null) return;
        HomeActivity.mark("car: model parse begins");
        asset = assetLoader.createAsset(bb);
        if (asset == null) return;
        HomeActivity.mark("car: model parsed");
        resourceLoader.loadResources(asset);
        asset.releaseSourceData();
        int[] entities = asset.getEntities();
        RenderableManager rm = engine.getRenderableManager();
        for (int e : entities) {
            if (rm.hasComponent(e)) {
                int ri = rm.getInstance(e);
                rm.setCastShadows(ri, false);
                rm.setReceiveShadows(ri, false);
                rm.setFogEnabled(ri, false);
                rm.setScreenSpaceContactShadows(ri, false);
            }
        }
        scene.addEntities(entities);
        HomeActivity.mark("car: resources loaded");

        rootEntity = asset.getRoot();
        chassisEntity = asset.getFirstEntityByName("chassis");
        antennaEntity = asset.getFirstEntityByName("antenna");
        if (antennaEntity != 0) {
            TransformManager tm = engine.getTransformManager();
            tm.getTransform(tm.getInstance(antennaEntity), antennaRest);
        }
        steerFL = asset.getFirstEntityByName("steer_FL");
        steerFR = asset.getFirstEntityByName("steer_FR");
        wheelFL = asset.getFirstEntityByName("wheel_FL");
        wheelFR = asset.getFirstEntityByName("wheel_FR");
        wheelRL = asset.getFirstEntityByName("wheel_RL");
        wheelRR = asset.getFirstEntityByName("wheel_RR");

        animator = asset.getInstance().getAnimator();
        java.util.Arrays.fill(lastAppliedOpened, -1f);
        for (int i = 0; i < CLIP_NAMES.length; i++) {
            clipIdx[i] = -1;
            for (int c = 0; c < animator.getAnimationCount(); c++) {
                if (CLIP_NAMES[i].equals(animator.getAnimationName(c))) {
                    clipIdx[i] = c;
                    clipDur[i] = animator.getAnimationDuration(c);
                    break;
                }
            }
        }

        // Collect lamp MaterialInstances + number_plate + headlight cover
        plateMats.clear();
        lampMats.clear();
        lampColors.clear();
        indLeftOpaque.clear();
        indRightOpaque.clear();
        for (MaterialInstance mi : asset.getInstance().getMaterialInstances()) {
            String name = mi.getName();
            if ("number_plate".equals(name)) {
                plateMats.add(mi);
            } else if ("lamp_cover".equals(name)) {
                // Tone down the headlight cover's studio glare so internal indicators stay crisp
                mi.setParameter("baseColorFactor", 0.08f, 0.10f, 0.12f, 0.03f);
                mi.setParameter("roughnessFactor", 0.42f);
            } else if (name.startsWith("light_")) {
                lampMats.computeIfAbsent(name, k -> new ArrayList<>()).add(mi);
                lampColors.computeIfAbsent(name, CarStageView::defaultLampColor);
                mi.setParameter("emissiveFactor", 0f, 0f, 0f);
                if (mi.getMaterial().getBlendingMode() == Material.BlendingMode.OPAQUE) {
                    if ("light_indicator_left".equals(name)) indLeftOpaque.add(mi);
                    else if ("light_indicator_right".equals(name)) indRightOpaque.add(mi);
                }
            }
        }

        setPlateOnGl(pendingPlate);
        syncAccessoriesOnGl();

        // Start entrance unless already driving
        if (!driving) {
            reversingAtStart = reverseOn;
            move = reverseOn ? startupReverse : startupArrival;
            stand = standAim = move.back;
            if (!Float.isNaN(move.view)) yaw = targetYaw = move.view;
            if (reverseOn) { // seen from above at once, not swinging there while the driver backs
                yaw = targetYaw = homeYaw();
                lift = targetLift = homeLift();
            }
            low = 0f;
            place(move.samples.get(0));
        } else {
            settle();
            yaw = targetYaw;
            road = 1f;
            for (int i = 0; i < DOOR_KEYS.length; i++) opened[i] = doors[i] ? 1f : 0f;
            atEase = showing() ? 0f : 1f;
            high = climb = (doors[0] && doors[1]) ? 1f : 0f;
            place(null);
        }
        if (doors[8]) { // roof already open at start
            for (int i = 4; i <= 8; i++) opened[i] = 1f;
        }
        applyAnimations();
        applyLights(0, 0f);
        HomeActivity.mark("car: model set up");
        wake();
    }

    private static float[] defaultLampColor(String name) {
        if (name.startsWith("light_indicator")) return new float[]{1f, 0.14f, 0f}; // pure amber: bright green washes to white under ACES
        if ("light_tail".equals(name) || "light_brake".equals(name) || "light_fog_rear".equals(name))
            return new float[]{1f, 0.012f, 0.006f}; // a purer red: bright ones turn orange on screen
        return new float[]{1f, 0.96f, 0.9f};
    }

    void setPlate(String plate) {
        onGl(() -> setPlateOnGl(plate));
    }

    private void setPlateOnGl(String plate) {
        pendingPlate = PlateRenderer.format(plate);
        if (!plateMats.isEmpty() && !pendingPlate.equals(currentPlate)) {
            String requested = currentPlate = pendingPlate;
            plateWorker.execute(() -> {
                // Skip superseded keystrokes before rasterizing and again before upload.
                if (!requested.equals(currentPlate)) return;
                Bitmap bitmap = PlateRenderer.renderBitmap(requested);
                if (!gl.post(() -> {
                    if (requested.equals(currentPlate)) {
                        plateTex = PlateRenderer.upload(engine, plateMats, plateTex, bitmap);
                    } else bitmap.recycle();
                })) bitmap.recycle();
            });
            wake();
        }
    }

    void setRideHeight(int frontMm, int rearMm) {
        onGl(() -> setRideHeightOnGl(frontMm, rearMm));
    }

    private void setRideHeightOnGl(int frontMm, int rearMm) {
        if (rideFrontMm == frontMm && rideRearMm == rearMm) return;
        rideFrontMm = frontMm;
        rideRearMm = rearMm;
        if (asset != null && move == null) place(null);
        wake();
    }

    void onEvent(String type, String value) {
        onGl(() -> onEventOnGl(type, value));
    }

    private void onEventOnGl(String type, String value) {
        switch (type) {
            case "lights":
                lightsOn = "1".equals(value);
                if (asset != null && move == null) place(null); // the pools of light on the floor
                wake();
                break;
            case "reverse": {
                boolean next = "1".equals(value);
                if (next != reverseOn) {
                    follow(speedKmh, next, doors);
                    reverseOn = next;
                    retarget();
                }
                break;
            }
            case "speed": {
                float s;
                try {
                    s = Float.parseFloat(value);
                } catch (NumberFormatException ignored) {
                    break;
                }
                boolean prevDriving = driving;
                speedKmh = s < 3f ? 0f : s;
                hasSpeed = true;
                boolean flipped = follow(speedKmh, reverseOn, doors);
                boolean needsHeal = driving && !reverseOn && !looking && !isDragging && spin == 0f
                        && pendingYaw == 0f && catchSpin == 0f && move == null
                        && (targetYaw != homeYaw() || targetLift != homeLift());
                if (flipped || needsHeal) {
                    retarget();
                }
                if (flipped || needsHeal || driving || prevDriving || road > 0.01f || speedKmh > 0f) {
                    wake();
                }
                break;
            }
            case "frame": {
                float t = MapStageLayer.outsideTempFromFrame(value);
                if (!Float.isNaN(t) && t != outsideTempC) {
                    outsideTempC = t;
                    wake();
                }
                if (decodeDoors(value)) {
                    boolean flipped = follow(speedKmh, reverseOn, doors);
                    if (flipped || !stunt) retarget();
                    wake();
                }
                break;
            }
            case "doors": {
                try {
                    JSONObject o = new JSONObject(value);
                    for (int i = 0; i < DOOR_KEYS.length; i++) {
                        if (o.has(DOOR_KEYS[i])) doors[i] = o.getBoolean(DOOR_KEYS[i]);
                    }
                    boolean flipped = follow(speedKmh, reverseOn, doors);
                    if (flipped || !stunt) retarget();
                    wake();
                } catch (Exception ignored) {}
                break;
            }
            case "lamps": {
                try {
                    JSONObject o = new JSONObject(value);
                    if (o.has("brake")) lampBrake = o.getBoolean("brake");
                    if (o.has("fogFront")) lampFogF = o.getBoolean("fogFront");
                    if (o.has("fogRear")) lampFogR = o.getBoolean("fogRear");
                    if (o.has("indicatorLeft")) lampIndL = o.getBoolean("indicatorLeft");
                    if (o.has("indicatorRight")) lampIndR = o.getBoolean("indicatorRight");
                    wake();
                } catch (Exception ignored) {}
                break;
            }
        }
    }

    private boolean decodeDoors(String hex) {
        if (hex == null || hex.length() < 34) return false;
        int b10;
        try {
            b10 = Integer.parseInt(hex.substring(26, 28), 16);
        } catch (NumberFormatException ignored) {
            return false;
        }
        boolean fl = (b10 & 0x40) != 0, fr = (b10 & 0x80) != 0;
        boolean boot = (b10 & 0x08) != 0, bonnet = (b10 & 0x04) != 0;
        boolean changed = fl != doors[0] || fr != doors[1] || bonnet != doors[2] || boot != doors[3];
        doors[0] = fl; doors[1] = fr; doors[2] = bonnet; doors[3] = boot;
        return changed;
    }

    void onPointer(int action, float x, float y) {
        if (action == MotionEvent.ACTION_MOVE) {
            boolean post;
            synchronized (pointerLock) {
                pendingMoveX = x;
                pendingMoveY = y;
                post = !movePosted;
                movePosted = true;
            }
            if (post) gl.post(drainMoveTask);
            return;
        }
        onGl(() -> {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                drainPendingMoveOnGl();
            } else {
                synchronized (pointerLock) {
                    movePosted = false;
                }
            }
            onPointerOnGl(action, x, y);
        });
    }

    private void drainPendingMoveOnGl() {
        float mx, my;
        synchronized (pointerLock) {
            if (!movePosted) return;
            mx = pendingMoveX;
            my = pendingMoveY;
            movePosted = false;
        }
        onPointerOnGl(MotionEvent.ACTION_MOVE, mx, my);
    }

    private void onPointerOnGl(int action, float x, float y) {
        // Not on a moving car: a drag that happens to start by its antenna is meant for the view
        if (action == MotionEvent.ACTION_DOWN && move == null && onAntenna(x, y)) {
            grabAntenna(x, y);
            return;
        }
        if (antennaHeld) {
            if (action == MotionEvent.ACTION_MOVE) pullAntenna(x, y);
            else releaseAntenna();
            return;
        }
        if (action == MotionEvent.ACTION_UP && isDragging) tap(x, y);
        if (action == MotionEvent.ACTION_DOWN) {
            downX = x; downY = y;
            caughtSpin = spin != 0f;
            catchSpin = spin; // a spinning view is slowed under the finger, not stopped dead
            strayed = false;
            downAtMs = System.currentTimeMillis();
            isDragging = true;
            dragX = x; dragY = y;
            movedAtMs = System.currentTimeMillis();
            spin = 0f;
            pendingYaw = 0f;
            targetYaw = yaw;
            targetLift = lift;
            gl.removeCallbacks(returnTask);
            notifyCameraOverride();
        } else if (action == MotionEvent.ACTION_MOVE && isDragging) {
            if (Math.hypot(x - downX, y - downY) > 8) {
                if (!strayed) {
                    strayed = true;
                    looking = true;
                    catchSpin = 0f; // the finger has taken hold: the view follows it from here
                    settledFrames = 0;
                    setAaSamples((driving && !phoneLinked) ? AA_SAMPLES_DRIVING : 0);
                    reportBusy(true, System.nanoTime());
                    notifyCameraOverride();
                }
            }
            if (strayed) {
                float turned = -(x - dragX) * 0.008f;
                long now = System.currentTimeMillis();
                float dt = Math.max(now - movedAtMs, 4L);
                // The speed it will carry on at when let go: smoothed over the last ~50 ms, by how long each
                // step took, so that uneven touch events do not make the throw uneven
                float blend = 1f - (float) Math.exp(-dt / 50f);
                spin = Math.max(-0.02f, Math.min(spin + (turned / dt - spin) * blend, 0.02f));
                movedAtMs = now;
                pendingYaw += turned; // eased in by the frame loop, not taken in jumps
                dragX = x;
                targetLift = Math.max(-0.25f, Math.min(targetLift + (y - dragY) * 0.006f, 1.1f)); // eased towards, see the frame
                dragY = y;
                wake();
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (!isDragging) return;
            isDragging = false;
            if (System.currentTimeMillis() - movedAtMs > 80) spin = 0f;
            if (spin != 0f) {
                wake();
            } else if (looking) {
                scheduleReturn();
            } else {
                // Brief tap without dragging must never leave targetYaw frozen away from homeYaw
                targetYaw = homeYaw();
                targetLift = homeLift();
                wake();
            }
            notifyCameraOverride();
        }
    }

    /** Easter egg: a tap on the car makes it show off. */
    private void tap(float x, float y) {
        // Not a drag, a long press, or the touch that stops a spinning view
        if (caughtSpin || strayed || System.currentTimeMillis() - downAtMs > 300 || Math.hypot(x - downX, y - downY) > 8) return;
        if (onCar(x, y)) showOff();
    }

    /** Where a point in the world appears on screen. */
    private float[] onScreen(float wx, float wy, float wz) {
        float[] at = new float[4];
        Matrix.multiplyMV(at, 0, camera.getViewMatrix((float[]) null), 0, new float[]{wx, wy, wz, 1f}, 0);
        float focal = viewH / 2f / (float) Math.tan(Math.toRadians(shownFov / 2));
        // The middle of what is drawn: the viewport, which starts after the rail (updateCameraProjection).
        // It used to be taken as the middle of the surface less the side panel, 44 px too far left, and a
        // finger that was on the antenna, or on the car, was on its right side as far as this knew
        float centre = vpX >= 0 ? vpX + vpW / 2f : (viewW - asideWidth * viewW / 1024f) / 2f;
        return new float[]{
                centre + focal * at[0] / -at[2],
                (viewH - dockOffset * viewH / 600f) / 2f - focal * at[1] / -at[2]};
    }

    /** Whether the point is near enough to the antenna for a finger, which is far thicker than it is. */
    private boolean onAntenna(float x, float y) {
        if (antennaEntity == 0) return false;
        TransformManager tm = engine.getTransformManager();
        float[] world = tm.getWorldTransform(tm.getInstance(antennaEntity), (float[]) null);
        float[] foot = new float[4], tip = new float[4];
        Matrix.multiplyMV(foot, 0, world, 0, new float[]{0f, 0f, 0f, 1f}, 0);
        Matrix.multiplyMV(tip, 0, world, 0, new float[]{0f, 0.37f, -0.56f, 1f}, 0);
        float[] a = onScreen(foot[0], foot[1], foot[2]), b = onScreen(tip[0], tip[1], tip[2]);
        float dx = b[0] - a[0], dy = b[1] - a[1];
        float along = Math.max(0f, Math.min(((x - a[0]) * dx + (y - a[1]) * dy) / Math.max(1f, dx * dx + dy * dy), 1f));
        return Math.hypot(x - a[0] - dx * along, y - a[1] - dy * along) < 44f * viewH / 600f; // a finger, not a hair
    }

    /** Takes hold of the antenna: it then bends after the finger instead of the view turning. */
    private void grabAntenna(float x, float y) {
        antennaHeld = true;
        antennaPulled = false;
        antennaMs = -1f;
        antennaBend = 0f;
        downX = x; downY = y;
        TransformManager tm = engine.getTransformManager();
        tm.setTransform(tm.getInstance(antennaEntity), antennaRest);
        float[] world = tm.getWorldTransform(tm.getInstance(antennaEntity), (float[]) null);
        float[] foot = onScreen(world[12], world[13], world[14]);
        antennaFoot[0] = foot[0];
        antennaFoot[1] = foot[1];
        grabAngle = (float) Math.atan2(y - foot[1], x - foot[0]);
        // Bend about the line of sight, so that on screen it goes where the finger goes. This is that
        // line, from the antenna to the camera, in the antenna's own coordinates.
        float[] eye = camera.getPosition((float[]) null);
        float dx = eye[0] - world[12], dy = eye[1] - world[13], dz = eye[2] - world[14];
        float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        for (int i = 0; i < 3; i++) {
            bendAxis[i] = (world[i * 4] * dx + world[i * 4 + 1] * dy + world[i * 4 + 2] * dz) / length;
        }
        wake();
    }

    private void pullAntenna(float x, float y) {
        if (!antennaPulled && Math.hypot(x - downX, y - downY) < 12) return;
        antennaPulled = true;
        double turned = Math.atan2(y - antennaFoot[1], x - antennaFoot[0]) - grabAngle;
        turned = Math.atan2(Math.sin(turned), Math.cos(turned));
        // The screen's angles run clockwise, a rotation seen from the camera the other way
        antennaBend = (float) Math.max(-70, Math.min(-Math.toDegrees(turned), 70));
        antennaBend = bendAntenna(antennaBend); // so that it springs back from where it stopped
        wake();
    }

    /** Let go: it springs back. One that was only touched swings as from a flick. */
    private void releaseAntenna() {
        antennaHeld = false;
        antennaMs = 0f;
        wake();
    }

    /** As far towards `degrees` as it gets before the roof is in the way. */
    private float bendAntenna(float degrees) {
        float[] rod = {0f, 0.37f, -0.56f, 0f}, bent = new float[4];
        float lowest = 0.17f * (float) Math.hypot(0.37, 0.56); // 10 degrees up from flat
        float reached = 0f;
        System.arraycopy(antennaRest, 0, mTmp, 0, 16);
        while (reached != degrees) {
            float next = reached + Math.max(-2f, Math.min(degrees - reached, 2f));
            System.arraycopy(antennaRest, 0, mTmp2, 0, 16);
            Matrix.rotateM(mTmp2, 0, next, bendAxis[0], bendAxis[1], bendAxis[2]);
            Matrix.multiplyMV(bent, 0, mTmp2, 0, rod, 0);
            if (bent[1] < lowest) break;
            System.arraycopy(mTmp2, 0, mTmp, 0, 16);
            reached = next;
        }
        TransformManager tm = engine.getTransformManager();
        tm.setTransform(tm.getInstance(antennaEntity), mTmp);
        return reached;
    }

    /** Whips about its foot, dying away. */
    private void swingAntenna(float elapsedMs) {
        antennaMs += elapsedMs;
        float t = antennaMs / 1000f;
        float fade = t < 1.6f ? (float) Math.exp(-t / 0.5f) * (1f - t / 1.6f) : 0f;
        if (antennaPulled) {
            bendAntenna(antennaBend * fade * (float) Math.cos(2 * Math.PI * 4 * t));
        } else {
            System.arraycopy(antennaRest, 0, mTmp, 0, 16);
            Matrix.rotateM(mTmp, 0, 25f * fade * (float) Math.sin(2 * Math.PI * 4 * t), 0f, 0f, 1f);
            Matrix.rotateM(mTmp, 0, 12f * fade * (float) Math.sin(2 * Math.PI * 3 * t), 1f, 0f, 0f);
            TransformManager tm = engine.getTransformManager();
            tm.setTransform(tm.getInstance(antennaEntity), mTmp);
        }
        if (t >= 1.6f) antennaMs = -1f;
    }

    /** Whether the point is within the box around the parked car (including any open doors), as it appears on screen. */
    private boolean onCar(float x, float y) {
        float xMin = doors[1] ? -1.45f : -0.85f;
        float xMax = doors[0] ? 1.45f : 0.85f;
        float yMax = (doors[2] || doors[3]) ? 1.65f : 1.35f;
        float left = Float.MAX_VALUE, top = Float.MAX_VALUE, right = -Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            float[] at = onScreen((i & 1) == 0 ? xMin : xMax, (i & 2) == 0 ? 0f : yMax, (i & 4) == 0 ? -1.9f : 1.9f);
            left = Math.min(left, at[0]); right = Math.max(right, at[0]);
            top = Math.min(top, at[1]); bottom = Math.max(bottom, at[1]);
        }
        return x >= left && x <= right && y >= top && y <= bottom;
    }

    /** Only when parked (doors may be open); driving off or reversing cuts it short, like the entrance. */
    private void showOff() {
        if (!CameraLogic.canStartStunt(asset != null, arrived, move != null, driving, reverseOn, speedKmh)) return;
        gl.removeCallbacks(returnTask);
        int next = new Random().nextInt(CarArrivals.STUNTS.length - (lastStunt < 0 ? 0 : 1));
        if (lastStunt >= 0 && next >= lastStunt) next++; // never the same one twice running
        lastStunt = next;
        move = CarArrivals.stunt(CarArrivals.STUNTS[next]);
        stunt = true;
        looking = false;
        pendingYaw = 0f;
        catchSpin = 0f;
        spin = 0f;
        skidSample = 0; // marks already there stay, and the new ones join them
        for (int w = 0; w < 4; w++) skidding[w] = false;
        arrivalMs = cutMs = 0f;
        rampWanted = move.rampSide != 0f;
        if (rampWanted) rampSide = move.rampSide;
        cut = reversingAtStart = false;
        facing = false; // as in the entrance: the camera stands back, and comes home near the end
        wake();
    }

    private void scheduleReturn() {
        gl.removeCallbacks(returnTask);
        gl.postDelayed(returnTask, (driving || speedKmh > 0) ? 4000 : 8000);
    }

    private boolean showing() {
        return CameraLogic.isShowingDoors(facing, stunt, reverseOn, driving,
                doors[0] || doors[1] || doors[2] || doors[3]);
    }

    private float homeYaw() {
        boolean show = showing();
        return CameraLogic.homeYaw(reverseOn, driving, show, show ? openYaw() : PARKED_YAW,
                facing, move != null, move != null ? move.view : Float.NaN);
    }

    private float homeLift() {
        return CameraLogic.homeLift(reverseOn);
    }

    private float openYaw() {
        return CameraLogic.openYaw(doors[0], doors[1], doors[2], doors[3]);
    }

    private void retarget() {
        gl.removeCallbacks(returnTask);
        isDragging = false;
        pendingYaw = 0f;
        catchSpin = 0f;
        spin = 0f;
        targetYaw = homeYaw();
        targetLift = homeLift();
        looking = false;
        notifyCameraOverride();
        wake();
    }

    private void settle() {
        arrived = facing = true;
        retarget();
    }

    private boolean follow(float spd, boolean rev, boolean[] d) {
        boolean was = driving;
        boolean ajar = d[0] || d[1] || d[2] || d[3];
        boolean driveAllowed = debugMap || DriveOptions.shouldEnterDriveMode(navInfo, phoneLinked);
        driving = CameraLogic.followDriving(was, spd, rev, reverseOn, ajar, driveAllowed);
        // Repeated stationary GPS and navigation packets must not restart the ten seconds.
        boolean shouldStop = !debugMap && CameraLogic.shouldScheduleStop(driving, spd);
        if (shouldStop != stopPending) {
            stopPending = shouldStop;
            if (shouldStop) gl.postDelayed(stopTask, 10_000L);
            else gl.removeCallbacks(stopTask);
        }
        if (driving != was) {
            notifyDriving();
            if (!driving) notifyCameraOverride();
        }
        return driving != was;
    }


    /** Plays the entrance drive-in again when the head unit wakes from sleep. */
    void replayArrival() {
        replayArrival(null);
    }

    /**
     * Plays the entrance drive-in again using an optional off-thread precomputed move so neither the
     * main thread nor the GL render thread pays for physics simulation or SharedPreferences I/O.
     */
    void replayArrival(CarArrivals.Move precomputed) {
        if (precomputed != null) {
            onGl(() -> startReplayArrivalOnGl(precomputed));
            return;
        }
        onGl(() -> {
            if (!CameraLogic.shouldReplayArrival(asset != null, reverseOn, driving, speedKmh)) return;
            // Build off the GL thread so physics + SharedPreferences never stall frame cadence.
            new Thread(() -> {
                CarArrivals.Move built = CarArrivals.build(CarArrivals.pickMove(context));
                onGl(() -> startReplayArrivalOnGl(built));
            }, "206ArrivalBuild").start();
        });
    }

    private void startReplayArrivalOnGl(CarArrivals.Move nextMove) {
        if (nextMove == null || !CameraLogic.shouldReplayArrival(asset != null, reverseOn, driving, speedKmh)) return;
        gl.removeCallbacks(returnTask);
        arrived = facing = cut = stunt = reversingAtStart = false;
        moveBrake = moveReverse = false;
        arrivalMs = cutMs = 0f;
        spin = pendingYaw = catchSpin = turning = 0f;
        panX = panZ = panAimX = panAimZ = 0f;
        looking = false;
        settledFrames = 0;
        notifyCameraOverride();
        if (musicLayer != null) musicLayer.reset();
        // Switch from 4x MSAA to motion MSAA directly before frame 0 so wake arrival never double-switches 4 -> 0 -> 2.
        setAaSamples(phoneLinked ? 0 : AA_SAMPLES_DRIVING);
        move = nextMove;
        stand = standAim = move.back;
        if (!Float.isNaN(move.view)) yaw = targetYaw = move.view;
        lift = targetLift = 0f;
        low = 0f;
        // Hold at pose 0 for 2 rendered frames while PowerVR GPU & SurfaceFlinger settle after wake.
        arrivalHoldFrames = 2;
        freshWakeFrame = true;
        place(move.samples.get(0));
        wake();
    }

    /** Runs the frame rate comparison, see Bench. */
    void bench() {
        onGl(this::benchOnGl);
    }

    private void benchOnGl() {
        if (bench != null || asset == null) return;
        setAaSamples(0); // the frame rate it measures is that of the car in motion
        bench = new Bench(this);
        wake();
    }

    void setDebugPanX(float x) {
        onGl(() -> { debugPanX = x; wake(); });
    }

    /**
     * A GPS fix. {@code speedMps} is the fix's own speed, -1 if it has none; the bearing is only believed while
     * moving: at a walk or standing still GPS makes one up.
     */
    void setLocation(double lat, double lon, float accuracyM, float bearingDeg, boolean hasBearing, float speedMps, long elapsedMs) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) return;
        if (mapStore != null) mapStore.updatePosition(lat, lon);
        double xm = MvtDecoder.lonToXm(lon);
        double ym = MvtDecoder.latToYm(lat);
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(lat)));
        float effSpeed = speedMps >= 0f ? speedMps : continuousSpeedMps;
        boolean bearingOk = hasBearing && effSpeed >= 2f && (accuracyM <= 0f || accuracyM <= 20f);
        onGl(() -> {
            targetCarXm = xm;
            targetCarYm = ym;
            targetCosLat = cosLat;
            gpsAccuracyM = accuracyM > 0f ? accuracyM : 999f;
            gpsSpeedMps = speedMps;
            gpsFixElapsedMs = elapsedMs;
            if (bearingOk) {
                targetHeadingDeg = bearingDeg;
                headingElapsedMs = elapsedMs;
            }
            hasGpsFix = true;
            // no speed from the car (CAN), or stale speedKmh: keep driving mode synced with live speed
            float wakeSpeed = speedMps >= 0f ? speedMps : continuousSpeedMps;
            boolean flipped = false;
            if (wakeSpeed >= 5f / 3.6f && (speedMps >= 0f || continuousSpeedMps >= 0f)
                    && (continuousSpeedMps >= 0f || accuracyM <= 0f || accuracyM <= 25f)) {
                float wakeKmh = wakeSpeed * 3.6f;
                if (!hasSpeed || speedKmh < 3f) {
                    speedKmh = wakeKmh;
                    hasSpeed = true;
                }
                flipped = follow(wakeKmh, reverseOn, doors);
                if (flipped) retarget();
            }
            track.onFix(xm, ym, bearingDeg, bearingOk, accuracyM, speedMps, elapsedMs);
            pushGuidance();
            if (flipped || driving || debugMap || road > 0.01f || speedKmh > 0f) wake();
        });
    }

    /** The car's speed on the map, m/s (the road-following track's, else the plain reading). */
    float speedMps() {
        return hasSmoothPos ? track.speed() : speedKmh / 3.6f;
    }

    private float trackSpeedNow() {
        return track.speed();
    }

    /** Debug: the roads the map is built from now, or null. */
    MapTileStore.Snapshot currentSnapshot() {
        return mapStore != null ? mapStore.currentSnapshot() : null;
    }

    void routeTestOffline(boolean on) {
        NavMatcher.BLOCKERS = on ? DriveOptions.raw(DriveOptions.BLOCKERS) : DriveOptions.get(DriveOptions.BLOCKERS);
        mapStore.setOfflineOnly(on);
    }

    private boolean driveOpt(int opt) {
        return debugMap ? DriveOptions.raw(opt) : DriveOptions.get(opt);
    }
    int missingRouteTiles(double[][] points) { return mapStore.missingRouteTiles(points); }

    private volatile long testShownOut, testHiddenOut, testWrongOut;
    private float[] testRoute;
    private double testOriginX, testOriginY, testCos;
    private long testShown, testHidden, testWrong;
    private NavMatcher.GuidanceWall lastCheckedWall;
    private boolean testWallWrong;
    private long lastRoadDistCheckMs;
    private final DriveCam.Planner overviewPlanner = (cam, dist) -> planOverview(cam, dist);
    private static final DriveCam.Planner OVERVIEW_NONE = (cam, dist) -> false;

    void beginRouteStats(RouteReplay route) {
        onGl(() -> {
            continuousSpeedMps = -1f;
            track.reset();
            wallGate.reset();
            blockerGate.reset();
            routeGate.reset();
            wallOffPath = 999f;
            blockerOffPath = 999f;
            routeOffPath = 999f;
            hasSmoothPos = false;
            smoothHeadingDeg = Float.NaN;
            prevSmoothHeadingDeg = Float.NaN;
            smoothYawRateDegS = 0f;
            testRoute = route.sim.route.clone();
            testOriginX = route.originXm; testOriginY = route.originYm; testCos = route.cosLat;
            testShown = testHidden = testWrong = 0;
            lastCheckedWall = null;
            testWallWrong = false;
            testShownOut = testHiddenOut = testWrongOut = 0;
        });
    }
    void endRouteStats() {
        onGl(() -> {
            continuousSpeedMps = -1f;
            testRoute = null;
            track.reset();
            wallGate.reset();
            blockerGate.reset();
            routeGate.reset();
            wallOffPath = 999f;
            blockerOffPath = 999f;
            routeOffPath = 999f;
            hasSmoothPos = false;
            smoothHeadingDeg = Float.NaN;
            prevSmoothHeadingDeg = Float.NaN;
            smoothYawRateDegS = 0f;
        });
    }
    long[] routeStats() { return new long[]{testShownOut, testHiddenOut, testWrongOut}; }

    private boolean wallOffRoute(NavMatcher.GuidanceWall wall) {
        if (wall == null || testRoute == null) return false;
        for (int i = 0; i + 1 < wall.xy.length; i += 2) {
            double x = (wall.originXm + wall.xy[i] / wall.cosLat - testOriginX) * testCos;
            double y = (wall.originYm + wall.xy[i + 1] / wall.cosLat - testOriginY) * testCos;
            double best = Double.POSITIVE_INFINITY;
            for (int j = 0; j + 3 < testRoute.length; j += 2) {
                double ax = testRoute[j], ay = testRoute[j + 1], dx = testRoute[j + 2] - ax, dy = testRoute[j + 3] - ay;
                double den = dx * dx + dy * dy;
                double t = den == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / den));
                best = Math.min(best, Math.hypot(x - ax - t * dx, y - ay - t * dy));
            }
            if (best > 8) return true;
        }
        return false;
    }

    /** Test drives: where the car really is, so that the log can say how far the drawn one is from it. */
    void setDebugTruth(double xm, double ym, float bearingDeg, float speedMps, long elapsedMs) {
        debugTruthBearing = bearingDeg;
        debugTruthSpeed = speedMps;
        debugTruthMs = elapsedMs;
        debugTruthYm = ym;
        debugTruthXm = xm;
    }

    /** Once a second while a test drive runs: how far off the road and the truth the car is drawn, and how even its speed is. */
    private void logTrack(long nowMs, float elapsedMs) {
        if (Double.isNaN(debugTruthXm)) return;
        double cosLat = targetCosLat;
        if (!Double.isNaN(lastDrawnXm) && track.speed() > 1f && elapsedMs > 5f && elapsedMs < 40f) {
            double step = Math.hypot((smoothCarXm - lastDrawnXm) * cosLat, (smoothCarYm - lastDrawnYm) * cosLat);
            float ratio = (float) (step / (track.speed() * elapsedMs / 1000.0));
            stepMin = Math.min(stepMin, ratio);
            stepMax = Math.max(stepMax, ratio);
        }
        lastDrawnXm = smoothCarXm;
        lastDrawnYm = smoothCarYm;
        // the truth is set once a second; between, it keeps going the way it was going
        double ahead = debugTruthSpeed * Math.max(0L, nowMs - debugTruthMs) / 1000.0 / cosLat, rad = Math.toRadians(debugTruthBearing);
        double truthX = debugTruthXm + Math.sin(rad) * ahead, truthY = debugTruthYm + Math.cos(rad) * ahead;
        double err = Math.hypot((smoothCarXm - truthX) * cosLat, (smoothCarYm - truthY) * cosLat);
        errSum += err;
        errMax = Math.max(errMax, err);
        errN++;
        if (nowMs - lastRoadDistCheckMs >= 250) {
            lastRoadDistCheckMs = nowMs;
            roadMax = Math.max(roadMax, track.distanceToRoad());
        }
        if (nowMs - trackLogMs >= 1000) {
            Log.i(TAG, String.format(java.util.Locale.US,
                    "track: speed %.1f m/s, step %.2f..%.2f of expected, off road max %.2f m, from truth avg %.1f max %.1f m, %s, heading %.0f",
                    track.speed(), stepMin, stepMax, roadMax, errN > 0 ? errSum / errN : 0.0, errMax,
                    track.onRoad() ? "on road" : "in the open", smoothHeadingDeg));
            trackLogMs = nowMs;
            stepMin = 9f;
            stepMax = 0f;
            errSum = errMax = 0.0;
            errN = 0;
            roadMax = 0f;
        }
    }

    void setNav(NavFeed.NavInfo info) {
        setNav(info, 0L);
    }

    void setNav(NavFeed.NavInfo info, long lastPacketMs) {
        NavFeed.NavInfo next = info != null ? info : NavFeed.NavInfo.INACTIVE;
        onGl(() -> {
            long now = android.os.SystemClock.elapsedRealtime();
            long aliveMs = lastPacketMs > 0L ? Math.min(lastPacketMs, now) : now;
            if (next.equals(navInfo)) {
                navAliveElapsedMs = Math.max(navAliveElapsedMs, aliveMs);
                return;
            }
            boolean maneuverChanged = navInfo.active != next.active
                    || navInfo.turnEvent != next.turnEvent
                    || navInfo.turnSide != next.turnSide
                    || navInfo.turnNumber != next.turnNumber
                    || navInfo.distanceMeters != next.distanceMeters
                    || !java.util.Objects.equals(navInfo.road, next.road);
            navInfo = next;
            navAliveElapsedMs = aliveMs;
            if (maneuverChanged) {
                navElapsedMs = aliveMs;
            }
            if (!next.active) {
                wallGate.reset();
                blockerGate.reset();
                routeGate.reset();
                wallOffPath = 999f;
                blockerOffPath = 999f;
                routeOffPath = 999f;
                track.setNavHint(null, null);
            }
            if (maneuverChanged) {
                boolean turnLike = next.active && (next.turnEvent == NavFeed.TURN_TURN || next.turnEvent == NavFeed.TURN_SLIGHT_TURN
                        || next.turnEvent == NavFeed.TURN_SHARP_TURN || next.turnEvent == NavFeed.TURN_ON_RAMP
                        || next.turnEvent == NavFeed.TURN_OFF_RAMP || next.turnEvent == NavFeed.TURN_FORK);
                int side = !turnLike ? 0 : next.turnSide == NavFeed.SIDE_LEFT ? -1 : next.turnSide == NavFeed.SIDE_RIGHT ? 1 : 0;
                track.setIntent(side, next.distanceMeters);
            }
            if (follow(speedKmh, reverseOn, doors)) retarget();
            pushGuidance();
            wake();
        });
    }

    /** Which manoeuvres are worth a look from above (subject to complexity/geometry gating). */
    private static boolean overviewEligible(int ev, boolean overviewActive, boolean wallReady, NavMatcher.GuidanceWall wall) {
        if (ev == NavFeed.TURN_ROUNDABOUT_ENTER || ev == NavFeed.TURN_ROUNDABOUT_EXIT
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT || ev == NavFeed.TURN_U_TURN) {
            return true;
        }
        if (ev == NavFeed.TURN_SHARP_TURN) {
            return overviewActive || wallReady;
        }
        if (ev == NavFeed.TURN_TURN) {
            return overviewActive || (wallReady && wall != null);
        }
        return false;
    }

    private final float[] ovPts = new float[2 * 64];
    private boolean wallAllowedNow;

    /**
     * Hands the overview camera what to frame, every frame while it is wanted: the road ahead from the car to a little
     * past the junction (the car's own predicted path, which follows the navigation's turn), and, when an arrow wall is
     * up, all of it too (a roundabout's ring and exit). Car-relative metres (x right, z forward). False when nothing sure
     * can be framed: the camera then goes back behind the car.
     */
    private boolean planOverview(DriveCam cam, float junctionM) {
        if (viewW <= 0 || viewH <= 0 || track.uncertain() || !track.onRoad() || Float.isNaN(smoothHeadingDeg)) return false;
        float[] a = track.ahead();
        int an = a.length / 2;
        if (an < 8) return false;
        double h = Math.toRadians(smoothHeadingDeg), sh = Math.sin(h), ch = Math.cos(h);
        float ce = a[0], cn = a[1];
        int m = 0;
        int ev = navInfo.turnEvent;
        boolean rbEv = ev == NavFeed.TURN_ROUNDABOUT_ENTER || ev == NavFeed.TURN_ROUNDABOUT_EXIT
                || ev == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
        float targetReach = rbEv
                ? Math.max(24f, Math.min(Math.max(0f, junctionM) + 38f, 72f))
                : Math.max(16f, Math.min(Math.max(0f, junctionM) + 14f, 52f));
        float reachM = Math.min(targetReach, (an - 1) * CarTrack.AHEAD_STEP_M);
        int last = Math.min(an - 1, Math.max(4, (int) Math.ceil(reachM / CarTrack.AHEAD_STEP_M)));
        for (int i = 1; i <= last && m < 41; i++) {
            float dx = a[i * 2] - ce, dn = a[i * 2 + 1] - cn;
            ovPts[m * 2] = (float) (dx * ch - dn * sh);
            ovPts[m * 2 + 1] = (float) (dx * sh + dn * ch);
            m++;
        }
        // The exit direction comes from the ordered road path, not later wall samples.
        float x1 = ovPts[(m - 1) * 2], z1 = ovPts[(m - 1) * 2 + 1], x0 = ovPts[Math.max(0, m - 4) * 2], z0 = ovPts[Math.max(0, m - 4) * 2 + 1];
        float turn = (float) Math.toDegrees(Math.atan2(x1 - x0, z1 - z0));
        if (wallAllowedNow && wallInfo != null && wallInfo.xy.length >= 4) {
            double carE = track.localE(smoothCarXm), carN = track.localN(smoothCarYm);
            int step = Math.max(1, wallInfo.xy.length / 2 / 18);
            for (int i = 0; i + 1 < wallInfo.xy.length && m < 62; i += 2 * step) {
                double xm = wallInfo.originXm + wallInfo.xy[i] / wallInfo.cosLat, ym = wallInfo.originYm + wallInfo.xy[i + 1] / wallInfo.cosLat;
                double dx = track.localE(xm) - carE, dn = track.localN(ym) - carN;
                float right = (float) (dx * ch - dn * sh), fwd = (float) (dx * sh + dn * ch);
                if (fwd < -4f || fwd > reachM || Math.hypot(right, fwd) > reachM + 4f) continue;
                ovPts[m * 2] = right;
                ovPts[m * 2 + 1] = fwd;
                m++;
            }
        }
        if (m < 4) return false;
        if (!cam.overviewActive()) {
            boolean wallReady = wallAllowedNow && wallInfo != null;
            if (rbEv) {
                if (!wallReady && !DriveCam.isRoundabout(ovPts, m)) return false;
            } else if (ev == NavFeed.TURN_U_TURN) {
                if (!wallReady && Math.abs(turn) < 105f) return false;
            } else if (ev == NavFeed.TURN_SHARP_TURN) {
                if (!wallReady || Math.abs(turn) < 95f) return false;
            } else if (ev == NavFeed.TURN_TURN) {
                if (!wallReady || (!wallInfo.complexJunction && Math.abs(wallInfo.turnAngleDeg) < 105f && Math.abs(turn) < 105f)) {
                    return false;
                }
            } else {
                return false;
            }
        }
        // Frame inside the unobstructed stage between the left rail and right-side Bento cards,
        // matching follow mode's viewport shift while compensating for the +14 px tuck behind the cards.
        float sx = viewW / 1024f, sy = viewH / 600f;
        float vpL = vpW > 0 ? vpX : Math.max(0, Math.min(viewW - 64, Math.round(RAIL * sx) - 2));
        float vpR = vpW > 0 ? vpX + vpW : Math.max(vpL + 64f, Math.min(viewW, Math.round(viewW - asideWidth * sx) + 14));
        float vpB = vpH > 0 ? vpY : Math.max(0, Math.min(viewH - 64, Math.round(dockOffset * sy) - 2));
        float vpT = vpH > 0 ? vpY + vpH : viewH;
        float actW = Math.max(64f, vpR - vpL), actH = Math.max(64f, vpT - vpB);
        float clearL = Math.max(vpL, (RAIL + 6f) * sx);
        float clearR = Math.min(vpR, viewW - (asideWidth + 4f) * sx);
        if (clearR <= clearL + 32f) {
            clearL = vpL;
            clearR = vpR;
        }
        float clearB = Math.max(vpB, dockOffset * sy + 14f * sy);
        float clearT = Math.max(clearB + 64f, viewH - 44f * sy);
        float vpCx = 0.5f * (vpL + vpR), vpCy = 0.5f * (vpB + vpT);
        float mLeft = Math.max(0.35f, Math.min(0.86f, (vpCx - clearL) / (0.5f * actW) * 0.86f));
        float mRight = Math.max(0.35f, Math.min(0.86f, (clearR - vpCx) / (0.5f * actW) * 0.86f));
        float mLow = Math.max(0.35f, Math.min(0.82f, (vpCy - clearB) / (0.5f * actH) * 0.84f));
        float mHigh = Math.max(0.35f, Math.min(0.82f, (clearT - vpCy) / (0.5f * actH) * 0.88f));
        float tan = (float) Math.tan(Math.toRadians(DriveCam.OVERVIEW_FOV * 0.5f));
        float tanV = tan * actH / viewH, tanH = tan * actW / viewH;
        return cam.setTargets(ovPts, m, turn, tanV, tanH, mLeft, mRight, mLow, mHigh);
    }

    /** Debug/perf: the low buildings on or off. */
    void setDebugBuildings(boolean on) {
        if (mapStore != null) mapStore.buildingsOn = on;
        onGl(() -> {
            if (mapLayer != null) mapLayer.setBuildingsOn(on);
            wake();
        });
    }

    void setDebugMap(boolean on) {
        onGl(() -> {
            debugMap = on;
            boolean was = driving;
            if (on) {
                gl.removeCallbacks(stopTask);
                stopPending = false;
                driving = true;
                retarget();
            } else {
                continuousSpeedMps = -1f;
                if (follow(speedKmh, reverseOn, doors)) {
                    retarget();
                } else if (!hasSpeed || speedKmh < 2f) {
                    driving = false;
                    retarget();
                }
            }
            if (driving != was) notifyDriving();
            wake();
        });
    }

    /** Hands the map thread what it matches the navigation against. Cheap: one small object. */
    private void pushGuidance() {
        if (mapStore == null || !hasGpsFix) return;
        float cont = continuousSpeedMps;
        float speed = cont >= 0f ? cont : (hasSpeed ? speedKmh / 3.6f : Math.max(0f, gpsSpeedMps));
        mapStore.setGuidance(new MapTileStore.Guidance(targetCarXm, targetCarYm, targetHeadingDeg, gpsAccuracyM,
                speed, gpsFixElapsedMs, headingElapsedMs, navInfo, navElapsedMs, navAliveElapsedMs));
    }

    /** Bench: the parked view from the given side. */
    void look(float at) {
        double distance = Math.hypot(8.6, 3.15), angle = Math.atan2(3.15, 8.6), out = distance * Math.cos(angle);
        updateCameraProjection(30f);
        camCacheValid = false;
        camera.lookAt(Math.sin(at) * out, 0.55 + distance * Math.sin(angle), Math.cos(at) * out, 0, 0.55, 0, 0, 1, 0);
    }

    private static final int MAX_LATE_RUN = 2;
    private int lateRun, fpsSkipped;
    private boolean suspended = true;
    private boolean dirtyWhileSuspended = true;

    void wake() {
        onGl(this::wakeOnGl);
    }

    private Choreographer choreographerOnGl() {
        if (glChoreographer == null) glChoreographer = Choreographer.getInstance();
        return glChoreographer;
    }

    private void wakeOnGl() {
        if (suspended) {
            dirtyWhileSuspended = true;
            return;
        }
        if (running) return;
        running = true;
        freshWakeFrame = true;
        lastFrameNs = System.nanoTime();
        choreographerOnGl().postFrameCallback(this);
    }

    void pause() {
        onGl(this::pauseOnGl);
    }

    private void pauseOnGl() {
        suspended = true;
        running = false;
        if (isDragging) {
            isDragging = false;
            strayed = false;
            pendingYaw = 0f;
            catchSpin = 0f;
            if (looking) {
                scheduleReturn();
            } else if (spin == 0f) {
                targetYaw = homeYaw();
                targetLift = homeLift();
            }
            notifyCameraOverride();
        }
        if (antennaHeld) {
            antennaHeld = false;
            antennaMs = 0f;
        }
        if (musicAudio != null) musicAudio.setEnabled(false);
        reportBusy(false, 0);
        choreographerOnGl().removeFrameCallback(this);
    }

    void resume() {
        onGl(this::resumeOnGl);
    }

    private void resumeOnGl() {
        if (!suspended) return;
        suspended = false;
        if (CameraLogic.shouldSelfHealCamera(move != null, looking, isDragging, spin, pendingYaw, catchSpin)) {
            float hy = homeYaw(), hl = homeLift();
            if (targetYaw != hy || targetLift != hl) {
                targetYaw = hy;
                targetLift = hl;
                dirtyWhileSuspended = true;
            }
        }
        if (dirtyWhileSuspended || !firstCarFrameRendered || !warmedUp || !surfaceRendered
                || nightTransition.active || move != null || driving || spin != 0f
                || Math.abs((roadRiskIcy ? 0.85f : 0f) - roadRiskIcyFrac) >= 0.002f
                || (weatherLayer != null && weatherLayer.isActive())) {
            dirtyWhileSuspended = false;
            wakeOnGl();
        }
    }

    void destroy() {
        mainHandler.removeCallbacksAndMessages(null);
        uiHelper.detach(); // the swap chain goes with the surface
        CountDownLatch done = new CountDownLatch(1);
        gl.post(() -> {
            destroyOnGl();
            done.countDown();
        });
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) { }
        glThread.quitSafely();
    }

    private void destroyOnGl() {
        currentPlate = null;
        plateMats.clear();
        plateWorker.shutdownNow();
        pauseOnGl();
        gl.removeCallbacksAndMessages(null);
        if (engine == null) {
            if (musicAudio != null) { musicAudio.release(); musicAudio = null; }
            if (mapStore != null) { mapStore.destroy(); mapStore = null; }
            return;
        }
        if (warming != null) engine.destroyFence(warming);
        if (asset != null) { assetLoader.destroyAsset(asset); asset = null; }
        if (ghostEntity != 0) { scene.removeEntity(ghostEntity); engine.destroyEntity(ghostEntity); EntityManager.get().destroy(ghostEntity); ghostEntity = 0; }
        if (ghostMat != null) { engine.destroyMaterialInstance(ghostMat); ghostMat = null; }
        if (shadowEntity != 0) { scene.removeEntity(shadowEntity); engine.destroyEntity(shadowEntity); EntityManager.get().destroy(shadowEntity); shadowEntity = 0; }
        if (beamLeftEntity != 0) { scene.removeEntity(beamLeftEntity); engine.destroyEntity(beamLeftEntity); EntityManager.get().destroy(beamLeftEntity); beamLeftEntity = 0; }
        if (beamRightEntity != 0) { scene.removeEntity(beamRightEntity); engine.destroyEntity(beamRightEntity); EntityManager.get().destroy(beamRightEntity); beamRightEntity = 0; }
        if (dotsEntity != 0) { scene.removeEntity(dotsEntity); engine.destroyEntity(dotsEntity); EntityManager.get().destroy(dotsEntity); dotsEntity = 0; }
        if (shadowMat != null) { engine.destroyMaterialInstance(shadowMat); shadowMat = null; }
        if (rampEntity != 0) { scene.removeEntity(rampEntity); engine.destroyEntity(rampEntity); EntityManager.get().destroy(rampEntity); rampEntity = 0; }
        if (rampMat != null) { engine.destroyMaterialInstance(rampMat); rampMat = null; }
        if (skidEntity != 0) { scene.removeEntity(skidEntity); engine.destroyEntity(skidEntity); EntityManager.get().destroy(skidEntity); skidEntity = 0; }
        if (skidMat != null) { engine.destroyMaterialInstance(skidMat); skidMat = null; }
        if (beamLeftMat != null) { engine.destroyMaterialInstance(beamLeftMat); beamLeftMat = null; }
        if (beamRightMat != null) { engine.destroyMaterialInstance(beamRightMat); beamRightMat = null; }
        if (dotsMat != null) { engine.destroyMaterialInstance(dotsMat); dotsMat = null; }
        if (mapLayer != null) { mapLayer.destroy(); mapLayer = null; }
        if (musicAudio != null) { musicAudio.release(); musicAudio = null; }
        if (musicLayer != null) { musicLayer.destroy(); musicLayer = null; }
        if (weatherLayer != null) { weatherLayer.destroy(); weatherLayer = null; }
        if (mapStore != null) { mapStore.destroy(); mapStore = null; }
        if (assetLoader != null) assetLoader.destroy();
        if (resourceLoader != null) resourceLoader.destroy();
        if (materialProvider != null) { materialProvider.destroyMaterials(); materialProvider.destroy(); }
        if (plateTex != null) engine.destroyTexture(plateTex);
        if (shadowTex != null) engine.destroyTexture(shadowTex);
        if (ghostTex != null) engine.destroyTexture(ghostTex);
        if (rampTex != null) engine.destroyTexture(rampTex);
        if (beamTex != null) engine.destroyTexture(beamTex);
        if (skidTex != null) engine.destroyTexture(skidTex);
        if (iblReflectionsTex != null) engine.destroyTexture(iblReflectionsTex);
        if (whiteDummyTex != null) engine.destroyTexture(whiteDummyTex);
        engine.destroy();
        engine = null;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;
        if (bench != null) {
            if (!bench.frame(frameTimeNanos)) bench = null;
            lastFrameNs = frameTimeNanos;
            choreographerOnGl().postFrameCallback(this);
            return;
        }
        if (asset != null && !warmedUp) {
            warmUp(frameTimeNanos);
            choreographerOnGl().postFrameCallback(this);
            return;
        }
        float elapsedMs = Math.max(1f, Math.min((frameTimeNanos - lastFrameNs) / 1_000_000f, 100f));
        if (freshWakeFrame) {
            freshWakeFrame = false;
            elapsedMs = Math.min(elapsedMs, 16.67f);
        }
        lastFrameNs = frameTimeNanos;
        float step = -1f;
        boolean moving = false;

        // 1. Openables + roof choreography
        float moveDurMs = move != null ? move.samples.size() * 1000f / CarArrivals.RATE : 0f;
        boolean opening = CameraLogic.isOpeningAllowed(arrived, move != null, arrivalMs, moveDurMs);
        boolean wantRoof = doors[8] && (arrived || move != null);
        boolean windowsDown = opened[4] > 0.95f && opened[5] > 0.95f && opened[6] > 0.95f && opened[7] > 0.95f;
        boolean roofSettled = opened[8] < 0.02f || opened[8] > 0.98f;
        boolean roofMoving = wantRoof != (opened[8] > 0.5f) || !roofSettled;
        for (int i = 0; i < 3; i++) {
            float target = (opening && doors[i]) ? 1f : 0f;
            if (Math.abs(target - opened[i]) >= 0.002f) {
                if (step < 0f) step = 1f - (float) Math.exp(-elapsedMs / 180f);
                opened[i] += (target - opened[i]) * step; moving = true; animDirty = true;
            } else if (opened[i] != target) { opened[i] = target; animDirty = true; }
        }
        float bootTarget = (opening && doors[3] && !roofMoving) ? 1f : 0f;
        if (Math.abs(bootTarget - opened[3]) >= 0.002f) {
            if (step < 0f) step = 1f - (float) Math.exp(-elapsedMs / 180f);
            opened[3] += (bootTarget - opened[3]) * step; moving = true; animDirty = true;
        } else if (opened[3] != bootTarget) { opened[3] = bootTarget; animDirty = true; }
        float winStep = -1f;
        for (int i = 4; i < 8; i++) {
            float target = ((opening && doors[i]) || wantRoof || opened[8] > 0.02f) ? 1f : 0f;
            if (Math.abs(target - opened[i]) >= 0.002f) {
                if (winStep < 0f) winStep = 1f - (float) Math.exp(-elapsedMs / 350f);
                opened[i] += (target - opened[i]) * winStep; moving = true; animDirty = true;
            } else if (opened[i] != target) { opened[i] = target; animDirty = true; }
        }
        float roofTarget = wantRoof ? (opened[3] < 0.02f && windowsDown ? 1f : opened[8]) : (opened[3] < 0.02f ? 0f : opened[8]);
        if (Math.abs(roofTarget - opened[8]) >= 0.002f) {
            opened[8] = Math.max(0f, Math.min(1f, opened[8] + Math.signum(roofTarget - opened[8]) * elapsedMs / 5400f));
            moving = true;
            animDirty = true;
        } else if (opened[8] != roofTarget) {
            opened[8] = roofTarget;
            animDirty = true;
        }
        if (animator != null && animDirty) {
            applyAnimations();
            animDirty = false;
        }

        if (antennaMs >= 0f && antennaEntity != 0) {
            swingAntenna(elapsedMs);
            moving = true;
        }

        if (moveRamp(elapsedMs)) moving = true;
        if (skidCount > 0) {
            fadeSkids(elapsedMs);
            moving = true;
        }

        // 2. Camera orbit & lift
        if (spin != 0f && !isDragging) {
            yaw = targetYaw = yaw + spin * elapsedMs;
            spin *= (float) Math.exp(-elapsedMs / 520f);
            moving = true;
            if (Math.abs(spin) < 0.00005f) { spin = 0f; scheduleReturn(); notifyCameraOverride(); } // slow enough to be still
        }
        if (catchSpin != 0f) {
            // A finger on a spinning view slows it over about a fifth of a second
            yaw = targetYaw = yaw + catchSpin * elapsedMs;
            catchSpin *= (float) Math.exp(-elapsedMs / 90f);
            if (Math.abs(catchSpin) < 0.00005f) catchSpin = 0f;
            moving = true;
        }
        // The finger's movement is shown eased over ~40 ms: smooth, and never a step of its own
        if (pendingYaw != 0f) {
            float dy = pendingYaw * (1f - (float) Math.exp(-elapsedMs / 40f));
            yaw = targetYaw = yaw + dy;
            pendingYaw -= dy;
            if (Math.abs(pendingYaw) < 0.0002f) {
                yaw = targetYaw = yaw + pendingYaw;
                pendingYaw = 0f;
            }
            moving = true;
        }
        if (CameraLogic.shouldSelfHealCamera(move != null, looking, isDragging, spin, pendingYaw, catchSpin)) {
            float hy = homeYaw(), hl = homeLift();
            if (targetYaw != hy || targetLift != hl) {
                targetYaw = hy;
                targetLift = hl;
            }
        }
        float turn = (float) Math.atan2(Math.sin(targetYaw - yaw), Math.cos(targetYaw - yaw));
        if (isDragging || spin != 0f) turning = 0f;
        else if (Math.abs(turn) < 0.002f && Math.abs(turning) < 0.01f) { yaw += turn; turning = 0f; }
        else {
            float dt = Math.min(elapsedMs / 1000f, 0.05f);
            turning += (SWING * SWING * turn - 2 * SWING * turning) * dt;
            yaw += turning * dt;
            moving = true;
        }
        float lookTarget = looking || isDragging || spin != 0f ? 1f : 0f;
        if (Math.abs(lookTarget - lookBlend) >= 0.002f) {
            lookBlend += (lookTarget - lookBlend) * (1f - (float) Math.exp(-elapsedMs / 150f));
            moving = true;
        } else {
            lookBlend = lookTarget;
        }
        if (Math.abs(targetLift - lift) >= 0.002f) {
            float liftStep = 1f - (float) Math.exp(-elapsedMs / (isDragging ? 40f : 450f)); // quick under the finger
            lift += (targetLift - lift) * liftStep;
            moving = true;
        } else {
            lift = targetLift;
        }

        // 3. Entrance or driving wheel spin + suspension pitch
        boolean dynActive = false, dynSettled = false;
        if (asset != null) {
            if (move != null) {
                moving = true;
                accelPitch = accelPitchVel = rollA = rollV = lastSteer = smoothYawRateDegS = 0f;
                prevSmoothHeadingDeg = Float.NaN;
                if (firstCarFrameRendered && arrivalHoldFrames <= 0) stepArrival(elapsedMs);
            } else {
                // on the map the car steers into the turns, leans outwards and nods with the pedals (smoothHeadingDeg yaw rate)
                float dynDt = Math.min(elapsedMs / 1000f, 0.05f);
                float trackSpd = trackSpeedNow();
                boolean wheelDrive = driving || road > 0.01f;
                boolean drive = hasSmoothPos && !Float.isNaN(smoothHeadingDeg) && road > 0.3f && !reverseOn
                        && trackSpd > 0.5f && driveOpt(DriveOptions.DYNAMICS);
                float yawRadS = drive ? (float) Math.toRadians(smoothYawRateDegS) : 0f;
                float targetSteer = 0f;
                if (drive) {
                    float rawSteer = (float) -Math.atan(2.44f * yawRadS / Math.max(trackSpd, 1.5f)) * 1.6f;
                    targetSteer = Math.max(-MAX_STEER_RAD, Math.min(rawSteer, MAX_STEER_RAD));
                }
                float wheelKmh = CameraLogic.wheelSpinKmh(hasSpeed, speedKmh, drive, trackSpd);
                if (wheelKmh > 0f || Math.abs(targetSteer) > 0.002f || lastSteer != 0f) {
                    moving = true;
                    float turned = Math.min(wheelKmh * 0.6f, 6f) * dynDt * (reverseOn ? -1f : 1f);
                    for (int i = 0; i < 4; i++) wheelSpin[i] += turned;
                    float steerStep = 1f - (float) Math.exp(-dynDt / 0.14f);
                    lastSteer += (targetSteer - lastSteer) * steerStep;
                    lastSteer = Math.max(-MAX_STEER_RAD, Math.min(lastSteer, MAX_STEER_RAD));
                    if (Math.abs(targetSteer) < 0.002f && Math.abs(lastSteer) < 0.002f) lastSteer = 0f;
                    applyWheels(lastSteer);
                }
                float pitchKmh = wheelDrive ? speedKmh : 0f;
                if (smoothSpeed < 0f) smoothSpeed = pitchKmh;
                float dv = pitchKmh - smoothSpeed;
                if (drive || wheelDrive || Math.abs(dv) > 1e-3f
                        || accelPitch != 0f || accelPitchVel != 0f || rollA != 0f || rollV != 0f) {
                    if (Math.abs(dv) > 1e-3f) {
                        smoothSpeed += dv * (1f - (float) Math.exp(-dynDt / 0.26f));
                    } else {
                        smoothSpeed = pitchKmh;
                    }
                    float targetPitch = drive ? -Math.max(-4f, Math.min(track.longitudinalAccel(), 4f)) * 0.0075f
                            : (wheelDrive ? -Math.max(-18f, Math.min(dv, 18f)) * 0.002f : 0f);
                    float latAccel = yawRadS * trackSpd; // m/s^2, positive = right turn (leans left)
                    float targetRoll = drive ? Math.max(-MAX_ROLL_RAD, Math.min(-latAccel * 0.009f, MAX_ROLL_RAD)) : 0f;
                    int dynSteps = dynDt > 0.02f ? 2 : 1;
                    float dynH = dynDt / dynSteps;
                    float w = 1.6f * 2f * (float) Math.PI;
                    float wr = 1.5f * 2f * (float) Math.PI;
                    for (int s = 0; s < dynSteps; s++) {
                        accelPitchVel += (w * w * (targetPitch - accelPitch) - 2 * 0.68f * w * accelPitchVel) * dynH;
                        accelPitch += accelPitchVel * dynH;
                        rollV += (wr * wr * (targetRoll - rollA) - 2 * 0.72f * wr * rollV) * dynH;
                        rollA += rollV * dynH;
                    }
                    rollA = Math.max(-MAX_ROLL_RAD, Math.min(rollA, MAX_ROLL_RAD));
                    dynActive = Math.abs(accelPitch) > 0.0002f || Math.abs(accelPitchVel) > 0.001f
                            || Math.abs(rollA) > 0.0003f || Math.abs(rollV) > 0.002f;
                    if (dynActive) {
                        moving = true;
                    } else if (accelPitch != 0f || rollA != 0f || accelPitchVel != 0f || rollV != 0f) {
                        accelPitch = accelPitchVel = rollA = rollV = 0f;
                        dynSettled = true;
                    }
                }
            }
            if (lampIndL || lampIndR) moving = true;
            if (applyLights(frameTimeNanos, elapsedMs * 0.001f)) moving = true;
        }

        // 4. Road, night, reverse layout transitions
        // the map is for driving: once the car has stood still for a few seconds it fades out
        float effKmh = continuousSpeedMps >= 0f ? Math.max(speedKmh, continuousSpeedMps * 3.6f) : speedKmh;
        if (hasSpeed && effKmh < 2f && !reverseOn && !navInfo.active) standMs += elapsedMs; else standMs = 0f;
        float roadTarget = ((driving || debugMap) && standMs < 3000f) ? 1f : 0f;
        if (standMs > 0f && standMs < 3200f) moving = true;
        float roadBefore = road;
        if (Math.abs(roadTarget - road) >= 0.002f) {
            road += (roadTarget - road) * (1f - (float) Math.exp(-elapsedMs / 500f));
            moving = true;
        } else {
            road = roadTarget;
        }
        if (road != roadBefore) placeBeams();
        if (road > 0f && speedKmh > 0f) moving = true;

        if (nightDrivenByTheme) {
            if (!firstCarFrameRendered) {
                nightTransition.snap(nightTransition.to);
                night = nightTransition.value;
            } else {
                if (nightTransition.step(android.os.SystemClock.elapsedRealtimeNanos())) {
                    moving = true;
                }
                night = nightTransition.value;
            }
        } else {
            float nightTarget = lightsOn ? 1f : 0f;
            if (!firstCarFrameRendered) {
                // Snap night before the first frame so clearColor and Filament's ghost match cover/StageGhostView exactly.
                night = nightTarget;
            } else if (Math.abs(nightTarget - night) >= 0.002f) {
                night += (nightTarget - night) * (1f - (float) Math.exp(-elapsedMs / 200f));
                moving = true;
            } else {
                night = nightTarget;
            }
        }
        if (night != lastClearNight) {
            updateClearColor();
            lastClearNight = night;
        }

        // The car on its road (CarTrack), and the real map + arrow walls around it.
        // Skip track, wall/blocker gates, driveCam, and mapLayer work entirely when parked and hidden.
        boolean mapActive = driving || debugMap || road > 0.001f;
        boolean wallAllowed = false, blockersAllowed = false, routeAllowed = false;
        boolean showRealMap = false;
        if (mapActive) {
            float cont = continuousSpeedMps;
            float trackSpeed = driving && !reverseOn && hasGpsFix
                    ? (cont >= 0f ? cont : (hasSpeed ? speedKmh / 3.6f : Math.max(0f, gpsSpeedMps))) : 0f;
            long nowMs = android.os.SystemClock.elapsedRealtime();
            track.step(nowMs, elapsedMs / 1000f, trackSpeed);
            hasSmoothPos = track.hasPosition();
            if (hasSmoothPos) {
                smoothCarXm = track.xm();
                smoothCarYm = track.ym();
                float nextHeadingDeg = track.headingDeg();
                float dtYaw = Math.max(0.001f, Math.min(elapsedMs / 1000f, 0.1f));
                if (!Float.isNaN(nextHeadingDeg) && !Float.isNaN(prevSmoothHeadingDeg)) {
                    float dHeading = RoadGraph.angleDiff(prevSmoothHeadingDeg, nextHeadingDeg);
                    if (Math.abs(dHeading) <= 35f && track.speed() > 0.5f && !reverseOn) {
                        float instYawDegS = Math.max(-55f, Math.min(dHeading / dtYaw, 55f));
                        float yawAlpha = 1f - (float) Math.exp(-dtYaw / 0.14f);
                        smoothYawRateDegS += (instYawDegS - smoothYawRateDegS) * yawAlpha;
                    } else if (Math.abs(dHeading) > 35f) {
                        smoothYawRateDegS = 0f;
                    } else {
                        smoothYawRateDegS *= (float) Math.exp(-dtYaw / 0.14f);
                    }
                } else {
                    smoothYawRateDegS = 0f;
                }
                smoothHeadingDeg = nextHeadingDeg;
                prevSmoothHeadingDeg = nextHeadingDeg;
                if (road > 0f && track.busy()) moving = true;
                logTrack(nowMs, elapsedMs);
            } else {
                prevSmoothHeadingDeg = Float.NaN;
                smoothYawRateDegS = 0f;
            }
            // Walls are only shown while the car on screen and the wall agree on which road this is
            if (mapLayer != null && hasSmoothPos) {
                boolean wallHardCertain = WallGate.trackHardCertainForWall(track, wallInfo);
                boolean wallLagOk = WallGate.trackLagOk(track);
                if (wallInfo != null && nowMs - wallCheckMs >= 200L) {
                    wallCheckMs = nowMs;
                    wallOffPath = track.distanceToPathAhead(wallStartXm, wallStartYm, 450f);
                    // driving along the wall (in the junction, past its start): the car being on the wall is what counts
                    if (wallOffPath > WallGate.MAX_OFF_PATH_M && ((track.edge() != null && wallInfo.routeEdges.contains(track.edge()))
                            || (wallHardCertain && WallHold.holds(wallInfo, track.xm(), track.ym(), track.headingDeg(), 5f, 0L)))) wallOffPath = 0f;
                }
                wallAllowed = wallGate.step(elapsedMs / 1000f, wallHardCertain, wallLagOk, wallInfo != null ? wallOffPath : 999f)
                        && driveOpt(DriveOptions.WALLS);
                wallAllowedNow = wallAllowed;
                if (testRoute != null) {
                    if (wallAllowed && wallInfo != null) {
                        testShown++;
                        if (wallInfo != lastCheckedWall) {
                            lastCheckedWall = wallInfo;
                            testWallWrong = wallOffRoute(wallInfo);
                        }
                        if (testWallWrong) testWrong++;
                    } else testHidden++;
                    testShownOut = testShown;
                    testHiddenOut = testHidden;
                    testWrongOut = testWrong;
                }
                // debug: how often is the wall hidden while the car is on it (it should be ~never)
                if (wallInfo != null && WallHold.holds(wallInfo, track.xm(), track.ym(), track.headingDeg(), 5f, 0L)) {
                    onWallFrames++;
                    if (!wallAllowed) {
                        hiddenOnWallFrames++;
                        if (hiddenFirst < 0) hiddenFirst = onWallFrames;
                        hiddenLast = onWallFrames;
                        if (track.uncertain()) { hiddenUncertain++; uncertainMask |= track.uncertainBits(); }
                        else if (wallOffPath > WallGate.MAX_OFF_PATH_M) hiddenOffPath++;
                    }
                } else if (onWallFrames > 0 && wallInfo == null) {
                    Log.i(TAG, "wall coverage: hidden " + hiddenOnWallFrames + " of " + onWallFrames + " frames on the wall (track uncertain " + hiddenUncertain + " bits " + uncertainMask
                            + ", off path " + hiddenOffPath + ", hidden between frame " + hiddenFirst + " and " + hiddenLast + ", rest = gate warm-up/grace)");
                    hiddenFirst = -1;
                    onWallFrames = hiddenOnWallFrames = hiddenUncertain = hiddenOffPath = uncertainMask = 0;
                }
                // barriers: only while the car is certain and nearby junctions they guard lie on the road the car follows
                if (nowMs - blockerCheckMs >= 200L) {
                    blockerCheckMs = nowMs;
                    double carE = track.localE(track.xm()), carN = track.localN(track.ym());
                    float nearBestOff = Float.MAX_VALUE, nearestOff = 999f;
                    double minDist2 = Double.POSITIVE_INFINITY;
                    boolean anyNear = false, nearDangerousWrong = false;
                    for (int i = 0; i + 1 < blockerAnchors.length; i += 2) {
                        double ax = blockerAnchors[i], ay = blockerAnchors[i + 1];
                        double dx = track.localE(ax) - carE, dy = track.localN(ay) - carN;
                        double d2 = dx * dx + dy * dy;
                        float off = track.distanceToPathAhead(ax, ay, 300f);
                        if (d2 <= 90f * 90f) {
                            if (d2 <= 35f * 35f && off > WallGate.CLEAR_OFF_PATH_M) nearDangerousWrong = true;
                            nearBestOff = Math.min(nearBestOff, off);
                            anyNear = true;
                        }
                        if (d2 < minDist2) {
                            minDist2 = d2;
                            nearestOff = off;
                        }
                    }
                    if (blockerAnchors.length == 0) blockerOffPath = 999f;
                    else if (nearDangerousWrong) blockerOffPath = Math.max(nearestOff, WallGate.CLEAR_OFF_PATH_M + 1f);
                    else blockerOffPath = anyNear ? nearBestOff : nearestOff;
                }
                boolean blockerHardCertain = WallGate.trackHardCertainForBlockers(track, blockerOffPath);
                blockersAllowed = blockerGate.step(elapsedMs / 1000f, blockerHardCertain, wallLagOk, blockerOffPath)
                        && driveOpt(DriveOptions.BLOCKERS);

                if (routeInfo != null && nowMs - routeCheckMs >= 200L) {
                    routeCheckMs = nowMs;
                    routeOffPath = track.distanceToPathAhead(routeInfo.anchorXm, routeInfo.anchorYm, 260f);
                    if (routeInfo.hasManeuver && routeOffPath > WallGate.MAX_OFF_PATH_M && wallInfo != null
                            && WallHold.holds(wallInfo, track.xm(), track.ym(), track.headingDeg(), 5f, 0L)) {
                        routeOffPath = 0f;
                    }
                } else if (routeInfo == null) {
                    routeOffPath = 999f;
                }
                boolean routeHardCertain = WallGate.trackHardCertainForBlockers(track, routeOffPath);
                routeAllowed = routeGate.step(elapsedMs / 1000f, routeHardCertain, wallLagOk, routeOffPath)
                        && driveOpt(DriveOptions.MAP);
            }
            if (hasSmoothPos) {
                float sp = track.speed();
                driveCam.step(elapsedMs / 1000f, sp, track.aheadRelativeBearing(Math.max(30f, sp * 3.2f)));
                if (driveCam.overviewActive() && !Float.isNaN(smoothHeadingDeg)) {
                    if (wallInfo != null && !Float.isNaN(wallInfo.exitBearingDeg)) {
                        driveCam.noteTurnProgress(smoothHeadingDeg, wallInfo.exitBearingDeg);
                    } else {
                        float[] a = track.ahead();
                        int an = a.length / 2;
                        if (an >= 6) {
                            int i1 = an - 1, i0 = Math.max(0, an - 4);
                            float ex = a[i1 * 2] - a[i0 * 2], en = a[i1 * 2 + 1] - a[i0 * 2 + 1];
                            if (ex * ex + en * en > 1f) {
                                driveCam.noteTurnProgress(smoothHeadingDeg, RoadGraph.bearing(ex, en));
                            }
                        }
                    }
                }
                boolean maneuver = navInfo.active && driveOpt(DriveOptions.OVERVIEW) && driveOpt(DriveOptions.MAP)
                        && !track.uncertain() && overviewEligible(navInfo.turnEvent, driveCam.overviewActive(), wallAllowedNow && wallInfo != null, wallInfo)
                        && navInfo.distanceMeters >= 0;
                driveCam.stepOverview(elapsedMs / 1000f, sp, maneuver, navInfo.distanceMeters, navInfo.turnEvent, overviewPlanner);
                if (!Float.isNaN(smoothHeadingDeg)) {
                    driveCam.stabilizeOverview(elapsedMs / 1000f,
                            (float) track.localE(smoothCarXm), (float) track.localN(smoothCarYm),
                            (float) Math.toRadians(smoothHeadingDeg));
                }
            } else {
                driveCam.step(elapsedMs / 1000f, 0f, 0f);
                driveCam.stepOverview(elapsedMs / 1000f, 0f, false, -1f, OVERVIEW_NONE);
            }
            if (driveCam.overviewBusy() || driveCam.speedFactor > 0.004f) moving = true;
            boolean buildingsOpt = driveOpt(DriveOptions.BUILDINGS);
            if (buildingsOpt != lastBuildingsOpt) {
                lastBuildingsOpt = buildingsOpt;
                if (mapStore != null) mapStore.buildingsOn = buildingsOpt;
                if (mapLayer != null) mapLayer.setBuildingsOn(buildingsOpt);
            }
            float icyTarget = roadRiskIcy ? 0.85f : 0f;
            if (Math.abs(icyTarget - roadRiskIcyFrac) >= 0.002f) {
                float icyStep = 1f - (float) Math.exp(-(elapsedMs / 1000f) / 0.45f);
                roadRiskIcyFrac += (icyTarget - roadRiskIcyFrac) * icyStep;
                if (Math.abs(icyTarget - roadRiskIcyFrac) < 0.002f) roadRiskIcyFrac = icyTarget;
                moving = true;
            } else {
                roadRiskIcyFrac = icyTarget;
            }
            boolean mapOn = driveOpt(DriveOptions.MAP);
            showRealMap = mapOn && mapLayer != null && mapLayer.hasRoads() && hasSmoothPos && !Float.isNaN(smoothHeadingDeg) && road > 0.01f;
            if (mapLayer != null) {
                mapLayer.step(elapsedMs, smoothCarXm, smoothCarYm, smoothHeadingDeg, showRealMap ? road : 0f, night,
                        roadRiskIcyFrac, wallAllowed, blockersAllowed, driveCam.overview, false);
                if (showRealMap && (mapLayer.wallActive() || mapLayer.animating())) moving = true; // the arrows keep running, new roads grow in
            }
        } else {
            wallAllowedNow = false;
            float icyTarget = roadRiskIcy ? 0.85f : 0f;
            if (Math.abs(icyTarget - roadRiskIcyFrac) >= 0.002f) {
                float icyStep = 1f - (float) Math.exp(-(elapsedMs / 1000f) / 0.45f);
                roadRiskIcyFrac += (icyTarget - roadRiskIcyFrac) * icyStep;
                if (Math.abs(icyTarget - roadRiskIcyFrac) < 0.002f) roadRiskIcyFrac = icyTarget;
                moving = true;
            } else {
                roadRiskIcyFrac = icyTarget;
            }
            if (driveCam.overviewBusy() || driveCam.speedFactor > 0.001f) {
                driveCam.step(elapsedMs / 1000f, 0f, 0f);
                driveCam.stepOverview(elapsedMs / 1000f, 0f, false, -1f, OVERVIEW_NONE);
                if (driveCam.overviewBusy() || driveCam.speedFactor > 0.004f) moving = true;
            }
            if (mapLayer != null && mapLayer.needsStepWhenHidden()) {
                mapLayer.step(elapsedMs, smoothCarXm, smoothCarYm, smoothHeadingDeg, 0f, night,
                        roadRiskIcyFrac, false, false, 0f, false);
            }
        }
        boolean bounceApplied = false;
        if (musicAudio != null && musicLayer != null) {
            boolean vizOn = DriveOptions.get(DriveOptions.VISUALIZER) && (move == null || stunt) && road < 0.72f;
            boolean vizWantActive = vizOn && (musicPlaying || vizRadioMode);
            if (vizWantActive || musicLayer.busy() || musicSnapshot.active || lastHasBounce
                    || visBounceY != 0f || visBouncePitch != 0f || visBounceRoll != 0f) {
                float dtS = Math.min(elapsedMs / 1000f, 0.05f);
                musicAudio.setEnabled(vizOn && !vizRadioMode);
                musicAudio.step(dtS, musicPlaying, musicTrackSeed, musicSnapshot);
                if (vizOn && musicPlaying) moving = true;
                int accent = musicAccentColor;
                if (accent != 0) musicLayer.setAccentColor(accent);
                musicLayer.setCarPose(beamX, carY, beamZ, beamHeading);
                musicLayer.step(dtS, musicSnapshot, vizOn && musicPlaying, road, night, yaw);
                float targetBounceY = 0f, targetBouncePitchRad = 0f, targetBounceRollRad = 0f;
                if (road < 0.05f) {
                    targetBounceY = musicLayer.bassBounceY();
                    targetBouncePitchRad = (float) Math.toRadians(musicLayer.bassBouncePitchDeg());
                    targetBounceRollRad = (float) Math.toRadians(musicLayer.bassBounceRollDeg());
                }
                boolean rawHasBounce = targetBounceY != 0f || targetBouncePitchRad != 0f || targetBounceRollRad != 0f;
                if (rawHasBounce) {
                    float bStep = 1f - (float) Math.exp(-dtS / 0.035f);
                    visBounceY += (targetBounceY - visBounceY) * bStep;
                    visBouncePitch += (targetBouncePitchRad - visBouncePitch) * bStep;
                    visBounceRoll += (targetBounceRollRad - visBounceRoll) * bStep;
                } else if (visBounceY != 0f || visBouncePitch != 0f || visBounceRoll != 0f) {
                    float decayStep = 1f - (float) Math.exp(-dtS / 0.12f);
                    visBounceY += (0f - visBounceY) * decayStep;
                    visBouncePitch += (0f - visBouncePitch) * decayStep;
                    visBounceRoll += (0f - visBounceRoll) * decayStep;
                    if (Math.abs(visBounceY) < 1e-4f && Math.abs(visBouncePitch) < 1e-4f && Math.abs(visBounceRoll) < 1e-4f) {
                        visBounceY = visBouncePitch = visBounceRoll = 0f;
                    }
                }
                boolean hasBounce = visBounceY != 0f || visBouncePitch != 0f || visBounceRoll != 0f;
                if (asset != null && move == null && (dynActive || dynSettled || hasBounce || lastHasBounce)) {
                    placePitchOnly(accelPitch + visBouncePitch, rollA + visBounceRoll, visBounceY);
                    lastHasBounce = hasBounce;
                    bounceApplied = true;
                    if (hasBounce) moving = true;
                } else if (move != null) {
                    visBounceY = visBouncePitch = visBounceRoll = 0f;
                    lastHasBounce = false;
                }
                if (musicLayer.busy()) moving = true;
            } else {
                musicAudio.setEnabled(false);
            }
        }
        if (!bounceApplied && asset != null && move == null && (dynActive || dynSettled)) {
            placePitchOnly(accelPitch, rollA, 0f);
        }
        if (weatherLayer != null) {
            weatherLayer.update(elapsedMs, night, road, driving, reverseOn, yaw, frameTimeNanos);
            if (weatherLayer.needsAnimation()) moving = true;
        }

        if (!showRealMap && (road > 0f || road != lastDotRoad)) {
            float flow = (float) (14.0 * (1.0 - Math.exp(-speedKmh / 40.0)));
            updateDotsMesh(road * flow * elapsedMs / 1000f);
            lastDotRoad = road;
        } else if (showRealMap && dotsInScene) {
            dotsMat.setParameter("baseColorFactor", 0.55f, 0.58f, 0.64f, 0f);
            dotsInScene = inScene(dotsEntity, false, dotsInScene);
        }

        // 5. Camera framing (reverse camera is always full-screen and pauses this stage)
        float easeStep = -1f;
        float atEaseTarget = (looking || showing()) ? 0f : 1f;
        if (Math.abs(atEaseTarget - atEase) >= 0.002f) {
            easeStep = 1f - (float) Math.exp(-elapsedMs / 350f);
            atEase += (atEaseTarget - atEase) * easeStep;
            moving = true;
        } else atEase = atEaseTarget;
        float chase = road > 0f ? (float) (road * atEase * Math.pow(Math.max(0.0, -Math.cos(yaw)), 2)) : 0f;

        float bothTarget = CameraLogic.isShowingBothDoors(facing, stunt, reverseOn, driving, doors[0], doors[1]) ? 1f : 0f;
        if (Math.abs(bothTarget - climb) >= 0.002f) {
            if (easeStep < 0f) easeStep = 1f - (float) Math.exp(-elapsedMs / 350f);
            climb += (bothTarget - climb) * easeStep;
            moving = true;
        } else climb = bothTarget;
        if (Math.abs(climb - high) >= 0.002f) {
            if (easeStep < 0f) easeStep = 1f - (float) Math.exp(-elapsedMs / 350f);
            high += (climb - high) * easeStep;
            moving = true;
        } else high = climb;

        float standTarget = (move != null && !cut && !facing) ? move.back : 1f;
        float standStep = -1f;
        if (Math.abs(standTarget - standAim) >= 0.002f) {
            standStep = 1f - (float) Math.exp(-elapsedMs / 300f);
            standAim += (standTarget - standAim) * standStep;
            moving = true;
        } else standAim = standTarget;
        if (Math.abs(standAim - stand) >= 0.002f) {
            if (standStep < 0f) standStep = 1f - (float) Math.exp(-elapsedMs / 300f);
            stand += (standAim - stand) * standStep;
            moving = true;
        } else stand = standAim;

        float sx = viewW / 1024f, sy = viewH / 600f;
        float visW = Math.max(150f, viewW - asideWidth * sx);
        float visAspect = visW / Math.max(1f, viewH - dockOffset * sy);
        float fitZoom = Math.max(1f, 0.72f / Math.max(visAspect, 0.35f)); // no easing: the width is eased

        float distance = 8.6f - high * 0.8f + chase * (0.6f + driveCam.extraDistance());
        float rise = 3.7f + high * 2f + chase * (1.0f + driveCam.extraHeight()) - 0.55f;
        float range = (float) Math.hypot(distance, rise) * stand * fitZoom;
        float angle = Math.max(0.1f, Math.min((float) Math.atan2(rise, distance) + lift - low, 1.45f));
        float out = (float) (range * Math.cos(angle));
        if (panAimX != panX || panAimZ != panZ || panX != 0f || panZ != 0f) {
            float follow = 1f - (float) Math.exp(-elapsedMs / 220f);
            if (Math.abs(panAimX - panX) + Math.abs(panAimZ - panZ) >= 0.004f
                    || Math.abs(panX) + Math.abs(panZ) > 0f && move == null) moving = true;
            panX += (panAimX - panX) * follow;
            panZ += (panAimZ - panZ) * follow;
            if (move == null && Math.abs(panX) + Math.abs(panZ) < 0.004f) panX = panZ = 0f;
        }
        double px = panX + debugPanX;
        // driving: a steady chase view, or (before a manoeuvre) the fixed overview from above
        double yawEye = yaw;
        double lookLen = chase * (5.0 + 6.0 * driveCam.speedFactor); // look well past the car, further the faster
        double cx = px + Math.sin(yawEye) * out, cy = 0.55 + range * Math.sin(angle), cz = panZ + Math.cos(yawEye) * out;
        double tx = px, ty = 0.55, tz = panZ + lookLen;
        float fov = 30f + chase * (5f + driveCam.extraFov());
        float ov = driveCam.overview * atEase * (road > 0.01f && hasSmoothPos ? 1f : 0f);
        if (ov > 0.001f) {
            // the overview's camera and focus are in the car's frame (x right, z forward); the stage has +x on the left
            double ox = -driveCam.camRight, oz = driveCam.camFwd, fx = -driveCam.focusRight, fz = driveCam.focusFwd;
            // blend as "look at, from this far, in this direction" (not camera and target separately): the car cannot slip out of view half way
            double ctx = tx + (fx - tx) * ov, cty = ty + (0.55 - ty) * ov, ctz = tz + (fz - tz) * ov;
            double ax = cx - tx, ay = cy - ty, az = cz - tz, bx = ox - fx, by = driveCam.camH - 0.55, bz = oz - fz;
            double la = Math.sqrt(ax * ax + ay * ay + az * az), lb = Math.sqrt(bx * bx + by * by + bz * bz);
            if (la > 1e-6 && lb > 1e-6) {
                double dirT = 1.0 - Math.pow(1.0 - ov, 1.6); // pitches UP steeply first
                double lenT = Math.pow(ov, 1.25);            // expands range AFTER lifting
                double dx = ax / la + (bx / lb - ax / la) * dirT, dy = ay / la + (by / lb - ay / la) * dirT, dz = az / la + (bz / lb - az / la) * dirT;
                double dl = Math.sqrt(dx * dx + dy * dy + dz * dz), len = la + (lb - la) * lenT;
                if (dl > 1e-6) {
                    cx = ctx + dx / dl * len;
                    cy = cty + dy / dl * len;
                    cz = ctz + dz / dl * len;
                }
            }
            tx = ctx;
            ty = cty;
            tz = ctz;
            fov += (driveCam.fov - fov) * ov;
        }
        updateCameraProjection(fov);
        if (!camCacheValid || cx != lastCamCx || cy != lastCamCy || cz != lastCamCz
                || tx != lastCamTx || ty != lastCamTy || tz != lastCamTz) {
            camCacheValid = true;
            lastCamCx = cx; lastCamCy = cy; lastCamCz = cz;
            lastCamTx = tx; lastCamTy = ty; lastCamTz = tz;
            camera.lookAt(cx, cy, cz, tx, ty, tz, 0, 1, 0);
        }
        if (stepGhost(elapsedMs)) moving = true;

        // Smooth edges: 2x MSAA while driving, 4x once still, 0x during drags/parked motion for locked 60 fps
        if (moving || isDragging) {
            settledFrames = 0;
            setAaSamples((driving && !phoneLinked) ? AA_SAMPLES_DRIVING : 0);
        } else if (settledFrames < STILL_SETTLE_FRAMES) {
            settledFrames++;
            moving = true;
        } else {
            setAaSamples(phoneLinked ? 0 : AA_SAMPLES_STILL);
        }

        boolean rendered = false;
        if (fpsWindowStartNs == 0) fpsWindowStartNs = frameTimeNanos;
        if (swapChain != null) {
            // beginFrame says no when the GPU still holds the frame before last. On this unit that is
            // often only the display being slow to let go of a buffer, and skipping the frame then is what
            // makes the car stutter, so a frame or two in a row are drawn anyway; more than that is a
            // real stall, and the queue is left to drain
            boolean begun = renderer.beginFrame(swapChain, frameTimeNanos);
            if (!begun && lateRun < MAX_LATE_RUN) {
                lateRun++;
                fpsLate++;
                begun = true;
            } else if (begun) {
                lateRun = 0;
            }
            if (begun) {
                renderer.render(view);
                renderer.endFrame();
                if (!surfaceRendered && swapChainGen >= 0) {
                    surfaceRendered = true;
                    final int readyGen = swapChainGen;
                    mainHandler.post(() -> {
                        if (readyGen == surfaceGen) notifySurfaceReadyMain(true);
                    });
                }
                if (mapLayer != null) mapLayer.onFrameRendered();
                rendered = true;
                if (arrivalHoldFrames > 0) {
                    arrivalHoldFrames--;
                    if (arrivalHoldFrames == 0) {
                        freshWakeFrame = true;
                        lastFrameNs = frameTimeNanos;
                    }
                }
                if (asset != null && !firstCarFrameRendered) {
                    firstCarFrameRendered = true;
                    lastFrameNs = frameTimeNanos;
                    Consumer<Boolean> ready = onCarReady;
                    boolean carried = ghostDrawn;
                    if (ready != null) mainHandler.post(() -> ready.accept(carried));
                }
                if (firstCarFrameRendered && move == null && !arrivalFinishedNotified) {
                    arrivalFinishedNotified = true;
                    Runnable done = onArrivalFinished;
                    if (done != null) mainHandler.post(done);
                }
                fpsFrames++;
            } else {
                fpsSkipped++;
            }
        }
        long winNs = frameTimeNanos - fpsWindowStartNs;
        if (winNs >= 1_000_000_000L) {
            float fps = fpsFrames * 1_000_000_000f / winNs;
            Log.i(TAG, String.format("render fps=%.1f (frames=%d late=%d skipped=%d)", fps, fpsFrames, fpsLate, fpsSkipped));
            fpsSkipped = 0;
            fpsFrames = 0;
            fpsLate = 0;
            fpsWindowStartNs = frameTimeNanos;
        }

        running = moving || (swapChain != null && !rendered);
        reportBusy(running, frameTimeNanos);
        if (!running) { fpsFrames = 0; fpsLate = 0; fpsWindowStartNs = 0; }
        if (running) choreographerOnGl().postFrameCallback(this);
    }

    /**
     * A shader is compiled when something first uses it, which takes long enough to stall the
     * entrance. So draw the whole car once where it will park, while the screen is still covered.
     */
    private void warmUp(long frameTimeNanos) {
        if (warming == null) {
            if (swapChain == null) return;
            if (nightDrivenByTheme) {
                nightTransition.snap(nightTransition.to);
                night = nightTransition.value;
            } else {
                night = lightsOn ? 1f : 0f;
                nightTransition.snap(night);
            }
            if (night != lastClearNight) {
                updateClearColor();
                lastClearNight = night;
            }
            warmStartNs = System.nanoTime();
            place(null);
            look(PARKED_YAW);
            if (!renderer.beginFrame(swapChain, frameTimeNanos)) return;
            renderer.render(view);
            renderer.endFrame();
            warming = engine.createFence();
        }
        // Compiling takes seconds the first time; ask each frame instead of blocking the app
        if (warming.wait(Fence.Mode.FLUSH, 0) == Fence.FenceStatus.TIMEOUT_EXPIRED) return;
        engine.destroyFence(warming);
        warming = null;
        warmedUp = true;
        if (move != null) place(move.samples.get(0));
        lastFrameNs = System.nanoTime();
        Log.i(TAG, "warm up " + (lastFrameNs - warmStartNs) / 1_000_000 + " ms");
        HomeActivity.mark("car: warm up done");
    }

    /** The marks stay a few seconds after the last stunt, then fade; driving off fades them sooner. */
    private void fadeSkids(float elapsedMs) {
        skidAgeMs = stunt && !cut ? 0f : skidAgeMs + elapsedMs;
        float wanted = driving || reverseOn ? 0f : Math.max(0f, Math.min((6500f - skidAgeMs) / 1500f, 1f));
        // Never in one step, whatever it is that calls for them to go or to come back
        float step = elapsedMs / 700f;
        skidShown += Math.max(-step, Math.min(wanted - skidShown, step));
        float alpha = 0.7f * skidShown;
        float grey = (0.02f + 0.3f * night) * alpha; // lighter at night, or black would not show
        skidMat.setParameter("baseColorFactor", grey, grey, grey, alpha);
        if (wanted == 0f && skidShown <= 0f) clearSkids();
    }

    /** Whether hazard lights flash during a stunt (a setting; on by default). */
    void setStuntHazards(boolean on) {
        stuntHazards = on;
        wake();
    }

    void setAccessories(CarAccessories.State next) {
        final CarAccessories.State clean = next != null ? next : CarAccessories.State.DEFAULT;
        onGl(() -> setAccessoriesOnGl(clean));
    }

    private void setAccessoriesOnGl(CarAccessories.State next) {
        if (next.equals(accessories)) return;
        accessories = next;
        syncAccessoriesOnGl();
        if (asset != null) applyLights(System.nanoTime(), 0f);
        wake();
    }

    /**
     * Hook for 3D accessory glTF assets. Entries with {@code modelReady == false} stay no-op on
     * the render thread until their {@code assets/model/acc_*.glb} meshes are added to the catalog.
     */
    private void syncAccessoriesOnGl() {
        if (engine == null || asset == null) return;
        for (CarAccessories.Placement p : accessories.enabledPlacements()) {
            if (!p.isModelReady()) continue;
            // Ready for 3D asset attachment: load p.stageHook().assetPath off-thread, parent root to
            // asset.getFirstEntityByName(p.anchor.parentNode) with p.anchor.toMatrix(mTmp, 0).
        }
    }

    private void stepArrival(float elapsedMs) {
        arrivalMs += elapsedMs;
        float at = Math.min(arrivalMs / 1000f * CarArrivals.RATE, move.samples.size() - 1);
        int i = (int) at;
        float part = at - i;
        CarArrivals.Sample now = move.samples.get(i);
        CarArrivals.Sample next = move.samples.get(Math.min(i + 1, move.samples.size() - 1));
        if (!cut && (driving || (reverseOn && !reversingAtStart))) {
            cut = true;
            settle();
        }
        CarArrivals.Sample pose = arrivalPose;
        pose.x = now.x + (next.x - now.x) * part;
        pose.y = now.y + (next.y - now.y) * part;
        pose.z = now.z + (next.z - now.z) * part;
        pose.h = now.h + (next.h - now.h) * part;
        pose.tilt = now.tilt + (next.tilt - now.tilt) * part;
        pose.bank = now.bank + (next.bank - now.bank) * part;
        pose.pitch = now.pitch + (next.pitch - now.pitch) * part;
        pose.roll = now.roll + (next.roll - now.roll) * part;
        pose.heave = now.heave + (next.heave - now.heave) * part;
        pose.steer = now.steer + (next.steer - now.steer) * part;
        pose.warp = now.warp + (next.warp - now.warp) * part;
        if (cut) {
            cutMs += elapsedMs;
            float t = Math.min(cutMs / 1300f, 1f);
            float keep = 1f - t * t * (3f - 2f * t);
            pose.h = (float) Math.atan2(Math.sin(pose.h), Math.cos(pose.h)) * keep;
            pose.x *= keep; pose.y *= keep; pose.z *= keep;
            pose.tilt *= keep; pose.bank *= keep; pose.pitch *= keep;
            pose.roll *= keep; pose.heave *= keep; pose.steer *= keep; pose.warp *= keep;
        }
        // Brake lamps belong to a stunt only: the entrance rolls in without them. Reversing lamps are for both.
        moveBrake = stunt && !cut && now.brake;
        moveReverse = !cut && now.reverse;
        if (stunt && !cut) laySkids(i);
        if (cut || i >= move.rampGone) rampWanted = false;
        if (stunt && !cut) {
            CarArrivals.frame(move.samples, at, yaw, framed);
            // The camera's frame trails the car, which is what keeps a big stunt in view, but it also
            // moves with the view's direction: turning the view around it then swung about a point that
            // was not the car. While it is being turned, the view pivots about the car itself instead.
            panX = panAimX = framed[0] + (pose.x - framed[0]) * lookBlend;
            panZ = panAimZ = framed[1] + (pose.z - framed[1]) * lookBlend;
        } else {
            panAimX = panAimZ = 0f;
        }
        if (!facing && arrivalMs > move.samples.size() * 1000f / CarArrivals.RATE - 1500f) {
            facing = true;
            if (!(stunt && (looking || isDragging || spin != 0f))) retarget();
        }
        float dt = elapsedMs / 1000f;
        float most = now.slideFront ? 24f : 9f; // wheelspin has to look like it
        float front = Math.max(-most, Math.min(now.spinFront, most)) * dt;
        float rear = Math.max(-9f, Math.min(now.spinRear, 9f)) * dt;
        wheelSpin[0] += front;
        wheelSpin[1] += front;
        wheelSpin[2] += rear;
        wheelSpin[3] += rear;
        warp = pose.warp;
        boolean finished = cut ? cutMs >= 1300f : i >= move.samples.size() - 1;
        TransformManager tm = engine.getTransformManager();
        tm.openLocalTransformTransaction();
        try {
            if (finished) {
                boolean keepView = stunt && looking && !cut;
                move = null;
                stunt = false;
                moveBrake = moveReverse = false;
                panAimX = panAimZ = 0f;
                placeInTx(tm, null);
                warp = 0f;
                applyWheelsInTx(tm, 0f);
                if (keepView) arrived = facing = true; // the usual wait after a drag brings it home
                else settle();
            } else {
                placeInTx(tm, pose);
                applyWheelsInTx(tm, pose.steer);
            }
        } finally {
            tm.commitLocalTransformTransaction();
        }
    }

    private void place(CarArrivals.Sample p) {
        if (asset == null) return;
        TransformManager tm = engine.getTransformManager();
        tm.openLocalTransformTransaction();
        try {
            placeInTx(tm, p);
        } finally {
            tm.commitLocalTransformTransaction();
        }
    }

    private void placeInTx(TransformManager tm, CarArrivals.Sample p) {
        if (asset == null) return;
        float x = p != null ? p.x : 0f, y = p != null ? p.y : 0f, z = p != null ? p.z : 0f;
        float h = p != null ? p.h : 0f, tilt = p != null ? p.tilt : 0f, bank = p != null ? p.bank : 0f;
        float pitch = p != null ? p.pitch : 0f, roll = p != null ? p.roll : 0f, heave = p != null ? p.heave : 0f;
        float hDeg = (float) Math.toDegrees(h);

        // Root car (YXZ)
        Matrix.setIdentityM(mTmp, 0);
        Matrix.translateM(mTmp, 0, x, y, z);
        if (hDeg != 0f) Matrix.rotateM(mTmp, 0, hDeg, 0f, 1f, 0f);
        if (tilt != 0f) Matrix.rotateM(mTmp, 0, (float) Math.toDegrees(tilt), 1f, 0f, 0f);
        if (bank != 0f) Matrix.rotateM(mTmp, 0, (float) Math.toDegrees(bank), 0f, 0f, 1f);
        tm.setTransform(tm.getInstance(rootEntity), mTmp);

        placePitchOnlyInTx(tm, pitch, roll, heave);

        // Shadow & headlight pools
        float shadowAlpha = y == 0f ? 1f : (float) Math.pow(Math.max(0f, 1f - y / 4.5f), 1.6);
        float shadowScale = 1f + y * 0.06f;
        if (shadowAlpha != lastShadowAlpha) {
            lastShadowAlpha = shadowAlpha;
            shadowMat.setParameter("baseColorFactor", 1f, 1f, 1f, shadowAlpha);
        }
        Matrix.setIdentityM(mTmp, 0);
        Matrix.translateM(mTmp, 0, x, 0.002f, z);
        if (hDeg != 0f) Matrix.rotateM(mTmp, 0, hDeg, 0f, 1f, 0f);
        if (shadowScale != 1f) Matrix.scaleM(mTmp, 0, shadowScale, 1f, shadowScale);
        tm.setTransform(tm.getInstance(shadowEntity), mTmp);

        float dip = tilt + pitch;
        float reach = y * 1.6f - Math.max(-0.2f, Math.min(dip, 0.2f)) * 5f;
        lit = (y == 0f && dip >= 0f) ? 1f
                : (float) (Math.pow(Math.max(0f, 1f - y / 1.4f), 2) * Math.max(0f, 1f - Math.max(0f, -dip) * 3f));
        beamX = x;
        carY = y;
        beamZ = z;
        beamHeading = h;
        beamReach = reach;
        beamsTransformDirty = true;
        updateBeams();
        if (beamsInScene) placeBeamsInTx(tm);
    }

    /**
     * The headlights' pools on the floor. Parked, there is little floor on screen ahead of the car, so
     * they are short and close; on the road they stretch out, to be seen past the car from behind.
     */
    private void placeBeams() {
        beamsTransformDirty = true;
        if (!beamsInScene || beamLeftEntity == 0) return;
        placeBeamsInTx(engine.getTransformManager());
    }

    private void placeBeamsInTx(TransformManager tm) {
        if (beamLeftEntity == 0) return;
        beamsTransformDirty = false;
        float hx = (float) (beamX + Math.sin(beamHeading) * beamReach);
        float hz = (float) (beamZ + Math.cos(beamHeading) * beamReach);
        float hDeg = (float) Math.toDegrees(beamHeading);
        for (int s = 0; s < 2; s++) {
            Matrix.setIdentityM(mTmp, 0);
            Matrix.translateM(mTmp, 0, hx, 0.008f, hz);
            if (hDeg != 0f) Matrix.rotateM(mTmp, 0, hDeg, 0f, 1f, 0f);
            Matrix.translateM(mTmp, 0, (s == 0 ? 1f : -1f) * (0.42f + 0.18f * road), 0f, 2.1f + 1.1f * road);
            Matrix.scaleM(mTmp, 0, 0.75f + 0.25f * road, 1f, 0.55f + 0.45f * road);
            tm.setTransform(tm.getInstance(s == 0 ? beamLeftEntity : beamRightEntity), mTmp);
        }
    }

    private void placePitchOnly(float pitch) {
        placePitchOnly(pitch, 0f, 0f);
    }

    private void placePitchOnly(float pitch, float roll, float heave) {
        if (chassisEntity == 0) return;
        placePitchOnlyInTx(engine.getTransformManager(), pitch, roll, heave);
    }

    private void placePitchOnlyInTx(TransformManager tm, float pitch, float roll, float heave) {
        if (chassisEntity == 0) return;
        float rideY = (rideFrontMm + rideRearMm) / 2000f;
        float ridePitch = rideRearMm == rideFrontMm ? 0f : (float) Math.asin((rideRearMm - rideFrontMm) / 2442.0);
        float totalPitch = pitch + ridePitch;

        // ZXY rotation around SPRUNG pivot
        Matrix.setIdentityM(mTmp, 0);
        if (roll != 0f) Matrix.rotateM(mTmp, 0, (float) Math.toDegrees(roll), 0f, 0f, 1f);
        if (totalPitch != 0f) Matrix.rotateM(mTmp, 0, (float) Math.toDegrees(totalPitch), 1f, 0f, 0f);
        Matrix.multiplyMV(mRotPivot, 0, mTmp, 0, mPivot, 0);

        Matrix.setIdentityM(mTmp2, 0);
        Matrix.translateM(mTmp2, 0, -mRotPivot[0], SPRUNG - mRotPivot[1] + heave + rideY, -mRotPivot[2]);
        Matrix.multiplyMM(mTmp, 0, mTmp2, 0, mTmp, 0);
        tm.setTransform(tm.getInstance(chassisEntity), mTmp);
    }

    private void applyWheels(float steer) {
        TransformManager tm = engine.getTransformManager();
        tm.openLocalTransformTransaction();
        try {
            applyWheelsInTx(tm, steer);
        } finally {
            tm.commitLocalTransformTransaction();
        }
    }

    private void applyWheelsInTx(TransformManager tm, float steer) {
        float steerDeg = (float) Math.toDegrees(steer);
        if (steerFL != 0) {
            Matrix.setIdentityM(mTmp, 0);
            Matrix.translateM(mTmp, 0, 0.719f, 0.298f + warp, 1.221f);
            if (steerDeg != 0f) Matrix.rotateM(mTmp, 0, steerDeg, 0f, 1f, 0f);
            tm.setTransform(tm.getInstance(steerFL), mTmp);
        }
        if (steerFR != 0) {
            Matrix.setIdentityM(mTmp, 0);
            Matrix.translateM(mTmp, 0, -0.719f, 0.298f - warp, 1.221f);
            if (steerDeg != 0f) Matrix.rotateM(mTmp, 0, steerDeg, 0f, 1f, 0f);
            tm.setTransform(tm.getInstance(steerFR), mTmp);
        }
        setSpin(tm, wheelFL, 0f, 0f, 0f, wheelSpin[0]);
        setSpin(tm, wheelFR, 0f, 0f, 0f, wheelSpin[1]);
        setSpin(tm, wheelRL, 0.719f, 0.298f - warp, -1.221f, wheelSpin[2]);
        setSpin(tm, wheelRR, -0.719f, 0.298f + warp, -1.221f, wheelSpin[3]);
    }

    private void setSpin(TransformManager tm, int entity, float tx, float ty, float tz, float rx) {
        if (entity == 0) return;
        Matrix.setIdentityM(mTmp, 0);
        if (tx != 0f || ty != 0f || tz != 0f) Matrix.translateM(mTmp, 0, tx, ty, tz);
        if (rx != 0f) Matrix.rotateM(mTmp, 0, (float) Math.toDegrees(rx), 1f, 0f, 0f);
        tm.setTransform(tm.getInstance(entity), mTmp);
    }

    private void applyAnimations() {
        boolean any = false;
        for (int i = 0; i < clipIdx.length; i++) {
            if (clipIdx[i] >= 0 && opened[i] != lastAppliedOpened[i]) {
                lastAppliedOpened[i] = opened[i];
                // gltfio wraps the time around the clip, so exactly the end would draw it shut
                animator.applyAnimation(clipIdx[i], Math.min(opened[i] * clipDur[i], clipDur[i] - 0.001f));
                any = true;
            }
        }
        if (any) animator.updateBoneMatrices();
    }

    private void updateBeams() {
        if (beamLeftMat == null || beamRightMat == null) return;
        float bAlpha = lit * 0.75f * bulbGlow(bulbHead);
        if (bAlpha != lastBeamAlpha) {
            lastBeamAlpha = bAlpha;
            beamLeftMat.setParameter("baseColorFactor", 1f, 1f, 1f, bAlpha);
            beamRightMat.setParameter("baseColorFactor", 1f, 1f, 1f, bAlpha);
        }
        boolean beamsWanted = bAlpha > 0.003f;
        boolean wasInScene = beamsInScene;
        beamsInScene = inScene(beamLeftEntity, beamsWanted, wasInScene);
        inScene(beamRightEntity, beamsWanted, wasInScene);
        if (beamsInScene && beamsTransformDirty) {
            placeBeamsInTx(engine.getTransformManager());
        }
    }

    private static float stepBulb(float cur, boolean targetOn, float dt) {
        float target = targetOn ? 1f : 0f;
        if (cur == target) return cur;
        float tau = targetOn ? BULB_RISE_TAU_S : BULB_FALL_TAU_S;
        float next = cur + (target - cur) * (1f - (float) Math.exp(-dt / tau));
        return Math.abs(next - target) < 0.004f ? target : next;
    }

    /** Subtle non-linear curve so incandescent filaments dim warmly before extinguishing. */
    private static float bulbGlow(float b) {
        return b * (0.4f + 0.6f * b);
    }

    private boolean applyLights(long nowNs, float dt) {
        // A stunt flashes the hazards (unless turned off in the settings); the car's own indicators go on as before
        boolean hazard = stuntHazards && stunt && move != null && !cut;
        boolean left = lampIndL || hazard, right = lampIndR || hazard;
        boolean flash = (left || right) && ((nowNs / 380_000_000L) % 2 == 0);
        boolean iL = left && flash, iR = right && flash;
        boolean brake = lampBrake || moveBrake, back = reverseOn || moveReverse;

        boolean snap = dt <= 0f;
        float nextHead = snap ? (lightsOn ? 1f : 0f) : stepBulb(bulbHead, lightsOn, dt);
        float nextTail = snap ? (lightsOn ? 1f : 0f) : stepBulb(bulbTail, lightsOn, dt);
        float nextBrake = snap ? (brake ? 1f : 0f) : stepBulb(bulbBrake, brake, dt);
        float nextRev = snap ? (back ? 1f : 0f) : stepBulb(bulbRev, back, dt);
        float nextFogF = snap ? (lampFogF ? 1f : 0f) : stepBulb(bulbFogF, lampFogF, dt);
        float nextFogR = snap ? (lampFogR ? 1f : 0f) : stepBulb(bulbFogR, lampFogR, dt);
        float nextIndL = snap ? (iL ? 1f : 0f) : stepBulb(bulbIndL, iL, dt);
        float nextIndR = snap ? (iR ? 1f : 0f) : stepBulb(bulbIndR, iR, dt);

        boolean tailDirty = snap || nextTail != bulbTail || nextBrake != bulbBrake;
        if (snap || nextHead != bulbHead) {
            bulbHead = nextHead;
            setLamp("light_head", 6f * bulbGlow(bulbHead));
            updateBeams();
        }
        if (snap || nextBrake != bulbBrake) {
            bulbBrake = nextBrake;
            setLamp("light_brake", 6f * bulbGlow(bulbBrake));
        }
        if (tailDirty) {
            bulbTail = nextTail;
            float tTail = bulbGlow(bulbTail);
            float tBrake = bulbGlow(bulbBrake);
            setLamp("light_tail", 0.55f * tTail + (2.4f - 0.55f * tTail) * tBrake);
        }
        if (snap || nextRev != bulbRev) {
            bulbRev = nextRev;
            setLamp("light_reverse", 12f * bulbGlow(bulbRev));
        }
        if (snap || nextFogF != bulbFogF) {
            bulbFogF = nextFogF;
            setLamp("light_fog_front", 5.5f * bulbGlow(bulbFogF));
        }
        if (snap || nextFogR != bulbFogR) {
            bulbFogR = nextFogR;
            setLamp("light_fog_rear", 7f * bulbGlow(bulbFogR));
        }
        if (snap || nextIndL != bulbIndL) {
            bulbIndL = nextIndL;
            setLamp("light_indicator_left", 3.4f * bulbGlow(bulbIndL));
            setIndicatorReflector(indLeftOpaque, bulbIndL);
        }
        if (snap || nextIndR != bulbIndR) {
            bulbIndR = nextIndR;
            setLamp("light_indicator_right", 3.4f * bulbGlow(bulbIndR));
            setIndicatorReflector(indRightOpaque, bulbIndR);
        }
        boolean auxHellaOn = accessories.isLightAccessoryLit(
                CarAccessories.ID_HELLA_3000, lightsOn, lampHighBeam);
        float nextAuxHella = snap ? (auxHellaOn ? 1f : 0f) : stepBulb(bulbAuxHella, auxHellaOn, dt);
        if (snap || nextAuxHella != bulbAuxHella) {
            bulbAuxHella = nextAuxHella;
            setLamp("light_aux_hella", 7.5f * bulbGlow(bulbAuxHella));
        }

        return bulbHead != (lightsOn ? 1f : 0f)
                || bulbTail != (lightsOn ? 1f : 0f)
                || bulbBrake != (brake ? 1f : 0f)
                || bulbRev != (back ? 1f : 0f)
                || bulbFogF != (lampFogF ? 1f : 0f)
                || bulbFogR != (lampFogR ? 1f : 0f)
                || bulbIndL != (iL ? 1f : 0f)
                || bulbIndR != (iR ? 1f : 0f)
                || bulbAuxHella != (auxHellaOn ? 1f : 0f);
    }

    private void setLamp(String name, float intensity) {
        List<MaterialInstance> list = lampMats.get(name);
        float[] c = lampColors.get(name);
        if (list == null || c == null) return;
        for (int i = 0, n = list.size(); i < n; i++) {
            list.get(i).setParameter("emissiveFactor", c[0] * intensity, c[1] * intensity, c[2] * intensity);
        }
    }

    private static void setIndicatorReflector(List<MaterialInstance> list, float b) {
        // Suppress chrome/blue studio reflection proportionally so ACES keeps the front indicator crisp amber
        float r = 0.7105665f + (0.35f - 0.7105665f) * b;
        float g = 0.7293471f + (0.045f - 0.7293471f) * b;
        float bl = 0.76776874f + (0f - 0.76776874f) * b;
        float metallic = 1f + (0.85f - 1f) * b;
        float roughness = 0.14f + (0.28f - 0.14f) * b;
        for (int i = 0, n = list.size(); i < n; i++) {
            MaterialInstance mi = list.get(i);
            mi.setParameter("baseColorFactor", r, g, bl, 1f);
            mi.setParameter("metallicFactor", metallic);
            mi.setParameter("roughnessFactor", roughness);
        }
    }

    private void updateDotsMesh(float travelled) {
        if (road <= 0.001f && travelled == 0f) {
            dotsMat.setParameter("baseColorFactor", 0.55f, 0.58f, 0.64f, 0f);
            dotsInScene = inScene(dotsEntity, false, dotsInScene);
            return;
        }
        dotsInScene = inScene(dotsEntity, true, dotsInScene);
        dotBuf.clear();
        float s = 0.11f;
        for (int r = 0; r < ROWS; r++) {
            float z = dotZ[r] - travelled;
            if (z < DOT_NEAR) z += DOT_FAR - DOT_NEAR;
            dotZ[r] = z;
            for (int c = 0; c < COLS; c++) {
                float x = (c - (COLS - 1) / 2f) * DOT_ACROSS;
                dotBuf.put(x - s).put(0.004f).put(z - s);
                dotBuf.put(x + s).put(0.004f).put(z - s);
                dotBuf.put(x + s).put(0.004f).put(z + s);
                dotBuf.put(x - s).put(0.004f).put(z + s);
            }
        }
        dotBuf.flip();
        dotVb.setBufferAt(engine, 0, dotBuf);
        float rC = 0.54f + (0.46f - 0.54f) * night, gC = 0.58f + (0.51f - 0.58f) * night, bC = 0.64f + (0.60f - 0.64f) * night;
        dotsMat.setParameter("baseColorFactor", rC, gC, bC, road * 0.7f);
        dotsMat.setParameter("dotBounds", (float) viewW, (float) viewH, asideWidth / 1024f, 1f);
    }

    private static final float DAYLIGHT = 1.45f; // how much brighter the car is than at night

    private void updateClearColor() {
        // Without post-processing the clear colour goes to the screen as it is, so day #f2f2f7 and
        // night #0a0b0e match the page exactly
        float r = (0xf2 / 255f) + ((0x0a - 0xf2) / 255f) * night;
        float g = (0xf2 / 255f) + ((0x0b - 0xf2) / 255f) * night;
        float b = (0xf7 / 255f) + ((0x0e - 0xf7) / 255f) * night;
        matGlobalBuf[0] = DAYLIGHT + (1f - DAYLIGHT) * night;
        matGlobalBuf[1] = 0f;
        matGlobalBuf[2] = 0f;
        matGlobalBuf[3] = 0f;
        view.setMaterialGlobal(0, matGlobalBuf);
        clearColorBuf[0] = r;
        clearColorBuf[1] = g;
        clearColorBuf[2] = b;
        clearColorBuf[3] = 1f;
        clearOpts.clearColor = clearColorBuf;
        renderer.setClearOptions(clearOpts);
    }

    private void updateCameraProjection() {
        updateCameraProjection(30f);
    }

    private int vpX = -1, vpY, vpW, vpH;

    /**
     * Only the part of the surface that is not under the rail and the side panel is drawn. The page
     * covers the rest with opaque cards, so shading it cost a third of the GPU for nothing. It is the
     * same picture at the same pixel size: the projection is stretched to fill the smaller viewport.
     */
    private void updateCameraProjection(float fov) {
        if (fov == lastProjFov && viewW == lastProjW && viewH == lastProjH
                && asideWidth == lastProjAside && dockOffset == lastProjDock && vpX >= 0) {
            return;
        }
        lastProjFov = fov;
        lastProjW = viewW;
        lastProjH = viewH;
        lastProjAside = asideWidth;
        lastProjDock = dockOffset;
        float aspect = (float) viewW / Math.max(1f, viewH);
        shownFov = fov;
        camera.setProjection(fov, aspect, 0.75f, 260f, Camera.Fov.VERTICAL);
        camera.setShift(0.0, 0.0);
        float sx = viewW / 1024f, sy = viewH / 600f;
        int left = Math.max(0, Math.min(viewW - 64, Math.round(RAIL * sx) - 2));
        // Tuck the right viewport edge behind the side cards (+14 px) so no MSAA/clear seam is visible in the 12 px margin
        int right = Math.max(left + 64, Math.min(viewW, Math.round(viewW - asideWidth * sx) + 14));
        int bottom = Math.max(0, Math.min(viewH - 64, Math.round(dockOffset * sy) - 2));
        int w = right - left, h = viewH - bottom;
        // The viewport is centred on what the page leaves visible, as the old shift did for the whole surface
        camera.setScaling((double) viewW / w, (double) viewH / h);
        if (left != vpX || bottom != vpY || w != vpW || h != vpH) {
            vpX = left; vpY = bottom; vpW = w; vpH = h;
            view.setViewport(new Viewport(left, bottom, w, h));
        }
    }
}
