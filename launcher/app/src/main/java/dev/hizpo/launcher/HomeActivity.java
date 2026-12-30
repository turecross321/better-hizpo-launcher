package dev.hizpo.launcher;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.media.AudioManager;
import android.view.KeyEvent;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The home screen, drawn natively: a rail, the car (CarStageView, behind the window) with a column of
 * cards beside it, and panels for radio, music and video, settings and apps. See README.
 *
 * Layers, back to front: the car's surface, a cover that hides it until it has drawn, the video surface,
 * the HUD (every view of ours), the reverse camera. Nothing is ever faded or scaled as a whole: only the
 * HUD's children are, or the car would be cut out of the window.
 */
public class HomeActivity extends Activity {
    private static final int W = 1024, H = 600, RAIL = 88;
    private static final String REVERSE_LAUNCH = "reverse_launch";
    /** Unified Day<->Night crossfade duration shared between UI Choreographer and Filament 3D stage. */
    static final long THEME_TRANSITION_NS = 360_000_000L;

    private static boolean visible;
    private static HomeActivity current;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences homePrefs;
    private HomeState state;
    private Theme theme = Theme.DAY;
    private float themeNightFrac, themeFromFrac, themeToFrac;
    private long themeStartNs;
    private boolean themeTargetNight, themeTransitionActive;
    private boolean aaNightPushed, lastPushedAaNight;
    private Screen screen = Screen.HOME;
    private boolean cinemaOn;
    private boolean resumed, shown, wasShown, destroyed, restStarted, carReady, carSurfaceReady,
            firstHudFrameDrawn, arrivalFinished, busy, carInteracting;
    private Runnable[] pendingWarmSteps;
    private int pendingWarmIndex;
    private final SharedPreferences.OnSharedPreferenceChangeListener tabPrefsListener = (sp, key) -> {
        if (key == null || SettingsSheetView.TAB_RADIO.equals(key)
                || SettingsSheetView.TAB_MUSIC.equals(key)
                || SettingsSheetView.TAB_VIDEO.equals(key)
                || SettingsSheetView.TAB_AUX.equals(key)) {
            ui.post(() -> {
                if (!destroyed) applyTabVisibility();
            });
        }
    };
    private boolean reverseActive, reverseReturn, reverseFinishedBeforeResume;
    private int pendingChanges;

    private FrameLayout root, hud, panelHost;
    private View cover;
    private SurfaceView videoSurface;
    private CarStageView carStage;
    private ReverseCamera reverseCamera;
    private CarSource source;
    private RadioController radio;
    private LocalMedia localMedia;
    private AppCatalog catalog;
    private NavFeed navFeed;
    private NavFeed.NavInfo navInfo = NavFeed.NavInfo.INACTIVE, debugNav;
    private long navPacketMs;
    private boolean debugGps;

    private StageView stageView;
    private StageGhostView ghost;
    private ReversePill reversePill;
    private ThermalPillView thermalPill;
    private ThermalMonitor thermalMonitor;
    private RoadRiskPillView roadRiskPill;
    private RoadRiskPillView.DetailCard roadRiskDetail;
    private volatile RoadRiskProvider roadRiskProvider = RoadRiskProvider.NO_OP;
    private RoadRiskSpeaker roadRiskSpeaker;
    private RoadRiskState liveRoadRisk = RoadRiskState.INACTIVE;
    private RoadRiskState debugRoadRisk;
    private RestartConfirmOverlay restartOverlay;
    private SpeedHudView speedHud;
    private final PriorityRoadTracker priorityRoadTracker = new PriorityRoadTracker();
    private BentoView bento;
    private SettingsSheetView settings;
    private RailView rail;
    private float railTargetX;
    private Btn auxRailBtn;
    private StageQuickBar quickBar;
    private Btn resetCamBtn;
    private RadioPanelView radioPanel;
    private MediaPanelView mediaPanel;
    private AuxCdPanelView auxCdPanel;
    private AppsGridView appsPanel;
    private CinemaView cinema;
    private AaPreviewOverlayView aaPreviewOverlay;
    private AaClient aaClient;
    private TextView toast;
    private GradientDrawable toastBg;
    private enum AutoFailAction { NONE, RETRY, OPEN_AA }
    static final long AUTO_WAIT_MS = 20_000L, AUTO_STAGE_EXTEND_MS = 30_000L,
            AUTO_CONNECT_POLL_MS = 10_000L, AUTO_MAX_CONNECT_MS = 70_000L,
            AUTO_STAGE_MS = 2_000L, AUTO_ERROR_MS = 8_000L;
    private static final int MAX_QUICK_APPS = 4;
    private static final class RecentApp {
        final String pkg, activity;
        RecentApp(String pkg, String activity) {
            this.pkg = pkg;
            this.activity = activity;
        }
    }
    private final List<RecentApp> recentApps = new ArrayList<>(MAX_QUICK_APPS);
    private boolean auxCdOpen, quickBarShown, cameraOverridden, resetCamShown;
    private boolean thermalWarningActive, thermalPillShown, roadRiskPillShown, roadRiskDetailShown;
    private boolean carActive, bentoTransitioning, homeOccluded;
    private Runnable deferredLoadList;
    private final Runnable deferredCarResume = () -> {
        if (destroyed || !resumed || !carWanted() || carStage == null) return;
        carActive = true;
        carStage.resume();
        scheduleWakeArrivalIfPending();
    };
    private final Runnable finishBentoTransition = () -> {
        bentoTransitioning = false;
        if (!destroyed) updateEq();
    };
    private final Runnable deferredStartupAa = this::runDeferredStartupAa;

    private void runDeferredStartupAa() {
        if (destroyed) return;
        final boolean auto = state.autoConnect;
        final int density = state.aaDensity, res = state.aaRes, fps = state.aaFps;
        final boolean dockRight = state.aaDockRight;
        ioExec.execute(() -> {
            if (destroyed) return;
            if (auto) AndroidAuto.wake(HomeActivity.this, state);
            else {
                AndroidAuto.setAutoConnect(HomeActivity.this, false);
                AndroidAuto.sendConfig(HomeActivity.this, density, dockRight, res, fps);
                if (!AndroidAuto.isConnected()) AndroidAuto.disconnect(HomeActivity.this, false);
            }
        });
        if (aaClient != null) aaClient.bind();
    }
    private boolean waitingForAuto, pendingWakeArrival, aaUiOn, drivingMode, userLeftSinceWake, gpsMoving;
    private volatile boolean aaServiceLinked;
    private long preserveAudioUntilMs, autoConnectStartedMs;
    private boolean preserveRadioOnLink;
    private String lastAutoLink = "", lastAutoStage = "idle";
    private String autoCardError = "";
    private AutoFailAction autoFailAction = AutoFailAction.NONE;
    private long lastWake = -10_000;
    private long lastHwReapplyMs = -10_000;
    private static final long MEDIA_LIST_FRESH_MS = 15_000L;
    private volatile int cachedMcuSource = -1;
    private volatile List<LocalMedia.Item> cachedAudioItems, cachedVideoItems;
    private volatile long lastAudioListMs, lastVideoListMs;
    private volatile CarArrivals.Move prebuiltWakeMove;
    private volatile boolean prebuildingWakeMove;
    private boolean catalogRequested;
    private final java.util.concurrent.ExecutorService ioExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(() -> {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    r.run();
                }, "206HomeIO");
                t.setDaemon(true);
                return t;
            });
    private OfflineSpeedLimitLookup offlineSpeedLookup;
    private SpeedLimitLookup.Debug speedLimitLookup = new SpeedLimitLookup.Debug(SpeedLimitLookup.NONE);
    private final java.util.concurrent.ExecutorService speedLimitExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "206SpeedLimit"));
    private SpeedLimitLookup.Result lastValidLimit = SpeedLimitLookup.Result.UNKNOWN;

    static boolean isAlive() { return current != null; }

    /** True when the 88 px left RailView is on screen and not covered by a full-screen surface. */
    static boolean railShowing() {
        HomeActivity h = current;
        return visible && h != null && h.state != null
                && !h.cinemaOn && !h.state.reverse
                && !h.offlineMapOpen() && !h.searchOpen()
                && !h.aaPreviewOpen() && !h.carBridgeOpen();
    }

    /** True when the center 3D car / driving map stage (x=88..664) is visible (Home or Settings). */
    static boolean stageShowing() {
        HomeActivity h = current;
        return railShowing() && h != null && !h.auxCdOpen
                && (h.screen == Screen.HOME || h.screen == Screen.SETTINGS);
    }

    /** True when bottom-left of the car stage (x=104..360, y=468..584) is occupied by SpeedHudView. */
    static boolean stageBottomLeftOccupied() {
        HomeActivity h = current;
        if (!stageShowing() || h == null) return false;
        return h.drivingMode || (h.speedHud != null && h.speedHud.getVisibility() == View.VISIBLE);
    }

    /** True when a top-left bar/header occupies y=8..80 at the volume dial's X column. */
    static boolean topLeftBarShowing() {
        HomeActivity h = current;
        if (!visible || h == null || h.state == null || h.state.reverse) return false;
        if (railShowing()) {
            if (h.auxCdOpen) return true;
            if (h.screen == Screen.HOME) return h.quickBarShown || h.routeTestRunning;
            if (h.screen == Screen.SETTINGS) return h.routeTestRunning;
            return false;
        }
        return h.offlineMapOpen() || h.aaPreviewOpen() || h.cinemaOn;
    }

    /** Whether the car and its cards are what is on screen (not an app list, not another app). */
    static boolean dockShowing() {
        return visible && current != null && current.screen == Screen.HOME
                && !current.auxCdOpen && !current.cinemaOn
                && !current.state.reverse && !current.offlineMapOpen()
                && !current.searchOpen() && !current.aaPreviewOpen()
                && !current.carBridgeOpen();
    }

    /** True when the top-left StageQuickBar (AA voice mic / recent-app shortcuts) is visible on Home. */
    static boolean quickBarShowing() {
        return dockShowing() && current != null && current.quickBarShown;
    }

    private static volatile boolean inCall; // a phone call is on: the speed-compensated volume holds still
    private float speedKmh; // the last speed the car told
    private final Runnable speedVolumeTick = this::applySpeedVolume;

    /** The strength of the speed-compensated volume was changed in Settings: take it up at once. Main thread. */
    static void speedVolumeChanged() {
        if (current != null) current.applySpeedVolume();
    }

    /**
     * Speed-compensated volume: raises the media volume a few silent steps with speed and gives it back.
     * Held in a call, in reverse, or while a finger is on the volume dial. Ticks again while it is settling,
     * so that the steps keep their pace between the one-a-second GPS fixes.
     */
    private void applySpeedVolume() {
        ui.removeCallbacks(speedVolumeTick);
        if (destroyed) return;
        boolean hold = state.reverse || inCall || VolumeOverlay.held();
        int level = SpeedVolume.onSpeed(this, speedKmh, hold);
        if (level >= 0) VolumeOverlay.setMediaSilent(level);
        if (SpeedVolume.settling()) ui.postDelayed(speedVolumeTick, 700);
    }

    /** The folded call for the side column's card, or null for none. Main thread. */
    static void call(CallInfo call) {
        inCall = call != null;
        if (current != null && current.bento != null) current.bento.setCall(call);
    }

    /** Milliseconds since the process started, for the startup log lines (tag 206Start). */
    static void mark(String what) {
        android.util.Log.i("206Start", what + " +" + (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) + " ms");
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // Crash shield first, before any engine or view exists: a loop of crashes (or silent deaths) opens RecoveryActivity
        SafeFallback.install(this);
        if (SafeFallback.beginStartup(this)) {
            SafeFallback.launchRecovery(this, (String) null);
            finish();
            return;
        }
        try {
            build();
            ui.postDelayed(() -> {
                if (!destroyed) ioExec.execute(() -> SafeFallback.markHealthy(HomeActivity.this));
            }, 8_000L);
        } catch (Throwable t) {
            SafeFallback.recordCrash(this, t);
            SafeFallback.launchRecovery(this, t);
            finish();
        }
    }

    /** The body of onCreate, so that anything it throws lands in the recovery screen instead of a black one. */
    private void build() {
        DriveOptions.load(this);
        Units.load(this);
        mark("onCreate");
        current = this;
        // First of all: the 3D engine starts up and the car's file is read on threads of their own while
        // the rest of the screen is built. Nothing here waits for them.
        ghost = new StageGhostView(this);
        carStage = new CarStageView(this, ghost::setMask);
        homePrefs = getSharedPreferences(SettingsSheetView.PREFS_HOME, MODE_PRIVATE);
        state = new HomeState(homePrefs);
        catalog = new AppCatalog(this);

        root = new FrameLayout(this);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        cover = new View(this); // the car's surface is black until it has been drawn to
        cover.setBackgroundColor(theme.bg);
        videoSurface = new SurfaceView(this);
        videoSurface.setZOrderMediaOverlay(true);
        videoSurface.setVisibility(View.GONE);
        videoSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { localMedia.attachSurface(holder); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { localMedia.detachSurface(); }
        });
        hud = new FrameLayout(this);
        hud.setWillNotDraw(false); // or the window's see-through part is worked out from layout alone
        hud.setClipChildren(false);
        reverseCamera = new ReverseCamera(this);

        buildHud();
        homePrefs.registerOnSharedPreferenceChangeListener(tabPrefsListener);

        root.addView(carStage.view(), match());
        root.addView(cover, match());
        root.addView(videoSurface, match());
        root.addView(hud, match());
        root.addView(reverseCamera.view(), match());
        setContentView(root);
        // Reverse camera is always full-screen
        reverseCamera.ensureFullScreen();

        source = new CarSource(this, (type, value) -> ui.post(() -> onCarEvent(type, value)));
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            }, 1);
        }
        // The radio and the media players only talk to their panels while those are open
        radio = new RadioController(this, s -> ui.post(() -> {
            if (!destroyed && radioPanel != null && screen == Screen.RADIO) radioPanel.update(s);
        }));
        localMedia = new LocalMedia(this, () -> {
            if (radio != null && localMedia != null && localMedia.isAudioPlaying()) radio.clearPaused();
            source.refreshMedia();
        }, s -> ui.post(() -> {
            if (!destroyed) onMediaState(s);
        }));
        source.setRadio(radio);
        source.setLocalMedia(localMedia);
        source.setLocationListener(l -> {
            boolean firstFix = Double.isNaN(lastGpsLat) || Double.isNaN(lastGpsLon);
            lastGpsLat = l.getLatitude();
            lastGpsLon = l.getLongitude();
            maybePersistLastGps(lastGpsLat, lastGpsLon);
            if (firstFix && shown && lastCompanionSyncElapsedMs == 0L) {
                scheduleCompanionSync(true, 1000L);
            }
            if (settings != null) settings.setLastLocation(lastGpsLat, lastGpsLon);
            if (offlineMapView != null) offlineMapView.updateLocation(lastGpsLat, lastGpsLon, true);
            if (searchOverlay != null) searchOverlay.setLastLocation(lastGpsLat, lastGpsLon);
            if (!destroyed && !debugGps) {
                long now = android.os.SystemClock.elapsedRealtime();
                long rawFixMs = l.getElapsedRealtimeNanos() > 0L ? l.getElapsedRealtimeNanos() / 1_000_000L : now;
                long fixMs = Math.max(now - 10_000L, Math.min(now, rawFixMs));
                float filtSpeed = source.filteredSpeedMps();
                boolean filtHasBearing = source.isBearingTrusted(l);
                if (carStage != null && (now - rawFixMs <= 10_000L)) {
                    carStage.setLocation(l.getLatitude(), l.getLongitude(),
                            l.hasAccuracy() ? l.getAccuracy() : 999f,
                            l.getBearing(), filtHasBearing, filtSpeed,
                            fixMs);
                }
                updateSpeedLimit(new SpeedLimitLookup.Query(
                        l.getLatitude(), l.getLongitude(),
                        filtHasBearing ? l.getBearing() : 0f, filtHasBearing,
                        l.hasAccuracy() ? l.getAccuracy() : 999f,
                        filtSpeed,
                        fixMs), now);
                RoadRiskProvider rp = roadRiskProvider;
                if (rp != null && rp.isAvailable() && DriveOptions.raw(DriveOptions.ROAD_RISK)) {
                    long epochMs = l.getTime() > 0L ? l.getTime() : System.currentTimeMillis();
                    rp.onGpsFix(l.getLatitude(), l.getLongitude(), filtSpeed,
                            filtHasBearing ? l.getBearing() : 0f,
                            l.hasAccuracy() ? l.getAccuracy() : 999f,
                            epochMs);
                }
            }
        });
        source.setSpeedListener((valid, displayKmh, speedMps, gradePercent, src) -> ui.post(() -> {
            if (destroyed || debugGps) return;
            if (speedHud != null) {
                speedHud.setSpeed(valid ? displayKmh : -1);
            }
            if (carStage != null) carStage.setContinuousSpeedMps(valid ? speedMps : -1f);
            boolean movingNow = valid && speedMps * 3.6f >= 3f;
            if (movingNow != gpsMoving) {
                gpsMoving = movingNow;
                syncSpeedStaleTimer();
            }
            if (!valid && speedLimitLookup.getOverrideLimitKph() <= 0) {
                updateSpeedLimit(null, android.os.SystemClock.elapsedRealtime());
            }
        }));
        radio.setOnActivate(() -> ui.post(() -> {
            if (!destroyed && localMedia != null) localMedia.pause();
        }));
        source.start();
        radio.start();
        thermalMonitor = new ThermalMonitor(this);
        if (rail != null) {
            rail.setFan(thermalMonitor.fanIconEnabled() && thermalMonitor.isFanOn());
        }
        thermalMonitor.addListener(this::onThermalUpdate);
        thermalMonitor.start();
        VolumeOverlay.start(this); // bind volume & stalk keys immediately so volume works during the start animation
        DspEqController.init(this);
        offlineSpeedLookup = new OfflineSpeedLimitLookup(new java.io.File(getFilesDir(), "speedpacks"));
        speedLimitLookup = new SpeedLimitLookup.Debug(offlineSpeedLookup);
        roadRiskSpeaker = new RoadRiskSpeaker(this);
        ioExec.execute(() -> {
            if (destroyed) return;
            RoadRiskProvider provider = RoadRiskProvider.discover();
            roadRiskProvider = provider;
            if (provider.isAvailable()) {
                provider.start(getApplicationContext(), riskState -> ui.post(() -> {
                    if (destroyed) return;
                    liveRoadRisk = riskState != null ? riskState : RoadRiskState.INACTIVE;
                    applyEffectiveRoadRisk();
                }));
                String base = companionClient != null ? companionClient.activeCompanionBaseUrl() : null;
                if (base != null) provider.setProxyBaseUrl(base);
            }
        });
        refreshMcuSourceAsync();
        reapplyHardwareSettings(true);
        aaClient = new AaClient(this, new AaClient.Listener() {
            @Override public void onBound(boolean bound) {
                ui.post(() -> {
                    if (destroyed) return;
                    if (!bound) source.refreshLink();
                });
            }

            @Override public void onStateChanged(String st, String stage, String error,
                                                 String localBt, String phone, boolean uiVis) {
                boolean linked = st != null && !st.isEmpty() && !AndroidAuto.CONNECTING.equals(st);
                aaServiceLinked = linked;
                if (destroyed) return;
                if (source != null) source.applyAaState(st, stage, error, localBt, phone, uiVis ? 1 : 0);
            }

            @Override public void onExitToHome() {
            }

            @Override public void onMicStateChanged(boolean active, float level) {
                ui.post(() -> {
                    if (destroyed) return;
                    CallOverlay.setAaVoiceActive(active);
                    if (quickBar != null) quickBar.setLiveMic(active, level);
                });
            }

            @Override public void onAudioSpectrum(float[] bands) {
                if (!destroyed && carStage != null) carStage.setAaSpectrum(bands);
            }
        });
        navFeed = new NavFeed(new NavFeed.Listener() {
            @Override public void onNavChanged(NavFeed.NavInfo info) {
                long packetMs = navFeed.lastNavPacketMs();
                ui.post(() -> {
                    if (destroyed) return;
                    navInfo = info;
                    navPacketMs = packetMs;
                    if (debugNav == null) updateNav();
                });
            }

            @Override public void onNavHeartbeat(long packetMs) {
                ui.post(() -> {
                    if (destroyed) return;
                    navPacketMs = packetMs;
                    if (debugNav == null && carStage != null && DriveOptions.shouldEnterDriveMode(navInfo, state.linked())) {
                        carStage.setNav(navInfo, packetMs);
                    }
                });
            }

            @Override public void onMediaChanged(NavFeed.AaMedia media) {
                ui.post(() -> {
                    if (!destroyed && source != null) source.setAaMedia(media);
                });
            }

            @Override public void onPhoneStatusChanged(boolean active, int phase, String number, String name, byte[] thumbnail) {
                ui.post(() -> {
                    if (!destroyed) CallOverlay.setAaPhoneStatus(active, phase, number, name, thumbnail);
                });
            }
        });
        navFeed.start();

        IntentFilter wake = new IntentFilter(Intent.ACTION_SCREEN_ON);
        wake.addAction(Intent.ACTION_SCREEN_OFF);
        wake.addAction(Intent.ACTION_USER_PRESENT);
        wake.addAction("com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE");
        wake.addAction(WakeReceiver.ACTION_MCU_STATE_CHANGE);
        wake.addAction(WakeReceiver.ACTION_MCU_POWER_OFF);
        registerReceiver(wakeReceiver, wake);
        IntentFilter time = new IntentFilter(Intent.ACTION_TIME_TICK);
        time.addAction(Intent.ACTION_TIME_CHANGED);
        time.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(timeReceiver, time);
        tick();

        bento.setTrip(state.trip);
        rail.setTemp(state.temp);

        attachCar();
        // The ghost of the car fades in with the first frame, to stand in until the car has drawn
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                firstHudFrameDrawn = true;
                mark("first HUD frame");
                ghost.showWhenReady();
                // Defer AA service IPC & binding until right after the first HUD frame so onCreate stays fast.
                ui.postDelayed(deferredStartupAa, 160L);
                return true;
            }
        });
        Intent launchIntent = getIntent();
        String open = launchIntent != null ? launchIntent.getStringExtra("open") : null;
        if (open != null) openFromStalk(open);
        handleDebug(launchIntent, 2500);
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private void buildHud() {
        Ui.place(hud, ghost, RAIL, 138, 570, 360);
        ghost.setClickable(false);
        stageView = Ui.place(hud, new StageView(this, RAIL - 2, (action, x, y) -> {
            if (carStage != null) carStage.onPointer(action, x, y);
        }), RAIL - 2, 0, 592, H);
        reversePill = new ReversePill(this);
        Ui.place(hud, reversePill, 142 - reversePill.width() / 2, 540, reversePill.width(), ReversePill.HEIGHT);
        thermalPill = Ui.place(hud, new ThermalPillView(this),
                ThermalPillView.RIGHT_X - 180, ThermalPillView.TOP_Y, 180, ThermalPillView.HEIGHT);
        thermalPill.setOnClickListener(v -> openThermalsSettings());
        roadRiskPill = Ui.place(hud, new RoadRiskPillView(this),
                RoadRiskPillView.RIGHT_X - RoadRiskPillView.MIN_WIDTH, ThermalPillView.TOP_Y,
                RoadRiskPillView.MIN_WIDTH, RoadRiskPillView.HEIGHT);
        roadRiskPill.setOnClickListener(v -> toggleRoadRiskDetail());
        roadRiskDetail = Ui.place(hud, new RoadRiskPillView.DetailCard(this),
                RoadRiskPillView.DetailCard.RIGHT_X - RoadRiskPillView.DetailCard.WIDTH,
                ThermalPillView.TOP_Y + RoadRiskPillView.HEIGHT + 8,
                RoadRiskPillView.DetailCard.WIDTH, 120);
        roadRiskDetail.setOnDismissListener(() -> setRoadRiskDetailShown(false, false));
        speedHud = Ui.place(hud, new SpeedHudView(this), SpeedHudView.X, SpeedHudView.Y, SpeedHudView.WIDTH, SpeedHudView.HEIGHT);
        bento = Ui.place(hud, new BentoView(this, new BentoView.Actions() {
            @Override public void openAuto() { onAutoCardTap(); }
            @Override public void disconnectAuto() { disconnectAndroidAuto(); }
            @Override public void openMedia() { openMediaSource(); }
            @Override public void media(String action) { source.control(action); }
            @Override public void seek(long ms) { source.seek(ms); }
            @Override public void openCall() { CallOverlay.press("unfold"); }
            @Override public void endCall() { CallOverlay.press("hangup"); }
        }), 664, 0, 360, H);
        bento.setSpeed(() -> carStage != null ? carStage.speedMps() : 0f);
        routeHud = new RouteTestUi.HudBar(this, new RouteTestUi.HudBar.Actions() {
            @Override public void onTogglePause() { toggleCorpusPause(); }
            @Override public void onCycleSpeed() { cycleCorpusSpeed(); }
            @Override public void onNextTurn() { jumpCorpusNextTurn(); }
            @Override public void onStop() { finishCorpusTest(false); }
            @Override public void onHide() { setRouteHudHidden(true); }
        });
        Ui.place(hud, routeHud, RouteTestUi.HudBar.X, RouteTestUi.HudBar.Y, RouteTestUi.HudBar.W, RouteTestUi.HudBar.H);
        routeHud.setVisibility(View.GONE);
        routeHudShowBtn = Ui.place(hud, new Btn(this).label("Test", Ui.text(Ui.BOLD, 12.5f)).radius(14),
                RouteTestUi.HudBar.X, RouteTestUi.HudBar.Y, 64, 30);
        routeHudShowBtn.setContentDescription("Show test drive bar");
        routeHudShowBtn.skin((b, t) -> b.colors(t.surface, t.fillActive, t.ink2));
        routeHudShowBtn.setOnClickListener(v -> setRouteHudHidden(false));
        routeHudShowBtn.setVisibility(View.GONE);

        quickBar = Ui.place(hud, new StageQuickBar(this, ioExec, new StageQuickBar.Listener() {
            @Override public void onVoiceTap() {
                boolean linked = (state != null && state.linked()) || AndroidAuto.isConnected() || aaServiceLinked;
                if (linked) {
                    if (quickBar != null) quickBar.triggerListening();
                    if (aaClient != null) aaClient.sendKey(AndroidAuto.KEY_VOICE);
                    else AndroidAuto.sendMediaKey(HomeActivity.this, AndroidAuto.KEY_VOICE);
                    if (state != null && !state.linked() && source != null) source.refreshLink();
                } else {
                    if (aaClient != null && aaClient.isBound()) aaClient.sendKey(AndroidAuto.KEY_VOICE);
                    if (source != null) source.refreshLink();
                    toast("Connect Android Auto for voice");
                }
            }

            @Override public void onShortcutTap(StageQuickBar.Shortcut shortcut) {
                if (shortcut.aaKeyCode != 0) {
                    if (aaClient != null) aaClient.sendKey(shortcut.aaKeyCode);
                    else AndroidAuto.sendMediaKey(HomeActivity.this, shortcut.aaKeyCode);
                    openAndroidAuto();
                } else if (shortcut.mediaSource) {
                    if (!NowPlaying.openSource(HomeActivity.this, shortcut.pkg) && !shortcut.pkg.isEmpty()) {
                        launch(shortcut.pkg, shortcut.activity);
                    }
                } else {
                    launch(shortcut.pkg, shortcut.activity);
                }
            }

            @Override public void onShortcutRemove(StageQuickBar.Shortcut shortcut) {
                if (shortcut == null || shortcut.pkg.isEmpty()) return;
                for (int i = recentApps.size() - 1; i >= 0; i--) {
                    if (shortcut.pkg.equals(recentApps.get(i).pkg)) recentApps.remove(i);
                }
                refreshQuickBar();
            }
        }), 104 - StageQuickBar.PAD, 16 - StageQuickBar.PAD, StageQuickBar.MAX_W, StageQuickBar.H);
        quickBar.setVisibility(View.GONE);
        refreshQuickBar();
        showAiBtnPref = getSharedPreferences("car_bridge_hu", MODE_PRIVATE).getBoolean("show_ai_btn", false);
        agentPill = new CarBridgeOverlayView.PillView(this);
        Ui.place(hud, agentPill,
                ThermalPillView.RIGHT_X - agentPill.desiredWidth(), ThermalPillView.TOP_Y,
                agentPill.desiredWidth(), CarBridgeOverlayView.PillView.HEIGHT);
        agentPill.setOnClickListener(v -> openCarBridge());
        resetCamBtn = Ui.place(hud, new Btn(this)
                .label("Reset camera", Ui.text(Ui.BOLD, 13.5f))
                .radius(20f)
                .card(new CardDrawable(20f))
                .skin((b, t) -> {
                    b.card().theme(t);
                    b.colors(0, t.fill, t.ink);
                }), 514, 544, 134, 40);
        resetCamBtn.setContentDescription("Reset camera");
        resetCamBtn.setVisibility(View.GONE);
        resetCamBtn.setOnClickListener(v -> {
            if (carStage != null) carStage.resetCamera();
        });
        panelHost = Ui.place(hud, new FrameLayout(this), RAIL, 0, W - RAIL, H);
        panelHost.setClipChildren(false);
        panelHost.forceHasOverlappingRendering(false);
        rail = Ui.place(hud, new RailView(this, this::go, this::showRestartConfirm), 0, 0, RAIL, H);
        auxRailBtn = new Btn(this)
                .label("AUX", Ui.text(Ui.BOLD, 13f, 0.04f))
                .radius(18f)
                .skin((b, t) -> b.colors(
                        auxCdOpen ? t.accentSoft : 0,
                        auxCdOpen ? t.accentSoft : t.fill,
                        auxCdOpen ? t.accent : t.ink2));
        auxRailBtn.setContentDescription("AUX and CD");
        auxRailBtn.setOnClickListener(v -> openAuxCd(null));
        Ui.place(rail, auxRailBtn, 8, rail.nextAuxY(), 72, RailView.AUX_HEIGHT);
        toast = new TextView(this);
        toast.setTextSize(14);
        toast.setTypeface(Ui.MEDIUM);
        toast.setPadding(18, 10, 18, 10);
        toastBg = new GradientDrawable();
        toastBg.setCornerRadius(40);
        toast.setBackground(toastBg);
        toast.setVisibility(View.GONE);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tp.bottomMargin = 24;
        hud.addView(toast, tp);
        Ui.theme(hud, theme);
        applyTabVisibility();
    }

    private void addPanel(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x - RAIL;
        lp.topMargin = y;
        v.setVisibility(View.GONE);
        panelHost.addView(v, lp);
        Ui.theme(v, theme);
    }

    // ---- the car -------------------------------------------------------------------------------

    /**
     * The car's engine has been starting since the top of onCreate; this hands it what it needs from the
     * rest of the screen, and takes over from the ghost once it has drawn.
     */
    private void attachCar() {
        carStage.setOnBusy(b -> ui.post(() -> {
            if (destroyed) return;
            busy = b;
            updateEq();
            if (!b) onCarSettled();
        }));
        carStage.setOnInteracting(i -> ui.post(() -> {
            if (destroyed) return;
            carInteracting = i;
            updateEq();
            if (!i) onCarSettled();
        }));
        carStage.setOnDrivingChanged(d -> {
            if (destroyed) return;
            drivingMode = d;
            updateSpeedHudVisibility(false);
            syncSpeedStaleTimer();
            updateEq();
        });
        carStage.setOnCameraOverrideChanged(overridden -> {
            if (destroyed) return;
            cameraOverridden = overridden;
            updateResetCamVisibility(false);
        });
        carStage.setOnSurfaceReady(ready -> {
            if (destroyed || carSurfaceReady == ready) return;
            carSurfaceReady = ready;
            updateCover(false);
        });
        carStage.setOnCarReady(ghostCarried -> {
            mark("car first frame");
            // Once the frame is on screen. When Filament has drawn its own ghost silhouette in the
            // exact same place, colour, and alpha (and ours has finished fading in), both cover and
            // 2D ghost step aside on the exact same UI frame with zero brightness/colour shift.
            ui.postDelayed(() -> {
                if (destroyed) return;
                carReady = true;
                boolean seamless = ghostCarried && ghost.isHandoverReady();
                updateCover(seamless);
                ghost.release(seamless);
                mark("ghost released");
            }, 100);
        });
        carStage.setOnArrivalFinished(() -> {
            if (destroyed) return;
            arrivalFinished = true;
            scheduleRestAfterSettle(450L);
        });
        carStage.hudShown();
        carStage.setPhoneLinked(state.linked());
        carStage.setPlate(state.plate);
        carStage.setRideHeight(state.rideFront, state.rideRear);
        carStage.setStuntHazards(state.stuntHazards);
        carStage.setAccessories(state.accessories);
        float initNight = state.night ? 1f : 0f;
        carStage.setNightTransition(initNight, initNight, 0L, 0L);
        applyLayout();
        source.replay(); // what it has missed
        ui.postDelayed(restFallback, 15_000); // should the car never be ready
    }

    private final Runnable restFallback = this::startRest;
    private final Runnable deferredStartRest = this::maybeStartRest;
    private final Runnable resumeWarmTask = this::resumePendingWarmSteps;

    private boolean carAnimatingNow() {
        return busy || carInteracting || pendingWakeArrival;
    }

    private void scheduleRestAfterSettle(long delayMs) {
        if (destroyed || restStarted) return;
        ui.removeCallbacks(deferredStartRest);
        ui.postDelayed(deferredStartRest, delayMs);
    }

    private void maybeStartRest() {
        if (destroyed || restStarted) return;
        if (carAnimatingNow()) return; // onCarSettled() will resume once the 3D stage goes idle
        ui.removeCallbacks(restFallback);
        startRest();
    }

    private void onCarSettled() {
        if (destroyed || carAnimatingNow()) return;
        if (arrivalFinished && !restStarted) {
            scheduleRestAfterSettle(400L);
        }
        if (pendingWarmSteps != null) {
            ui.removeCallbacks(resumeWarmTask);
            ui.postDelayed(resumeWarmTask, 250L);
        }
    }

    private void resumePendingWarmSteps() {
        if (destroyed || carAnimatingNow() || pendingWarmSteps == null) return;
        Runnable[] steps = pendingWarmSteps;
        int idx = pendingWarmIndex;
        pendingWarmSteps = null;
        scheduleWarmStep(steps, idx);
    }

    private void updateCover() {
        updateCover(false);
    }

    private void updateCover(boolean snapHide) {
        boolean black = cinemaOn && !state.reverse;
        if (carStage != null) {
            if (!black) carStage.view().setVisibility(View.VISIBLE);
        }
        if (black) {
            cover.animate().cancel();
            cover.setBackgroundColor(Color.BLACK);
            if (cover.getVisibility() != View.VISIBLE) {
                cover.setAlpha(0f);
                cover.setVisibility(View.VISIBLE);
            }
            if (shown) {
                cover.animate().alpha(1f).setDuration(220L).setInterpolator(Ui.OUT).withEndAction(null).start();
            } else {
                cover.setAlpha(1f);
            }
        } else if (!carReady || !carSurfaceReady) {
            cover.animate().cancel();
            cover.setAlpha(1f);
            cover.setBackgroundColor(theme.bg);
            cover.setVisibility(View.VISIBLE);
        } else if (cover.getVisibility() == View.VISIBLE) {
            cover.animate().cancel();
            if (shown && !snapHide) {
                cover.animate().alpha(0f).setDuration(200L).setInterpolator(Ui.IN).withEndAction(() -> {
                    if (carReady && carSurfaceReady && !(cinemaOn && !state.reverse)) {
                        cover.setVisibility(View.GONE);
                        cover.setAlpha(1f);
                    }
                }).start();
            } else {
                cover.setVisibility(View.GONE);
                cover.setAlpha(1f);
            }
        }
    }

    private OfflineMapView offlineMapView;
    private SearchOverlayView searchOverlay;
    private CarBridgeOverlayView carBridgeOverlay;
    private CarBridgeOverlayView.PillView agentPill;
    private CarBridgeClient companionClient;
    private WeatherState liveWeather = WeatherState.INACTIVE;
    private WeatherState debugWeather;
    private long lastCompanionSyncElapsedMs;
    private long lastGpsSavedElapsedMs;
    private static final long COMPANION_SYNC_INTERVAL_MS = 15L * 60L * 1000L;
    private static final long GPS_PERSIST_INTERVAL_MS = 5L * 60L * 1000L;
    private static final String PREF_LAST_GPS_LAT = "last_gps_lat";
    private static final String PREF_LAST_GPS_LON = "last_gps_lon";
    private boolean showAiBtnPref, agentPillShown;
    private double lastGpsLat = Double.NaN, lastGpsLon = Double.NaN;

    private final Runnable companionSyncTask = this::runCompanionSync;

    private void applyEffectiveWeather() {
        WeatherState effective = debugWeather != null ? debugWeather : liveWeather;
        if (effective == null) effective = WeatherState.INACTIVE;
        if (rail != null) rail.setWeather(effective);
        if (carStage != null) carStage.setWeather(effective);
    }

    private void maybePersistLastGps(double lat, double lon) {
        if (homePrefs == null || Double.isNaN(lat) || Double.isNaN(lon)) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastGpsSavedElapsedMs != 0L && now - lastGpsSavedElapsedMs < GPS_PERSIST_INTERVAL_MS) return;
        lastGpsSavedElapsedMs = now;
        homePrefs.edit()
                .putFloat(PREF_LAST_GPS_LAT, (float) lat)
                .putFloat(PREF_LAST_GPS_LON, (float) lon)
                .apply();
    }

    private boolean resolveSyncCoords(double[] outLatLon) {
        if (!Double.isNaN(lastGpsLat) && !Double.isNaN(lastGpsLon)) {
            outLatLon[0] = lastGpsLat;
            outLatLon[1] = lastGpsLon;
            return true;
        }
        if (homePrefs != null && homePrefs.contains(PREF_LAST_GPS_LAT) && homePrefs.contains(PREF_LAST_GPS_LON)) {
            float lat = homePrefs.getFloat(PREF_LAST_GPS_LAT, Float.NaN);
            float lon = homePrefs.getFloat(PREF_LAST_GPS_LON, Float.NaN);
            if (!Float.isNaN(lat) && !Float.isNaN(lon)) {
                outLatLon[0] = lat;
                outLatLon[1] = lon;
                return true;
            }
        }
        return false;
    }

    private void scheduleCompanionSync(boolean force, long delayMs) {
        if (destroyed || !shown) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && lastCompanionSyncElapsedMs != 0L
                && now - lastCompanionSyncElapsedMs < COMPANION_SYNC_INTERVAL_MS) {
            long remaining = COMPANION_SYNC_INTERVAL_MS - (now - lastCompanionSyncElapsedMs);
            ui.removeCallbacks(companionSyncTask);
            ui.postDelayed(companionSyncTask, Math.max(1000L, remaining));
            return;
        }
        ui.removeCallbacks(companionSyncTask);
        ui.postDelayed(companionSyncTask, Math.max(0L, delayMs));
    }

    private void runCompanionSync() {
        if (destroyed || !shown) return;
        double[] coords = new double[2];
        if (!resolveSyncCoords(coords)) return;
        lastCompanionSyncElapsedMs = android.os.SystemClock.elapsedRealtime();
        if (companionClient == null) companionClient = new CarBridgeClient(this);
        final double lat = coords[0], lon = coords[1];
        companionClient.fetchWeather(lat, lon, new CarBridgeClient.Callback<CarBridgeClient.WeatherSnapshot>() {
            @Override public void onSuccess(CarBridgeClient.WeatherSnapshot snap) {
                if (destroyed || snap == null) return;
                liveWeather = WeatherState.fromSnapshot(snap);
                applyEffectiveWeather();
                syncRoadRiskProxyUrl();
            }

            @Override public void onError(String message) {
                // Optional companion feature: fail silently when Hizpo Bridge is offline.
                if (!destroyed) syncRoadRiskProxyUrl();
            }
        });
        String fuelType = FuelPrefs.fuelType(this);
        companionClient.fetchFuelPrice(lat, lon, fuelType, new CarBridgeClient.Callback<CarBridgeClient.FuelPriceSnapshot>() {
            @Override public void onSuccess(CarBridgeClient.FuelPriceSnapshot snap) {
                if (destroyed || snap == null) return;
                syncRoadRiskProxyUrl();
                if (Double.isNaN(snap.pricePerLiter) || Double.isInfinite(snap.pricePerLiter)
                        || snap.pricePerLiter <= 0.0) {
                    return;
                }
                FuelPrefs.setPricePerLiter(HomeActivity.this, (float) snap.pricePerLiter);
                if (snap.currency != null && !snap.currency.trim().isEmpty()) {
                    FuelPrefs.setCurrency(HomeActivity.this, snap.currency);
                }
                if (bento != null) bento.setTrip(state.trip);
            }

            @Override public void onError(String message) {
                // Optional companion feature: fail silently when Hizpo Bridge is offline.
                if (!destroyed) syncRoadRiskProxyUrl();
            }
        });
        ui.removeCallbacks(companionSyncTask);
        ui.postDelayed(companionSyncTask, COMPANION_SYNC_INTERVAL_MS);
    }

    private boolean offlineMapOpen() {
        return offlineMapView != null && offlineMapView.isOpen();
    }

    private boolean searchOpen() {
        return searchOverlay != null && searchOverlay.isOpen();
    }

    private boolean carBridgeOpen() {
        return carBridgeOverlay != null && carBridgeOverlay.isOpen();
    }

    private boolean aaPreviewOpen() {
        return aaPreviewOverlay != null && aaPreviewOverlay.isOpen();
    }

    private void openOfflineMaps() {
        if (carBridgeOpen()) carBridgeOverlay.close();
        if (aaPreviewOpen()) closeAaPreview();
        if (searchOpen()) searchOverlay.close();
        if (offlineMapView == null) {
            offlineMapView = Ui.place(hud, new OfflineMapView(this), 0, 0, W, H);
            offlineMapView.applyTheme(theme);
            offlineMapView.setOnClose(() -> {
                applyLayout();
                if (settings != null) settings.refreshDevice();
            });
            offlineMapView.setOnCacheChanged(() -> {
                if (settings != null) settings.refreshDevice();
            });
        }
        offlineMapView.bringToFront();
        offlineMapView.open(lastGpsLat, lastGpsLon, !Double.isNaN(lastGpsLat));
        applyLayout();
    }

    private void openSearch() {
        openSearch(null);
    }

    private void openSearch(String initialQuery) {
        if (state.reverse) return;
        if (carBridgeOpen()) carBridgeOverlay.close();
        if (aaPreviewOpen()) closeAaPreview();
        if (offlineMapOpen()) offlineMapView.close();
        if (searchOverlay == null) {
            searchOverlay = Ui.place(hud, new SearchOverlayView(this), 0, 0, W, H);
            searchOverlay.applyTheme(theme);
            searchOverlay.setOnClose(this::applyLayout);
            if (!Double.isNaN(lastGpsLat) && !Double.isNaN(lastGpsLon)) {
                searchOverlay.setLastLocation(lastGpsLat, lastGpsLon);
            }
        }
        searchOverlay.bringToFront();
        searchOverlay.open(initialQuery);
        applyLayout();
    }

    private void openCarBridge() {
        if (state.reverse) return;
        if (aaPreviewOpen()) closeAaPreview();
        if (offlineMapOpen()) offlineMapView.close();
        if (searchOpen()) searchOverlay.close();
        if (carBridgeOverlay == null) {
            carBridgeOverlay = Ui.place(hud, new CarBridgeOverlayView(this), 0, 0, W, H);
            carBridgeOverlay.applyTheme(theme);
            carBridgeOverlay.setOnClose(() -> {
                applyLayout();
                if (settings != null) settings.refreshDevice();
            });
            carBridgeOverlay.setStatusListener((label, active) -> {
                if (agentPill != null) {
                    agentPill.updateStatus(label, active);
                    positionTopRightPills();
                }
                applyLayout();
            });
        }
        carBridgeOverlay.bringToFront();
        if (toast != null) toast.bringToFront();
        carBridgeOverlay.open();
        applyLayout();
    }

    private boolean carWanted() {
        return !state.reverse
                && (screen == Screen.HOME || screen == Screen.SETTINGS)
                && !cinemaOn && !auxCdOpen
                && !offlineMapOpen() && !searchOpen() && !aaPreviewOpen() && !carBridgeOpen();
    }

    /** What nobody is waiting for: overlays, the app list, then the panels, staggered one per idle slot. */
    private void startRest() {
        if (destroyed || restStarted) return;
        restStarted = true;
        VolumeOverlay.start(this);
        ensureCatalogLoading();
        // Stores, logos, and media lists are read off the main thread so tab switches stay instant.
        ioExec.execute(() -> {
            RadioStationStore.shared(this);
            RadioLogoStore.shared(this);
            List<LocalMedia.Item> audio = localMedia.list("audio");
            List<LocalMedia.Item> video = localMedia.list("video");
            cachedAudioItems = audio;
            cachedVideoItems = video;
            long nowMs = android.os.SystemClock.uptimeMillis();
            lastAudioListMs = nowMs;
            lastVideoListMs = nowMs;
            ui.post(() -> {
                if (destroyed || mediaPanel == null) return;
                if (screen == Screen.MUSIC) {
                    mediaPanel.setItems(false, audio);
                } else if (screen == Screen.VIDEO) {
                    mediaPanel.setItems(true, video);
                } else if (mediaPanel.getVisibility() == View.GONE) {
                    mediaPanel.open(false, audio, localMedia.state(), false);
                    Ui.prewarmLayout(mediaPanel, 0, 0, W - RAIL, H);
                }
                mediaPanel.prewarmVideoThumbs(video, ui, () -> !destroyed, this::carAnimatingNow);
            });
        });
        final Runnable[] steps = {
                () -> CallOverlay.start(this),
                this::ensureRadio,
                () -> {
                    if (radioPanel != null && radioPanel.getVisibility() == View.GONE) {
                        Ui.prewarmLayout(radioPanel, 0, 0, W - RAIL, H);
                        radioPanel.prewarmTextures(ui, () -> !destroyed, this::carAnimatingNow);
                    }
                },
                this::ensureMedia,
                () -> {
                    if (mediaPanel != null && mediaPanel.getVisibility() == View.GONE) {
                        List<LocalMedia.Item> audio = cachedAudioItems;
                        if (audio != null) mediaPanel.open(false, audio, localMedia.state(), false);
                        Ui.prewarmLayout(mediaPanel, 0, 0, W - RAIL, H);
                        List<LocalMedia.Item> video = cachedVideoItems;
                        if (video != null) mediaPanel.prewarmVideoThumbs(video, ui, () -> !destroyed, this::carAnimatingNow);
                    }
                },
                this::ensureApps,
                () -> {
                    if (appsPanel != null && appsPanel.getVisibility() == View.GONE) {
                        Ui.prewarmLayout(appsPanel, 0, 0, W - RAIL, H);
                        appsPanel.prewarmTextures(ui, () -> !destroyed, this::carAnimatingNow);
                    }
                },
                this::ensureSettings,
                () -> {
                    if (settings != null && settings.getVisibility() == View.GONE) {
                        Ui.prewarmLayout(settings, 664, 0, 360, H);
                    }
                },
                () -> {
                    if (settings != null && settings.getVisibility() == View.GONE) {
                        settings.refreshDevice();
                    }
                },
                this::ensureAuxCd,
                () -> {
                    if (auxCdPanel != null && auxCdPanel.getVisibility() == View.GONE) {
                        Ui.prewarmLayout(auxCdPanel, 0, 0, W - RAIL, H);
                    }
                },
                this::ensureCinema
        };
        scheduleWarmStep(steps, 0);
    }

    /** Runs one panel pre-warm step per spaced idle slot, pausing automatically while the 3D car stage is animating. */
    private void scheduleWarmStep(Runnable[] steps, int index) {
        if (destroyed || index >= steps.length) return;
        Looper.myQueue().addIdleHandler(() -> {
            if (destroyed) return false;
            if (carAnimatingNow()) {
                pendingWarmSteps = steps;
                pendingWarmIndex = index;
                return false;
            }
            steps[index].run();
            if (index + 1 < steps.length) {
                ui.postDelayed(() -> scheduleWarmStep(steps, index + 1), 160L);
            }
            return false;
        });
    }

    private void ensureCatalogLoading() {
        ensureCatalogLoading(false);
    }

    private void ensureCatalogLoading(boolean urgent) {
        if (catalogRequested && !urgent) return;
        catalogRequested = true;
        catalog.load(this::appsReady, urgent);
    }

    private void appsReady() {
        if (destroyed) return;
        if (settings != null) settings.setApps(catalog.apps());
        if (appsPanel != null) {
            appsPanel.setApps(catalog.apps());
            if (appsPanel.getVisibility() == View.GONE) {
                Looper.myQueue().addIdleHandler(() -> {
                    if (!destroyed && appsPanel != null && appsPanel.getVisibility() == View.GONE) {
                        if (carAnimatingNow()) {
                            ui.postDelayed(() -> {
                                if (!destroyed && appsPanel != null && appsPanel.getVisibility() == View.GONE) {
                                    Ui.prewarmLayout(appsPanel, 0, 0, W - RAIL, H);
                                    appsPanel.prewarmTextures(ui, () -> !destroyed, this::carAnimatingNow);
                                }
                            }, 350L);
                            return false;
                        }
                        Ui.prewarmLayout(appsPanel, 0, 0, W - RAIL, H);
                        appsPanel.prewarmTextures(ui, () -> !destroyed, this::carAnimatingNow);
                    }
                    return false;
                });
            }
        }
        refreshQuickBar();
    }

    private void ensureRadio() {
        if (radioPanel != null) return;
        radioPanel = new RadioPanelView(this, new RadioPanelView.Actions() {
            @Override public void changeBand() { radio.changeBand(); }
            @Override public void ams() { radio.ams(); }
            @Override public void setLoc(boolean on) { radio.setLoc(on); }
            @Override public void setStereo(boolean on) { radio.setStereo(on); }
            @Override public void setRds(boolean on) { radio.setRds(on); }
            @Override public void seek(boolean up) { radio.seek(up); }
            @Override public void search(boolean up) { radio.search(up); }
            @Override public void skipChannel(boolean up, boolean favoritesOnly) { radio.skipChannel(up, favoritesOnly); }
            @Override public void tune(int freq, int band, int index) { radio.tune(freq, band, index); }
            @Override public void savePreset(int index) { radio.savePreset(index); }
            @Override public void togglePlay() {
                if (isRadioPlaying()) radio.pauseAudio();
                else radio.activateAudio();
            }
        });
        addPanel(radioPanel, RAIL, 0, W - RAIL, H);
        if (radio != null) {
            radioPanel.update(radio.state());
            radioPanel.setPlaying(isRadioPlaying());
        }
    }

    private void refreshMcuSourceAsync() {
        if (destroyed) return;
        ioExec.execute(() -> {
            try {
                cachedMcuSource = android.provider.Settings.System.getInt(getContentResolver(), "mcu_current_source", 0);
            } catch (RuntimeException ignored) { }
        });
    }

    private boolean isRadioPlaying() {
        if (radio == null || radio.isPaused()) return false;
        if (state != null && state.media != null && "com.nwd.radio".equals(state.media.source) && state.media.playing) {
            return true;
        }
        return cachedMcuSource == 4;
    }

    private void ensureMedia() {
        if (mediaPanel != null) return;
        mediaPanel = new MediaPanelView(this, new MediaPanelView.Actions() {
            @Override public void play(boolean video, int index) {
                if (video) {
                    ensureCinema();
                    cinemaOn = true;
                    applyLayout();
                }
                localMedia.play(video ? "video" : "audio", index);
            }
            @Override public void toggle(boolean video) {
                if (video) {
                    ensureCinema();
                    cinemaOn = true;
                    applyLayout();
                }
                localMedia.toggle(video);
            }
            @Override public void next(boolean video) { localMedia.next(video); }
            @Override public void prev(boolean video) { localMedia.prev(video); }
            @Override public void seek(int ms) { localMedia.seekTo(ms); }
        });
        addPanel(mediaPanel, RAIL, 0, W - RAIL, H);
    }

    private void ensureApps() {
        if (appsPanel != null) return;
        appsPanel = new AppsGridView(this, app -> launch(app.pkg, app.activity));
        appsPanel.setApps(catalog.apps());
        addPanel(appsPanel, RAIL, 0, W - RAIL, H);
    }

    private void ensureAuxCd() {
        if (auxCdPanel != null) return;
        auxCdPanel = new AuxCdPanelView(this);
        auxCdPanel.controller().setOnActivate(() -> ui.post(() -> {
            if (!destroyed && localMedia != null) localMedia.pause();
        }));
        addPanel(auxCdPanel, RAIL, 0, W - RAIL, H);
        if (!auxCdOpen) {
            // AuxCdPanelView.onAttachedToWindow starts its controller; stop it while pre-warmed GONE.
            auxCdPanel.post(() -> {
                if (!destroyed && !auxCdOpen && auxCdPanel != null) auxCdPanel.controller().stop();
            });
        }
    }

    private void ensureCinema() {
        if (cinema != null) return;
        cinema = new CinemaView(this, new CinemaView.Actions() {
            @Override public void library() {
                localMedia.pauseVideo();
                cinemaOn = false;
                applyLayout();
            }
            @Override public void toggle() { localMedia.toggle(true); }
            @Override public void next() { localMedia.next(true); }
            @Override public void prev() { localMedia.prev(true); }
            @Override public void seek(int ms) { localMedia.seekTo(ms); }
        });
        hud.addView(cinema, hud.indexOfChild(toast), match());
        Ui.theme(cinema, theme);
    }

    private void ensureSettings() {
        if (settings != null) return;
        settings = new SettingsSheetView(this, new SettingsSheetView.Actions() {
            @Override public void routeTest(String asset, float speed) { startCorpusTest(asset, speed); }

            @Override public void resetWifi() {
                DeviceControl.resetWifi(HomeActivity.this,
                        () -> { if (settings != null) settings.setWifiResetting(true); },
                        () -> { if (settings != null) settings.setWifiResetting(false); });
                toast("Resetting Wi-Fi\u2026");
            }

            @Override public void openWifiSettings() { DeviceControl.openWifiSettings(HomeActivity.this); }

            @Override public void restartUnit() {
                toast("Restarting head unit\u2026");
                DeviceControl.rebootHeadUnit(HomeActivity.this, () -> toast("Couldn\u2019t restart head unit"));
            }

            @Override public void openOfflineMaps() {
                HomeActivity.this.openOfflineMaps();
            }

            @Override public void openCarBridge() {
                HomeActivity.this.openCarBridge();
            }

            @Override public void carBridgeSettingsChanged() {
                showAiBtnPref = getSharedPreferences("car_bridge_hu", MODE_PRIVATE).getBoolean("show_ai_btn", false);
                if (carBridgeOverlay != null) carBridgeOverlay.syncSettings();
                applyLayout();
            }

            @Override public void tabsChanged() {
                applyTabVisibility();
            }

            @Override public void plate(String text) {
                if (state.setPlate(text) != 0 && carStage != null) carStage.setPlate(state.plate);
            }

            @Override public void ride(boolean front, int mm) {
                state.setRide(front, mm);
                if (carStage != null) carStage.setRideHeight(state.rideFront, state.rideRear);
            }

            @Override public void stuntHazards(boolean on) {
                state.setStuntHazards(on);
                if (carStage != null) carStage.setStuntHazards(state.stuntHazards);
            }

            @Override public void accessories(CarAccessories.State next) {
                if (state.setAccessories(next) != 0 && carStage != null) {
                    carStage.setAccessories(state.accessories);
                }
            }

            @Override public void reset() {
                state.resetPrefs();
                if (settings != null) settings.bind(state);
                if (carStage != null) {
                    carStage.setPlate(state.plate);
                    carStage.setRideHeight(state.rideFront, state.rideRear);
                    carStage.setStuntHazards(state.stuntHazards);
                }
            }

            @Override public void launch(AppCatalog.App app) { HomeActivity.this.launch(app.pkg, app.activity); }

            @Override public void openAndroidAuto() {
                HomeActivity.this.openAndroidAuto();
            }
            @Override public void disconnectAndroidAuto() {
                HomeActivity.this.disconnectAndroidAuto();
            }
            @Override public void autoOpen(boolean on) {
                state.setAutoOpen(on);
            }
            @Override public void aaDensity(int density) {
                if (state.setAaDensity(density) == 0) return;
                pushAaConfig("AA scale set to " + density + " dpi");
            }
            @Override public void aaDockRight(boolean right) {
                if (state.setAaDockRight(right) == 0) return;
                pushAaConfig("App dock set to " + (right ? "Right" : "Left"));
            }
            @Override public void aaRes(int res) {
                if (state.setAaRes(res) == 0) return;
                pushAaConfig("AA resolution updated");
            }
            @Override public void aaFps(int fps) {
                if (state.setAaFps(fps) == 0) return;
                pushAaConfig("AA frame rate set to " + (fps == 2 ? "30" : "60") + " fps");
            }
            @Override public void openAaPreview() {
                HomeActivity.this.openAaPreview();
            }
            @Override public void aaNavChanged(boolean on) {
                updateNav();
                if (carStage != null) carStage.refreshDrivingMode();
            }
            @Override public void roadRiskChanged(boolean enabled) {
                applyEffectiveRoadRisk();
            }
            @Override public void toast(String msg) {
                HomeActivity.this.toast(msg);
            }
            @Override public void autoConnect(boolean on) {
                if (state.setAutoConnect(on) == 0) return;
                AndroidAuto.setAutoConnect(HomeActivity.this, on);
                if (on) AndroidAuto.wake(HomeActivity.this, state);
                else if (state.link.isEmpty() || state.link.equals(AndroidAuto.CONNECTING)) {
                    AndroidAuto.disconnect(HomeActivity.this);
                }
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(360, H);
        lp.leftMargin = 664;
        lp.topMargin = 0;
        settings.setVisibility(View.GONE);
        int bentoIdx = hud.indexOfChild(bento);
        hud.addView(settings, bentoIdx >= 0 ? bentoIdx + 1 : hud.indexOfChild(rail), lp);
        Ui.theme(settings, theme);
        if (state != null) {
            settings.bind(state);
            if (!state.link.isEmpty()) settings.setLink(state.link);
        }
        if (!Double.isNaN(lastGpsLat) && !Double.isNaN(lastGpsLon)) {
            settings.setLastLocation(lastGpsLat, lastGpsLon);
        }
        if (catalog != null && !catalog.apps().isEmpty()) {
            settings.setApps(catalog.apps());
        }
        if (routeAsset != null) settings.setSelectedRoute(routeAsset);
        settings.setRouteSpeed(routeMultiplier);
        if (thermalMonitor != null) {
            settings.onThermalSample(thermalMonitor, thermalMonitor.latest(), thermalMonitor.level());
        }
    }

    private void onThermalUpdate(ThermalMonitor.Sample latest, ThermalMonitor.Level level) {
        if (destroyed) return;
        if (settings != null) {
            settings.onThermalSample(thermalMonitor, latest, level);
        }
        if (rail != null && thermalMonitor != null) {
            rail.setFan(thermalMonitor.fanIconEnabled() && thermalMonitor.isFanOn());
        }
        boolean warn = level != null && level.isWarning() && latest != null && latest.hasAnyTemp();
        if (warn && thermalPill != null) {
            int rounded = Math.round(latest.peakC);
            if (thermalPill.update(rounded, level)) {
                int w = thermalPill.desiredWidth();
                Ui.move(thermalPill, ThermalPillView.RIGHT_X - w, ThermalPillView.TOP_Y, w, ThermalPillView.HEIGHT);
            }
        }
        if (warn != thermalWarningActive) {
            thermalWarningActive = warn;
            updateThermalPillVisibility(false);
            updateAgentPillVisibility(false);
            updateRoadRiskPillVisibility(false);
            VolumeOverlay.follow();
        }
    }

    private void openThermalsSettings() {
        if (state.reverse || destroyed) return;
        if (screen != Screen.SETTINGS) {
            go(Screen.SETTINGS, true);
        } else {
            ensureSettings();
        }
        if (settings != null) {
            if (thermalMonitor != null) {
                settings.onThermalSample(thermalMonitor, thermalMonitor.latest(), thermalMonitor.level());
            }
            settings.scrollToThermals();
        }
    }

    private void showRestartConfirm() {
        if (destroyed || state.reverse) return;
        if (restartOverlay == null) {
            restartOverlay = new RestartConfirmOverlay(this, () -> {
                toast("Restarting head unit\u2026");
                DeviceControl.rebootHeadUnit(HomeActivity.this, () -> toast("Couldn\u2019t restart head unit"));
            });
            int toastIdx = hud.indexOfChild(toast);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(W, H);
            if (toastIdx >= 0) hud.addView(restartOverlay, toastIdx, lp);
            else hud.addView(restartOverlay, lp);
            Ui.theme(restartOverlay, theme);
        }
        restartOverlay.bringToFront();
        if (toast != null) toast.bringToFront();
        restartOverlay.show();
    }

    // ---- what the car tells ---------------------------------------------------------------------

    private void onCarEvent(String type, String value) {
        if (destroyed) return;
        if (carStage != null && ("lights".equals(type) || "reverse".equals(type) || "speed".equals(type)
                || "frame".equals(type) || "doors".equals(type) || "lamps".equals(type))) {
            carStage.onEvent(type, value);
        }
        if ("speed".equals(type)) {
            try {
                speedKmh = Float.parseFloat(value);
            } catch (NumberFormatException e) {
                speedKmh = 0f;
            }
            if (speedHud != null && (debugGps || source == null || !source.hasSpeedFix())) {
                speedHud.setSpeed(Math.round(speedKmh));
            }
            applySpeedVolume();
        }
        if ("lights".equals(type)) reverseCamera.setNight("1".equals(value));
        if ("reverse".equals(type)) {
            boolean rev = "1".equals(value);
            reverseCamera.setActive(rev);
            if (rev && localMedia != null) localMedia.pauseVideo();
            if (rev != reverseActive) {
                reverseActive = rev;
                if (rev && !shown && wasShown) {
                    reverseReturn = true;
                    startActivity(new Intent(this, HomeActivity.class).putExtra(REVERSE_LAUNCH, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                } else if (!rev && reverseReturn) {
                    reverseReturn = false;
                    if (resumed) moveTaskToBack(true);
                    else reverseFinishedBeforeResume = true;
                }
            }
        }
        if ("aa_ui".equals(type)) {
            aaUiOn = "1".equals(value);
            CallOverlay.setAndroidAutoVisible(aaUiOn);
            CallOverlay.follow();
            return;
        }
        boolean wasLinked = state.linked();
        int changed = state.apply(type, value);
        if (changed == 0) return;
        if ("aa".equals(type) && wasLinked != state.linked()) {
            CallOverlay.setAndroidAutoActive(state.linked());
            if (state.linked()) {
                if (localMedia != null) localMedia.releaseForExternalAudio();
                boolean hadRadio = state.media != null && "com.nwd.radio".equals(state.media.source) && state.media.playing;
                if (hadRadio) {
                    preserveAudioUntilMs = android.os.SystemClock.uptimeMillis() + 12_000L;
                    preserveRadioOnLink = true;
                } else {
                    preserveAudioUntilMs = 0L;
                    preserveRadioOnLink = false;
                }
                pushAaNightMode(state.night);
            } else {
                if (navFeed != null) navFeed.clear();
                if (aaUiOn && !shown) {
                    aaUiOn = false;
                    bringHomeToFront();
                }
            }
        }
        if ("reverse".equals(type) && state.linked()) {
            AndroidAuto.sendBackcar(this, state.reverse);
        }
        if ("media".equals(type) && state.media != null
                && AndroidAuto.PACKAGE.equals(state.media.source)
                && state.media.playing
                && preserveRadioOnLink
                && android.os.SystemClock.uptimeMillis() < preserveAudioUntilMs) {
            preserveAudioUntilMs = 0L;
            preserveRadioOnLink = false;
            AndroidAuto.sendMediaKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE);
            if (radio != null) radio.activateAudio();
        }
        if (shouldSyncAaNightImmediately(changed)) {
            pushAaNightMode(state.night);
        }
        // Nothing is drawn for a screen nobody sees; onStart brings it up to date
        if (!shown) {
            if ((changed & HomeState.NIGHT) != 0 && carStage != null) {
                float snap = state.night ? 1f : 0f;
                carStage.setNightTransition(snap, snap, 0L, 0L);
            }
            pendingChanges |= changed;
        } else {
            render(changed);
        }
    }

    private void render(int changed) {
        if ((changed & HomeState.NIGHT) != 0) applyTheme(state.night, shown && firstHudFrameDrawn);
        if ((changed & HomeState.REVERSE) != 0) {
            syncCamera();
            applyLayout();
        }
        if ((changed & HomeState.TRIP) != 0) bento.setTrip(state.trip);
        if ((changed & HomeState.TEMP) != 0) rail.setTemp(state.temp);
        if ((changed & HomeState.WIFI) != 0) rail.setWifi(state.wifi);
        if ((changed & HomeState.ADB) != 0) rail.setAdb(state.adb);
        if ((changed & HomeState.LINK) != 0) {
            boolean wasConnecting = isAutoActivelyConnecting(lastAutoLink, lastAutoStage);
            boolean wasConnected = !lastAutoLink.isEmpty() && !AndroidAuto.CONNECTING.equals(lastAutoLink);
            boolean stageChanged = !state.aaStage.equals(lastAutoStage);
            lastAutoLink = state.link;
            lastAutoStage = state.aaStage;
            bento.setBtState(state.btState, state.phone);
            bento.setStage(state.aaStage, state.aaError);
            bento.setLink(state.link, state.phone);
            if (settings != null) settings.setLink(state.link);
            boolean connected = state.linked();
            boolean activelyConnecting = !connected && isAutoActivelyConnecting(state.link, state.aaStage);
            if (carStage != null) carStage.setPhoneLinked(connected);
            if (wasConnected != connected) updateNav();
            if (connected) {
                if (!wasConnected) scheduleCompanionSync(true, 2500L);
                clearAutoErrorNow();
                ui.removeCallbacks(autoStageWait);
                bento.setLaunching(false);
                boolean activeListening = isRadioPlaying()
                        || (localMedia != null && localMedia.state().playing)
                        || (state.media != null && state.media.playing && !AndroidAuto.PACKAGE.equals(state.media.source));
                if (!activeListening && localMedia != null && android.os.SystemClock.uptimeMillis() >= preserveAudioUntilMs) {
                    localMedia.releaseForExternalAudio();
                }
                boolean autoLaunch = !wasConnected && (waitingForAuto
                        || (state.autoOpen && resumed && !state.reverse));
                if (waitingForAuto) {
                    waitingForAuto = false;
                    ui.removeCallbacks(cancelAutoWait);
                }
                if (autoLaunch && !state.reverse) openAndroidAuto();
            } else if (activelyConnecting) {
                clearAutoErrorNow();
                if (waitingForAuto && (!wasConnecting || stageChanged)) {
                    ui.removeCallbacks(cancelAutoWait);
                    ui.postDelayed(cancelAutoWait, AUTO_STAGE_EXTEND_MS);
                    bento.setLaunching(true, aaStageLabel(state.aaStage, "Connecting phone\u2026"));
                }
            } else if (state.link.isEmpty()) {
                if (wasConnecting) {
                    boolean wasWaiting = waitingForAuto;
                    waitingForAuto = false;
                    ui.removeCallbacks(cancelAutoWait);
                    ui.removeCallbacks(autoStageWait);
                    bento.setLaunching(false);
                    if (!state.aaError.isEmpty()) {
                        reportAutoConnectFailure(wasWaiting);
                    }
                }
            }
            refreshQuickBar();
        }
        if ((changed & HomeState.MEDIA) != 0) {
            refreshMcuSourceAsync();
            bento.setMedia(state.media, screen == Screen.HOME && !auxCdOpen && !homeOccluded);
            String playing = state.media != null && state.media.playing ? state.media.source : "";
            rail.setPlaying("com.nwd.radio".equals(playing), "com.nwd.android.music.ui".equals(playing),
                    "com.nwd.android.video.ui".equals(playing));
            if (radioPanel != null) radioPanel.setPlaying("com.nwd.radio".equals(playing));
            if (carStage != null) {
                boolean isRadio = state.media != null && "com.nwd.radio".equals(state.media.source);
                boolean isPlaying = state.media != null && state.media.playing;
                int seed = state.media == null ? 0 : ((state.media.title == null ? "" : state.media.title)
                        + "|" + (state.media.artist == null ? "" : state.media.artist)).hashCode();
                carStage.setVisualizerRadioMode(isRadio && isPlaying);
                carStage.setMusicPlayback(isPlaying, seed, theme != null ? theme.accent : 0);
            }
            updateEq();
            refreshQuickBar();
        }
        if ((changed & HomeState.PREFS) != 0) {
            if (settings != null) settings.bind(state);
            if (carStage != null) {
                carStage.setPlate(state.plate);
                carStage.setRideHeight(state.rideFront, state.rideRear);
                carStage.setStuntHazards(state.stuntHazards);
                carStage.setAccessories(state.accessories);
            }
        }
    }

    private final android.view.Choreographer.FrameCallback themeFrameCallback =
            new android.view.Choreographer.FrameCallback() {
                @Override public void doFrame(long frameTimeNanos) {
                    if (!themeTransitionActive || destroyed) return;
                    long nowNs = android.os.SystemClock.elapsedRealtimeNanos();
                    long elapsed = nowNs - themeStartNs;
                    if (elapsed >= THEME_TRANSITION_NS) {
                        themeTransitionActive = false;
                        themeNightFrac = themeToFrac;
                        applyThemeVisual(Theme.of(themeTargetNight), true);
                        return;
                    }
                    float u = elapsed <= 0L ? 0f : (float) elapsed / (float) THEME_TRANSITION_NS;
                    float p = themeFromFrac + (themeToFrac - themeFromFrac) * Theme.ease(u);
                    themeNightFrac = p;
                    applyThemeVisual(Theme.blend(p), false);
                    android.view.Choreographer.getInstance().postFrameCallback(this);
                }
            };

    private void cancelThemeTransition() {
        if (!themeTransitionActive) return;
        themeTransitionActive = false;
        android.view.Choreographer.getInstance().removeFrameCallback(themeFrameCallback);
    }

    private void applyTheme(boolean targetNight, boolean animate) {
        themeTargetNight = targetNight;
        reverseCamera.setNight(targetNight);
        if (!aaNightPushed || lastPushedAaNight != targetNight) {
            pushAaNightMode(targetNight);
        }
        float targetFrac = targetNight ? 1f : 0f;
        if (!animate || !shown || !firstHudFrameDrawn) {
            cancelThemeTransition();
            themeNightFrac = targetFrac;
            if (carStage != null) carStage.setNightTransition(targetFrac, targetFrac, 0L, 0L);
            applyThemeVisual(Theme.of(targetNight), true);
            return;
        }
        long nowNs = android.os.SystemClock.elapsedRealtimeNanos();
        if (themeTransitionActive) {
            long elapsed = nowNs - themeStartNs;
            float u = elapsed <= 0L ? 0f
                    : (elapsed >= THEME_TRANSITION_NS ? 1f : (float) elapsed / (float) THEME_TRANSITION_NS);
            themeNightFrac = themeFromFrac + (themeToFrac - themeFromFrac) * Theme.ease(u);
        }
        if (Math.abs(targetFrac - themeNightFrac) < 1e-4f) {
            cancelThemeTransition();
            themeNightFrac = targetFrac;
            if (carStage != null) carStage.setNightTransition(targetFrac, targetFrac, 0L, 0L);
            applyThemeVisual(Theme.of(targetNight), true);
            return;
        }
        themeFromFrac = themeNightFrac;
        themeToFrac = targetFrac;
        themeStartNs = nowNs;
        themeTransitionActive = true;
        if (carStage != null) {
            carStage.setNightTransition(themeFromFrac, themeToFrac, nowNs, THEME_TRANSITION_NS);
        }
        android.view.Choreographer ch = android.view.Choreographer.getInstance();
        ch.removeFrameCallback(themeFrameCallback);
        ch.postFrameCallback(themeFrameCallback);
    }

    private void applyThemeVisual(Theme t, boolean fullTree) {
        if (t == null) return;
        theme = t;
        if (fullTree) Ui.theme(hud, t);
        else Ui.themeVisible(hud, t);
        if (cover != null && cover.getVisibility() == View.VISIBLE && !(cinemaOn && !state.reverse)) {
            cover.setBackgroundColor(t.bg);
        }
        if (toast != null && toast.getVisibility() == View.VISIBLE) {
            toastBg.setColor(t.ink);
            toast.setTextColor(t.bg);
        }
    }

    private void pushAaNightMode(boolean night) {
        aaNightPushed = true;
        lastPushedAaNight = night;
        if (aaClient != null) aaClient.setNightMode(night);
        else AndroidAuto.setNightMode(this, night);
    }

    /** The equaliser bars and AA spinner pause cleanly while the 3D car stage owns the GPU. */
    private void updateEq() {
        boolean homeVisible = shown && screen == Screen.HOME && !auxCdOpen && !state.reverse && !cinemaOn
                && !searchOpen() && !offlineMapOpen() && !aaPreviewOpen() && !carBridgeOpen();
        boolean live = homeVisible && !bentoTransitioning;
        boolean calm = !busy;
        bento.setLive(live && resumed, calm, live && calm, !carInteracting);
    }

    // ---- screens ------------------------------------------------------------------------------

    private void applyTabVisibility() {
        if (homePrefs == null || rail == null) return;
        boolean showRadio = homePrefs.getBoolean(SettingsSheetView.TAB_RADIO, true);
        boolean showMusic = homePrefs.getBoolean(SettingsSheetView.TAB_MUSIC, true);
        boolean showVideo = homePrefs.getBoolean(SettingsSheetView.TAB_VIDEO, true);
        boolean showAux = homePrefs.getBoolean(SettingsSheetView.TAB_AUX, true);

        rail.setVisibleTabs(showRadio, showMusic, showVideo);
        if (auxRailBtn != null) {
            RailView.placeTab(auxRailBtn, showAux, rail.nextAuxY(), RailView.AUX_HEIGHT, shown);
        }

        if ((screen == Screen.RADIO && !showRadio)
                || (screen == Screen.MUSIC && !showMusic)
                || (screen == Screen.VIDEO && !showVideo)
                || (auxCdOpen && !showAux)) {
            goHome();
        }
    }

    private void syncRailSelection() {
        rail.setActive(auxCdOpen ? null : screen);
        if (auxRailBtn != null) auxRailBtn.applyTheme(theme);
    }

    private void openAuxCd(Boolean cdTab) {
        if (state.reverse) return;
        if (auxCdOpen && screen == Screen.HOME && cdTab == null) {
            goHome();
            return;
        }
        ensureAuxCd();
        if (cdTab != null) {
            if (cdTab) auxCdPanel.showCd();
            else auxCdPanel.showAux();
        }
        if (searchOpen()) searchOverlay.close();
        if (offlineMapOpen()) offlineMapView.close();
        auxCdOpen = true;
        if (screen != Screen.HOME) {
            Screen prev = screen;
            screen = Screen.HOME;
            if (prev == Screen.VIDEO && cinemaOn) {
                cinemaOn = false;
                localMedia.pauseVideo();
            }
            if (prev == Screen.SETTINGS && settings != null) settings.blur();
            radio.setStreaming(false);
            localMedia.setPanelOpen(false);
        }
        syncRailSelection();
        applyLayout();
        VolumeOverlay.follow();
        CallOverlay.follow();
    }

    private void go(Screen next) {
        go(next, true);
    }

    private final Runnable deferredSettingsRefresh = () -> {
        if (destroyed || screen != Screen.SETTINGS || settings == null) return;
        settings.refreshLink();
        settings.refreshDevice();
    };

    private void go(Screen next, boolean user) {
        if (next == screen && next != Screen.HOME) next = Screen.HOME;
        if (auxCdOpen) auxCdOpen = false;
        if (searchOpen()) searchOverlay.close();
        Screen prev = screen;
        screen = next;
        ui.removeCallbacks(deferredSettingsRefresh);
        if (deferredLoadList != null) {
            ui.removeCallbacks(deferredLoadList);
            deferredLoadList = null;
        }
        if (prev == Screen.VIDEO && next != Screen.VIDEO && cinemaOn) {
            cinemaOn = false;
            localMedia.pauseVideo();
        }
        if (prev == Screen.SETTINGS && settings != null) settings.blur();
        if (next == Screen.SETTINGS) {
            ensureSettings();
            // Defer IPC-heavy Wi-Fi / ADB / hardware reads until after the slide-in & rapid tab cycling settle.
            ui.postDelayed(deferredSettingsRefresh, 420L);
        }
        if (prev != Screen.HOME && next == Screen.HOME && shown) {
            bentoTransitioning = true;
            ui.removeCallbacks(finishBentoTransition);
            ui.postDelayed(finishBentoTransition, 300L);
        }
        syncRailSelection();
        radio.setStreaming(next == Screen.RADIO);
        localMedia.setPanelOpen(next == Screen.MUSIC || next == Screen.VIDEO);
        if (next == Screen.RADIO) {
            ensureRadio();
            radioPanel.update(radio.state());
            radioPanel.setPlaying(isRadioPlaying());
            refreshMcuSourceAsync();
        } else if (next == Screen.MUSIC || next == Screen.VIDEO) {
            ensureMedia();
            boolean video = next == Screen.VIDEO;
            List<LocalMedia.Item> cached = video ? cachedVideoItems : cachedAudioItems;
            boolean directModeSwitch = (prev == Screen.MUSIC || prev == Screen.VIDEO)
                    && mediaPanel.getVisibility() == View.VISIBLE && mediaPanel.getAlpha() >= 0.99f;
            mediaPanel.open(video, cached, localMedia.state(), directModeSwitch);
            if (cached != null) {
                long lastMs = video ? lastVideoListMs : lastAudioListMs;
                boolean fresh = lastMs > 0L
                        && (android.os.SystemClock.uptimeMillis() - lastMs) < MEDIA_LIST_FRESH_MS;
                if (!fresh) {
                    // Defer MediaStore Binder IPC well past panel animations and rapid tab switching.
                    deferredLoadList = () -> {
                        deferredLoadList = null;
                        if (!destroyed && (screen == Screen.MUSIC || screen == Screen.VIDEO)) loadList(video);
                    };
                    ui.postDelayed(deferredLoadList, 750L);
                }
            } else {
                loadList(video);
            }
        } else if (next == Screen.APPS) {
            ensureCatalogLoading(true);
            ensureApps();
        }
        applyLayout();
        VolumeOverlay.follow();
        CallOverlay.follow();
    }

    private void loadList(boolean video) {
        ioExec.execute(() -> {
            List<LocalMedia.Item> items = localMedia.list(video ? "video" : "audio");
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (video) {
                cachedVideoItems = items;
                lastVideoListMs = nowMs;
            } else {
                cachedAudioItems = items;
                lastAudioListMs = nowMs;
            }
            ui.post(() -> {
                if (!destroyed && mediaPanel != null) mediaPanel.setItems(video, items);
            });
        });
    }

    private void onMediaState(LocalMedia.State s) {
        if (mediaPanel != null && (screen == Screen.MUSIC || screen == Screen.VIDEO)) mediaPanel.update(s);
        if (cinema != null && cinemaOn) cinema.update(s);
        if (cinemaOn) fitVideo(s);
    }

    /** The picture keeps its shape: fitted into the screen over the black cover, not stretched. */
    private void fitVideo(LocalMedia.State s) {
        if (s.videoWidth <= 0 || s.videoHeight <= 0) return;
        float scale = Math.min((float) W / s.videoWidth, (float) H / s.videoHeight);
        int w = Math.round(s.videoWidth * scale), h = Math.round(s.videoHeight * scale);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) videoSurface.getLayoutParams();
        if (lp.width == w && lp.height == h && lp.gravity == Gravity.CENTER) return;
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        videoSurface.setLayoutParams(lp);
    }

    /** Everything on screen as it should be for the screen, the gear, and the video. */
    private void applyLayout() {
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        // The rail slides out for the camera and for the film
        float railX = rev || cin ? -RAIL : 0f;
        if (railTargetX != railX) {
            railTargetX = railX;
            rail.animate().cancel();
            if (!shown) rail.setTranslationX(railX);
            else rail.animate().translationX(railX).setDuration(Ui.DUR_ENTER).setInterpolator(Ui.OUT).start();
        }
        reversePill.show(rev);
        updateSpeedHudVisibility(!shown || cin);
        stageView.setFade(true);
        // Panels & columns animate smoothly out even as the full-screen reverse camera slides in
        boolean snapHide = !shown;
        boolean showAux = auxCdOpen && !rev && !cin;
        View activePanel = activeOpaquePanel(rev, cin, showAux);
        boolean wasHomeOccluded = homeOccluded;
        View backdropPanel = null;
        if (activePanel != null && !snapHide) {
            View[] allPanels = {radioPanel, mediaPanel, auxCdPanel, appsPanel};
            float bestAlpha = 0f;
            for (View p : allPanels) {
                if (p != null && p != activePanel && p.getVisibility() == View.VISIBLE) {
                    float a = p.getAlpha();
                    if (a >= 0.5f && (backdropPanel == null || a > bestAlpha)) {
                        backdropPanel = p;
                        bestAlpha = a;
                    }
                }
            }
            if (backdropPanel == null && homeOccluded) {
                for (View p : allPanels) {
                    if (p != null && p != activePanel && p.getVisibility() == View.VISIBLE) {
                        float a = p.getAlpha();
                        if (backdropPanel == null || a > bestAlpha) {
                            backdropPanel = p;
                            bestAlpha = a;
                        }
                    }
                }
            }
        }
        if (activePanel == null) {
            homeOccluded = false;
        }
        if (activePanel != null && activePanel.getParent() == panelHost) {
            activePanel.bringToFront();
        }
        final View targetPanel = activePanel;
        Runnable onPanelOpaque = targetPanel == null ? null : () -> {
            if (destroyed) return;
            boolean curRev = state.reverse, curCin = cinemaOn && !curRev;
            boolean curShowAux = auxCdOpen && !curRev && !curCin;
            if (activeOpaquePanel(curRev, curCin, curShowAux) != targetPanel) return;
            if (targetPanel.getVisibility() != View.VISIBLE) return;
            hideInactivePanels(targetPanel);
            occludeHomeViews();
        };
        boolean hideNonBackdropNow = snapHide || activePanel != null;
        panel(radioPanel, activePanel == radioPanel, activePanel == radioPanel ? snapHide : hideNonBackdropNow,
                backdropPanel == radioPanel, onPanelOpaque);
        panel(mediaPanel, activePanel == mediaPanel, activePanel == mediaPanel ? snapHide : hideNonBackdropNow,
                backdropPanel == mediaPanel, onPanelOpaque);
        panel(auxCdPanel, activePanel == auxCdPanel, (activePanel == auxCdPanel ? snapHide : hideNonBackdropNow) || cin,
                backdropPanel == auxCdPanel, onPanelOpaque);
        panel(appsPanel, activePanel == appsPanel, activePanel == appsPanel ? snapHide : hideNonBackdropNow,
                backdropPanel == appsPanel, onPanelOpaque);
        if (auxCdPanel != null) {
            if (resumed && showAux) {
                auxCdPanel.controller().start();
                auxCdPanel.refresh();
            } else {
                auxCdPanel.controller().stop();
            }
        }
        if (activePanel != null) {
            // Keep visible home/settings column static behind an entering opaque panel (zero double-fade
            // overdraw); occludeHomeViews() hides them cleanly once the panel reaches alpha == 1.
            if (settings != null) {
                if (!homeOccluded && !snapHide && settings.getVisibility() == View.VISIBLE && settings.getAlpha() >= 0.5f) {
                    Ui.cancelAnim(settings);
                    settings.setAlpha(1f);
                    settings.setTranslationX(0f);
                } else {
                    slide(settings, false, 18f, true);
                }
            }
            if (!homeOccluded && bento.getVisibility() == View.VISIBLE) {
                Ui.cancelAnim(bento);
                bento.setAlpha(1f);
                bento.setTranslationX(0f);
            } else if (!homeOccluded && bento.getVisibility() != View.VISIBLE) {
                bentoTransitioning = false;
                ui.removeCallbacks(finishBentoTransition);
                slide(bento, false, -10f, true);
            }
        } else {
            boolean showSettings = screen == Screen.SETTINGS && !rev;
            boolean snapSettings = snapHide || (showSettings && wasHomeOccluded);
            slide(settings, showSettings, 18f, snapSettings);
            boolean showBento = screen == Screen.HOME && !rev && !cin && !auxCdOpen;
            boolean snapBento = snapHide || cin || wasHomeOccluded;
            Object bentoWas = bento.getTag();
            boolean wasBentoShown = bentoWas instanceof Boolean ? (Boolean) bentoWas : bento.getVisibility() == View.VISIBLE;
            if (showBento && !wasBentoShown && !snapBento) {
                bentoTransitioning = true;
                ui.removeCallbacks(finishBentoTransition);
                ui.postDelayed(finishBentoTransition, 300L);
            } else if (!showBento) {
                bentoTransitioning = false;
                ui.removeCallbacks(finishBentoTransition);
            }
            slide(bento, showBento, -10f, snapBento);
        }
        updateRouteHudVisibility(rev, cin, auxCdOpen);
        if (cinema != null) {
            if (cin) cinema.open();
            else cinema.close();
        }
        syncVideoSurface();
        updateCover();
        if (rev && aaPreviewOpen()) closeAaPreview();
        if (rev && offlineMapOpen()) offlineMapView.close();
        if (rev && searchOpen()) searchOverlay.close();
        if (rev && carBridgeOpen()) carBridgeOverlay.close();
        if (rev && restartOverlay != null && restartOverlay.isOpen()) restartOverlay.dismiss(true);
        boolean holdOverlayBehindPanel = activePanel != null && !snapHide && !homeOccluded;
        if (holdOverlayBehindPanel) {
            if (quickBar != null) quickBar.stopListeningPulse();
        } else {
            updateQuickBarVisibility(snapHide || cin || wasHomeOccluded);
            updateResetCamVisibility(snapHide || cin || wasHomeOccluded);
            updateThermalPillVisibility(snapHide || cin || wasHomeOccluded);
            updateAgentPillVisibility(snapHide || cin || wasHomeOccluded);
            updateRoadRiskPillVisibility(snapHide || cin || wasHomeOccluded);
        }
        boolean hideHomeBackdrop = cin || offlineMapOpen() || homeOccluded;
        stageView.setVisibility(hideHomeBackdrop ? View.INVISIBLE : View.VISIBLE);
        if (carStage != null) {
            ui.removeCallbacks(deferredCarResume);
            if (resumed && carWanted()) {
                if (carActive || !shown || pendingWakeArrival) {
                    carActive = true;
                    carStage.resume();
                    scheduleWakeArrivalIfPending();
                } else {
                    // Let outgoing 936x600 panel & incoming Settings/Home column finish settling
                    // before waking the Filament render thread on PowerVR GE8300.
                    ui.postDelayed(deferredCarResume, 480L);
                }
            } else {
                carActive = false;
                carStage.pause();
            }
        }
        updateNav();
        updateEq();
        VolumeOverlay.follow();
    }

    private void updateNav() {
        if (bento == null) return;
        NavFeed.NavInfo effective = debugNav != null ? debugNav : navInfo;
        long pktMs = debugNav != null ? android.os.SystemClock.elapsedRealtime() : navPacketMs;
        boolean navAllowed = debugNav != null || DriveOptions.shouldEnterDriveMode(effective, state.linked());
        NavFeed.NavInfo shownNav = navAllowed ? effective : NavFeed.NavInfo.INACTIVE;
        if (carStage != null) carStage.setNav(shownNav, pktMs);
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean show = effective != null && effective.active
                && !rev && !cin && !auxCdOpen && !aaPreviewOpen()
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        bento.setNav(show ? effective : null); // a page of the bottom right card, see BentoView.Pager
    }

    private void updateSpeedHudVisibility(boolean immediate) {
        if (speedHud == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean showSpeed = drivingMode && !rev && !cin && !auxCdOpen && !aaPreviewOpen()
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        speedHud.show(showSpeed, immediate || rev || cin);
        VolumeOverlay.follow();
    }

    private void updateQuickBarVisibility(boolean immediate) {
        if (quickBar == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean anyVisible = quickBar.hasContent();
        boolean show = anyVisible && screen == Screen.HOME && !auxCdOpen && !rev && !cin
                && !aaPreviewOpen()
                && !routeTestRunning && !offlineMapOpen() && !searchOpen() && !carBridgeOpen();
        if (!immediate && show == quickBarShown) return;
        quickBarShown = show;
        if (!show) quickBar.stopListeningPulse();
        if (immediate || !shown) {
            quickBar.animate().cancel();
            quickBar.setAlpha(1f);
            quickBar.setVisibility(show ? View.VISIBLE : View.GONE);
        } else {
            Ui.fade(quickBar, show, 180);
        }
        VolumeOverlay.follow();
    }

    private void updateResetCamVisibility(boolean immediate) {
        if (resetCamBtn == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean show = cameraOverridden && screen == Screen.HOME && !auxCdOpen
                && !rev && !cin && !aaPreviewOpen()
                && !offlineMapOpen() && !searchOpen() && !carBridgeOpen();
        if (!immediate && show == resetCamShown) return;
        resetCamShown = show;
        if (immediate || !shown) {
            Ui.cancelAnim(resetCamBtn);
            resetCamBtn.setAlpha(1f);
            resetCamBtn.setTranslationY(0f);
            resetCamBtn.setScaleX(1f);
            resetCamBtn.setScaleY(1f);
            resetCamBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (show) {
            Ui.popIn(resetCamBtn, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(resetCamBtn, Ui.DUR_EXIT);
        }
    }

    private void updateThermalPillVisibility(boolean immediate) {
        if (thermalPill == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean routeBarVisible = routeTestRunning && !routeHudHidden;
        boolean show = thermalWarningActive && screen == Screen.HOME && !auxCdOpen
                && !rev && !cin && !homeOccluded && !aaPreviewOpen()
                && !offlineMapOpen() && !searchOpen() && !carBridgeOpen() && !routeBarVisible;
        if (!immediate && show == thermalPillShown) {
            positionTopRightPills();
            return;
        }
        thermalPillShown = show;
        if (immediate || !shown) {
            Ui.cancelAnim(thermalPill);
            thermalPill.setAlpha(1f);
            thermalPill.setTranslationY(0f);
            thermalPill.setScaleX(1f);
            thermalPill.setScaleY(1f);
            thermalPill.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (show) {
            Ui.popIn(thermalPill, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(thermalPill, Ui.DUR_EXIT);
        }
        positionTopRightPills();
    }

    private void positionTopRightPills() {
        int y = ThermalPillView.TOP_Y;
        if (thermalPillShown && thermalPill != null) {
            y += ThermalPillView.HEIGHT + 8;
        }
        if (agentPill != null) {
            int aw = agentPill.desiredWidth();
            Ui.move(agentPill, ThermalPillView.RIGHT_X - aw, y, aw, CarBridgeOverlayView.PillView.HEIGHT);
            if (agentPillShown) {
                y += CarBridgeOverlayView.PillView.HEIGHT + 8;
            }
        }
        if (roadRiskPill != null) {
            int rw = roadRiskPill.desiredWidth();
            Ui.move(roadRiskPill, RoadRiskPillView.RIGHT_X - rw, y, rw, RoadRiskPillView.HEIGHT);
            if (roadRiskDetail != null) {
                Ui.move(roadRiskDetail,
                        RoadRiskPillView.DetailCard.RIGHT_X - RoadRiskPillView.DetailCard.WIDTH,
                        y + RoadRiskPillView.HEIGHT + 8,
                        RoadRiskPillView.DetailCard.WIDTH,
                        roadRiskDetail.desiredHeight());
            }
        }
    }

    private void updateAgentPillVisibility(boolean immediate) {
        if (agentPill == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean routeBarVisible = routeTestRunning && !routeHudHidden;
        boolean activeSession = carBridgeOverlay != null && carBridgeOverlay.isSessionActive();
        boolean show = (showAiBtnPref || activeSession) && screen == Screen.HOME && !auxCdOpen
                && !rev && !cin && !homeOccluded && !aaPreviewOpen()
                && !offlineMapOpen() && !searchOpen() && !carBridgeOpen() && !routeBarVisible;
        positionTopRightPills();
        if (!immediate && show == agentPillShown) return;
        agentPillShown = show;
        positionTopRightPills();
        if (immediate || !shown) {
            Ui.cancelAnim(agentPill);
            agentPill.setAlpha(1f);
            agentPill.setTranslationY(0f);
            agentPill.setScaleX(1f);
            agentPill.setScaleY(1f);
            agentPill.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (show) {
            Ui.popIn(agentPill, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(agentPill, Ui.DUR_EXIT);
        }
    }

    private RoadRiskState effectiveRoadRisk() {
        if (debugRoadRisk != null) return debugRoadRisk;
        if (!DriveOptions.raw(DriveOptions.ROAD_RISK)) return RoadRiskState.INACTIVE;
        return liveRoadRisk != null ? liveRoadRisk : RoadRiskState.INACTIVE;
    }

    private void syncRoadRiskProxyUrl() {
        RoadRiskProvider p = roadRiskProvider;
        if (p == null || !p.isAvailable()) return;
        String base = companionClient != null ? companionClient.activeCompanionBaseUrl() : null;
        p.setProxyBaseUrl(base);
    }

    private void applyEffectiveRoadRisk() {
        RoadRiskState effective = effectiveRoadRisk();
        if (roadRiskPill != null && effective.isElevated()) {
            roadRiskPill.update(effective);
            if (roadRiskDetail != null) {
                roadRiskDetail.update(effective);
            }
            positionTopRightPills();
        }
        updateRoadRiskPillVisibility(false);
        if (carStage != null) {
            carStage.setRoadRiskIcy(effective.active && effective.iceConfirmed);
        }
        boolean rev = state != null && state.reverse;
        boolean cin = cinemaOn && !rev;
        if (effective.spokenAlert != null
                && DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE)
                && !inCall && !rev && !cin
                && roadRiskSpeaker != null) {
            roadRiskSpeaker.speak(effective.spokenAlert);
        }
    }

    private void updateRoadRiskPillVisibility(boolean immediate) {
        if (roadRiskPill == null) return;
        RoadRiskState effective = effectiveRoadRisk();
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean routeBarVisible = routeTestRunning && !routeHudHidden;
        boolean show = effective.isElevated() && screen == Screen.HOME && !auxCdOpen
                && !rev && !cin && !homeOccluded && !aaPreviewOpen()
                && !offlineMapOpen() && !searchOpen() && !carBridgeOpen() && !routeBarVisible;
        positionTopRightPills();
        if (!show) {
            setRoadRiskDetailShown(false, immediate || !shown);
        }
        if (!immediate && show == roadRiskPillShown) return;
        roadRiskPillShown = show;
        if (immediate || !shown) {
            Ui.cancelAnim(roadRiskPill);
            roadRiskPill.setAlpha(1f);
            roadRiskPill.setTranslationY(0f);
            roadRiskPill.setScaleX(1f);
            roadRiskPill.setScaleY(1f);
            roadRiskPill.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (show) {
            Ui.popIn(roadRiskPill, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(roadRiskPill, Ui.DUR_EXIT);
        }
    }

    private void toggleRoadRiskDetail() {
        if (!roadRiskPillShown || roadRiskDetail == null) return;
        setRoadRiskDetailShown(!roadRiskDetailShown, false);
    }

    private void setRoadRiskDetailShown(boolean show, boolean immediate) {
        if (roadRiskDetail == null) return;
        if (show) {
            roadRiskDetail.update(effectiveRoadRisk());
            positionTopRightPills();
            roadRiskDetail.resetAutoDismissTimer();
        } else {
            roadRiskDetail.cancelAutoDismissTimer();
        }
        if (!immediate && show == roadRiskDetailShown) return;
        roadRiskDetailShown = show;
        if (immediate || !shown) {
            Ui.cancelAnim(roadRiskDetail);
            roadRiskDetail.setAlpha(1f);
            roadRiskDetail.setTranslationY(0f);
            roadRiskDetail.setScaleX(1f);
            roadRiskDetail.setScaleY(1f);
            roadRiskDetail.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (show) {
            Ui.popIn(roadRiskDetail, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(roadRiskDetail, Ui.DUR_EXIT);
        }
    }

    private final Runnable speedStaleTick = new Runnable() {
        @Override public void run() {
            if (destroyed || (!drivingMode && !gpsMoving) || debugGps) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (source != null) source.checkSpeedStaleness(now);
            if (speedLimitLookup.getOverrideLimitKph() <= 0 && lastValidLimit.isKnown()) {
                updateSpeedLimit(null, now);
            } else if (speedHud != null) {
                speedHud.setPriorityRoad(priorityRoadTracker.checkStaleness(now));
            }
            ui.postDelayed(this, 1000);
        }
    };

    private void syncSpeedStaleTimer() {
        ui.removeCallbacks(speedStaleTick);
        if (!destroyed && (drivingMode || gpsMoving) && !debugGps && resumed) {
            ui.postDelayed(speedStaleTick, 1000);
        }
    }

    private void updateSpeedLimit(SpeedLimitLookup.Query query, long nowElapsedMs) {
        if (speedHud == null) return;
        if (speedLimitLookup.getOverrideLimitKph() > 0 || query == null) {
            applySpeedLimitResult(query, speedLimitLookup.lookup(query), nowElapsedMs);
            return;
        }
        speedLimitExec.execute(() -> {
            SpeedLimitLookup.Result res = speedLimitLookup.lookup(query);
            ui.post(() -> {
                if (!destroyed) applySpeedLimitResult(query, res, android.os.SystemClock.elapsedRealtime());
            });
        });
    }

    private void applySpeedLimitResult(SpeedLimitLookup.Query query, SpeedLimitLookup.Result res, long nowElapsedMs) {
        if (speedHud == null) return;
        if (query != null) {
            boolean matchedPrio = res != null && res.priorityRoad
                    && query.horizAccuracyM > 0f && query.horizAccuracyM <= SpeedLimitLookup.MAX_ACCURACY_M
                    && (nowElapsedMs - query.fixElapsedMs) <= SpeedLimitLookup.MAX_FIX_AGE_MS
                    && (res.validUntilMs <= 0L || nowElapsedMs <= res.validUntilMs);
            speedHud.setPriorityRoad(priorityRoadTracker.update(
                    query.latDeg, query.lonDeg, query.horizAccuracyM,
                    matchedPrio, query.fixElapsedMs, nowElapsedMs));
        } else {
            speedHud.setPriorityRoad(priorityRoadTracker.checkStaleness(nowElapsedMs));
        }
        if (res != null && res.isKnown() && res.confidence == SpeedLimitLookup.Confidence.DEBUG) {
            lastValidLimit = res;
            speedHud.setLimit(res.limitKph);
            return;
        }
        boolean reliable = res != null && res.isKnown()
                && query != null && query.horizAccuracyM > 0f && query.horizAccuracyM <= SpeedLimitLookup.MAX_ACCURACY_M
                && (nowElapsedMs - query.fixElapsedMs) <= SpeedLimitLookup.MAX_FIX_AGE_MS
                && (res.validUntilMs <= 0L || nowElapsedMs <= res.validUntilMs);
        if (reliable) {
            long holdUntil = nowElapsedMs + SpeedLimitLookup.HOLD_GRACE_MS;
            if (res.validUntilMs > 0L) holdUntil = Math.min(holdUntil, res.validUntilMs);
            lastValidLimit = new SpeedLimitLookup.Result(res.limitKph, res.confidence, res.source, holdUntil, res.priorityRoad);
            speedHud.setLimit(res.limitKph);
            return;
        }
        if (lastValidLimit.isKnown()
                && lastValidLimit.confidence != SpeedLimitLookup.Confidence.DEBUG
                && nowElapsedMs <= lastValidLimit.validUntilMs) {
            speedHud.setLimit(lastValidLimit.limitKph);
            return;
        }
        lastValidLimit = SpeedLimitLookup.Result.UNKNOWN;
        speedHud.setLimit(0);
    }

    private View activeOpaquePanel(boolean rev, boolean cin, boolean showAux) {
        if (rev || cin) return null;
        if (showAux) return auxCdPanel;
        if (screen == Screen.RADIO) return radioPanel;
        if (screen == Screen.MUSIC || screen == Screen.VIDEO) return mediaPanel;
        if (screen == Screen.APPS) return appsPanel;
        return null;
    }

    private void occludeHomeViews() {
        homeOccluded = true;
        if (stageView != null) stageView.setVisibility(View.INVISIBLE);
        if (bento != null && bento.getVisibility() == View.VISIBLE) {
            bento.setVisibility(View.INVISIBLE);
        }
        if (settings != null && settings.getVisibility() == View.VISIBLE) {
            settings.setTag(false);
            Ui.hideNow(settings);
        }
        if (quickBar != null && quickBar.getVisibility() == View.VISIBLE) {
            quickBarShown = false;
            Ui.hideNow(quickBar);
        }
        if (resetCamBtn != null && resetCamBtn.getVisibility() == View.VISIBLE) {
            resetCamShown = false;
            Ui.hideNow(resetCamBtn);
        }
        if (thermalPill != null && thermalPill.getVisibility() == View.VISIBLE) {
            thermalPillShown = false;
            Ui.hideNow(thermalPill);
        }
        if (roadRiskPill != null && roadRiskPill.getVisibility() == View.VISIBLE) {
            roadRiskPillShown = false;
            Ui.hideNow(roadRiskPill);
        }
        if (roadRiskDetail != null && roadRiskDetail.getVisibility() == View.VISIBLE) {
            roadRiskDetail.cancelAutoDismissTimer();
            roadRiskDetailShown = false;
            Ui.hideNow(roadRiskDetail);
        }
    }

    private void hideInactivePanels(View keep) {
        View[] all = {radioPanel, mediaPanel, auxCdPanel, appsPanel};
        for (View p : all) {
            if (p != null && p != keep && p.getVisibility() != View.GONE) {
                p.setTag(false);
                Ui.hideNow(p);
            }
        }
    }

    private void panel(View v, boolean show, boolean immediate, boolean keepAsBackdrop, Runnable onOpaque) {
        if (v == null) return;
        Object was = v.getTag();
        if (!immediate && was instanceof Boolean && (Boolean) was == show) {
            if (!show && !keepAsBackdrop && v.getVisibility() == View.VISIBLE) {
                Ui.hideNow(v);
            }
            return;
        }
        v.setTag(show);
        if (show) {
            if (immediate) {
                Ui.cancelAnim(v);
                v.setAlpha(1f);
                v.setScaleX(1f);
                v.setScaleY(1f);
                v.setTranslationY(0f);
                v.setVisibility(View.VISIBLE);
                if (onOpaque != null) onOpaque.run();
            } else {
                Ui.panelIn(v, onOpaque, null);
            }
        } else if (keepAsBackdrop) {
            Ui.cancelAnim(v);
            v.setAlpha(1f);
            v.setTranslationY(0f);
            v.setVisibility(View.VISIBLE);
        } else if (immediate) {
            Ui.hideNow(v);
        } else {
            Ui.panelOut(v);
        }
    }

    /** A column that slides in from the side (or out again) while it fades. */
    private void slide(View v, boolean show, float from, boolean immediate) {
        if (v == null) return;
        Object was = v.getTag();
        if (!immediate && was instanceof Boolean && (Boolean) was == show) return;
        if (was == null && show && v.getVisibility() == View.VISIBLE) { // never shown yet, drawn in place
            v.setTag(true);
            return;
        }
        v.setTag(show);
        if (immediate) {
            Ui.cancelAnim(v);
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            v.setAlpha(1f);
            v.setTranslationX(0f);
            v.setTranslationY(0f);
        } else if (show) {
            Ui.slideIn(v, from, 0f, 280L);
        } else {
            Ui.slideOut(v, from, 0f, Ui.DUR_EXIT);
        }
    }

    private void syncVideoSurface() {
        boolean show = cinemaOn && !state.reverse;
        if (show) {
            videoSurface.setVisibility(View.VISIBLE);
            if (carStage != null) ui.postDelayed(() -> {
                if (cinemaOn && !state.reverse && carStage != null) carStage.view().setVisibility(View.GONE);
            }, 260);
        } else {
            if (carStage != null) carStage.view().setVisibility(View.VISIBLE);
            videoSurface.setVisibility(View.GONE);
        }
    }

    private void openMediaSource() {
        if (state.media == null) return;
        if ("com.nwd.radio".equals(state.media.source)) go(Screen.RADIO);
        else if ("com.nwd.android.music.ui".equals(state.media.source)) go(Screen.MUSIC);
        else if ("com.nwd.android.video.ui".equals(state.media.source)) {
            go(Screen.VIDEO);
            ensureCinema();
            cinemaOn = true;
            applyLayout();
        }
        else if (AndroidAuto.PACKAGE.equals(state.media.source)) {
            if (state.linked()) {
                AndroidAuto.sendMediaKey(this, AndroidAuto.KEY_MEDIA);
                openAndroidAuto();
            } else {
                onAutoCardTap();
            }
        }
    }

    // ---- the camera ---------------------------------------------------------------------------

    private void syncCamera() {
        reverseCamera.ensureFullScreen();
        if (carStage != null) {
            ui.removeCallbacks(deferredCarResume);
            if (resumed && carWanted()) {
                carActive = true;
                carStage.resume();
            } else {
                carActive = false;
                carStage.pause();
            }
        }
    }

    // ---- the rest -----------------------------------------------------------------------------

    /** True when car-event change flags include night mode, which must reach AA even while Home is stopped. */
    static boolean shouldSyncAaNightImmediately(int changed) {
        return (changed & HomeState.NIGHT) != 0;
    }

    /** True while AaService is actively negotiating a wireless/USB session (never fail-toast during this). */
    static boolean isAutoActivelyConnecting(String link, String stage) {
        if (AndroidAuto.CONNECTING.equals(link)) return true;
        return "bt_waking".equals(stage) || "softap".equals(stage)
                || "tcp_wait".equals(stage) || "tls".equals(stage);
    }

    /** True if the timeout firing now should defer instead of popping up a failure toast. */
    static boolean shouldDeferAutoTimeout(String link, String stage, long elapsedMs, long maxConnectMs) {
        return isAutoActivelyConnecting(link, stage) && elapsedMs < maxConnectMs;
    }

    static String aaStageLabel(String stage, String fallback) {
        if ("bt_waking".equals(stage)) return "Waking Bluetooth\u2026";
        if ("softap".equals(stage)) return "Starting hotspot\u2026";
        if ("tcp_wait".equals(stage)) return "Waiting for phone Wi-Fi\u2026";
        if ("tls".equals(stage)) return "Handshaking\u2026";
        if ("phone_locked".equals(stage)) return "Unlock phone to connect";
        return fallback;
    }

    private static String aaErrorLabel(String err) {
        if ("softap_failed".equals(err)) return "Hotspot failed \u00b7 Tap retry";
        if ("tcp_timeout".equals(err)) return "Phone didn\u2019t join Wi-Fi \u00b7 Tap retry";
        if ("session_failed".equals(err)) return "Session interrupted \u00b7 Tap retry";
        if ("Unlock phone to connect".equals(err)) return "Unlock phone to connect";
        return "";
    }

    private final Runnable clearAutoError = () -> {
        autoFailAction = AutoFailAction.NONE;
        autoCardError = "";
        if (!destroyed && bento != null) bento.setAutoError(null);
    };

    private void clearAutoErrorNow() {
        ui.removeCallbacks(clearAutoError);
        autoFailAction = AutoFailAction.NONE;
        autoCardError = "";
        if (bento != null) bento.setAutoError(null);
    }

    private void showAutoError(String cardMessage, String toastMessage, AutoFailAction action) {
        if (destroyed) return;
        autoFailAction = action;
        autoCardError = cardMessage == null ? "" : cardMessage;
        if (bento != null) bento.setAutoError(cardMessage);
        ui.removeCallbacks(clearAutoError);
        ui.postDelayed(clearAutoError, AUTO_ERROR_MS);
        if (toastMessage != null) toast(toastMessage);
    }

    private void reportAutoConnectFailure(boolean fromTap) {
        if (!AndroidAuto.installed(this)) {
            showAutoError("AA receiver not installed", fromTap ? "Android Auto receiver is not installed" : null, AutoFailAction.NONE);
            return;
        }
        String stageErr = aaErrorLabel(state != null ? state.aaError : "");
        if (!stageErr.isEmpty()) {
            showAutoError(stageErr, fromTap ? stageErr.replace(" \u00b7 Tap retry", "") : null, AutoFailAction.RETRY);
            return;
        }
        boolean btOn = true;
        try {
            android.bluetooth.BluetoothAdapter bt = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            btOn = bt != null && bt.isEnabled();
        } catch (SecurityException ignored) {}
        if (!btOn) {
            showAutoError("Bluetooth off \u00b7 Tap retry",
                    fromTap ? "Turn on Bluetooth to connect Android Auto" : null,
                    AutoFailAction.RETRY);
        } else if (fromTap) {
            showAutoError("Timed out \u00b7 Tap to retry",
                    "No phone found \u2014 check BT/Wi-Fi and tap to retry",
                    AutoFailAction.RETRY);
        } else {
            showAutoError("No phone \u00b7 Check BT/Wi-Fi", null, AutoFailAction.RETRY);
        }
    }

    private final Runnable autoStageWait = () -> {
        if (destroyed || !waitingForAuto || state.linked() || bento == null) return;
        String label = isAutoActivelyConnecting(state.link, state.aaStage)
                ? aaStageLabel(state.aaStage, "Connecting phone\u2026")
                : "Waiting for phone\u2026";
        bento.setLaunching(true, label);
    };

    private final Runnable cancelAutoWait = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (state.linked()) {
                waitingForAuto = false;
                ui.removeCallbacks(autoStageWait);
                return;
            }
            long elapsed = android.os.SystemClock.uptimeMillis() - autoConnectStartedMs;
            if (shouldDeferAutoTimeout(state.link, state.aaStage, elapsed, AUTO_MAX_CONNECT_MS)) {
                // Handshake is actively advancing (bt_waking -> softap -> tcp_wait -> tls): keep waiting silently
                ui.postDelayed(this, AUTO_CONNECT_POLL_MS);
                return;
            }
            waitingForAuto = false;
            ui.removeCallbacks(autoStageWait);
            bento.setLaunching(false);
            if (!isAutoActivelyConnecting(state.link, state.aaStage)) {
                reportAutoConnectFailure(true);
            }
        }
    };

    private void onAutoCardTap() {
        boolean connected = state.linked();
        if (connected) {
            openAndroidAuto();
            return;
        }
        if (waitingForAuto) {
            cancelAutoConnectWait();
            return;
        }
        if (autoFailAction == AutoFailAction.OPEN_AA) {
            clearAutoErrorNow();
            openAndroidAuto();
            return;
        }
        startAutoConnect();
    }

    private void cancelAutoConnectWait() {
        waitingForAuto = false;
        ui.removeCallbacks(cancelAutoWait);
        ui.removeCallbacks(autoStageWait);
        if (bento != null) bento.setLaunching(false);
    }

    private void startAutoConnect() {
        if (!AndroidAuto.installed(this)) {
            showAutoError("AA receiver not installed", "Android Auto receiver is not installed", AutoFailAction.NONE);
            return;
        }
        clearAutoErrorNow();
        waitingForAuto = true;
        autoConnectStartedMs = android.os.SystemClock.uptimeMillis();
        boolean active = isAutoActivelyConnecting(state.link, state.aaStage);
        bento.setLaunching(true, active ? aaStageLabel(state.aaStage, "Connecting phone\u2026") : "Connecting\u2026");
        AndroidAuto.connect(this, state);
        ui.removeCallbacks(autoStageWait);
        ui.postDelayed(autoStageWait, AUTO_STAGE_MS);
        ui.removeCallbacks(cancelAutoWait);
        ui.postDelayed(cancelAutoWait, active ? AUTO_STAGE_EXTEND_MS : AUTO_WAIT_MS);
    }

    private final Runnable clearOpeningAuto = () -> {
        if (!destroyed && !waitingForAuto && bento != null) bento.setLaunching(false);
    };

    /** Opens the full-screen Android Auto projection activity. */
    private void openAndroidAuto() {
        if (state.reverse || destroyed) return;
        if (!state.linked()) {
            startAutoConnect();
            return;
        }
        boolean activeListening = isRadioPlaying()
                || (localMedia != null && localMedia.state().playing)
                || (state.media != null && state.media.playing && !AndroidAuto.PACKAGE.equals(state.media.source));
        if (!activeListening) {
            preserveAudioUntilMs = 0L;
            preserveRadioOnLink = false;
            if (localMedia != null) localMedia.releaseForExternalAudio();
        }
        clearAutoErrorNow();
        bento.setLaunching(true, "Opening Android Auto\u2026");
        ui.removeCallbacks(clearOpeningAuto);
        if (!AndroidAuto.open(this)) {
            bento.setLaunching(false);
            showAutoError("AA receiver not installed", "Android Auto receiver is not installed", AutoFailAction.NONE);
        } else {
            ui.postDelayed(clearOpeningAuto, 4000L);
        }
    }

    /** Disconnects the active Android Auto session. */
    private void disconnectAndroidAuto() {
        waitingForAuto = false;
        ui.removeCallbacks(cancelAutoWait);
        ui.removeCallbacks(autoStageWait);
        ui.removeCallbacks(clearOpeningAuto);
        clearAutoErrorNow();
        bento.setLaunching(false);
        if (settings != null) settings.setDisconnecting(true);
        if (aaClient != null && aaClient.isBound()) aaClient.disconnect(true);
        AndroidAuto.disconnect(this);
        if (navFeed != null) navFeed.clear();
        source.refreshLink();
        toast("Disconnecting Android Auto\u2026");
    }

    private void pushAaConfig(String msg) {
        AndroidAuto.sendConfig(this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
        toast(state.linked() ? msg + " \u2014 reconnect AA to apply" : msg);
    }

    private boolean aaPreviewChanged;

    private void openAaPreview() {
        if (state.reverse) return;
        if (carBridgeOpen()) carBridgeOverlay.close();
        if (searchOpen()) searchOverlay.close();
        if (offlineMapOpen()) offlineMapView.close();
        if (aaPreviewOverlay == null) {
            aaPreviewOverlay = Ui.place(hud, new AaPreviewOverlayView(this, new AaPreviewOverlayView.Listener() {
                @Override public void onChanged(int density, boolean dockRight, int res, int fps) {
                    int changed = state.setAaDensity(density)
                            | state.setAaDockRight(dockRight)
                            | state.setAaRes(res)
                            | state.setAaFps(fps);
                    if (changed != 0) {
                        aaPreviewChanged = true;
                        if (settings != null) settings.bind(state);
                        AndroidAuto.sendConfig(HomeActivity.this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
                    }
                }

                @Override public void onClose() {
                    closeAaPreview();
                }
            }), 0, 0, W, H);
            aaPreviewOverlay.setVisibility(View.GONE);
        }
        aaPreviewChanged = false;
        if (theme != null) aaPreviewOverlay.applyTheme(theme);
        aaPreviewOverlay.bind(state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
        aaPreviewOverlay.setOpenState(true);
        aaPreviewOverlay.bringToFront();
        if (toast != null) toast.bringToFront();
        Ui.fade(aaPreviewOverlay, true, Ui.DUR_EXIT);
        applyLayout();
    }

    private void closeAaPreview() {
        if (aaPreviewOverlay == null || !aaPreviewOverlay.isOpen()) return;
        aaPreviewOverlay.setOpenState(false);
        Ui.fade(aaPreviewOverlay, false, Ui.DUR_FAST);
        applyLayout();
        if (aaPreviewChanged) {
            if (state.linked()) {
                AndroidAuto.sendConfig(this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps, true);
                toast("Applying AA display settings\u2026");
            } else {
                toast("AA display updated");
            }
        }
    }

    private void launch(String pkg, String activity) {
        Intent intent = activity.isEmpty()
                ? getPackageManager().getLaunchIntentForPackage(pkg)
                : new Intent(Intent.ACTION_MAIN).setClassName(pkg, activity);
        try {
            if (intent == null) throw new ActivityNotFoundException();
            userLeftSinceWake = true;
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            recordRecentApp(pkg, activity);
        } catch (ActivityNotFoundException | SecurityException e) {
            toast("Could not open that app");
        }
    }

    private void recordRecentApp(String pkg, String activity) {
        if (pkg == null || pkg.isEmpty()
                || AndroidAuto.PACKAGE.equals(pkg)
                || getPackageName().equals(pkg)
                || NowPlaying.SELF_PACKAGE.equals(pkg)) {
            return;
        }
        String act = activity == null ? "" : activity;
        for (int i = recentApps.size() - 1; i >= 0; i--) {
            if (pkg.equals(recentApps.get(i).pkg)) recentApps.remove(i);
        }
        recentApps.add(0, new RecentApp(pkg, act));
        while (recentApps.size() > MAX_QUICK_APPS) recentApps.remove(recentApps.size() - 1);
        refreshQuickBar();
    }

    private void refreshQuickBar() {
        if (quickBar == null) return;
        boolean aaConnected = state != null && state.linked();
        List<StageQuickBar.Shortcut> items = new ArrayList<>(MAX_QUICK_APPS);
        String activeMediaPkg = state != null && state.media != null && NowPlaying.isThirdPartySource(state.media.source)
                ? state.media.source : "";
        List<AppCatalog.App> installed = catalog != null ? catalog.apps() : Collections.emptyList();
        if (!activeMediaPkg.isEmpty() && items.size() < MAX_QUICK_APPS) {
            AppCatalog.App match = findCatalogApp(installed, activeMediaPkg, "");
            String act = match != null ? match.activity : findRecentActivity(activeMediaPkg);
            String label = match != null ? match.label : NowPlaying.appName(this, activeMediaPkg);
            items.add(StageQuickBar.Shortcut.app(activeMediaPkg, act, label,
                    match != null ? match.icon : null, true));
        }
        for (int i = 0; i < recentApps.size() && items.size() < MAX_QUICK_APPS; i++) {
            RecentApp ra = recentApps.get(i);
            if (ra.pkg.equals(activeMediaPkg)) continue;
            AppCatalog.App match = findCatalogApp(installed, ra.pkg, ra.activity);
            String label = match != null ? match.label : NowPlaying.appName(this, ra.pkg);
            items.add(StageQuickBar.Shortcut.app(ra.pkg,
                    !ra.activity.isEmpty() ? ra.activity : (match != null ? match.activity : ""),
                    label, match != null ? match.icon : null, false));
        }
        quickBar.setState(aaConnected, items);
        updateQuickBarVisibility(false);
    }

    private static AppCatalog.App findCatalogApp(List<AppCatalog.App> apps, String pkg, String activity) {
        if (apps == null || pkg == null || pkg.isEmpty()) return null;
        AppCatalog.App fallback = null;
        for (int i = 0, n = apps.size(); i < n; i++) {
            AppCatalog.App a = apps.get(i);
            if (!pkg.equals(a.pkg)) continue;
            if (activity != null && !activity.isEmpty() && activity.equals(a.activity)) return a;
            if (fallback == null) fallback = a;
        }
        return fallback;
    }

    private String findRecentActivity(String pkg) {
        for (int i = 0; i < recentApps.size(); i++) {
            if (pkg.equals(recentApps.get(i).pkg)) return recentApps.get(i).activity;
        }
        return "";
    }

    private final Runnable hideToast = () -> Ui.popOut(toast, Ui.DUR_EXIT);

    private void toast(String text) {
        toastBg.setColor(theme.ink);
        toast.setTextColor(theme.bg);
        toast.setText(text);
        Ui.popIn(toast, Ui.DUR_EXIT);
        ui.removeCallbacks(hideToast);
        ui.postDelayed(hideToast, 2500);
    }

    private void tick() {
        String now = Ui.clock();
        rail.setClock(now);
        if (cinema != null) cinema.setClock(now);
    }

    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            checkDeepSleepWake();
            tick();
        }
    };

    private long lastSleepOffset = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis();
    private long sleptAtElapsed;

    private void checkDeepSleepWake() {
        long offset = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis();
        long delta = offset - lastSleepOffset;
        lastSleepOffset = offset;
        if (delta > 3000L) triggerWakeArrival();
    }

    private void bringHomeToFront() {
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setClassName(this, HomeActivity.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        overridePendingTransition(0, 0);
    }

    private void triggerWakeArrival() {
        triggerWakeArrival(true);
    }

    private final Runnable hwReapplyTask = () -> {
        if (destroyed) return;
        ioExec.execute(() -> {
            if (destroyed) return;
            HeadUnitSettings.reapplyLedColor(HomeActivity.this);
            HeadUnitSettings.reapplyAntennaPower(HomeActivity.this);
        });
    };

    /** Deduplicates and optionally defers vendor LED/antenna reapply calls off critical wake/resume frames. */
    private void reapplyHardwareSettings(boolean defer) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastHwReapplyMs < 2500L) return;
        lastHwReapplyMs = now;
        ui.removeCallbacks(hwReapplyTask);
        if (defer) ui.postDelayed(hwReapplyTask, 350L);
        else hwReapplyTask.run();
    }

    private void prebuildWakeMoveAsync() {
        if (prebuiltWakeMove != null || prebuildingWakeMove || destroyed) return;
        prebuildingWakeMove = true;
        ioExec.execute(() -> {
            try {
                prebuiltWakeMove = CarArrivals.build(CarArrivals.pickMove(getApplicationContext()));
            } finally {
                prebuildingWakeMove = false;
            }
        });
    }

    private final Runnable wakeArrivalTask = () -> {
        if (destroyed || !pendingWakeArrival || carStage == null || !resumed || state.reverse || !carWanted()) return;
        pendingWakeArrival = false;
        CarArrivals.Move ready = prebuiltWakeMove;
        prebuiltWakeMove = null;
        carStage.replayArrival(ready);
    };

    /**
     * Schedules the wake-from-sleep 3D arrival cleanly after backlight/resume/surface settle so it
     * never collides with the broadcast storm or SurfaceFlinger recreation.
     */
    private void scheduleWakeArrivalIfPending() {
        if (!pendingWakeArrival || destroyed || carStage == null || !resumed || state.reverse || !carWanted()) return;
        prebuildWakeMoveAsync();
        ui.removeCallbacks(wakeArrivalTask);
        long sinceWake = android.os.SystemClock.elapsedRealtime() - lastWake;
        // Wait for LCD backlight & resume frame settle (~520 ms after wake, at least 140 ms after resume).
        long delay = Math.max(140L, 520L - Math.max(0L, sinceWake));
        ui.postDelayed(wakeArrivalTask, delay);
    }

    private final Runnable deferredWakeServices = () -> {
        if (destroyed) return;
        if (state.autoConnect) {
            AndroidAuto.wake(HomeActivity.this, state);
        } else {
            AndroidAuto.setAutoConnect(this, false);
            AndroidAuto.sendConfig(this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
            if (state.link.isEmpty() || state.link.equals(AndroidAuto.CONNECTING)) {
                AndroidAuto.disconnect(HomeActivity.this, false);
            }
        }
        if (localMedia != null && state.link.isEmpty()) {
            ioExec.execute(() -> {
                if (!destroyed && localMedia != null && state.link.isEmpty()) localMedia.resumeIfLocal();
            });
        }
    };

    private void triggerWakeArrival(boolean forceHomeOverLinkedAa) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (sleptAtElapsed == 0L && now - lastWake < 3000) return;
        lastWake = now;
        sleptAtElapsed = 0L;
        userLeftSinceWake = false;
        if (!AndroidAuto.isConnected() && !state.link.isEmpty()) {
            CallOverlay.setAndroidAutoActive(false);
            CallOverlay.setAndroidAutoVisible(false);
            if (navFeed != null) navFeed.clear();
            int c = state.apply("aa", "");
            if (c != 0) {
                if (!shown) pendingChanges |= c;
                else render(c);
            }
        }
        boolean keepLinkedAaFront = !forceHomeOverLinkedAa && state.linked() && aaUiOn;
        if (!resumed && !keepLinkedAaFront) bringHomeToFront();
        if (!keepLinkedAaFront) {
            go(Screen.HOME, false);
            ui.postDelayed(() -> {
                if (!destroyed && !resumed && !userLeftSinceWake && !state.reverse) bringHomeToFront();
            }, 350L);
            ui.postDelayed(() -> {
                if (!destroyed && !resumed && !userLeftSinceWake && !state.reverse) bringHomeToFront();
            }, 900L);
        }
        pendingWakeArrival = true;
        prebuildWakeMoveAsync();
        scheduleWakeArrivalIfPending();
        // Defer AA foreground-service wake, media resume IPC, and vendor LED/antenna calls off the
        // critical wake frame so the 3D entrance animation starts with zero main-thread contention.
        ui.removeCallbacks(deferredWakeServices);
        ui.postDelayed(deferredWakeServices, 260L);
        reapplyHardwareSettings(true);
        tick();
    }

    private void handleSleepBroadcast() {
        sleptAtElapsed = android.os.SystemClock.elapsedRealtime();
        if (localMedia != null) localMedia.pauseForSleep();
        if (thermalMonitor != null) thermalMonitor.onSleep();
    }

    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || WakeReceiver.ACTION_MCU_POWER_OFF.equals(action)) {
                handleSleepBroadcast();
                return;
            }
            if (WakeReceiver.ACTION_MCU_STATE_CHANGE.equals(action)) {
                byte mcuState = intent.getByteExtra(WakeReceiver.EXTRA_MCU_STATE, (byte) -1);
                if (mcuState == 3 || mcuState == 0) {
                    handleSleepBroadcast();
                    return;
                }
                if (mcuState != 1) return;
                if (thermalMonitor != null) thermalMonitor.onWake();
                triggerWakeArrival(true);
                return;
            }
            if ("com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE".equals(action)) {
                int s = intent.getIntExtra("extra_sleep_wake_state", -1);
                if (s == 0) {
                    handleSleepBroadcast();
                    return;
                }
                if (s != 1 && s != 2) return;
                if (thermalMonitor != null) thermalMonitor.onWake();
                triggerWakeArrival(true);
                return;
            }
            if (thermalMonitor != null) thermalMonitor.onWake();
            triggerWakeArrival(false);
        }
    };

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        source.startGps();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && root != null) {
            root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        shown = visible = wasShown = true;
        aaUiOn = false;
        CallOverlay.setAndroidAutoVisible(false);
        ui.removeCallbacks(clearOpeningAuto);
        if (!waitingForAuto) bento.setLaunching(false);
        source.setVisible(true);
        if (thermalMonitor != null) thermalMonitor.setSamplingEnabled(true);
        updateEq();
        VolumeOverlay.follow();
        CallOverlay.follow();
        tick();
        if (pendingChanges != 0) {
            int c = pendingChanges;
            pendingChanges = 0;
            if ((c & HomeState.NIGHT) != 0) {
                applyTheme(state.night, false);
                c &= ~HomeState.NIGHT;
            }
            if (c != 0) render(c);
        }
        refreshQuickBar();
        scheduleCompanionSync(false, 3000L);
    }

    @Override protected void onStop() {
        shown = visible = false;
        ui.removeCallbacks(companionSyncTask);
        if (themeTransitionActive) {
            applyTheme(themeTargetNight, false);
        }
        ui.removeCallbacks(clearOpeningAuto);
        if (quickBar != null) quickBar.stopListeningPulse();
        if (restartOverlay != null && restartOverlay.isOpen()) restartOverlay.dismiss(true);
        if (thermalMonitor != null) thermalMonitor.setSamplingEnabled(false);
        source.setVisible(false);
        if (!state.reverse) go(Screen.HOME, false);
        updateEq();
        VolumeOverlay.follow();
        CallOverlay.follow();
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (reverseFinishedBeforeResume) {
            reverseFinishedBeforeResume = false;
            if (state.reverse) reverseReturn = true;
            else moveTaskToBack(true);
        }
        if (carStage != null && carWanted()) {
            ui.removeCallbacks(deferredCarResume);
            carActive = true;
            carStage.resume();
        }
        reverseCamera.resume();
        if (auxCdPanel != null && auxCdOpen && !state.reverse) {
            auxCdPanel.controller().start();
            auxCdPanel.refresh();
        }
        if (sleptAtElapsed > 0L) {
            triggerWakeArrival(false);
        } else {
            checkDeepSleepWake();
        }
        scheduleWakeArrivalIfPending();
        reapplyHardwareSettings(true);
        source.replay();
        refreshMcuSourceAsync();
        updateEq();
        syncSpeedStaleTimer();
    }

    @Override protected void onPause() {
        if (quickBar != null) quickBar.stopListeningPulse();
        if (resumed && reverseReturn) reverseReturn = false;
        if (localMedia != null) localMedia.pauseVideo();
        if (auxCdPanel != null) auxCdPanel.controller().stop();
        reverseCamera.pause();
        resumed = false;
        ui.removeCallbacks(deferredCarResume);
        if (carStage != null) {
            carActive = false;
            carStage.pause();
        }
        updateEq();
        syncSpeedStaleTimer();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (routeDialog != null) {
            routeDialog.dismiss();
            routeDialog = null;
        }
        if (routeTestRunning) {
            routeTestRunning = false;
            if (simStep != null) ui.removeCallbacks(simStep);
            carStage.endRouteStats();
            carStage.routeTestOffline(false);
        }
        destroyed = true;
        cancelThemeTransition();
        if (bento != null) SafeFallback.markCleanExit(this);
        if (homePrefs != null) homePrefs.unregisterOnSharedPreferenceChangeListener(tabPrefsListener);
        HeadUnitSettings.stopLedCycle();
        DspEqController.release();
        ui.removeCallbacksAndMessages(null);
        try { unregisterReceiver(wakeReceiver); } catch (IllegalArgumentException ignored) {}
        try { unregisterReceiver(timeReceiver); } catch (IllegalArgumentException ignored) {}
        if (radio != null) radio.stop();
        if (auxCdPanel != null) auxCdPanel.controller().stop();
        if (localMedia != null) localMedia.release();
        if (aaClient != null) aaClient.unbind();
        if (navFeed != null) navFeed.stop();
        if (thermalMonitor != null) thermalMonitor.stop();
        RoadRiskProvider rp = roadRiskProvider;
        roadRiskProvider = RoadRiskProvider.NO_OP;
        if (rp != null) rp.stop();
        if (roadRiskSpeaker != null) { roadRiskSpeaker.shutdown(); roadRiskSpeaker = null; }
        if (source != null) source.stop(); // null if startup was cut short (recovery)
        if (carStage != null) carStage.destroy();
        if (reverseCamera != null) reverseCamera.destroy();
        if (carBridgeOverlay != null) carBridgeOverlay.destroy();
        if (companionClient != null) { companionClient.shutdown(); companionClient = null; }
        speedLimitExec.shutdownNow();
        ioExec.shutdownNow();
        if (offlineSpeedLookup != null) offlineSpeedLookup.close();
        if (current == this) current = null;
        super.onDestroy();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) reverseReturn = false;
        return super.dispatchTouchEvent(event);
    }

    @Override public void onBackPressed() {
        reverseReturn = false;
        if (restartOverlay != null && restartOverlay.isOpen()) {
            restartOverlay.dismiss(false);
            return;
        }
        if (aaPreviewOpen()) {
            closeAaPreview();
            return;
        }
        if (searchOpen()) {
            searchOverlay.close();
            return;
        }
        if (carBridgeOpen()) {
            carBridgeOverlay.close();
            return;
        }
        if (offlineMapOpen()) {
            offlineMapView.close();
            return;
        }
        goHome();
    }

    private void goHome() {
        go(Screen.HOME, false);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("bench", false)) { // tools/bench.sh
            if (carStage != null) carStage.bench();
            return;
        }
        String open = intent.getStringExtra("open"); // a stalk button (StalkKeys)
        if (open != null) {
            openFromStalk(open);
            return;
        }
        if (intent.getBooleanExtra(WakeReceiver.EXTRA_WAKE_LAUNCH, false)) {
            reverseReturn = false;
            triggerWakeArrival(true);
            return;
        }
        if (!intent.getBooleanExtra(REVERSE_LAUNCH, false)) {
            reverseReturn = false;
            goHome();
        }
        handleDebug(intent, 500);
    }

    private void openFromStalk(String what) {
        if (state.reverse) return; // the camera comes first
        if (stalkAction(what)) return; // toggles, radio seeks and the phone link: no change of screen
        if (what.equals("search")) {
            openSearch();
            return;
        }
        if (what.equals("agent")) {
            openCarBridge();
            return;
        }
        if (what.equals("aux")) {
            openAuxCd(false);
            return;
        }
        if (what.equals("cd")) {
            openAuxCd(true);
            return;
        }
        if (what.equals("home") || what.equals("cycle") && !shown) {
            goHome();
            return;
        }
        if (what.equals("cycle")) { // home, radio, music, home
            go(screen == Screen.HOME ? Screen.RADIO : screen == Screen.RADIO ? Screen.MUSIC : Screen.HOME, false);
            return;
        }
        Screen target = what.equals("radio") ? Screen.RADIO : what.equals("music") ? Screen.MUSIC
                : what.equals("video") ? Screen.VIDEO : what.equals("settings") ? Screen.SETTINGS : Screen.APPS;
        if (screen == target && !shown) return; // already there, it only has to come to the front
        go(target, false); // the same button again goes back home
    }

    /**
     * A stalk button that does not change the screen: the driving view's switches, the radio's station seek and
     * the phone link. True if it was one of those.
     */
    private boolean stalkAction(String what) {
        switch (what) {
            case "toggle_map": toggleDrive(DriveOptions.MAP, "Driving map"); return true;
            case "toggle_overview": toggleDrive(DriveOptions.OVERVIEW, "Turn overview"); return true;
            case "toggle_visualizer": toggleDrive(DriveOptions.VISUALIZER, "3D visualizer"); return true;
            case "toggle_buildings": toggleDrive(DriveOptions.BUILDINGS, "3D buildings"); return true;
            case "radio_seek_up": radio.skipChannel(true); return true;
            case "radio_seek_down": radio.skipChannel(false); return true;
            case "aa": onAutoCardTap(); return true;
            case "aa_disconnect": disconnectAndroidAuto(); return true;
            default: return false;
        }
    }

    private void toggleDrive(int option, String name) {
        if (option != DriveOptions.VISUALIZER && option != DriveOptions.AA_NAV && !DriveOptions.isAaNavEnabled()) {
            toast("Enable AA navigation in Settings");
            return;
        }
        boolean on = !DriveOptions.get(option);
        DriveOptions.set(option, on);
        if (settings != null) settings.refreshDrive();
        if (option == DriveOptions.VISUALIZER && carStage != null) carStage.wake();
        toast(name + (on ? " on" : " off"));
    }

    /**
     * Stalk buttons that can be done without bringing the launcher to the front (it may be behind the phone's
     * projection): true if they were. False means the caller has to start the activity.
     */
    static boolean stalkQuiet(String what) {
        HomeActivity h = current;
        if (h == null || h.state == null || h.radio == null || h.bento == null || h.toast == null) return false;
        if (!what.startsWith("toggle_") && !what.startsWith("radio_seek_")) return false;
        return h.stalkAction(what);
    }

    /** Next, previous or play/pause, wherever the sound comes from. */
    static void media(Context c, String action) {
        HomeActivity h = current;
        if (h != null && h.source != null) {
            h.source.control(action);
            return;
        }
        int key = action.equals("next") ? KeyEvent.KEYCODE_MEDIA_NEXT
                : action.equals("previous") ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        AudioManager audio = c.getSystemService(AudioManager.class);
        audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }

    private RouteTestUi.HudBar routeHud;
    private Btn routeHudShowBtn;
    private RouteReplay routeReplay;
    private String routeAsset;
    private float routeMultiplier = 1f, routeSimSeconds;
    private long routeLastTickMs;
    private boolean routeTestRunning, routePaused, routeHudHidden;
    private String routeTestName;
    private int routeMissing;
    private float routeProgress;
    private double lastTruthXm = Double.NaN, lastTruthYm;
    private float lastTruthBearing;
    private android.app.Dialog routeDialog;

    private void startCorpusTest(String asset, float multiplier) {
        final RouteReplay replay;
        try (java.io.Reader reader = new java.io.InputStreamReader(getAssets().open("routes/" + asset), java.nio.charset.StandardCharsets.UTF_8)) {
            replay = RouteReplay.read(reader, 1);
        } catch (Exception e) { toast("Could not load route"); return; }
        if (routeDialog != null) {
            routeDialog.dismiss();
            routeDialog = null;
        }
        startSim("off");
        carStage.routeTestOffline(true);
        routeMissing = carStage.missingRouteTiles(replay.data.polyline);
        routeAsset = asset;
        routeReplay = replay;
        routeMultiplier = multiplier;
        routeSimSeconds = 0f;
        routeLastTickMs = android.os.SystemClock.elapsedRealtime();
        routePaused = false;
        routeTestName = replay.data.name == null || replay.data.name.isEmpty() ? asset.replace(".json", "") : replay.data.name;
        routeProgress = 0f;
        lastTruthXm = Double.NaN;
        routeTestRunning = true;
        routeHudHidden = false;
        debugGps = true;
        if (carStage != null) carStage.setContinuousSpeedMps(-1f);
        syncSpeedStaleTimer();
        debugNav = null;
        if (settings != null) {
            settings.setSelectedRoute(asset);
            settings.setRouteSpeed(multiplier);
        }
        carStage.beginRouteStats(replay);
        routeHud.start(routeTestName, routeMultiplier, routeMissing, hasNextTurnAfter(0f));
        go(Screen.HOME, false);
        carStage.setDebugMap(true);
        simStep = new Runnable() {
            @Override public void run() {
                if (!routeTestRunning || destroyed || routePaused) return;
                long now = android.os.SystemClock.elapsedRealtime();
                float dt = Math.max(0f, (now - routeLastTickMs) / 1000f);
                routeLastTickMs = now;
                routeSimSeconds += dt * routeMultiplier;
                if (!stepCorpusFrame(now, false)) return;
                ui.postDelayed(this, 1000);
            }
        };
        routeLastTickMs = android.os.SystemClock.elapsedRealtime();
        ui.post(simStep);
    }

    private boolean stepCorpusFrame(long now, boolean stationary) {
        if (!routeTestRunning || routeReplay == null) return false;
        float d = routeReplay.sim.distanceAt(routeSimSeconds);
        routeProgress = Math.min(1f, d / routeReplay.sim.lengthM);
        if (d >= routeReplay.sim.lengthM) {
            finishCorpusTest(true);
            return false;
        }
        float speed = stationary ? 0f : routeReplay.sim.speedAt(d) * routeMultiplier;
        RouteSim.Fix f = routeReplay.sim.fixAt(d, speed);
        double fx = routeReplay.originXm + f.x / routeReplay.cosLat, fy = routeReplay.originYm + f.y / routeReplay.cosLat;
        lastTruthXm = routeReplay.originXm + f.truthX / routeReplay.cosLat;
        lastTruthYm = routeReplay.originYm + f.truthY / routeReplay.cosLat;
        lastTruthBearing = f.truthBearing;
        double simLat = MvtDecoder.ymToLat(fy), simLon = MvtDecoder.xmToLon(fx);
        lastGpsLat = simLat;
        lastGpsLon = simLon;
        carStage.setDebugTruth(lastTruthXm, lastTruthYm, lastTruthBearing, speed, now);
        carStage.setLocation(simLat, simLon, f.accuracy, f.bearing, true, f.speed, now - 200);
        int corpusKmh = Math.round(f.speed * 3.6f);
        carStage.onEvent("speed", String.valueOf(corpusKmh));
        if (speedHud != null) {
            speedHud.setSpeed(corpusKmh);
            int simLimit = speedLimitLookup.getOverrideLimitKph() > 0
                    ? speedLimitLookup.getOverrideLimitKph()
                    : (f.speed * 3.6f >= 68f ? 80 : 60);
            lastValidLimit = new SpeedLimitLookup.Result(simLimit, SpeedLimitLookup.Confidence.DEBUG, "test", now + 5000L);
            speedHud.setLimit(simLimit);
        }
        debugNav = buildSimNav(routeReplay.sim, d, routeSimSeconds, routeTestName);
        updateNav();
        long[] stats = carStage.routeStats();
        routeHud.update(routeProgress, stats[0], stats[1], stats[2], hasNextTurnAfter(d));
        return true;
    }

    /** Builds a {@link NavFeed.NavInfo} snapshot for the upcoming maneuver along a simulated route. */
    private static NavFeed.NavInfo buildSimNav(RouteSim sim, float d, float elapsedSec, String destination) {
        RouteSim.Maneuver m = sim.next(d);
        if (m == null) return NavFeed.NavInfo.INACTIVE;
        float remainToTurn = Math.max(0f, m.atM - d);
        int meters = remainToTurn >= 1000f
                ? Math.round(remainToTurn / 100f) * 100
                : Math.round(remainToTurn / 10f) * 10;
        String dist = NavFeed.formatDistance(meters, -1, 0);
        float roadSpeed = sim.speedAt(d);
        int secToTurn = roadSpeed > 0.5f ? Math.max(1, Math.round(remainToTurn / roadSpeed)) : -1;
        int remainTotalM = Math.max(0, Math.round(sim.lengthM - d));
        int etaSec = Math.max(0, Math.round(sim.duration() - elapsedSec));
        List<NavFeed.Step> upcomingSteps = new ArrayList<>(3);
        for (RouteSim.Maneuver future : sim.maneuvers) {
            if (future.atM > m.atM) {
                int angle = simStepAngle(future.event, future.side);
                upcomingSteps.add(new NavFeed.Step(future.road, future.event, future.number, angle));
                if (upcomingSteps.size() >= 3) break;
            }
        }
        String thenText = upcomingSteps.isEmpty() ? "" : upcomingSteps.get(0).road;
        NavFeed.TripProgress tp = new NavFeed.TripProgress(remainTotalM, etaSec, destination, thenText);
        return new NavFeed.NavInfo(true, m.road, dist, meters, m.side, m.event, m.number, 0, null,
                secToTurn, tp, "", Collections.emptyList(), upcomingSteps);
    }

    private static int simStepAngle(int event, int side) {
        int sign = side == NavFeed.SIDE_LEFT ? -1 : (side == NavFeed.SIDE_RIGHT ? 1 : 0);
        if (sign == 0) return 0;
        switch (event) {
            case NavFeed.TURN_SLIGHT_TURN: return sign * 45;
            case NavFeed.TURN_SHARP_TURN: return sign * 135;
            case NavFeed.TURN_U_TURN: return sign * 180;
            default: return sign * 90;
        }
    }

    private void setRouteHudHidden(boolean hidden) {
        if (routeHudHidden == hidden) return;
        routeHudHidden = hidden;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        updateRouteHudVisibility(rev, cin, auxCdOpen);
    }

    private void updateRouteHudVisibility(boolean rev, boolean cin, boolean auxCdOpen) {
        boolean active = routeTestRunning && !rev && !cin && !auxCdOpen
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        boolean showBar = active && !routeHudHidden;
        boolean showBtn = active && routeHudHidden;
        if (routeHud != null) {
            if (rev || cin || !shown) {
                Ui.cancelAnim(routeHud);
                routeHud.setAlpha(1f);
                routeHud.setVisibility(showBar ? View.VISIBLE : View.GONE);
            } else if (showBar) {
                Ui.popIn(routeHud, Ui.DUR_MEDIUM);
            } else {
                Ui.popOut(routeHud, Ui.DUR_FAST);
            }
        }
        if (routeHudShowBtn != null) {
            if (rev || cin || !shown) {
                Ui.cancelAnim(routeHudShowBtn);
                routeHudShowBtn.setAlpha(1f);
                routeHudShowBtn.setVisibility(showBtn ? View.VISIBLE : View.GONE);
            } else if (showBtn) {
                Ui.popIn(routeHudShowBtn, Ui.DUR_MEDIUM);
            } else {
                Ui.popOut(routeHudShowBtn, Ui.DUR_FAST);
            }
        }
        updateThermalPillVisibility(false);
        updateAgentPillVisibility(false);
        updateRoadRiskPillVisibility(false);
        VolumeOverlay.follow();
    }

    private void toggleCorpusPause() {
        if (!routeTestRunning || routeReplay == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!routePaused) {
            float dt = Math.max(0f, (now - routeLastTickMs) / 1000f);
            routeSimSeconds += dt * routeMultiplier;
            routeLastTickMs = now;
            routePaused = true;
            if (simStep != null) ui.removeCallbacks(simStep);
            carStage.onEvent("speed", "0");
            if (speedHud != null) speedHud.setSpeed(0);
            if (!Double.isNaN(lastTruthXm)) {
                carStage.setDebugTruth(lastTruthXm, lastTruthYm, lastTruthBearing, 0f, now);
            }
            routeHud.setPaused(true);
        } else {
            routePaused = false;
            routeLastTickMs = now;
            routeHud.setPaused(false);
            if (simStep != null) {
                ui.removeCallbacks(simStep);
                ui.post(simStep);
            }
        }
    }

    private void cycleCorpusSpeed() {
        if (!routeTestRunning || routeReplay == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!routePaused) {
            float dt = Math.max(0f, (now - routeLastTickMs) / 1000f);
            routeSimSeconds += dt * routeMultiplier;
            routeLastTickMs = now;
        }
        int nextIdx = (RouteTestUi.speedIndex(routeMultiplier) + 1) % RouteTestUi.SPEEDS.length;
        routeMultiplier = RouteTestUi.SPEEDS[nextIdx];
        routeHud.setSpeed(routeMultiplier);
        if (settings != null) settings.setRouteSpeed(routeMultiplier);
    }

    private RouteSim.Maneuver nextTurnJumpTarget(float d) {
        if (routeReplay == null) return null;
        for (RouteSim.Maneuver m : routeReplay.sim.maneuvers) {
            if (m.atM > d + 130f) return m;
        }
        return null;
    }

    private boolean hasNextTurnAfter(float d) {
        return nextTurnJumpTarget(d) != null;
    }

    private static float timeForDistance(RouteSim sim, float targetD) {
        float lo = 0f, hi = sim.duration();
        if (targetD <= 0f) return 0f;
        if (targetD >= sim.lengthM) return hi;
        for (int i = 0; i < 24; i++) {
            float mid = (lo + hi) * 0.5f;
            if (sim.distanceAt(mid) < targetD) lo = mid;
            else hi = mid;
        }
        return (lo + hi) * 0.5f;
    }

    private void jumpCorpusNextTurn() {
        if (!routeTestRunning || routeReplay == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!routePaused) {
            float dt = Math.max(0f, (now - routeLastTickMs) / 1000f);
            routeSimSeconds += dt * routeMultiplier;
            routeLastTickMs = now;
        }
        float d = routeReplay.sim.distanceAt(routeSimSeconds);
        RouteSim.Maneuver target = nextTurnJumpTarget(d);
        if (target == null) return;
        float jumpD = Math.max(d, target.atM - 120f);
        routeSimSeconds = timeForDistance(routeReplay.sim, jumpD);
        routeLastTickMs = now;
        if (routePaused) {
            stepCorpusFrame(now, true);
        } else if (simStep != null) {
            ui.removeCallbacks(simStep);
            ui.post(simStep);
        }
    }

    private void finishCorpusTest(boolean completed) {
        if (!routeTestRunning) return;
        routeTestRunning = false;
        routePaused = false;
        routeHudHidden = false;
        long[] stats = carStage.routeStats();
        startSim("off");
        debugGps = false;
        lastValidLimit = SpeedLimitLookup.Result.UNKNOWN;
        if (speedHud != null) speedHud.setLimit(0);
        syncSpeedStaleTimer();
        debugNav = null;
        carStage.onEvent("speed", "0");
        if (speedHud != null) speedHud.setSpeed(0);
        carStage.setDebugMap(false);
        carStage.endRouteStats();
        carStage.routeTestOffline(false);
        updateNav();
        if (routeHud != null) routeHud.setVisibility(View.GONE);
        if (routeHudShowBtn != null) routeHudShowBtn.setVisibility(View.GONE);
        updateQuickBarVisibility(false);
        final String replayAsset = routeAsset;
        final float replaySpeed = routeMultiplier;
        routeReplay = null;
        if (routeDialog != null) routeDialog.dismiss();
        routeDialog = RouteTestUi.showSummary(this, theme, routeTestName, completed,
                completed ? 1f : routeProgress, stats[0], stats[1], stats[2], routeMissing,
                new RouteTestUi.SummaryListener() {
                    @Override public void onReplay() {
                        if (replayAsset != null) startCorpusTest(replayAsset, replaySpeed);
                    }
                    @Override public void onChooseRoute() {
                        RouteTestUi.loadRoutesAsync(HomeActivity.this, routes -> {
                            if (destroyed) return;
                            if (routeDialog != null) routeDialog.dismiss();
                            routeDialog = RouteTestUi.showPicker(HomeActivity.this, theme, routes,
                                    replayAsset, true, new RouteTestUi.PickerListener() {
                                        @Override public void onSelect(RouteTestUi.RouteEntry entry) {
                                            if (settings != null) settings.setSelectedRoute(entry.asset);
                                        }
                                        @Override public void onStart(RouteTestUi.RouteEntry entry) {
                                            startCorpusTest(entry.asset, replaySpeed);
                                        }
                                    });
                        });
                    }
                });
    }

    // Debug drive: --es sim "lat,lon,bearing,kmh" moves a fake GPS along that bearing once a second, and counts a
    // debug nav distance (--es nav "meters=...") down with it; --es sim off stops it.
    private int simNavMeters = -1;
    private Runnable simStep;
    private double simLat, simLon;
    private float simBearing, simKmh;

    private void startSim(String spec) {
        if (simStep != null) ui.removeCallbacks(simStep);
        simStep = null;
        if (carStage != null) carStage.setDebugTruth(Double.NaN, 0.0, 0f, 0f, 0L);
        if (spec.equals("off")) {
            syncSpeedStaleTimer();
            return;
        }
        if (spec.startsWith("route:")) {
            startRouteSim(spec.substring(6));
            return;
        }
        String[] p = spec.split(",");
        try {
            simLat = Double.parseDouble(p[0]);
            simLon = Double.parseDouble(p[1]);
            simBearing = Float.parseFloat(p[2]);
            simKmh = Float.parseFloat(p[3]);
        } catch (RuntimeException e) {
            return;
        }
        debugGps = true;
        if (carStage != null) carStage.setContinuousSpeedMps(-1f);
        syncSpeedStaleTimer();
        final long startNav = simNavMeters;
        simStep = new Runnable() {
            @Override public void run() {
                if (destroyed || carStage == null) return;
                double metres = simKmh / 3.6;
                double rad = Math.toRadians(simBearing);
                simLat += metres * Math.cos(rad) / 111_320.0;
                simLon += metres * Math.sin(rad) / (111_320.0 * Math.cos(Math.toRadians(simLat)));
                carStage.setLocation(simLat, simLon, 3f, simBearing, true, simKmh / 3.6f, android.os.SystemClock.elapsedRealtime());
                int simRoundedKmh = Math.round(simKmh);
                carStage.onEvent("speed", String.valueOf(simRoundedKmh));
                if (speedHud != null) speedHud.setSpeed(simRoundedKmh);
                if (debugNav != null && simNavMeters >= 0) {
                    simNavMeters = Math.max(-30, simNavMeters - (int) Math.round(metres));
                    debugNav = new NavFeed.NavInfo(true, debugNav.road, simNavMeters + " m", simNavMeters, debugNav.turnSide,
                            debugNav.turnEvent, debugNav.turnNumber, 0, null);
                    updateNav();
                }
                ui.postDelayed(this, 1000);
            }
        };
        ui.post(simStep);
    }

    /**
     * A drive along the real roads: --es sim "route:lat,lon,bearing,kmh[,turns[,seed]]" where turns is e.g. "RSLS"
     * (L, R or S at each junction with a choice; a digit sets the exit of the next roundabout). The car gets a GPS fix
     * and the navigation's next turn once a second, as RouteSim makes them, and the log (tag 206Home3D, "track:")
     * says how far off the road and the truth the car was drawn.
     */
    private void startRouteSim(String spec) {
        String[] p = spec.split(",");
        final double lat, lon;
        final float bearing, kmh;
        final String turns;
        final long seed;
        try {
            lat = Double.parseDouble(p[0]);
            lon = Double.parseDouble(p[1]);
            bearing = Float.parseFloat(p[2]);
            kmh = Float.parseFloat(p[3]);
            turns = p.length > 4 ? p[4] : "";
            seed = p.length > 5 ? Long.parseLong(p[5]) : 1L;
        } catch (RuntimeException e) {
            android.util.Log.w("206Home", "bad route sim " + spec);
            return;
        }
        debugGps = true;
        if (carStage != null) carStage.setContinuousSpeedMps(-1f);
        syncSpeedStaleTimer();
        debugNav = null;
        final double startXm = MvtDecoder.lonToXm(lon), startYm = MvtDecoder.latToYm(lat);
        final double cosLat = Math.cos(Math.toRadians(lat));
        carStage.setLocation(lat, lon, 4f, bearing, true, kmh / 3.6f, android.os.SystemClock.elapsedRealtime());
        carStage.setDebugMap(true);
        final long began = android.os.SystemClock.elapsedRealtime();
        simStep = new Runnable() {
            RouteSim sim;
            double originXm, originYm, oCos;
            long driveStart;

            @Override public void run() {
                if (destroyed || carStage == null) return;
                if (sim == null) {
                    MapTileStore.Snapshot snap = carStage.currentSnapshot();
                    if (snap != null && Math.hypot((startXm - snap.originXm) * snap.cosLat, (startYm - snap.originYm) * snap.cosLat) < 400.0) {
                        float sx = (float) ((startXm - snap.originXm) * snap.cosLat), sy = (float) ((startYm - snap.originYm) * snap.cosLat);
                        sim = RouteSim.planBest(snap.graph, sx, sy, bearing, turns, 2500f, seed);
                        if (sim != null) sim.planSpeeds(kmh / 3.6f, kmh / 3.6f);
                        originXm = snap.originXm;
                        originYm = snap.originYm;
                        oCos = snap.cosLat;
                        if (sim != null) {
                            driveStart = android.os.SystemClock.elapsedRealtime();
                            android.util.Log.i("206Home", "route sim: " + Math.round(sim.lengthM) + " m, " + sim.maneuvers.size()
                                    + " turns, " + Math.round(sim.duration()) + " s, along " + sim.summary);
                        }
                    }
                    if (sim == null) {
                        // the map is built when a fix arrives and the tiles around it are in: keep the fixes coming
                        carStage.setLocation(lat, lon, 4f, bearing, true, kmh / 3.6f, android.os.SystemClock.elapsedRealtime());
                        if (android.os.SystemClock.elapsedRealtime() - began > 40_000) {
                            android.util.Log.w("206Home", "route sim: no map or no road at the start");
                            return;
                        }
                        ui.postDelayed(this, 500);
                        return;
                    }
                }
                long now = android.os.SystemClock.elapsedRealtime();
                float elapsedSec = (now - driveStart) / 1000f;
                float d = sim.distanceAt(elapsedSec), speed = sim.speedAt(d);
                if (d >= sim.lengthM) {
                    android.util.Log.i("206Home", "route sim: finished");
                    carStage.setDebugTruth(Double.NaN, 0.0, 0f, 0f, 0L);
                    if (speedHud != null) speedHud.setSpeed(0);
                    debugNav = null;
                    updateNav();
                    return;
                }
                RouteSim.Fix f = sim.fixAt(d, speed);
                double fxm = originXm + f.x / oCos, fym = originYm + f.y / oCos;
                carStage.setDebugTruth(originXm + f.truthX / oCos, originYm + f.truthY / oCos, f.truthBearing, speed, now);
                carStage.setLocation(MvtDecoder.ymToLat(fym), MvtDecoder.xmToLon(fxm), f.accuracy, f.bearing, true, f.speed, now - 200);
                int routeKmh = Math.round(f.speed * 3.6f);
                carStage.onEvent("speed", String.valueOf(routeKmh));
                if (speedHud != null) speedHud.setSpeed(routeKmh);
                debugNav = buildSimNav(sim, d, elapsedSec, sim.summary);
                updateNav();
                ui.postDelayed(this, 1000);
            }
        };
        ui.post(simStep);
    }

    /**
     * Debug builds only, for looking at screens without a car: `am start -n .../.HomeActivity --es view radio`,
     * `--es event "lights=1;;reverse=1"`, `--es call active:Alex:5550100:75:m`, `--es volume 14:23:40:0`.
     */
    private void handleDebug(Intent intent, long delay) {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0 || intent == null) return;
        final String view = intent.getStringExtra("view"), event = intent.getStringExtra("event"),
                callSpec = intent.getStringExtra("call"), volume = intent.getStringExtra("volume"),
                nav = intent.getStringExtra("nav"), panX = intent.getStringExtra("panX"),
                gps = intent.getStringExtra("gps"), map = intent.getStringExtra("map"), sim = intent.getStringExtra("sim"),
                buildingsExtra = intent.getStringExtra("buildings"), limit = intent.getStringExtra("limit"),
                thermalExtra = intent.getStringExtra("thermal"), weatherExtra = intent.getStringExtra("weather"),
                riskExtra = intent.getStringExtra("risk"), priorityExtra = intent.getStringExtra("priority");
        if (view == null && event == null && callSpec == null && volume == null && nav == null
                && panX == null && gps == null && map == null && sim == null && buildingsExtra == null
                && limit == null && thermalExtra == null && weatherExtra == null
                && riskExtra == null && priorityExtra == null) return;
        ui.postDelayed(() -> {
            if (destroyed) return;
            if (event != null) {
                for (String pair : event.split(";;")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) onCarEvent(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
            if (view != null) {
                if (view.equals("cinema")) {
                    go(Screen.VIDEO, false);
                    ensureCinema();
                    cinemaOn = true;
                    applyLayout();
                } else if (view.equals("aux")) {
                    openAuxCd(false);
                } else if (view.equals("cd")) {
                    openAuxCd(true);
                } else if (view.equals("search")) {
                    openSearch();
                } else {
                    go(Screen.valueOf(view.toUpperCase()), false);
                }
            }
            if (panX != null && carStage != null) {
                try { carStage.setDebugPanX(Float.parseFloat(panX)); } catch (NumberFormatException ignored) {}
            }
            if (gps != null && carStage != null) {
                if (gps.equals("off")) {
                    debugGps = false;
                    syncSpeedStaleTimer();
                } else {
                    String[] p = gps.split(",");
                    if (p.length >= 3) {
                        try {
                            double lat = Double.parseDouble(p[0]);
                            double lon = Double.parseDouble(p[1]);
                            float bearing = Float.parseFloat(p[2]);
                            debugGps = true;
                            if (carStage != null) carStage.setContinuousSpeedMps(-1f);
                            syncSpeedStaleTimer();
                            float kmh = p.length >= 4 ? Float.parseFloat(p[3]) : 0f;
                            carStage.setLocation(lat, lon, 3f, bearing, true, kmh / 3.6f, android.os.SystemClock.elapsedRealtime());
                            if (p.length >= 4) {
                                carStage.onEvent("speed", p[3]);
                                if (speedHud != null) speedHud.setSpeed(Math.round(kmh));
                            }
                            RoadRiskProvider rp = roadRiskProvider;
                            if (rp != null && rp.isAvailable() && DriveOptions.raw(DriveOptions.ROAD_RISK)) {
                                rp.onGpsFix(lat, lon, kmh / 3.6f, bearing, 3f, System.currentTimeMillis());
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (limit != null) {
                if ("off".equalsIgnoreCase(limit)) {
                    speedLimitLookup.setLimitKph(0);
                } else {
                    try {
                        speedLimitLookup.setLimitKph(Integer.parseInt(limit));
                    } catch (NumberFormatException ignored) {}
                }
                updateSpeedLimit(null, android.os.SystemClock.elapsedRealtime());
            }
            if (map != null && carStage != null) {
                carStage.setDebugMap("1".equals(map) || "true".equalsIgnoreCase(map));
            }
            if (buildingsExtra != null && carStage != null) carStage.setDebugBuildings("1".equals(buildingsExtra));
            if (thermalExtra != null && thermalMonitor != null) {
                if ("off".equalsIgnoreCase(thermalExtra)) {
                    thermalMonitor.setDebugTempC(Float.NaN);
                } else {
                    try {
                        thermalMonitor.setDebugTempC(Float.parseFloat(thermalExtra));
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (weatherExtra != null) {
                WeatherState parsed = WeatherState.parseDebug(weatherExtra);
                if (parsed != null) {
                    debugWeather = parsed.active ? parsed : null;
                    applyEffectiveWeather();
                }
            }
            if (riskExtra != null) {
                RoadRiskState parsed = RoadRiskState.parseDebug(riskExtra);
                if (parsed != null) {
                    debugRoadRisk = parsed.active ? parsed : null;
                    applyEffectiveRoadRisk();
                }
            }
            if (priorityExtra != null) {
                String cleanPrio = priorityExtra.trim().toLowerCase(java.util.Locale.US);
                if ("on".equals(cleanPrio) || "priority".equals(cleanPrio)) {
                    priorityRoadTracker.setDebugOverride(PriorityRoadTracker.State.PRIORITY);
                } else if ("ended".equals(cleanPrio) || "end".equals(cleanPrio)) {
                    priorityRoadTracker.setDebugOverride(PriorityRoadTracker.State.ENDED);
                } else if ("off".equals(cleanPrio) || "none".equals(cleanPrio)) {
                    priorityRoadTracker.setDebugOverride(null);
                }
                if (speedHud != null) speedHud.setPriorityRoad(priorityRoadTracker.effectiveState());
            }
            if (sim != null) startSim(sim);
            if (callSpec != null) CallOverlay.debug(callSpec);
            if (volume != null) {
                String[] p = volume.split(":");
                VolumeOverlay.debug(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]), p[3].equals("1"));
            }
            if (nav != null) {
                if (nav.equals("off")) {
                    debugNav = null;
                } else {
                    String road = "", dist = "";
                    int side = NavFeed.SIDE_RIGHT, ev = NavFeed.TURN_TURN, meters = -1, turnNum = 0;
                    for (String pair : nav.split(";;")) {
                        int eq = pair.indexOf('=');
                        if (eq <= 0) continue;
                        String k = pair.substring(0, eq), v = pair.substring(eq + 1);
                        if (k.equals("dist")) dist = v;
                        else if (k.equals("meters")) { try { meters = Integer.parseInt(v); } catch (NumberFormatException ignored) {} }
                        else if (k.equals("exit")) { try { turnNum = Integer.parseInt(v); } catch (NumberFormatException ignored) {} }
                        else if (k.equals("road")) road = v;
                        else if (k.equals("turn")) {
                            if (v.equals("left")) { side = NavFeed.SIDE_LEFT; ev = NavFeed.TURN_TURN; }
                            else if (v.equals("right")) { side = NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_TURN; }
                            else if (v.equals("slight_left")) { side = NavFeed.SIDE_LEFT; ev = NavFeed.TURN_SLIGHT_TURN; }
                            else if (v.equals("slight_right")) { side = NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_SLIGHT_TURN; }
                            else if (v.equals("sharp_left")) { side = NavFeed.SIDE_LEFT; ev = NavFeed.TURN_SHARP_TURN; }
                            else if (v.equals("sharp_right")) { side = NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_SHARP_TURN; }
                            else if (v.equals("uturn")) { side = NavFeed.SIDE_LEFT; ev = NavFeed.TURN_U_TURN; }
                            else if (v.equals("straight")) { side = 0; ev = NavFeed.TURN_STRAIGHT; }
                            else if (v.equals("roundabout")) { side = NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT; }
                            else if (v.equals("destination")) { side = 0; ev = NavFeed.TURN_DESTINATION; }
                            else if (v.equals("roundabout_left")) { side = NavFeed.SIDE_LEFT; ev = NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT; }
                            else if (v.startsWith("fork_")) { side = v.endsWith("left") ? NavFeed.SIDE_LEFT : NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_FORK; }
                            else if (v.startsWith("offramp_")) { side = v.endsWith("left") ? NavFeed.SIDE_LEFT : NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_OFF_RAMP; }
                            else if (v.startsWith("onramp_")) { side = v.endsWith("left") ? NavFeed.SIDE_LEFT : NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_ON_RAMP; }
                            else if (v.startsWith("merge_")) { side = v.endsWith("left") ? NavFeed.SIDE_LEFT : NavFeed.SIDE_RIGHT; ev = NavFeed.TURN_MERGE; }
                        }
                    }
                    if (meters < 0 && dist.endsWith(" m")) {
                        try { meters = Integer.parseInt(dist.substring(0, dist.length() - 2).trim()); } catch (NumberFormatException ignored) {}
                    }
                    debugNav = new NavFeed.NavInfo(true, road, dist, meters, side, ev, turnNum, 0, null);
                    simNavMeters = meters;
                }
                updateNav();
            }
        }, delay);
    }

    /** Top-left car stage bar: Android Auto Voice Assistant button + up to 4 open-app shortcuts. */
    private static final class StageQuickBar extends FrameLayout implements Theme.Themed {
        static final int BTN_SIZE = 56, GAP = 10, PAD = 8, MAX_APPS = 4;
        static final int STRIDE = BTN_SIZE + GAP;
        static final int MIC_SIZE = BTN_SIZE + 2 * PAD;
        static final int MAX_W = BTN_SIZE + MAX_APPS * STRIDE + 2 * PAD;
        static final int H = BTN_SIZE + 2 * PAD;

        interface Listener {
            void onVoiceTap();
            void onShortcutTap(Shortcut shortcut);
            void onShortcutRemove(Shortcut shortcut);
        }

        static final class Shortcut {
            final int aaKeyCode;
            final int iconRes;
            final String pkg, activity, label;
            final Bitmap appBitmap;
            final boolean mediaSource;

            private Shortcut(int aaKeyCode, int iconRes, String pkg, String activity, String label,
                             Bitmap appBitmap, boolean mediaSource) {
                this.aaKeyCode = aaKeyCode;
                this.iconRes = iconRes;
                this.pkg = pkg;
                this.activity = activity;
                this.label = label;
                this.appBitmap = appBitmap;
                this.mediaSource = mediaSource;
            }

            static Shortcut aa(int aaKeyCode, int iconRes, String label) {
                return new Shortcut(aaKeyCode, iconRes, "", "", label, null, false);
            }

            static Shortcut app(String pkg, String activity, String label, Bitmap appBitmap, boolean mediaSource) {
                return new Shortcut(0, 0, pkg, activity, label, appBitmap, mediaSource);
            }

            boolean sameAs(Shortcut o) {
                return o != null
                        && aaKeyCode == o.aaKeyCode
                        && iconRes == o.iconRes
                        && mediaSource == o.mediaSource
                        && pkg.equals(o.pkg)
                        && activity.equals(o.activity)
                        && appBitmap == o.appBitmap;
            }
        }

        private static class QuickBtn extends View implements Theme.Themed {
            protected final CardDrawable card;
            protected final float radius;
            protected final int pad;
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            protected final RectF bounds = new RectF();
            private final RectF bmpRect;
            private int fillPressed, tintColor;
            private Drawable vectorIcon;
            private Bitmap bitmapIcon;
            private boolean useThemeTint;

            QuickBtn(Context c, float radius, int pad) {
                super(c);
                this.radius = radius;
                this.pad = pad;
                this.card = new CardDrawable(radius);
                this.bmpRect = new RectF(pad + 8f, pad + 8f, pad + BTN_SIZE - 8f, pad + BTN_SIZE - 8f);
                Ui.press(this);
                setClickable(true);
                setFocusable(false);
                applyTheme(Theme.DAY);
            }

            void setVector(int resId, boolean useThemeTint) {
                this.bitmapIcon = null;
                this.useThemeTint = useThemeTint;
                Drawable d = resId != 0 ? getContext().getDrawable(resId) : null;
                this.vectorIcon = d != null ? d.mutate() : null;
                if (this.vectorIcon != null) {
                    int iconPad = (BTN_SIZE - 24) / 2;
                    this.vectorIcon.setBounds(pad + iconPad, pad + iconPad,
                            pad + BTN_SIZE - iconPad, pad + BTN_SIZE - iconPad);
                    if (useThemeTint) this.vectorIcon.setTint(tintColor);
                }
                invalidate();
            }

            void setBitmap(Bitmap bmp) {
                this.vectorIcon = null;
                this.useThemeTint = false;
                this.bitmapIcon = bmp;
                invalidate();
            }

            void setTintColor(int color) {
                if (tintColor == color) return;
                tintColor = color;
                if (vectorIcon != null && useThemeTint) vectorIcon.setTint(color);
                invalidate();
            }

            @Override public void applyTheme(Theme t) {
                card.theme(t);
                fillPressed = t.fill;
                invalidate();
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                int right = Math.max(pad, w - pad);
                int bottom = Math.max(pad, h - pad);
                card.setBounds(pad, pad, right, bottom);
                bounds.set(pad, pad, right, bottom);
            }

            @Override public void setPressed(boolean pressed) {
                boolean was = isPressed();
                super.setPressed(pressed);
                if (was != pressed) invalidate();
            }

            protected float contentScale() {
                return 1f;
            }

            protected void drawUnderlay(Canvas c) {}

            protected void drawInnerOverlay(Canvas c) {}

            @Override protected void onDraw(Canvas c) {
                drawUnderlay(c);
                float s = contentScale();
                boolean scaled = Math.abs(s - 1f) > 0.001f;
                if (scaled) {
                    c.save();
                    c.scale(s, s, pad + BTN_SIZE * 0.5f, pad + BTN_SIZE * 0.5f);
                }
                card.draw(c);
                drawInnerOverlay(c);
                if (isPressed() && (fillPressed >>> 24) != 0) {
                    paint.setColor(fillPressed);
                    c.drawRoundRect(bounds, radius, radius, paint);
                }
                if (bitmapIcon != null && !bitmapIcon.isRecycled()) {
                    c.drawBitmap(bitmapIcon, null, bmpRect, bmpPaint);
                } else if (vectorIcon != null) {
                    vectorIcon.draw(c);
                }
                if (scaled) c.restore();
            }
        }

        /** Voice button with concentric sonar ripples and breathing glow on activation. */
        private static final class VoiceBtn extends QuickBtn {
            private static final int RIPPLE_CYCLES = 4; // repeatCount = 3 -> 4 total cycles (~4.4 s)
            private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final ValueAnimator pulseAnim = ValueAnimator.ofFloat(0f, 1f);
            private final ValueAnimator tapPunch = ValueAnimator.ofFloat(0f, 1f);
            private int accentColor;
            private boolean listening, punchActive;
            private float pulseT, punchT = 1f;
            private int pulseCycle;

            VoiceBtn(Context c) {
                super(c, BTN_SIZE * 0.5f, PAD);
                ripplePaint.setStyle(Paint.Style.STROKE);
                ripplePaint.setStrokeWidth(2.2f);
                glowPaint.setStyle(Paint.Style.FILL);
                setPivotX(MIC_SIZE * 0.5f);
                setPivotY(MIC_SIZE * 0.5f);

                pulseAnim.setDuration(1100L);
                pulseAnim.setRepeatCount(RIPPLE_CYCLES - 1);
                pulseAnim.setRepeatMode(ValueAnimator.RESTART);
                pulseAnim.setInterpolator(new LinearInterpolator());
                pulseAnim.addUpdateListener(a -> {
                    pulseT = (float) a.getAnimatedValue();
                    invalidate();
                });
                pulseAnim.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationRepeat(Animator animation) {
                        pulseCycle++;
                    }
                    @Override public void onAnimationEnd(Animator animation) {
                        listening = false;
                        pulseT = 0f;
                        pulseCycle = 0;
                        invalidate();
                    }
                });

                tapPunch.setDuration(220L);
                tapPunch.setInterpolator(new LinearInterpolator());
                tapPunch.addUpdateListener(a -> {
                    punchT = (float) a.getAnimatedValue();
                    invalidate();
                });
                tapPunch.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator animation) {
                        punchActive = false;
                        punchT = 1f;
                        invalidate();
                    }
                });
                applyTheme(Theme.DAY);
            }

            @Override public void applyTheme(Theme t) {
                accentColor = t.accent;
                super.applyTheme(t);
            }

            void triggerListening() {
                stopListeningPulse();
                listening = true;
                pulseCycle = 0;
                pulseT = 0f;
                punchActive = true;
                punchT = 0f;
                tapPunch.start();
                pulseAnim.start();
                invalidate();
            }

            void stopListeningPulse() {
                if (!listening && !punchActive) return;
                listening = false;
                punchActive = false;
                pulseT = 0f;
                pulseCycle = 0;
                punchT = 1f;
                tapPunch.cancel();
                pulseAnim.cancel();
                invalidate();
            }

            @Override protected float contentScale() {
                if (!punchActive || punchT >= 1f) return 1f;
                if (punchT < 0.42f) {
                    float u = Ui.OUT.getInterpolation(punchT / 0.42f);
                    return 0.90f + (1.08f - 0.90f) * u;
                }
                float u = Ui.OUT.getInterpolation((punchT - 0.42f) / 0.58f);
                return 1.08f + (1.0f - 1.08f) * u;
            }

            @Override protected void drawUnderlay(Canvas c) {
                if (!listening) return;
                float cx = MIC_SIZE * 0.5f, cy = MIC_SIZE * 0.5f;
                float tailFade = pulseCycle >= RIPPLE_CYCLES - 1 && pulseT > 0.70f
                        ? Ui.clamp(1f - (pulseT - 0.70f) / 0.30f, 0f, 1f) : 1f;
                drawRing(c, cx, cy, pulseT, tailFade);
                if (pulseCycle > 0 || pulseT >= 0.5f) {
                    float p2 = pulseT >= 0.5f ? pulseT - 0.5f : pulseT + 0.5f;
                    drawRing(c, cx, cy, p2, tailFade);
                }
            }

            private void drawRing(Canvas c, float cx, float cy, float p, float tailFade) {
                float fadeIn = Ui.clamp(p / 0.12f, 0f, 1f);
                float a = (1f - p) * (1f - p) * 0.58f * fadeIn * tailFade;
                if (a <= 0.005f) return;
                float r = BTN_SIZE * 0.5f + 7.5f * p;
                ripplePaint.setColor(Theme.alpha(accentColor, a));
                c.drawCircle(cx, cy, r, ripplePaint);
            }

            @Override protected void drawInnerOverlay(Canvas c) {
                if (!listening) return;
                float tailFade = pulseCycle >= RIPPLE_CYCLES - 1 && pulseT > 0.70f
                        ? Ui.clamp(1f - (pulseT - 0.70f) / 0.30f, 0f, 1f) : 1f;
                float breath = 0.5f * (1f - (float) Math.cos(pulseT * Math.PI * 2.0));
                float glowA = (0.14f + 0.18f * breath) * tailFade;
                glowPaint.setColor(Theme.alpha(accentColor, glowA));
                c.drawRoundRect(bounds, radius, radius, glowPaint);
            }

            @Override protected void onDetachedFromWindow() {
                stopListeningPulse();
                super.onDetachedFromWindow();
            }
        }

        private static final class BurstParticle {
            float x0, y0, vx, vy, size, rot0, rotVel;
            int color;
            boolean square;
        }

        private final VoiceBtn micBtn;
        private final QuickBtn[] slotBtns = new QuickBtn[MAX_APPS];
        private final Shortcut[] bound = new Shortcut[MAX_APPS];
        private final Map<String, Bitmap> fallbackIcons = new HashMap<>();
        private final java.util.Set<String> fallbackLoading = new java.util.HashSet<>();
        private final java.util.concurrent.ExecutorService iconExec;
        private final List<BurstParticle> burstParticles = new ArrayList<>();
        private final Paint burstPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF burstRect = new RectF();
        private final ValueAnimator burstAnim = ValueAnimator.ofFloat(0f, 1f);
        private float burstT;
        private Theme theme = Theme.DAY;
        private boolean aaConnected, stateInitialized;

        StageQuickBar(Context c, java.util.concurrent.ExecutorService iconExec, Listener listener) {
            super(c);
            this.iconExec = iconExec;
            setClipChildren(false);
            setClipToPadding(false);
            setClickable(false);
            setFocusable(false);

            burstAnim.setDuration(380L);
            burstAnim.setInterpolator(new LinearInterpolator());
            burstAnim.addUpdateListener(a -> {
                burstT = (float) a.getAnimatedValue();
                invalidate();
            });
            burstAnim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    burstParticles.clear();
                    burstT = 0f;
                    invalidate();
                }
            });

            micBtn = Ui.place(this, new VoiceBtn(c), 0, 0, MIC_SIZE, MIC_SIZE);
            micBtn.setVector(R.drawable.ic_mic, true);
            micBtn.setContentDescription("Android Auto voice assistant");
            micBtn.setOnClickListener(v -> listener.onVoiceTap());
            micBtn.setVisibility(GONE);

            for (int i = 0; i < MAX_APPS; i++) {
                final int idx = i;
                QuickBtn b = Ui.place(this, new QuickBtn(c, 16f, 0), PAD + i * STRIDE, PAD, BTN_SIZE, BTN_SIZE);
                b.setVisibility(GONE);
                b.setOnClickListener(v -> {
                    Shortcut s = bound[idx];
                    if (s != null) listener.onShortcutTap(s);
                });
                b.setOnLongClickListener(v -> {
                    Shortcut s = bound[idx];
                    if (s == null || s.aaKeyCode != 0) return false;
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                    spawnBurst(v, s);
                    listener.onShortcutRemove(s);
                    return true;
                });
                slotBtns[i] = b;
            }
            applyTheme(Theme.DAY);
        }

        private void spawnBurst(View btn, Shortcut s) {
            burstAnim.cancel();
            burstParticles.clear();
            float cx = btn.getLeft() + btn.getTranslationX() + btn.getWidth() * 0.5f;
            float cy = btn.getTop() + btn.getTranslationY() + btn.getHeight() * 0.5f;

            int[] palette = samplePalette(s);
            int count = 18;
            for (int i = 0; i < count; i++) {
                double baseAngle = (Math.PI * 2.0 * i) / count;
                double angle = baseAngle + (Math.random() - 0.5) * 0.38;
                float speed = 95f + (float) Math.random() * 145f;
                BurstParticle p = new BurstParticle();
                p.x0 = cx + (float) Math.cos(angle) * 6f;
                p.y0 = cy + (float) Math.sin(angle) * 6f;
                p.vx = (float) Math.cos(angle) * speed;
                p.vy = (float) Math.sin(angle) * speed - 24f;
                p.size = 4.2f + (float) Math.random() * 4.5f;
                p.rot0 = (float) (Math.random() * 360.0);
                p.rotVel = (float) ((Math.random() - 0.5) * 540.0);
                p.color = palette[i % palette.length];
                p.square = (i % 3) != 0;
                burstParticles.add(p);
            }
            burstT = 0f;
            burstAnim.start();
            invalidate();
        }

        private int[] samplePalette(Shortcut s) {
            Bitmap bmp = s.appBitmap != null ? s.appBitmap : fallbackIconFor(s.pkg);
            if (bmp != null && !bmp.isRecycled()) {
                int w = bmp.getWidth(), h = bmp.getHeight();
                int[] picked = new int[6];
                int n = 0;
                for (int gy = 1; gy <= 3 && n < picked.length; gy++) {
                    for (int gx = 1; gx <= 3 && n < picked.length; gx++) {
                        int c = bmp.getPixel((w * gx) / 4, (h * gy) / 4);
                        if ((c >>> 24) > 140) {
                            picked[n++] = c | 0xFF000000;
                        }
                    }
                }
                if (n > 0) {
                    int[] out = new int[n + 1];
                    System.arraycopy(picked, 0, out, 0, n);
                    out[n] = theme.accent;
                    return out;
                }
            }
            return new int[] {theme.accent, theme.ink, theme.amber};
        }

        @Override protected void dispatchDraw(Canvas c) {
            super.dispatchDraw(c);
            if (burstParticles.isEmpty()) return;
            float t = burstT;
            float sec = t * 0.38f;
            float ease = Ui.OUT.getInterpolation(t);
            float alpha = 1f - t * t;
            float scale = 1f - 0.68f * ease;
            if (alpha <= 0.01f) return;
            for (int i = 0; i < burstParticles.size(); i++) {
                BurstParticle p = burstParticles.get(i);
                float drag = 1f - 0.35f * t;
                float px = p.x0 + p.vx * sec * drag;
                float py = p.y0 + p.vy * sec * drag + 160f * sec * sec;
                float r = Math.max(1f, p.size * scale);
                burstPaint.setColor(Theme.alpha(p.color, alpha));
                if (p.square) {
                    c.save();
                    c.translate(px, py);
                    c.rotate(p.rot0 + p.rotVel * sec);
                    burstRect.set(-r, -r * 0.72f, r, r * 0.72f);
                    c.drawRoundRect(burstRect, r * 0.35f, r * 0.35f, burstPaint);
                    c.restore();
                } else {
                    c.drawCircle(px, py, r, burstPaint);
                }
            }
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            micBtn.setTintColor(aaConnected ? t.accent : t.ink2);
            for (int i = 0; i < MAX_APPS; i++) {
                Shortcut s = bound[i];
                slotBtns[i].setTintColor(s != null && s.aaKeyCode == 0 ? t.ink2 : t.ink);
            }
        }

        boolean hasContent() {
            if (aaConnected) return true;
            for (int i = 0; i < MAX_APPS; i++) {
                if (bound[i] != null) return true;
            }
            return false;
        }

        void triggerListening() {
            micBtn.triggerListening();
        }

        void setLiveMic(boolean active, float level) {
            if (active) {
                if (!micBtn.listening) micBtn.triggerListening();
                float s = 1f + Math.max(0f, Math.min(1f, level)) * 0.16f;
                micBtn.setScaleX(s);
                micBtn.setScaleY(s);
            } else {
                micBtn.stopListeningPulse();
                micBtn.setScaleX(1f);
                micBtn.setScaleY(1f);
            }
        }

        void stopListeningPulse() {
            micBtn.stopListeningPulse();
        }

        void setState(boolean aaConnected, List<Shortcut> shortcuts) {
            boolean first = !stateInitialized;
            stateInitialized = true;
            boolean animate = !first && isShown();
            boolean aaChanged = this.aaConnected != aaConnected;
            this.aaConnected = aaConnected;
            float targetShift = aaConnected ? STRIDE : 0f;

            int n = shortcuts != null ? Math.min(shortcuts.size(), MAX_APPS) : 0;
            for (int i = 0; i < MAX_APPS; i++) {
                Shortcut next = i < n ? shortcuts.get(i) : null;
                QuickBtn btn = slotBtns[i];
                if (next == null) {
                    final int slotIdx = i;
                    bound[i] = null;
                    if (btn.getVisibility() == VISIBLE) {
                        btn.animate().cancel();
                        if (animate) {
                            btn.animate().alpha(0f).scaleX(0.45f).scaleY(0.45f).setDuration(110)
                                    .setInterpolator(Ui.IN).withLayer()
                                    .withEndAction(() -> {
                                        if (bound[slotIdx] == null) {
                                            btn.setVisibility(GONE);
                                            btn.setAlpha(1f);
                                            btn.setScaleX(1f);
                                            btn.setScaleY(1f);
                                        }
                                    }).start();
                        } else {
                            btn.setAlpha(1f);
                            btn.setScaleX(1f);
                            btn.setScaleY(1f);
                            btn.setVisibility(GONE);
                        }
                    }
                    continue;
                }
                if (!next.sameAs(bound[i])) {
                    bound[i] = next;
                    if (next.aaKeyCode != 0) {
                        btn.setVector(next.iconRes, true);
                        btn.setTintColor(theme.ink);
                    } else {
                        Bitmap bmp = next.appBitmap != null ? next.appBitmap : fallbackIconFor(next.pkg);
                        if (bmp != null) {
                            btn.setBitmap(bmp);
                        } else {
                            btn.setVector(R.drawable.ic_apps, true);
                            btn.setTintColor(theme.ink2);
                        }
                    }
                    btn.setContentDescription(next.label != null && !next.label.isEmpty() ? next.label : next.pkg);
                }
                boolean wasVisible = btn.getVisibility() == VISIBLE;
                if (!wasVisible) {
                    btn.animate().cancel();
                    btn.setTranslationX(targetShift);
                    btn.setVisibility(VISIBLE);
                    if (animate) {
                        btn.setAlpha(0f);
                        btn.animate().alpha(1f).setDuration(200).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
                    } else {
                        btn.setAlpha(1f);
                    }
                } else if (animate) {
                    if (Math.abs(btn.getTranslationX() - targetShift) > 0.5f) {
                        btn.animate().cancel();
                        btn.animate().translationX(targetShift).alpha(1f).setDuration(240)
                                .setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
                    }
                } else {
                    btn.animate().cancel();
                    btn.setAlpha(1f);
                    btn.setTranslationX(targetShift);
                }
            }

            if (first || aaChanged) {
                applyAaVisibility(aaConnected, animate);
            }
        }

        private void applyAaVisibility(boolean connected, boolean animate) {
            micBtn.animate().cancel();
            if (!animate) {
                if (!connected) micBtn.stopListeningPulse();
                micBtn.setTintColor(connected ? theme.accent : theme.ink2);
                micBtn.setAlpha(connected ? 1f : 0f);
                micBtn.setScaleX(connected ? 1f : 0.72f);
                micBtn.setScaleY(connected ? 1f : 0.72f);
                micBtn.setVisibility(connected ? VISIBLE : GONE);
                return;
            }
            if (connected) {
                if (micBtn.getVisibility() != VISIBLE) {
                    micBtn.setAlpha(0f);
                    micBtn.setScaleX(0.72f);
                    micBtn.setScaleY(0.72f);
                    micBtn.setVisibility(VISIBLE);
                }
                micBtn.setTintColor(theme.accent);
                micBtn.animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setStartDelay(40).setDuration(240).setInterpolator(Ui.POP).withLayer()
                        .withEndAction(null).start();
            } else {
                micBtn.stopListeningPulse();
                micBtn.setTintColor(theme.ink2);
                if (micBtn.getVisibility() == VISIBLE) {
                    micBtn.animate().alpha(0f).scaleX(0.72f).scaleY(0.72f)
                            .setStartDelay(0).setDuration(180).setInterpolator(Ui.IN).withLayer()
                            .withEndAction(() -> {
                                if (!aaConnected) micBtn.setVisibility(GONE);
                            }).start();
                }
            }
        }

        private Bitmap fallbackIconFor(String pkg) {
            if (pkg == null || pkg.isEmpty()) return null;
            Bitmap cached = fallbackIcons.get(pkg);
            if (cached != null) return cached;
            if (!fallbackLoading.add(pkg)) return null;
            final Context appCtx = getContext().getApplicationContext();
            iconExec.execute(() -> {
                Bitmap decoded = null;
                try {
                    Drawable d = appCtx.getPackageManager().getApplicationIcon(pkg);
                    int size = AppCatalog.ICON;
                    Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    Bitmap square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    d.setBounds(0, 0, size, size);
                    d.draw(new Canvas(square));
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                    p.setShader(new BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                    new Canvas(out).drawRoundRect(new RectF(0, 0, size, size), AppCatalog.CORNER, AppCatalog.CORNER, p);
                    square.recycle();
                    decoded = out;
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
                final Bitmap ready = decoded;
                post(() -> {
                    fallbackLoading.remove(pkg);
                    if (!isAttachedToWindow()) {
                        if (ready != null && !ready.isRecycled()) ready.recycle();
                        return;
                    }
                    if (ready != null) {
                        fallbackIcons.put(pkg, ready);
                        for (int i = 0; i < MAX_APPS; i++) {
                            Shortcut s = bound[i];
                            if (s != null && s.aaKeyCode == 0 && s.appBitmap == null && pkg.equals(s.pkg)) {
                                slotBtns[i].setBitmap(ready);
                            }
                        }
                    }
                });
            });
            return null;
        }

        @Override protected void onDetachedFromWindow() {
            burstAnim.cancel();
            burstParticles.clear();
            micBtn.stopListeningPulse();
            for (Bitmap bmp : fallbackIcons.values()) {
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            }
            fallbackIcons.clear();
            super.onDetachedFromWindow();
        }
    }

    /**
     * Smooth Apple-styled confirmation sheet for restarting the head unit from the left rail power button.
     * The card is 376x168 px (63,168 px^2 <= Ui.MAX_LAYER_AREA) so Ui.popIn/popOut animate with a GPU
     * hardware layer (withLayer()) aligned cleanly on the first pre-draw frame.
     */
    private static final class RestartConfirmOverlay extends FrameLayout implements Theme.Themed {
        private static final int CARD_W = 376, CARD_H = 168;

        private final View scrim;
        private final ConfirmCard card;
        private final Runnable onConfirm;
        private boolean open;
        private int hideGen;
        private Runnable pendingHide;

        RestartConfirmOverlay(Context c, Runnable onConfirm) {
            super(c);
            this.onConfirm = onConfirm;
            setVisibility(GONE);
            setClipChildren(false);

            scrim = new View(c);
            scrim.setClickable(true);
            scrim.setSoundEffectsEnabled(false);
            scrim.setVisibility(GONE);
            scrim.setOnClickListener(v -> dismiss(false));
            addView(scrim, new FrameLayout.LayoutParams(W, H));

            card = new ConfirmCard(c, () -> dismiss(false), () -> {
                dismiss(false);
                if (this.onConfirm != null) this.onConfirm.run();
            });
            card.setVisibility(GONE);
            Ui.place(this, card, (W - CARD_W) / 2, (H - CARD_H) / 2, CARD_W, CARD_H);
            applyTheme(Theme.DAY);
        }

        boolean isOpen() {
            return open;
        }

        void show() {
            if (open) return;
            open = true;
            hideGen++;
            cancelPendingHide();
            setVisibility(VISIBLE);
            Ui.fade(scrim, true, Ui.DUR_FAST);
            Ui.popIn(card, Ui.DUR_MEDIUM);
        }

        void dismiss(boolean immediate) {
            if (!open && getVisibility() != VISIBLE) return;
            open = false;
            cancelPendingHide();
            if (immediate || !isShown()) {
                Ui.hideNow(scrim);
                Ui.hideNow(card);
                setVisibility(GONE);
                return;
            }
            final int gen = ++hideGen;
            Ui.fade(scrim, false, Ui.DUR_FAST);
            Ui.popOut(card, Ui.DUR_FAST);
            pendingHide = () -> {
                pendingHide = null;
                if (gen == hideGen && !open) setVisibility(GONE);
            };
            postDelayed(pendingHide, Ui.DUR_FAST + 24L);
        }

        private void cancelPendingHide() {
            if (pendingHide != null) {
                removeCallbacks(pendingHide);
                pendingHide = null;
            }
        }

        @Override public void applyTheme(Theme t) {
            scrim.setBackgroundColor(t.scrim);
            card.applyTheme(t);
        }

        @Override protected void onDetachedFromWindow() {
            cancelPendingHide();
            Ui.cancelAnim(scrim);
            Ui.cancelAnim(card);
            open = false;
            super.onDetachedFromWindow();
        }

        private static final class ConfirmCard extends FrameLayout implements Theme.Themed {
            private final CardDrawable bg = new CardDrawable(24f);
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final android.text.TextPaint title = Ui.text(Ui.BOLD, 19.5f);
            private final android.text.TextPaint body = Ui.text(Ui.REGULAR, 13.5f);
            private final android.text.TextPaint note = Ui.text(Ui.REGULAR, 13f);
            private final Drawable powerIcon;
            private final Btn cancelBtn, restartBtn;
            private int badgeFill;

            ConfirmCard(Context c, Runnable onCancel, Runnable onRestart) {
                super(c);
                setWillNotDraw(false);
                setClipChildren(false);
                setClickable(true);
                powerIcon = c.getDrawable(R.drawable.ic_power).mutate();

                cancelBtn = Ui.place(this, new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14f),
                        22, 102, 161, 46);
                cancelBtn.setContentDescription("Cancel restart");
                cancelBtn.setOnClickListener(v -> onCancel.run());

                restartBtn = Ui.place(this, new Btn(c).label("Restart", Ui.text(Ui.BOLD, 15.5f)).radius(14f),
                        193, 102, 161, 46);
                restartBtn.setContentDescription("Confirm restart head unit");
                restartBtn.setOnClickListener(v -> onRestart.run());

                applyTheme(Theme.DAY);
            }

            @Override public void applyTheme(Theme t) {
                bg.theme(t);
                title.setColor(t.ink);
                body.setColor(t.ink2);
                note.setColor(t.ink3);
                badgeFill = Theme.alpha(t.red, Theme.lerp(0.14f, 0.22f, t.nightAmount));
                powerIcon.setTint(t.red);
                cancelBtn.colors(t.fill, t.fillActive, t.ink);
                restartBtn.colors(t.red, Theme.over(0x33000000, t.red), 0xFFFFFFFF);
                invalidate();
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                bg.setBounds(0, 0, w, h);
            }

            @Override protected void onDraw(Canvas c) {
                bg.draw(c);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(badgeFill);
                c.drawCircle(42f, 44f, 20f, paint);
                powerIcon.setBounds(31, 33, 53, 55);
                powerIcon.draw(c);

                c.drawText("Restart head unit?", 74f, 40f, title);
                c.drawText("The unit reboots and drops the phone link.", 74f, 61f, body);
                c.drawText("Back online in about a minute.", 74f, 79f, note);
            }
        }
    }
}
