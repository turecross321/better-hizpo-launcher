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
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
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
    private static final int CAM_L = 300, CAM_T = 14, CAM_W = 708, CAM_H = 572;

    private static boolean visible;
    private static HomeActivity current;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences homePrefs;
    private HomeState state;
    private Theme theme = Theme.DAY;
    private Screen screen = Screen.HOME;
    private boolean cinemaOn, cameraFull;
    private boolean resumed, shown, wasShown, destroyed, restStarted, carReady, busy;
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

    private FrameLayout root, hud;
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
    private boolean debugGps;

    private StageView stageView;
    private StageGhostView ghost;
    private CompassView compass;
    private ReversePill reversePill;
    private SpeedHudView speedHud;
    private BentoView bento;
    private SettingsSheetView settings;
    private RailView rail;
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
    private AaFrameView aaContainer;
    private SurfaceView aaSurface;
    private boolean aaProjectionOn, aaSurfaceReady;
    private TextView toast;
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
    private boolean waitingForAuto, pendingWakeArrival, aaUiOn, drivingMode, userLeftSinceWake;
    private long preserveAudioUntilMs, autoConnectStartedMs;
    private boolean preserveRadioOnLink;
    private String lastAutoLink = "", lastAutoStage = "idle";
    private String autoCardError = "";
    private AutoFailAction autoFailAction = AutoFailAction.NONE;
    private long lastWake = -10_000;
    private OfflineSpeedLimitLookup offlineSpeedLookup;
    private SpeedLimitLookup.Debug speedLimitLookup = new SpeedLimitLookup.Debug(SpeedLimitLookup.NONE);
    private final java.util.concurrent.ExecutorService speedLimitExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "206SpeedLimit"));
    private SpeedLimitLookup.Result lastValidLimit = SpeedLimitLookup.Result.UNKNOWN;

    static boolean isAlive() { return current != null; }

    /** Whether the car and its cards are what is on screen (not an app list, not another app). */
    static boolean dockShowing() {
        return visible && current != null && current.screen == Screen.HOME
                && !current.aaProjectionOn && !current.auxCdOpen && !current.cinemaOn
                && !current.state.reverse && !current.offlineMapOpen()
                && !current.searchOpen() && !current.aaPreviewOpen();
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
                if (!destroyed) SafeFallback.markHealthy(this);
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
        SpeedingFines.loadAsync(this, null);
        mark("onCreate");
        current = this;
        // First of all: the 3D engine starts up and the car's file is read on threads of their own while
        // the rest of the screen is built. Nothing here waits for them.
        carStage = new CarStageView(this);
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
        reverseCamera = new ReverseCamera(this, this::toggleCameraFull);

        buildHud();
        homePrefs.registerOnSharedPreferenceChangeListener(tabPrefsListener);

        root.addView(carStage.view(), match());
        root.addView(cover, match());
        root.addView(videoSurface, match());
        root.addView(hud, match());
        root.addView(reverseCamera.view(), match());
        setContentView(root);
        // Where the camera's card is, for it to be there already when starting in reverse (after addView, which sets a size)
        reverseCamera.setRect(CAM_L, CAM_T, CAM_W, CAM_H, false);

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
            lastGpsLat = l.getLatitude();
            lastGpsLon = l.getLongitude();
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
            }
        });
        source.setSpeedListener((valid, displayKmh, speedMps, gradePercent, src) -> ui.post(() -> {
            if (destroyed || debugGps) return;
            if (speedHud != null) {
                speedHud.setSpeed(valid ? displayKmh : -1);
                updateSpeedFine(valid ? displayKmh : -1);
            }
            if (carStage != null) carStage.setContinuousSpeedMps(valid ? speedMps : -1f);
            if (!valid && speedLimitLookup.getOverrideLimitKph() <= 0) {
                updateSpeedLimit(null, android.os.SystemClock.elapsedRealtime());
            }
        }));
        radio.setOnActivate(() -> ui.post(() -> {
            if (!destroyed && localMedia != null) localMedia.pause();
        }));
        source.start();
        radio.start();
        VolumeOverlay.start(this); // bind volume & stalk keys immediately so volume works during the start animation
        offlineSpeedLookup = new OfflineSpeedLimitLookup(new java.io.File(getFilesDir(), "speedpacks"));
        speedLimitLookup = new SpeedLimitLookup.Debug(offlineSpeedLookup);
        HeadUnitSettings.reapplyLedColor(this);
        HeadUnitSettings.reapplyAntennaPower(this);
        if (state.autoConnect) AndroidAuto.wake(this, state);
        else {
            AndroidAuto.setAutoConnect(this, false);
            AndroidAuto.sendConfig(this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
            if (!AndroidAuto.isConnected()) AndroidAuto.disconnect(this, false);
        }
        aaClient = new AaClient(this, new AaClient.Listener() {
            @Override public void onBound(boolean bound) {
                ui.post(() -> {
                    if (destroyed) return;
                    if (!bound) {
                        if (aaProjectionOn) {
                            if (screen == Screen.AA) go(Screen.HOME, false);
                            else setAaProjection(false);
                        }
                        source.refreshLink();
                        return;
                    }
                    if (screen == Screen.AA && state.linked() && !aaProjectionOn && !state.reverse) {
                        setAaProjection(true);
                        return;
                    }
                    if (aaProjectionOn && aaSurfaceReady && aaSurface != null && !state.reverse) {
                        aaClient.attachSurface(aaSurface.getHolder().getSurface(),
                                aaSurface.getWidth(), aaSurface.getHeight());
                        aaClient.setVideoFocus(true);
                    }
                });
            }

            @Override public void onStateChanged(String st, String stage, String error,
                                                 String localBt, String phone, boolean uiVis) {
                ui.post(() -> {
                    if (destroyed) return;
                    if ((st == null || st.isEmpty()) && aaProjectionOn) {
                        if (screen == Screen.AA) go(Screen.HOME, false);
                        else setAaProjection(false);
                    }
                });
            }

            @Override public void onExitToHome() {
                ui.post(() -> {
                    if (!destroyed && (screen == Screen.AA || aaProjectionOn)) {
                        go(Screen.HOME, false);
                    }
                });
            }

            @Override public void onMicStateChanged(boolean active, float level) {
                ui.post(() -> {
                    if (!destroyed && quickBar != null) quickBar.setLiveMic(active, level);
                });
            }

            @Override public void onAudioSpectrum(float[] bands) {
                if (!destroyed && carStage != null) carStage.setAaSpectrum(bands);
            }
        });
        aaClient.bind();
        navFeed = new NavFeed(new NavFeed.Listener() {
            @Override public void onNavChanged(NavFeed.NavInfo info) {
                ui.post(() -> {
                    if (destroyed) return;
                    navInfo = info;
                    if (debugNav == null) updateNav();
                });
            }

            @Override public void onMediaChanged(NavFeed.AaMedia media) {
                ui.post(() -> {
                    if (!destroyed && source != null) source.setAaMedia(media);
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
        settings.bind(state);

        attachCar();
        // The ghost of the car fades in with the first frame, to stand in until the car has drawn
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                mark("first HUD frame");
                ghost.animate().alpha(StageGhostView.viewAlpha(theme)).setDuration(250).withEndAction(null).start();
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
        stageView = Ui.place(hud, new StageView(this, RAIL - 2, (action, x, y) -> {
            if (carStage != null) carStage.onPointer(action, x, y);
        }), RAIL - 2, 0, 592, H);
        ghost = Ui.place(hud, new StageGhostView(this), RAIL, 138, 570, 360);
        ghost.setClickable(false);
        compass = Ui.place(hud, new CompassView(this), RAIL, 0, 576, 40);
        reversePill = new ReversePill(this);
        Ui.place(hud, reversePill, 142 - reversePill.width() / 2, 540, reversePill.width(), ReversePill.HEIGHT);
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
        settings = Ui.place(hud, new SettingsSheetView(this, new SettingsSheetView.Actions() {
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
                DeviceControl.rebootHeadUnit(HomeActivity.this, () -> toast("Couldn\u2019t restart: no root access"));
            }

            @Override public void openOfflineMaps() {
                HomeActivity.this.openOfflineMaps();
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

            @Override public void reset() {
                state.resetPrefs();
                settings.bind(state);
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
                if (aaContainer != null) aaContainer.setVideoResolution(state.aaRes);
                pushAaConfig("AA resolution updated");
            }
            @Override public void aaFps(int fps) {
                if (state.setAaFps(fps) == 0) return;
                pushAaConfig("AA frame rate set to " + (fps == 2 ? "30" : "60") + " fps");
            }
            @Override public void openAaPreview() {
                HomeActivity.this.openAaPreview();
            }
            @Override public void autoConnect(boolean on) {
                if (state.setAutoConnect(on) == 0) return;
                AndroidAuto.setAutoConnect(HomeActivity.this, on);
                if (on) AndroidAuto.wake(HomeActivity.this, state);
                else if (state.link.isEmpty() || state.link.equals(AndroidAuto.CONNECTING)) {
                    AndroidAuto.disconnect(HomeActivity.this);
                }
            }
        }), 664, 0, 360, H);
        bento.setSpeed(() -> carStage != null ? carStage.speedMps() : 0f);
        settings.setVisibility(View.GONE);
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
        aaContainer = Ui.place(hud, new AaFrameView(this, this::onAaFrameAction), RAIL, 0, W - RAIL, H);
        aaContainer.setVideoResolution(state.aaRes);
        aaContainer.setVisibility(View.GONE);
        aaSurface = aaContainer.surface();
        aaSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                aaSurfaceReady = true;
                if (aaProjectionOn && !state.reverse && aaClient != null) {
                    aaClient.attachSurface(holder.getSurface(), aaSurface.getWidth(), aaSurface.getHeight());
                    aaClient.setVideoFocus(true);
                }
                if (aaContainer != null) aaContainer.onSurfaceReady();
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                aaSurfaceReady = true;
                if (aaProjectionOn && !state.reverse && aaClient != null) {
                    aaClient.attachSurface(holder.getSurface(), width, height);
                    aaClient.setVideoFocus(true);
                }
            }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                aaSurfaceReady = false;
                if (aaClient != null) {
                    aaClient.setVideoFocus(false);
                    aaClient.attachSurface(null, 0, 0);
                }
            }
        });
        aaSurface.setOnTouchListener((v, ev) -> {
            if (aaProjectionOn && aaClient != null) {
                aaClient.dispatchTouch(ev, v.getWidth(), v.getHeight());
                return true;
            }
            return false;
        });

        quickBar = Ui.place(hud, new StageQuickBar(this, new StageQuickBar.Listener() {
            @Override public void onVoiceTap() {
                if (state.linked()) {
                    if (quickBar != null) quickBar.triggerListening();
                    AndroidAuto.sendMediaKey(HomeActivity.this, AndroidAuto.KEY_VOICE);
                } else {
                    toast("Connect Android Auto for voice");
                }
            }

            @Override public void onShortcutTap(StageQuickBar.Shortcut shortcut) {
                if (shortcut.aaKeyCode != 0) {
                    AndroidAuto.sendMediaKey(HomeActivity.this, shortcut.aaKeyCode);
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
        rail = Ui.place(hud, new RailView(this, this::go), 0, 0, RAIL, H);
        auxRailBtn = new Btn(this)
                .label("AUX", Ui.text(Ui.BOLD, 13f, 0.04f))
                .radius(18f)
                .skin((b, t) -> b.colors(
                        auxCdOpen ? t.accentSoft : 0,
                        auxCdOpen ? t.accentSoft : t.fill,
                        auxCdOpen ? t.accent : t.ink2));
        auxRailBtn.setContentDescription("AUX and CD");
        auxRailBtn.setOnClickListener(v -> openAuxCd(null));
        Ui.place(hud, auxRailBtn, 8, 387, 72, RailView.AUX_HEIGHT);
        toast = new TextView(this);
        toast.setTextSize(14);
        toast.setTypeface(Ui.MEDIUM);
        toast.setPadding(18, 10, 18, 10);
        toast.setVisibility(View.GONE);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tp.bottomMargin = 24;
        hud.addView(toast, tp);
        Ui.theme(hud, theme);
        applyTabVisibility();
    }

    private void addPanel(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        v.setVisibility(View.GONE);
        hud.addView(v, hud.indexOfChild(rail), lp);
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
        }));
        carStage.setOnDrivingChanged(d -> {
            if (destroyed) return;
            drivingMode = d;
            updateSpeedHudVisibility(false);
            syncSpeedStaleTimer();
        });
        carStage.setOnCameraOverrideChanged(overridden -> {
            if (destroyed) return;
            cameraOverridden = overridden;
            updateResetCamVisibility(false);
        });
        carStage.setOnCarReady(ghostCarried -> {
            mark("car first frame");
            // Once the frame is on screen. The car's own ghost is drawn exactly where ours is, in the same
            // colour, so ours goes at once; but if the car came up driving, it has none to take over
            ui.postDelayed(() -> {
                carReady = true;
                updateCover();
                ghost.release(ghostCarried);
                mark("ghost released");
            }, 100);
            ui.postDelayed(() -> {
                ui.removeCallbacks(restFallback);
                startRest();
            }, 3200); // after the entrance, which it would make stutter
        });
        carStage.hudShown();
        carStage.setPhoneLinked(state.linked());
        carStage.setPlate(state.plate);
        carStage.setRideHeight(state.rideFront, state.rideRear);
        carStage.setStuntHazards(state.stuntHazards);
        applyLayout();
        source.replay(); // what it has missed
        ui.postDelayed(restFallback, 15_000); // should the car never be ready
    }

    private final Runnable restFallback = this::startRest;

    private void updateCover() {
        boolean black = cinemaOn && !state.reverse;
        // Keep carStage's SurfaceView visible during Screen.AA (paused via carWanted()) so leaving AA
        // reveals the 3D car smoothly with no EGL teardown or hard cut.
        boolean hideStage = cinemaOn && !state.reverse;
        if (carStage != null) carStage.view().setVisibility(hideStage ? View.INVISIBLE : View.VISIBLE);
        if (black) {
            cover.setBackgroundColor(Color.BLACK);
            cover.setVisibility(View.VISIBLE);
        } else if (!carReady) {
            cover.setBackgroundColor(theme.bg);
            cover.setVisibility(View.VISIBLE);
        } else {
            cover.setVisibility(View.GONE);
        }
    }

    private OfflineMapView offlineMapView;
    private SearchOverlayView searchOverlay;
    private double lastGpsLat = Double.NaN, lastGpsLon = Double.NaN;

    private boolean offlineMapOpen() {
        return offlineMapView != null && offlineMapView.isOpen();
    }

    private boolean searchOpen() {
        return searchOverlay != null && searchOverlay.isOpen();
    }

    private boolean aaPreviewOpen() {
        return aaPreviewOverlay != null && aaPreviewOverlay.isOpen();
    }

    private void openOfflineMaps() {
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

    private boolean carWanted() {
        return (state.reverse && !cameraFull) || (!state.reverse
                && (screen == Screen.HOME || screen == Screen.SETTINGS)
                && !cinemaOn && !auxCdOpen && !aaProjectionOn
                && !offlineMapOpen() && !searchOpen() && !aaPreviewOpen());
    }

    /** What nobody is waiting for: overlays, the app list, then the panels, one each time the thread is idle. */
    private void startRest() {
        if (destroyed || restStarted) return;
        restStarted = true;
        VolumeOverlay.start(this);
        CallOverlay.start(this);
        RadioLogoStore.shared(this);
        catalog.load(this::appsReady);
        final Runnable[] steps = {this::ensureRadio, this::ensureMedia, this::ensureApps, this::ensureCinema};
        Looper.myQueue().addIdleHandler(new android.os.MessageQueue.IdleHandler() {
            private int next;

            @Override public boolean queueIdle() {
                if (destroyed) return false;
                if (next < steps.length) steps[next++].run();
                return next < steps.length;
            }
        });
        // Lists of music and video are read in the background, ready for the first time a panel opens
        new Thread(() -> {
            localMedia.list("audio");
            localMedia.list("video");
        }, "MediaScan").start();
    }

    private void appsReady() {
        if (destroyed) return;
        settings.setApps(catalog.apps());
        if (appsPanel != null) appsPanel.setApps(catalog.apps());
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
            @Override public void tune(int freq, int band, int index) { radio.tune(freq, band, index); }
            @Override public void savePreset(int index) { radio.savePreset(index); }
            @Override public void togglePlay() {
                if (isRadioPlaying()) radio.pauseAudio();
                else radio.activateAudio();
            }
        });
        addPanel(radioPanel, RAIL, 0, W - RAIL, H);
    }

    private boolean isRadioPlaying() {
        return android.provider.Settings.System.getInt(getContentResolver(), "mcu_current_source", 0) == 4
                && !radio.isPaused();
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
            CallOverlay.setAndroidAutoVisible(aaProjectionOn || aaUiOn);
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
                AndroidAuto.setNightMode(this, state.night);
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
        // Nothing is drawn for a screen nobody sees; onStart brings it up to date
        if (!shown) pendingChanges |= changed;
        else render(changed);
    }

    private void render(int changed) {
        if ((changed & HomeState.NIGHT) != 0) applyTheme(Theme.of(state.night));
        if ((changed & HomeState.REVERSE) != 0) {
            if (!state.reverse) cameraFull = false;
            syncCamera();
            applyLayout();
        }
        if ((changed & HomeState.TRIP) != 0) bento.setTrip(state.trip);
        if ((changed & HomeState.TEMP) != 0) rail.setTemp(state.temp);
        if ((changed & HomeState.HEADING) != 0) compass.setHeading(state.heading);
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
            settings.setLink(state.link);
            boolean connected = state.linked();
            boolean activelyConnecting = !connected && isAutoActivelyConnecting(state.link, state.aaStage);
            if (rail != null) rail.setAaStatus(connected, activelyConnecting);
            if (carStage != null) carStage.setPhoneLinked(connected);
            if (connected) {
                clearAutoErrorNow();
                ui.removeCallbacks(autoStageWait);
                bento.setLaunching(false);
                if (localMedia != null && android.os.SystemClock.uptimeMillis() >= preserveAudioUntilMs) {
                    localMedia.releaseForExternalAudio();
                }
                boolean autoLaunch = !wasConnected && (waitingForAuto || screen == Screen.AA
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
                if (wasConnected && (screen == Screen.AA || aaProjectionOn)) {
                    go(Screen.HOME, false);
                } else if (wasConnecting) {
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
            syncAaFrameStatus();
            refreshQuickBar();
        }
        if ((changed & HomeState.MEDIA) != 0) {
            bento.setMedia(state.media);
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
            settings.bind(state);
            if (aaContainer != null) aaContainer.setVideoResolution(state.aaRes);
        }
    }

    private void applyTheme(Theme t) {
        if (t == null) return;
        boolean nightChanged = theme == null || theme.night != t.night;
        theme = t;
        Ui.theme(hud, t);
        updateCover();
        reverseCamera.setNight(t.night);
        if (nightChanged) AndroidAuto.setNightMode(this, t.night);
    }

    /** The equaliser bars move while resumed on Home; the AA spinner runs whenever the card is visible. */
    private void updateEq() {
        boolean homeVisible = shown && screen == Screen.HOME && !auxCdOpen && !state.reverse && !cinemaOn
                && !aaProjectionOn && !searchOpen() && !offlineMapOpen() && !aaPreviewOpen();
        bento.setLive(homeVisible && resumed, !busy, homeVisible);
    }

    // ---- screens ------------------------------------------------------------------------------

    private void applyTabVisibility() {
        if (homePrefs == null || rail == null) return;
        boolean showRadio = homePrefs.getBoolean(SettingsSheetView.TAB_RADIO, true);
        boolean showMusic = homePrefs.getBoolean(SettingsSheetView.TAB_MUSIC, true);
        boolean showVideo = homePrefs.getBoolean(SettingsSheetView.TAB_VIDEO, true);
        boolean showAux = homePrefs.getBoolean(SettingsSheetView.TAB_AUX, true);

        rail.setVisibleTabs(true, showRadio, showMusic, showVideo);
        if (auxRailBtn != null) {
            auxRailBtn.setVisibility(showAux ? View.VISIBLE : View.GONE);
            if (showAux) Ui.move(auxRailBtn, 8, rail.nextAuxY(), 72, RailView.AUX_HEIGHT);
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
        if (aaProjectionOn) setAaProjection(false);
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
            if (prev == Screen.SETTINGS) settings.blur();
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

    private void go(Screen next, boolean user) {
        if (next == screen && next != Screen.HOME) next = Screen.HOME;
        if (auxCdOpen) auxCdOpen = false;
        if (searchOpen()) searchOverlay.close();
        if (next == Screen.AA) {
            if (offlineMapOpen()) offlineMapView.close();
            if (aaPreviewOpen()) closeAaPreview();
            if (state.linked() && (aaClient == null || !aaClient.isBound())) {
                if (aaClient != null) aaClient.bind();
                if (AndroidAuto.open(this)) return;
            }
        }
        Screen prev = screen;
        screen = next;
        if (prev == Screen.VIDEO && next != Screen.VIDEO && cinemaOn) {
            cinemaOn = false;
            localMedia.pauseVideo();
        }
        if (prev == Screen.SETTINGS) settings.blur();
        if (next == Screen.SETTINGS) {
            settings.refreshLink();
            settings.refreshDevice();
        }
        if (next == Screen.AA) {
            if (state.linked()) {
                preserveAudioUntilMs = 0L;
                preserveRadioOnLink = false;
                if (localMedia != null) localMedia.releaseForExternalAudio();
                clearAutoErrorNow();
                aaProjectionOn = aaClient != null && aaClient.isBound();
            } else {
                aaProjectionOn = false;
                if (user && !waitingForAuto && !isAutoActivelyConnecting(state.link, state.aaStage)) {
                    startAutoConnect();
                }
            }
            CallOverlay.setAndroidAutoVisible(aaProjectionOn || aaUiOn);
            if (aaProjectionOn && aaClient != null && aaSurfaceReady && aaSurface != null && !state.reverse) {
                aaClient.attachSurface(aaSurface.getHolder().getSurface(),
                        aaSurface.getWidth(), aaSurface.getHeight());
                aaClient.setVideoFocus(true);
            }
        } else if (aaProjectionOn) {
            aaProjectionOn = false;
            CallOverlay.setAndroidAutoVisible(aaUiOn);
            if (aaClient != null) aaClient.setVideoFocus(false);
        }
        syncRailSelection();
        radio.setStreaming(next == Screen.RADIO);
        localMedia.setPanelOpen(next == Screen.MUSIC || next == Screen.VIDEO);
        if (next == Screen.RADIO) {
            ensureRadio();
            if (user && !isRadioPlaying()) radio.activateAudio();
            radioPanel.update(radio.state());
            radioPanel.setPlaying(isRadioPlaying());
        } else if (next == Screen.MUSIC || next == Screen.VIDEO) {
            ensureMedia();
            boolean video = next == Screen.VIDEO;
            mediaPanel.open(video);
            mediaPanel.update(localMedia.state());
            loadList(video);
        } else if (next == Screen.APPS) {
            ensureApps();
        } else if (next == Screen.AA) {
            syncAaFrameStatus();
        }
        applyLayout();
        VolumeOverlay.follow();
        CallOverlay.follow();
    }

    private void loadList(boolean video) {
        new Thread(() -> {
            List<LocalMedia.Item> items = localMedia.list(video ? "video" : "audio");
            ui.post(() -> {
                if (!destroyed && mediaPanel != null) mediaPanel.setItems(video, items);
            });
        }, "MediaList").start();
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
        boolean aaScreen = screen == Screen.AA && !rev && !cin;
        boolean aaVideo = aaScreen && aaProjectionOn;
        // The rail slides out for the camera and for the film (stays visible for embedded AA)
        float railX = rev || cin ? -RAIL : 0f;
        if (rail.getTranslationX() != railX) {
            rail.animate().cancel();
            if (!shown) rail.setTranslationX(railX);
            else rail.animate().translationX(railX).setDuration(300).setInterpolator(Ui.OUT).start();
        }
        if (auxRailBtn != null && auxRailBtn.getTranslationX() != railX) {
            auxRailBtn.animate().cancel();
            if (!shown) auxRailBtn.setTranslationX(railX);
            else auxRailBtn.animate().translationX(railX).setDuration(300).setInterpolator(Ui.OUT).start();
        }
        reversePill.show(rev);
        updateSpeedHudVisibility(false);
        stageView.setFade(!rev);
        // Panels: gone at once while the camera is up, smooth transitions between tabs including AA
        boolean showAux = auxCdOpen && !rev && !cin && !aaScreen;
        panel(radioPanel, screen == Screen.RADIO && !rev, rev);
        panel(mediaPanel, (screen == Screen.MUSIC || screen == Screen.VIDEO) && !cin && !rev, rev || cin);
        panel(auxCdPanel, showAux, rev || cin);
        panel(appsPanel, screen == Screen.APPS && !rev, rev);
        if (auxCdPanel != null) {
            if (resumed && showAux) {
                auxCdPanel.controller().start();
                auxCdPanel.refresh();
            } else {
                auxCdPanel.controller().stop();
            }
        }
        slide(settings, screen == Screen.SETTINGS && !rev, 18f, rev);
        slide(bento, screen != Screen.SETTINGS && !rev && !cin && !auxCdOpen && !aaScreen, -10f, rev || cin);
        updateRouteHudVisibility(rev, cin, auxCdOpen || aaScreen);
        if (aaContainer != null) {
            aaContainer.setState(aaScreen, aaVideo, rev || !shown);
        }
        if (aaClient != null && aaProjectionOn) {
            aaClient.setVideoFocus(aaVideo && aaSurfaceReady);
        }
        if (cinema != null) {
            if (cin) cinema.open();
            else cinema.close();
        }
        syncVideoSurface();
        updateCover();
        if (rev && offlineMapOpen()) offlineMapView.close();
        if (rev && searchOpen()) searchOverlay.close();
        updateQuickBarVisibility(rev || cin);
        updateResetCamVisibility(rev || cin);
        stageView.setVisibility(cin || aaScreen || offlineMapOpen() ? View.INVISIBLE : View.VISIBLE);
        compass.setAlpha(compass.getAlpha());
        if (carStage != null) {
            if (resumed && carWanted()) {
                carStage.resume();
                if (pendingWakeArrival && !rev) {
                    pendingWakeArrival = false;
                    carStage.replayArrival();
                }
            } else {
                carStage.pause();
            }
        }
        updateNav();
        updateEq();
    }

    private void updateNav() {
        if (bento == null) return;
        NavFeed.NavInfo effective = debugNav != null ? debugNav : navInfo;
        long pktMs = debugNav != null ? android.os.SystemClock.elapsedRealtime()
                : (navFeed != null ? navFeed.lastNavPacketMs() : 0L);
        if (carStage != null) carStage.setNav(effective, pktMs);
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean show = effective != null && effective.active
                && !rev && !cin && !auxCdOpen && !aaProjectionOn && !aaPreviewOpen()
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        bento.setNav(show ? effective : null); // a page of the bottom right card, see BentoView.Pager
    }

    private void updateSpeedHudVisibility(boolean immediate) {
        if (speedHud == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean showSpeed = drivingMode && !rev && !cin && !auxCdOpen && !aaProjectionOn && !aaPreviewOpen()
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        speedHud.show(showSpeed, immediate || rev || cin);
    }

    private void updateQuickBarVisibility(boolean immediate) {
        if (quickBar == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean anyVisible = quickBar.hasContent();
        boolean show = anyVisible && screen == Screen.HOME && !auxCdOpen && !rev && !cin
                && !aaProjectionOn && !aaPreviewOpen()
                && !routeTestRunning && !offlineMapOpen() && !searchOpen();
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
    }

    private void updateResetCamVisibility(boolean immediate) {
        if (resetCamBtn == null) return;
        boolean rev = state.reverse, cin = cinemaOn && !rev;
        boolean show = cameraOverridden && screen == Screen.HOME && !auxCdOpen
                && !rev && !cin && !aaProjectionOn && !aaPreviewOpen()
                && !offlineMapOpen() && !searchOpen();
        if (!immediate && show == resetCamShown) return;
        resetCamShown = show;
        if (immediate || !shown) {
            resetCamBtn.animate().cancel();
            resetCamBtn.setAlpha(1f);
            resetCamBtn.setTranslationY(0f);
            resetCamBtn.setScaleX(1f);
            resetCamBtn.setScaleY(1f);
            resetCamBtn.setVisibility(show ? View.VISIBLE : View.GONE);
        } else {
            resetCamBtn.animate().cancel();
            if (show) {
                if (resetCamBtn.getVisibility() != View.VISIBLE) {
                    resetCamBtn.setAlpha(0f);
                    resetCamBtn.setTranslationY(14f);
                    resetCamBtn.setScaleX(0.92f);
                    resetCamBtn.setScaleY(0.92f);
                    resetCamBtn.setVisibility(View.VISIBLE);
                }
                resetCamBtn.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setDuration(240).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
            } else if (resetCamBtn.getVisibility() == View.VISIBLE) {
                resetCamBtn.animate().alpha(0f).translationY(10f).scaleX(0.94f).scaleY(0.94f)
                        .setDuration(180).setInterpolator(Ui.IN).withLayer()
                        .withEndAction(() -> resetCamBtn.setVisibility(View.GONE)).start();
            }
        }
    }

    private final Runnable speedStaleTick = new Runnable() {
        @Override public void run() {
            if (destroyed || !drivingMode || debugGps) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (source != null) source.checkSpeedStaleness(now);
            if (speedLimitLookup.getOverrideLimitKph() <= 0 && lastValidLimit.isKnown()) {
                updateSpeedLimit(null, now);
            }
            ui.postDelayed(this, 1000);
        }
    };

    private void syncSpeedStaleTimer() {
        ui.removeCallbacks(speedStaleTick);
        if (!destroyed && drivingMode && !debugGps && resumed) {
            ui.postDelayed(speedStaleTick, 1000);
        }
    }

    private int lastHudSpeedKmh = -1;

    private void updateSpeedFine(int speedKmh) {
        lastHudSpeedKmh = speedKmh;
        if (speedHud == null) return;
        SpeedingFines fines = SpeedingFines.shared();
        int limit = lastValidLimit != null && lastValidLimit.isKnown() ? lastValidLimit.limitKph : 0;
        if (fines == null || !SpeedingFines.isEnabled(this) || limit <= 0 || speedKmh <= limit) {
            speedHud.setFine(null);
            return;
        }
        String override = SpeedingFines.countryOverride(this);
        String localeCc = java.util.Locale.getDefault().getCountry();
        SpeedingFines.Country country = fines.resolveCountry(lastGpsLat, lastGpsLon, override, localeCc);
        speedHud.setFine(fines.lookup(country, limit, speedKmh));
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
        if (res != null && res.isKnown() && res.confidence == SpeedLimitLookup.Confidence.DEBUG) {
            lastValidLimit = res;
            speedHud.setLimit(res.limitKph);
            updateSpeedFine(lastHudSpeedKmh);
            return;
        }
        boolean reliable = res != null && res.isKnown()
                && query != null && query.horizAccuracyM > 0f && query.horizAccuracyM <= SpeedLimitLookup.MAX_ACCURACY_M
                && (nowElapsedMs - query.fixElapsedMs) <= SpeedLimitLookup.MAX_FIX_AGE_MS
                && (res.validUntilMs <= 0L || nowElapsedMs <= res.validUntilMs);
        if (reliable) {
            long holdUntil = nowElapsedMs + SpeedLimitLookup.HOLD_GRACE_MS;
            if (res.validUntilMs > 0L) holdUntil = Math.min(holdUntil, res.validUntilMs);
            lastValidLimit = new SpeedLimitLookup.Result(res.limitKph, res.confidence, res.source, holdUntil);
            speedHud.setLimit(res.limitKph);
            updateSpeedFine(lastHudSpeedKmh);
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
        updateSpeedFine(lastHudSpeedKmh);
    }

    private void panel(View v, boolean show, boolean immediate) {
        if (v == null) return;
        Object was = v.getTag();
        if (!immediate && was instanceof Boolean && (Boolean) was == show) return;
        v.setTag(show);
        if (show) Ui.panelIn(v);
        else if (immediate) Ui.hideNow(v);
        else Ui.panelOut(v);
    }

    /** A column that slides in from the side (or out again) while it fades. */
    private void slide(View v, boolean show, float from, boolean immediate) {
        Object was = v.getTag();
        if (!immediate && was instanceof Boolean && (Boolean) was == show) return;
        if (was == null && show && v.getVisibility() == View.VISIBLE) { // never shown yet, drawn in place
            v.setTag(true);
            return;
        }
        v.setTag(show);
        v.animate().cancel();
        if (immediate) {
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            v.setAlpha(1f);
            v.setTranslationX(0f);
        } else if (show) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setAlpha(0f);
                v.setTranslationX(from);
                v.setVisibility(View.VISIBLE);
            }
            v.animate().alpha(1f).translationX(0f).setDuration(280).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
        } else if (v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).translationX(from < 0 ? from : from).setDuration(180).setInterpolator(Ui.IN).withLayer()
                    .withEndAction(() -> v.setVisibility(View.GONE)).start();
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

    private void toggleCameraFull() {
        if (!state.reverse) return;
        cameraFull = !cameraFull;
        syncCamera();
    }

    private void syncCamera() {
        if (cameraFull && state.reverse) reverseCamera.setRect(0, 0, W, H, true);
        else reverseCamera.setRect(CAM_L, CAM_T, CAM_W, CAM_H, false);
        if (carStage != null) {
            if (resumed && carWanted()) carStage.resume();
            else carStage.pause();
        }
    }

    // ---- the rest -----------------------------------------------------------------------------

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
        return fallback;
    }

    private static String aaErrorLabel(String err) {
        if ("softap_failed".equals(err)) return "Hotspot failed \u00b7 Tap retry";
        if ("tcp_timeout".equals(err)) return "Phone didn\u2019t join Wi-Fi \u00b7 Tap retry";
        if ("session_failed".equals(err)) return "Session interrupted \u00b7 Tap retry";
        return "";
    }

    private final Runnable clearAutoError = () -> {
        autoFailAction = AutoFailAction.NONE;
        autoCardError = "";
        if (!destroyed && bento != null) bento.setAutoError(null);
        if (!destroyed) syncAaFrameStatus();
    };

    private void clearAutoErrorNow() {
        ui.removeCallbacks(clearAutoError);
        autoFailAction = AutoFailAction.NONE;
        autoCardError = "";
        if (bento != null) bento.setAutoError(null);
        syncAaFrameStatus();
    }

    private void showAutoError(String cardMessage, String toastMessage, AutoFailAction action) {
        if (destroyed) return;
        autoFailAction = action;
        autoCardError = cardMessage == null ? "" : cardMessage;
        if (bento != null) bento.setAutoError(cardMessage);
        syncAaFrameStatus();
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
        syncAaFrameStatus();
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
                syncAaFrameStatus();
                return;
            }
            waitingForAuto = false;
            ui.removeCallbacks(autoStageWait);
            bento.setLaunching(false);
            if (!isAutoActivelyConnecting(state.link, state.aaStage)) {
                reportAutoConnectFailure(true);
            }
            syncAaFrameStatus();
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
        syncAaFrameStatus();
    }

    private void onAaFrameAction() {
        if (state.linked()) {
            openAndroidAuto();
        } else if (waitingForAuto || isAutoActivelyConnecting(state.link, state.aaStage)) {
            cancelAutoConnectWait();
            if (isAutoActivelyConnecting(state.link, state.aaStage)) {
                AndroidAuto.disconnect(this, false);
            }
        } else {
            startAutoConnect();
        }
    }

    private void syncAaFrameStatus() {
        if (aaContainer == null || state == null) return;
        boolean connecting = waitingForAuto || isAutoActivelyConnecting(state.link, state.aaStage);
        String subtitle;
        boolean isError = false;
        if (connecting) {
            subtitle = aaStageLabel(state.aaStage,
                    AndroidAuto.CONNECTING.equals(state.link) ? "Connecting phone\u2026" : "Waiting for phone\u2026");
        } else if (!autoCardError.isEmpty()) {
            subtitle = autoCardError;
            isError = true;
        } else if (!state.aaError.isEmpty()) {
            subtitle = aaErrorLabel(state.aaError);
            isError = !subtitle.isEmpty();
        } else {
            subtitle = "Connect your phone to project Android Auto";
        }
        String actionLabel = connecting ? "Cancel" : (isError ? "Retry" : "Connect");
        aaContainer.setStatus(subtitle, actionLabel, connecting, isError);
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
        syncAaFrameStatus();
        AndroidAuto.connect(this, state);
        ui.removeCallbacks(autoStageWait);
        ui.postDelayed(autoStageWait, AUTO_STAGE_MS);
        ui.removeCallbacks(cancelAutoWait);
        ui.postDelayed(cancelAutoWait, active ? AUTO_STAGE_EXTEND_MS : AUTO_WAIT_MS);
    }

    /** Opens the Android Auto projection screen (embedded in Screen.AA when bound, else fallback activity). */
    private void openAndroidAuto() {
        if (!state.linked()) {
            startAutoConnect();
            return;
        }
        preserveAudioUntilMs = 0L;
        preserveRadioOnLink = false;
        if (localMedia != null) localMedia.releaseForExternalAudio();
        clearAutoErrorNow();
        if (aaClient != null && aaClient.isBound()) {
            if (screen != Screen.AA) go(Screen.AA, false);
            else setAaProjection(true);
            return;
        }
        bento.setLaunching(true, "Opening Android Auto\u2026");
        if (!AndroidAuto.open(this)) {
            bento.setLaunching(false);
            showAutoError("AA receiver not installed", "Android Auto receiver is not installed", AutoFailAction.NONE);
        }
    }

    private void setAaProjection(boolean on) {
        if (aaProjectionOn == on) return;
        aaProjectionOn = on;
        CallOverlay.setAndroidAutoVisible(aaProjectionOn || aaUiOn);
        if (on) {
            if (aaPreviewOpen()) closeAaPreview();
            if (searchOpen()) searchOverlay.close();
            if (offlineMapOpen()) offlineMapView.close();
            if (cinemaOn) {
                cinemaOn = false;
                localMedia.pauseVideo();
            }
            auxCdOpen = false;
            if (screen != Screen.AA) {
                if (screen == Screen.SETTINGS) settings.blur();
                screen = Screen.AA;
                radio.setStreaming(false);
                localMedia.setPanelOpen(false);
                syncRailSelection();
            }
            if (aaClient != null && aaSurfaceReady && aaSurface != null && !state.reverse) {
                aaClient.attachSurface(aaSurface.getHolder().getSurface(),
                        aaSurface.getWidth(), aaSurface.getHeight());
                aaClient.setVideoFocus(true);
            }
        } else {
            if (aaClient != null) aaClient.setVideoFocus(false);
        }
        syncAaFrameStatus();
        applyLayout();
        updateEq();
        VolumeOverlay.follow();
        CallOverlay.follow();
    }

    /** Disconnects the active Android Auto session. */
    private void disconnectAndroidAuto() {
        waitingForAuto = false;
        ui.removeCallbacks(cancelAutoWait);
        ui.removeCallbacks(autoStageWait);
        clearAutoErrorNow();
        bento.setLaunching(false);
        if (screen == Screen.AA || aaProjectionOn) go(Screen.HOME, false);
        settings.setDisconnecting(true);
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
        if (screen == Screen.AA || aaProjectionOn) go(Screen.HOME, false);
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
                        settings.bind(state);
                        if (aaContainer != null) aaContainer.setVideoResolution(state.aaRes);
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
        aaPreviewOverlay.animate().cancel();
        aaPreviewOverlay.setAlpha(0f);
        aaPreviewOverlay.setVisibility(View.VISIBLE);
        aaPreviewOverlay.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(Ui.OUT)
                .withLayer()
                .withEndAction(null)
                .start();
        applyLayout();
    }

    private void closeAaPreview() {
        if (aaPreviewOverlay == null || !aaPreviewOverlay.isOpen()) return;
        aaPreviewOverlay.setOpenState(false);
        aaPreviewOverlay.animate().cancel();
        aaPreviewOverlay.animate()
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(Ui.IN)
                .withLayer()
                .withEndAction(() -> {
                    if (aaPreviewOverlay != null && !aaPreviewOverlay.isOpen()) {
                        aaPreviewOverlay.setVisibility(View.GONE);
                    }
                })
                .start();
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

    private final Runnable hideToast = () -> Ui.fade(toast, false, 200);

    private void toast(String text) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.ink);
        bg.setCornerRadius(40);
        toast.setBackground(bg);
        toast.setTextColor(theme.bg);
        toast.setText(text);
        Ui.fade(toast, true, 150);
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

    private void triggerWakeArrival(boolean forceHomeOverLinkedAa) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastWake < 3000) return;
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
        if (carStage != null && resumed && !state.reverse) {
            pendingWakeArrival = false;
            // Delay slightly so the head unit's LCD backlight is actually lit before the 206 drives in
            ui.postDelayed(() -> {
                if (!destroyed && carStage != null && resumed && !state.reverse) carStage.replayArrival();
            }, 600L);
        }
        if (localMedia != null && state.link.isEmpty()) localMedia.resumeIfLocal();
        if (state.autoConnect) AndroidAuto.wake(HomeActivity.this, state);
        else {
            AndroidAuto.setAutoConnect(this, false);
            AndroidAuto.sendConfig(this, state.aaDensity, state.aaDockRight, state.aaRes, state.aaFps);
            if (state.link.isEmpty() || state.link.equals(AndroidAuto.CONNECTING)) AndroidAuto.disconnect(HomeActivity.this, false);
        }
        HeadUnitSettings.reapplyLedColor(this);
        HeadUnitSettings.reapplyAntennaPower(this);
        tick();
    }

    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || WakeReceiver.ACTION_MCU_POWER_OFF.equals(action)) {
                sleptAtElapsed = android.os.SystemClock.elapsedRealtime();
                if (localMedia != null) localMedia.pauseForSleep();
                return;
            }
            if (WakeReceiver.ACTION_MCU_STATE_CHANGE.equals(action)) {
                byte mcuState = intent.getByteExtra(WakeReceiver.EXTRA_MCU_STATE, (byte) -1);
                if (mcuState == 3 || mcuState == 0) {
                    sleptAtElapsed = android.os.SystemClock.elapsedRealtime();
                    if (localMedia != null) localMedia.pauseForSleep();
                    return;
                }
                if (mcuState != 1) return;
                triggerWakeArrival(true);
                return;
            }
            if ("com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE".equals(action)) {
                int s = intent.getIntExtra("extra_sleep_wake_state", -1);
                if (s == 0) {
                    sleptAtElapsed = android.os.SystemClock.elapsedRealtime();
                    if (localMedia != null) localMedia.pauseForSleep();
                    return;
                }
                if (s != 1 && s != 2) return;
                triggerWakeArrival(true);
                return;
            }
            triggerWakeArrival(false);
        }
    };

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        source.startGps();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) {
            root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        shown = visible = wasShown = true;
        aaUiOn = false;
        CallOverlay.setAndroidAutoVisible(aaProjectionOn);
        if (!waitingForAuto) bento.setLaunching(false);
        source.setVisible(true);
        updateEq();
        VolumeOverlay.follow();
        CallOverlay.follow();
        tick();
        if (pendingChanges != 0) {
            int c = pendingChanges;
            pendingChanges = 0;
            render(c);
        }
        refreshQuickBar();
    }

    @Override protected void onStop() {
        shown = visible = false;
        if (quickBar != null) quickBar.stopListeningPulse();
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
            moveTaskToBack(true);
        }
        if (carStage != null && carWanted()) carStage.resume();
        reverseCamera.resume();
        if (auxCdPanel != null && auxCdOpen && !state.reverse) {
            auxCdPanel.controller().start();
            auxCdPanel.refresh();
        }
        HeadUnitSettings.reapplyLedColor(this);
        HeadUnitSettings.reapplyAntennaPower(this);
        source.replay();
        if (aaProjectionOn && aaSurfaceReady && aaSurface != null && !state.reverse && aaClient != null) {
            aaClient.attachSurface(aaSurface.getHolder().getSurface(), aaSurface.getWidth(), aaSurface.getHeight());
            aaClient.setVideoFocus(true);
        }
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
        if (aaProjectionOn && aaClient != null) aaClient.setVideoFocus(false);
        if (carStage != null) carStage.pause();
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
        if (bento != null) SafeFallback.markCleanExit(this);
        if (homePrefs != null) homePrefs.unregisterOnSharedPreferenceChangeListener(tabPrefsListener);
        HeadUnitSettings.stopLedCycle();
        ui.removeCallbacksAndMessages(null);
        try { unregisterReceiver(wakeReceiver); } catch (IllegalArgumentException ignored) {}
        try { unregisterReceiver(timeReceiver); } catch (IllegalArgumentException ignored) {}
        if (radio != null) radio.stop();
        if (auxCdPanel != null) auxCdPanel.controller().stop();
        if (localMedia != null) localMedia.release();
        if (aaClient != null) aaClient.unbind();
        if (navFeed != null) navFeed.stop();
        if (source != null) source.stop(); // null if startup was cut short (recovery)
        if (carStage != null) carStage.destroy();
        if (reverseCamera != null) reverseCamera.destroy();
        speedLimitExec.shutdownNow();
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
        if (screen == Screen.AA || aaProjectionOn) {
            goHome();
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
        if (offlineMapOpen()) {
            offlineMapView.close();
            return;
        }
        goHome();
    }

    private void goHome() {
        go(Screen.HOME, false);
        if (cameraFull) {
            cameraFull = false;
            syncCamera();
        }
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
            case "radio_seek_up": radio.seek(true); return true;
            case "radio_seek_down": radio.seek(false); return true;
            case "aa": onAutoCardTap(); return true;
            case "aa_disconnect": disconnectAndroidAuto(); return true;
            default: return false;
        }
    }

    private void toggleDrive(int option, String name) {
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
        if (h == null || h.state == null || h.radio == null || h.settings == null || h.toast == null) return false;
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
            updateSpeedFine(corpusKmh);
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
        updateRouteHudVisibility(rev, cin, auxCdOpen || screen == Screen.AA);
    }

    private void updateRouteHudVisibility(boolean rev, boolean cin, boolean auxCdOpen) {
        boolean active = routeTestRunning && !rev && !cin && !auxCdOpen
                && (screen == Screen.HOME || screen == Screen.SETTINGS);
        if (routeHud != null) {
            routeHud.setVisibility(active && !routeHudHidden ? View.VISIBLE : View.GONE);
        }
        if (routeHudShowBtn != null) {
            routeHudShowBtn.setVisibility(active && routeHudHidden ? View.VISIBLE : View.GONE);
        }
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
        updateSpeedFine(-1);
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
                buildingsExtra = intent.getStringExtra("buildings"), limit = intent.getStringExtra("limit");
        if (view == null && event == null && callSpec == null && volume == null && nav == null
                && panX == null && gps == null && map == null && sim == null && buildingsExtra == null
                && limit == null) return;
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
        private final List<BurstParticle> burstParticles = new ArrayList<>();
        private final Paint burstPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF burstRect = new RectF();
        private final ValueAnimator burstAnim = ValueAnimator.ofFloat(0f, 1f);
        private float burstT;
        private Theme theme = Theme.DAY;
        private boolean aaConnected, stateInitialized;

        StageQuickBar(Context c, Listener listener) {
            super(c);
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
            if (aaConnected) micBtn.triggerListening();
        }

        void setLiveMic(boolean active, float level) {
            if (active && aaConnected) {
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
                                    .setInterpolator(Ui.IN)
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
                        btn.animate().alpha(1f).setDuration(200).setInterpolator(Ui.OUT).withEndAction(null).start();
                    } else {
                        btn.setAlpha(1f);
                    }
                } else if (animate) {
                    if (Math.abs(btn.getTranslationX() - targetShift) > 0.5f) {
                        btn.animate().cancel();
                        btn.animate().translationX(targetShift).alpha(1f).setDuration(240)
                                .setInterpolator(Ui.OUT).withEndAction(null).start();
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
                        .setStartDelay(40).setDuration(240).setInterpolator(Ui.POP)
                        .withEndAction(null).start();
            } else {
                micBtn.stopListeningPulse();
                micBtn.setTintColor(theme.ink2);
                if (micBtn.getVisibility() == VISIBLE) {
                    micBtn.animate().alpha(0f).scaleX(0.72f).scaleY(0.72f)
                            .setStartDelay(0).setDuration(180).setInterpolator(Ui.IN)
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
            try {
                Drawable d = getContext().getPackageManager().getApplicationIcon(pkg);
                int size = AppCatalog.ICON;
                Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Bitmap square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, size, size);
                d.draw(new Canvas(square));
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                p.setShader(new BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                new Canvas(out).drawRoundRect(new RectF(0, 0, size, size), AppCatalog.CORNER, AppCatalog.CORNER, p);
                square.recycle();
                fallbackIcons.put(pkg, out);
                return out;
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                return null;
            }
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
     * Computes exact {@code FIT_CENTER} Android Auto video viewport bounds {@code {x, y, w, h}} inside
     * the stage beside the rail so 16:9 (720p/1080p) and 5:3 (480p) streams are never stretched and
     * leave symmetric Day/Night framing margins.
     */
    static void fitAaVideoRect(int stageW, int stageH, int videoW, int videoH, int[] out) {
        int vwSrc = videoW > 0 ? videoW : 1280;
        int vhSrc = videoH > 0 ? videoH : 720;
        int padX = AaFrameView.PAD_X + AaFrameView.BEZEL;
        int padY = AaFrameView.PAD_Y + AaFrameView.BEZEL;
        int maxW = Math.max(1, stageW - 2 * padX);
        int maxH = Math.max(1, stageH - 2 * padY);
        float scale = Math.min((float) maxW / vwSrc, (float) maxH / vhSrc);
        int vw = Math.max(1, Math.round(vwSrc * scale));
        int vh = Math.max(1, Math.round(vhSrc * scale));
        out[0] = (stageW - vw) / 2;
        out[1] = (stageH - vh) / 2;
        out[2] = vw;
        out[3] = vh;
    }

    /**
     * Integrated Android Auto tab view ({@code Screen.AA}) beside the left rail:
     * Day/Night {@code theme.bg} canvas, elevated concentric {@code theme.surface} bezel card with
     * anti-aliased rounded corners over a zero-copy {@code MediaOverlay} {@link SurfaceView}, a live
     * connecting/retry placeholder when not yet linked, and a two-phase veil + panel transition so
     * entering and leaving the 3D car is always smooth with zero SurfaceView hard-cut or flash.
     */
    private static final class AaFrameView extends FrameLayout implements Theme.Themed {
        static final int PAD_X = 16, PAD_Y = 14, BEZEL = 6;
        private static final float CARD_R = 22f, VIDEO_R = 16f; // concentric: CARD_R - BEZEL = VIDEO_R
        private static final int SURFACE_OVERLAP = 1; // covers ±0.5 px SurfaceFlinger rounding on Android 10
        private static final long ENTER_PANEL_MS = 220L;
        private static final long REVEAL_SETTLE_MS = 65L;
        private static final long REVEAL_VEIL_MS = 150L;
        private static final long EXIT_VEIL_MS = 90L;
        private static final long EXIT_PANEL_MS = 180L;

        private final SurfaceView surface;
        private final FrameMaskView mask;
        private final StatusOverlay statusOverlay;
        private final int[] fit = new int[4];

        private Theme theme = Theme.DAY;
        private int videoW = 1280, videoH = 720;
        private boolean shownState, projectionState;
        private float veilAlpha = 1f;
        private ValueAnimator veilAnim;
        private final Runnable revealAfterSettle = this::onRevealAfterSettle;

        private void onRevealAfterSettle() {
            if (shownState && projectionState && surface.getVisibility() == VISIBLE) {
                animateVeil(0f, REVEAL_VEIL_MS, false, null);
            }
        }

        AaFrameView(Context c, Runnable onAction) {
            super(c);
            setClickable(true);
            setFocusable(false);
            setClipChildren(false);
            setWillNotDraw(true);

            surface = new SurfaceView(c);
            surface.setZOrderMediaOverlay(true);
            surface.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), VIDEO_R);
                }
            });
            surface.setClipToOutline(true);
            surface.setVisibility(INVISIBLE);
            Ui.place(this, surface, 22, 49, 892, 502);

            mask = Ui.place(this, new FrameMaskView(c), 0, 0, W - RAIL, H);
            statusOverlay = Ui.place(this, new StatusOverlay(c, onAction), 0, 0, W - RAIL, H);
            statusOverlay.setVisibility(GONE);

            fitAaVideoRect(W - RAIL, H, videoW, videoH, fit);
            applyViewportBounds();
            applyTheme(Theme.DAY);
        }

        SurfaceView surface() {
            return surface;
        }

        void setVideoResolution(int aaRes) {
            int nextW = AndroidAuto.videoWidth(aaRes);
            int nextH = AndroidAuto.videoHeight(aaRes);
            if (nextW == videoW && nextH == videoH) return;
            videoW = nextW;
            videoH = nextH;
            int sw = getWidth() > 0 ? getWidth() : (W - RAIL);
            int sh = getHeight() > 0 ? getHeight() : H;
            fitAaVideoRect(sw, sh, videoW, videoH, fit);
            applyViewportBounds();
        }

        void setStatus(String subtitle, String actionLabel, boolean connecting, boolean isError) {
            statusOverlay.bind(subtitle, actionLabel, connecting, isError);
        }

        void onSurfaceReady() {
            if (!shownState || !projectionState) return;
            removeCallbacks(revealAfterSettle);
            postDelayed(revealAfterSettle, REVEAL_SETTLE_MS);
        }

        void setState(boolean show, boolean projecting, boolean immediate) {
            boolean wasShown = shownState;
            boolean wasProjecting = projectionState;
            shownState = show;
            projectionState = show && projecting;

            if (immediate) {
                cancelAllAnimations();
                if (show) {
                    setAlpha(1f);
                    setScaleX(1f);
                    setScaleY(1f);
                    setTranslationY(0f);
                    setVisibility(VISIBLE);
                    if (projectionState) {
                        statusOverlay.setVisibility(GONE);
                        surface.setVisibility(VISIBLE);
                        setVeilAlpha(0f);
                    } else {
                        surface.setVisibility(INVISIBLE);
                        setVeilAlpha(1f);
                        statusOverlay.setVisibility(VISIBLE);
                    }
                } else {
                    surface.setVisibility(GONE);
                    statusOverlay.setVisibility(GONE);
                    setVeilAlpha(1f);
                    setAlpha(1f);
                    setScaleX(1f);
                    setScaleY(1f);
                    setTranslationY(0f);
                    setVisibility(GONE);
                }
                return;
            }

            if (show) {
                removeCallbacks(revealAfterSettle);
                if (!wasShown || getVisibility() != VISIBLE || getAlpha() < 0.99f) {
                    animate().cancel();
                    if (veilAnim != null) {
                        veilAnim.cancel();
                        veilAnim = null;
                    }
                    // Keep the SurfaceView hidden behind the opaque card surface during container alpha fade
                    // so Android 10 never punches a raw opaque video hole through a translucent panel.
                    boolean canUnveilInPlace = getVisibility() == VISIBLE && getAlpha() >= 0.99f
                            && surface.getVisibility() == VISIBLE && projectionState;
                    if (canUnveilInPlace) {
                        statusOverlay.setVisibility(GONE);
                        animateVeil(0f, REVEAL_VEIL_MS, false, null);
                        return;
                    }
                    surface.setVisibility(INVISIBLE);
                    setVeilAlpha(1f);
                    statusOverlay.setVisibility(projectionState ? GONE : VISIBLE);
                    updatePivots();
                    if (getVisibility() != VISIBLE) {
                        setAlpha(0f);
                        setScaleX(0.985f);
                        setScaleY(0.985f);
                        setTranslationY(10f);
                        setVisibility(VISIBLE);
                    }
                    animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                            .setDuration(ENTER_PANEL_MS).setInterpolator(Ui.OUT).withLayer()
                            .withEndAction(() -> {
                                if (!shownState) return;
                                if (projectionState) {
                                    statusOverlay.setVisibility(GONE);
                                    revealSurface();
                                } else {
                                    statusOverlay.setVisibility(VISIBLE);
                                }
                            }).start();
                } else if (projectionState != wasProjecting) {
                    if (projectionState) {
                        Ui.fade(statusOverlay, false, 120L);
                        revealSurface();
                    } else {
                        animateVeil(1f, EXIT_VEIL_MS, true, () -> {
                            if (shownState && !projectionState) {
                                surface.setVisibility(INVISIBLE);
                                Ui.fade(statusOverlay, true, 140L);
                            }
                        });
                    }
                }
                return;
            }

            // Exiting Screen.AA -> smooth two-phase reveal back to the 3D car or next panel.
            if (getVisibility() != VISIBLE) {
                surface.setVisibility(GONE);
                setVeilAlpha(1f);
                return;
            }
            removeCallbacks(revealAfterSettle);
            animate().cancel();
            if (surface.getVisibility() == VISIBLE && veilAlpha < 0.99f) {
                animateVeil(1f, EXIT_VEIL_MS, true, () -> {
                    if (shownState) return;
                    surface.setVisibility(GONE);
                    statusOverlay.setVisibility(GONE);
                    animateContainerOut();
                });
            } else {
                if (veilAnim != null) {
                    veilAnim.cancel();
                    veilAnim = null;
                }
                surface.setVisibility(GONE);
                setVeilAlpha(1f);
                animateContainerOut();
            }
        }

        private void revealSurface() {
            if (surface.getVisibility() != VISIBLE) {
                surface.setVisibility(VISIBLE);
            }
            removeCallbacks(revealAfterSettle);
            postDelayed(revealAfterSettle, REVEAL_SETTLE_MS);
        }

        private void animateContainerOut() {
            updatePivots();
            animate().alpha(0f).scaleX(0.985f).scaleY(0.985f).translationY(10f)
                    .setDuration(EXIT_PANEL_MS).setInterpolator(Ui.IN).withLayer()
                    .withEndAction(() -> {
                        if (!shownState) {
                            setVisibility(GONE);
                            setAlpha(1f);
                            setScaleX(1f);
                            setScaleY(1f);
                            setTranslationY(0f);
                        }
                    }).start();
        }

        private void animateVeil(float to, long ms, boolean easeIn, Runnable endAction) {
            if (veilAnim != null) {
                veilAnim.cancel();
                veilAnim = null;
            }
            if (Math.abs(veilAlpha - to) <= 0.005f) {
                setVeilAlpha(to);
                if (endAction != null) endAction.run();
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(veilAlpha, to);
            a.setDuration(ms);
            a.setInterpolator(easeIn ? Ui.IN : Ui.OUT);
            a.addUpdateListener(anim -> setVeilAlpha((float) anim.getAnimatedValue()));
            if (endAction != null) {
                a.addListener(new AnimatorListenerAdapter() {
                    private boolean cancelled;
                    @Override public void onAnimationCancel(Animator animation) { cancelled = true; }
                    @Override public void onAnimationEnd(Animator animation) {
                        if (veilAnim == a) veilAnim = null;
                        if (!cancelled) endAction.run();
                    }
                });
            } else {
                a.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator animation) {
                        if (veilAnim == a) veilAnim = null;
                    }
                });
            }
            veilAnim = a;
            a.start();
        }

        private void setVeilAlpha(float a) {
            float clamped = Ui.clamp(a, 0f, 1f);
            if (Math.abs(veilAlpha - clamped) <= 0.001f) return;
            veilAlpha = clamped;
            mask.setVeilAlpha(clamped);
        }

        private void cancelAllAnimations() {
            removeCallbacks(revealAfterSettle);
            animate().cancel();
            if (veilAnim != null) {
                veilAnim.cancel();
                veilAnim = null;
            }
        }

        private void updatePivots() {
            setPivotX((getWidth() > 0 ? getWidth() : (W - RAIL)) * 0.5f);
            setPivotY((getHeight() > 0 ? getHeight() : H) * 0.5f);
        }

        private void applyViewportBounds() {
            Ui.move(surface, fit[0], fit[1], fit[2], fit[3]);
            mask.setViewport(fit[0], fit[1], fit[2], fit[3]);
            statusOverlay.setCardBounds(fit[0] - BEZEL, fit[1] - BEZEL, fit[2] + 2 * BEZEL, fit[3] + 2 * BEZEL);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w <= 0 || h <= 0) return;
            updatePivots();
            fitAaVideoRect(w, h, videoW, videoH, fit);
            Ui.move(mask, 0, 0, w, h);
            Ui.move(statusOverlay, 0, 0, w, h);
            applyViewportBounds();
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            mask.applyTheme(t);
            statusOverlay.applyTheme(t);
        }

        @Override protected void onDetachedFromWindow() {
            cancelAllAnimations();
            super.onDetachedFromWindow();
        }

        /** Draws the Day/Night canvas, soft card shadow, concentric surface bezel, hairlines, and transition veil. */
        private static final class FrameMaskView extends View implements Theme.Themed {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path outerBgPath = new Path();
            private final Path bezelPath = new Path();
            private final RectF cardRect = new RectF();
            private final RectF videoRect = new RectF();
            private final RectF tmpRect = new RectF();
            private Theme theme = Theme.DAY;
            private int vx, vy, vw, vh;
            private float veilAlpha = 1f;

            FrameMaskView(Context c) {
                super(c);
                setClickable(false);
                setFocusable(false);
            }

            void setViewport(int x, int y, int w, int h) {
                if (vx == x && vy == y && vw == w && vh == h && !outerBgPath.isEmpty()) return;
                vx = x;
                vy = y;
                vw = w;
                vh = h;
                rebuildPaths();
                invalidate();
            }

            void setVeilAlpha(float alpha) {
                if (Math.abs(veilAlpha - alpha) <= 0.001f) return;
                veilAlpha = alpha;
                invalidate();
            }

            @Override public void applyTheme(Theme t) {
                theme = t;
                invalidate();
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                rebuildPaths();
            }

            private void rebuildPaths() {
                int w = getWidth() > 0 ? getWidth() : (W - RAIL);
                int h = getHeight() > 0 ? getHeight() : H;
                if (vw <= 0 || vh <= 0) return;
                cardRect.set(vx - BEZEL, vy - BEZEL, vx + vw + BEZEL, vy + vh + BEZEL);
                videoRect.set(vx + SURFACE_OVERLAP, vy + SURFACE_OVERLAP,
                        vx + vw - SURFACE_OVERLAP, vy + vh - SURFACE_OVERLAP);

                outerBgPath.rewind();
                outerBgPath.addRect(0f, 0f, w, h, Path.Direction.CW);
                outerBgPath.addRoundRect(cardRect, CARD_R, CARD_R, Path.Direction.CCW);

                bezelPath.rewind();
                bezelPath.addRoundRect(cardRect, CARD_R, CARD_R, Path.Direction.CW);
                bezelPath.addRoundRect(videoRect, VIDEO_R, VIDEO_R, Path.Direction.CCW);
            }

            @Override protected void onDraw(Canvas c) {
                if (vw <= 0 || vh <= 0) return;
                // 1. Day/Night outer canvas (no raw black bars)
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.bg);
                c.drawPath(outerBgPath, paint);

                // 2. Soft stacked drop shadow strictly outside cardRect (zero GPU shader cost)
                if (theme.shadowAlpha > 0 && theme.shadowReach > 0) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f);
                    paint.setColor(theme.shadowAlpha << 24);
                    for (int i = theme.shadowReach; i >= 1; i--) {
                        tmpRect.set(cardRect.left - i + 0.5f, cardRect.top - i + theme.shadowDy + 0.5f,
                                cardRect.right + i - 0.5f, cardRect.bottom + i + theme.shadowDy - 0.5f);
                        c.drawRoundRect(tmpRect, CARD_R + i, CARD_R + i, paint);
                    }
                }

                // 3. Elevated Day/Night surface bezel & concentric rounded corner mask over the SurfaceView
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.surface);
                c.drawPath(bezelPath, paint);

                // 4. Outer card hairline + Night-mode lit top specular edge
                if ((theme.hairline >>> 24) != 0) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1f);
                    paint.setColor(theme.hairline);
                    tmpRect.set(cardRect.left + 0.5f, cardRect.top + 0.5f,
                            cardRect.right - 0.5f, cardRect.bottom - 0.5f);
                    c.drawRoundRect(tmpRect, CARD_R - 0.5f, CARD_R - 0.5f, paint);
                }
                if ((theme.specular >>> 24) != 0) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(theme.specular);
                    c.drawRect(cardRect.left + CARD_R * 0.7f, cardRect.top + 1f,
                            cardRect.right - CARD_R * 0.7f, cardRect.top + 2f, paint);
                }

                // 5. Crisp inner rim framing the AA viewport cleanly against light and dark bezels
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(theme.night ? 0x1FFFFFFF : 0x1A000000);
                tmpRect.set(videoRect.left + 0.5f, videoRect.top + 0.5f,
                        videoRect.right - 0.5f, videoRect.bottom - 0.5f);
                c.drawRoundRect(tmpRect, VIDEO_R - 0.5f, VIDEO_R - 0.5f, paint);

                // 6. Smooth Day/Night transition veil over the live video during enter/exit & connecting states
                if (veilAlpha > 0.001f) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Theme.alpha(theme.surface, veilAlpha));
                    c.drawRoundRect(videoRect, VIDEO_R, VIDEO_R, paint);
                }
            }
        }

        /** Centered connecting/idle state card shown on Screen.AA until projection is active. */
        private static final class StatusOverlay extends FrameLayout implements Theme.Themed {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final TextPaint titlePaint = Ui.text(Ui.BOLD, 24f, -0.015f);
            private final TextPaint subPaint = Ui.text(Ui.MEDIUM, 15.5f);
            private final Drawable icon;
            private final Btn actionBtn;
            private Theme theme = Theme.DAY;
            private String subtitle = "Connect your phone to project Android Auto";
            private boolean connecting, isError;
            private float cardCx = (W - RAIL) * 0.5f, cardCy = H * 0.5f;

            StatusOverlay(Context c, Runnable onAction) {
                super(c);
                setWillNotDraw(false);
                titlePaint.setTextAlign(Paint.Align.CENTER);
                subPaint.setTextAlign(Paint.Align.CENTER);
                icon = c.getDrawable(R.drawable.ic_aa).mutate();
                actionBtn = new Btn(c).label("Connect", Ui.text(Ui.BOLD, 15.5f)).radius(24f);
                actionBtn.setOnClickListener(v -> onAction.run());
                Ui.place(this, actionBtn, Math.round(cardCx - 88f), Math.round(cardCy + 58f), 176, 48);
                applyTheme(Theme.DAY);
            }

            void setCardBounds(int x, int y, int w, int h) {
                cardCx = x + w * 0.5f;
                cardCy = y + h * 0.5f;
                Ui.move(actionBtn, Math.round(cardCx - 88f), Math.round(cardCy + 58f), 176, 48);
                invalidate();
            }

            void bind(String sub, String btnLabel, boolean isConnecting, boolean err) {
                String nextSub = sub != null ? sub : "";
                boolean changed = !nextSub.equals(subtitle) || connecting != isConnecting || isError != err;
                subtitle = nextSub;
                connecting = isConnecting;
                isError = err;
                actionBtn.label(btnLabel != null ? btnLabel : "Connect");
                restyleButton();
                if (changed) invalidate();
            }

            private void restyleButton() {
                if (connecting) {
                    actionBtn.colors(theme.fill, theme.fillActive, theme.ink);
                } else {
                    actionBtn.colors(theme.accent, Theme.alpha(theme.accent, 0.82f), 0xFFFFFFFF);
                }
            }

            @Override public void applyTheme(Theme t) {
                theme = t;
                titlePaint.setColor(t.ink);
                icon.setTint(t.accent);
                restyleButton();
                invalidate();
            }

            @Override protected void onDraw(Canvas c) {
                float cx = cardCx;
                float badgeCy = cardCy - 66f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.accentSoft);
                c.drawCircle(cx, badgeCy, 34f, paint);
                int halfIcon = 17;
                icon.setBounds(Math.round(cx - halfIcon), Math.round(badgeCy - halfIcon),
                        Math.round(cx + halfIcon), Math.round(badgeCy + halfIcon));
                icon.draw(c);

                c.drawText("Android Auto", cx, cardCy + 2f, titlePaint);
                subPaint.setColor(isError ? theme.red : theme.ink2);
                c.drawText(subtitle, cx, cardCy + 32f, subPaint);
            }
        }
    }
}
