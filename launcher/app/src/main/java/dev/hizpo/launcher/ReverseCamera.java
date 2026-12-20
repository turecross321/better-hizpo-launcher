package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.SweepGradient;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextPaint;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Full-screen rear-view camera (Camera 0).
 *
 * The picture has a SurfaceView of its own so camera frames never invalidate the main window or
 * stall the 3D car. Frames flow zero-copy from the camera HAL into a hardware-backed SurfaceTexture
 * ({@code GL_TEXTURE_EXTERNAL_OES}) rendered by {@link CameraPicture} across the entire GL viewport,
 * preserving all camera pixels (slight stretch, no crop, no black bars).
 *
 * Before swapping a frame to screen, {@link CameraPicture#probe} samples a 16x18 GPU grid to detect
 * power loss when reverse is disengaged (over a second before the MCU reports it) and holds the
 * last good frame cleanly instead of flashing black or noise.
 */
@SuppressWarnings("deprecation")
class ReverseCamera implements SurfaceHolder.Callback {
    private static final String TAG = "206HomeCam";

    // Full-range RGB luma [0..255] equivalents of the original video-range Y thresholds (24 / 20)
    private static final int BLACK = 10;
    private static final int DEAD = 6;
    private static final int HOLD_MS = 1500; // MCU tells us ~1.2 s after reverse camera loses power
    private static final int ROWS = CameraPicture.PROBE_H;
    private static final int COLUMNS = CameraPicture.PROBE_W;

    private static final int FULL_BG = 0xFF000000;

    static final int STATE_STARTING = 0;
    static final int STATE_LIVE = 1;
    static final int STATE_NO_SIGNAL = 2;
    static final int STATE_SIGNAL_LOST = 3;
    static final int STATE_HELD = 4;

    static boolean isCoverVisible(int state) {
        return state == STATE_STARTING || state == STATE_NO_SIGNAL;
    }

    static boolean isSpinnerVisible(int state) {
        return state == STATE_STARTING;
    }

    static boolean isNoSignalVisible(int state) {
        return state == STATE_NO_SIGNAL;
    }

    static String warningLabel(int state) {
        if (state == STATE_SIGNAL_LOST) return "Low visibility";
        return null;
    }

    static boolean shouldHideImmediately(boolean paused, boolean panelShown) {
        return paused || !panelShown;
    }

    static boolean shouldHideOnLifecycle(boolean active) {
        return !active;
    }

    static int videoVisibility(boolean visible) {
        return visible ? View.VISIBLE : View.GONE;
    }

    private final FrameLayout panel; // what slides in and out
    private final SurfaceView video;
    private final StatusOverlay cover; // covers the video while starting or when camera has no feed
    private final CameraChromeView chrome; // top-left stale/low-visibility warning pill
    private final float slidePx;
    private final HandlerThread thread = new HandlerThread("ReverseCamera", Process.THREAD_PRIORITY_DISPLAY);
    private final Handler bg;

    // Main thread
    private SurfaceHolder surface;
    private volatile boolean active;
    private volatile boolean paused = true;
    private volatile int session;
    private int cameraSession;
    private boolean revealed;
    private int uiState = STATE_STARTING;

    // Camera thread
    private Camera camera;
    private final CameraPicture picture = new CameraPicture();
    private SurfaceTexture cameraTexture;
    private int previewW, previewH;
    private final ByteBuffer probePixels = ByteBuffer.allocateDirect(COLUMNS * ROWS * 4);
    private final int[] probeRows = new int[ROWS];
    private final int[] goodRows = new int[ROWS];
    private boolean hasGoodRows;
    private long lostAtMs;
    private boolean offscreenIdle;
    private int bgReportedState = STATE_STARTING;
    private volatile long lastFrameMs;

    private int openAttempts;
    private final Runnable closeTask = this::closeCamera;
    private final Runnable retryOpenTask = this::openCamera;
    private final Runnable idleTask = () -> offscreenIdle = true;
    private final Runnable signalTimeoutTask = this::onSignalTimeout;
    private final Runnable hideTask;

    ReverseCamera(Context context) {
        thread.start();
        bg = new Handler(thread.getLooper());
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        slidePx = Math.max(1024f * dm.density, dm.widthPixels);

        panel = new FrameLayout(context);
        video = new SurfaceView(context);
        video.setZOrderMediaOverlay(true); // above the car's surface, below the window
        video.getHolder().addCallback(this);
        cover = new StatusOverlay(context);
        chrome = new CameraChromeView(context);
        panel.addView(video);
        panel.addView(cover);
        Ui.place(panel, chrome, 16, 15, CameraChromeView.MAX_W, CameraChromeView.HEIGHT);
        panel.setVisibility(View.GONE);
        video.setVisibility(videoVisibility(false));
        // Absorb touches while full-screen reversing so views underneath are not clicked.
        panel.setClickable(true);
        panel.setSoundEffectsEnabled(false);
        panel.setContentDescription("Rear camera");
        bg.post(() -> picture.setBackground(FULL_BG));
        hideTask = () -> {
            if (!active) hidePanelNow();
        };
    }

    /** Hides the camera panel and tears down its SurfaceView off-screen without flashing at (0,0). */
    private void hidePanelNow() {
        panel.animate().cancel();
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(signalTimeoutTask);
        cover.cancelChildren();
        Ui.cancelAnim(cover);
        Ui.cancelAnim(chrome);
        // Hide the SurfaceView before resetting panel translation so SurfaceControl disappears off-screen.
        video.setVisibility(videoVisibility(false));
        panel.setVisibility(View.GONE);
        panel.setTranslationX(0f);
    }

    private float slideOffset() {
        int w = panel.getWidth();
        return (w > 0 ? w : slidePx) + 4f;
    }

    View view() {
        return panel;
    }

    /** The overlay adapts to the page's day/night palette when needed. */
    void setNight(boolean night) {
        chrome.setNight(night);
    }

    void setActive(boolean reversing) {
        if (active == reversing) return;
        active = reversing;
        session++;
        bg.removeCallbacks(closeTask);
        bg.removeCallbacks(idleTask);
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(signalTimeoutTask);
        panel.animate().cancel();
        Ui.cancelAnim(cover);
        if (reversing) {
            resetCover();
            if (panel.getVisibility() != View.VISIBLE) {
                panel.setTranslationX(slideOffset());
                video.setVisibility(videoVisibility(true));
                panel.setVisibility(View.VISIBLE);
            } else {
                video.setVisibility(videoVisibility(true));
            }
            panel.animate().translationX(0f).setDuration(420)
                    .setInterpolator(Ui.POP).withEndAction(null).start();
            open();
        } else {
            bg.removeCallbacks(retryOpenTask);
            if (shouldHideImmediately(paused, panel.isShown())) {
                hidePanelNow();
                bg.post(idleTask);
                bg.post(closeTask);
            } else {
                panel.animate().translationX(slideOffset()).setDuration(300)
                        .setInterpolator(Ui.IN).withEndAction(() -> {
                            if (!active) hidePanelNow();
                        }).start();
                // Stop GPU work once slid off-screen, and defer camera release until all animations settle
                bg.postDelayed(idleTask, 350);
                bg.postDelayed(closeTask, 2000);
                panel.postDelayed(hideTask, 450);
            }
        }
    }

    void pause() {
        paused = true;
        session++;
        panel.removeCallbacks(signalTimeoutTask);
        cover.stopSpinner();
        bg.removeCallbacks(retryOpenTask);
        if (shouldHideOnLifecycle(active)) hidePanelNow();
        bg.post(closeTask);
    }

    void resume() {
        paused = false;
        if (active) {
            resetCover();
            open();
        } else if (shouldHideOnLifecycle(active)) {
            hidePanelNow();
        }
    }

    void destroy() {
        active = false;
        video.getHolder().removeCallback(this);
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(signalTimeoutTask);
        panel.animate().cancel();
        Ui.cancelAnim(cover);
        Ui.cancelAnim(chrome);
        cover.cancelChildren();
        bg.removeCallbacksAndMessages(null);
        bg.post(closeTask);
        bg.post(picture::release);
        thread.quitSafely();
    }

    private boolean fullSized;

    /** Ensures the reverse camera panel and SurfaceView always fill the entire screen. */
    void ensureFullScreen() {
        if (fullSized) return;
        fullSized = true;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        if (lp != null) {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.setMargins(0, 0, 0, 0);
            panel.setLayoutParams(lp);
        }
        FrameLayout.LayoutParams inner = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (inner != null) {
            inner.width = FrameLayout.LayoutParams.MATCH_PARENT;
            inner.height = FrameLayout.LayoutParams.MATCH_PARENT;
            inner.setMargins(0, 0, 0, 0);
            video.setLayoutParams(inner);
        }
        panel.setContentDescription("Rear camera");
        bg.post(() -> picture.setBackground(FULL_BG));
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder;
        Surface window = holder.getSurface();
        int w = video.getWidth();
        int h = video.getHeight();
        bg.post(() -> {
            if (window.isValid()) picture.attach(window, w, h);
        });
        if (active) open();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        bg.post(() -> picture.resize(width, height));
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surface = null;
        session++;
        panel.removeCallbacks(signalTimeoutTask);
        if (active) resetCover();
        CountDownLatch done = new CountDownLatch(1);
        if (!bg.post(() -> {
            try {
                // Detach EGLSurface synchronously (<1 ms) so the destroyed window is never drawn to,
                // then release the Camera HAL asynchronously without blocking the main thread.
                picture.detach();
            } finally {
                done.countDown();
            }
            closeCamera();
        })) return;
        try {
            done.await(1, TimeUnit.SECONDS); // the surface must not be drawn to once we return
        } catch (InterruptedException ignored) {}
    }

    private void resetCover() {
        revealed = false;
        uiState = STATE_STARTING;
        Ui.cancelAnim(cover);
        cover.setState(STATE_STARTING, false);
        if (paused) cover.stopSpinner();
        cover.setAlpha(1f);
        cover.setVisibility(View.VISIBLE);
        chrome.setState(STATE_STARTING, false);
    }

    private void open() {
        if (surface == null || paused) return;
        int next = ++session;
        lastFrameMs = 0;
        panel.removeCallbacks(signalTimeoutTask);
        panel.postDelayed(signalTimeoutTask, HOLD_MS);
        bg.post(() -> {
            if (next != session) return;
            cameraSession = next;
            openAttempts = 0;
            bg.removeCallbacks(retryOpenTask);
            hasGoodRows = false;
            lostAtMs = 0;
            offscreenIdle = false;
            bgReportedState = STATE_STARTING;
            picture.resetFrameState();
            openCamera();
        });
    }

    private void onSignalTimeout() {
        if (!active || paused || surface == null) return;
        long frame = lastFrameMs;
        long age = SystemClock.uptimeMillis() - frame;
        if (frame == 0 || age >= HOLD_MS) {
            setUiState(STATE_NO_SIGNAL);
            // A frame racing this timeout may have suppressed its unchanged LIVE report.
            // Reconcile on the camera thread, even if that was the last frame delivered.
            int source = session;
            bg.post(() -> {
                if (source != session || source != cameraSession) return;
                int latest = bgReportedState;
                bgReportedState = STATE_NO_SIGNAL;
                if (lastFrameMs != frame && latest != STATE_STARTING) reportState(latest);
            });
        }
        // A HAL that stops delivering frames must never leave a frozen picture labelled live.
        panel.postDelayed(signalTimeoutTask, frame == 0 || age >= HOLD_MS ? HOLD_MS : HOLD_MS - age);
    }

    private void reportState(int state) {
        if (bgReportedState == state) return;
        bgReportedState = state;
        int source = cameraSession;
        panel.post(() -> {
            if (source == session && !paused) setUiState(state);
        });
    }

    private void setUiState(int next) {
        if (!active) return;
        if (uiState == next && (next != STATE_LIVE || revealed)) return;
        uiState = next;
        chrome.setState(next, true);
        if (!isCoverVisible(next)) {
            if (!revealed) {
                revealed = true;
                cover.setState(next, true);
                Ui.fade(cover, false, 220L);
            }
        } else {
            boolean wasRevealed = revealed || cover.getVisibility() != View.VISIBLE;
            revealed = false;
            cover.setState(next, !wasRevealed);
            if (wasRevealed) {
                Ui.fade(cover, true, 220L);
            }
        }
    }

    /** Runs on {@link #bg} for every zero-copy hardware camera frame. */
    private void onFrameAvailable(SurfaceTexture st) {
        if (st != cameraTexture || !picture.attached()) return;
        if (!picture.latchFrame(st)) return;
        if (paused || (active ? cameraSession != session : offscreenIdle)) return;
        long now = SystemClock.uptimeMillis();
        if (lastFrameMs != 0 && now - lastFrameMs >= HOLD_MS) {
            bgReportedState = STATE_STARTING;
            hasGoodRows = false;
            lostAtMs = 0;
        }
        lastFrameMs = now;
        boolean probed = picture.probe(probePixels);
        if (!probed) {
            picture.drawCurrentFrame(true);
            reportState(STATE_LIVE);
            return;
        }

        int sum = 0;
        int gone = 0;
        for (int y = 0; y < ROWS; y++) {
            int rowOff = y * COLUMNS * 4;
            int total = 0;
            int brightest = 0;
            for (int x = 0; x < COLUMNS; x++) {
                int p = rowOff + x * 4;
                int r = probePixels.get(p) & 0xff;
                int g = probePixels.get(p + 1) & 0xff;
                int b = probePixels.get(p + 2) & 0xff;
                int luma = (77 * r + 150 * g + 29 * b) >> 8;
                total += luma;
                if (luma > brightest) brightest = luma;
            }
            int avg = total / COLUMNS;
            probeRows[y] = avg;
            sum += avg;
            // Lit a moment ago and nothing at all now: no scene does that, a dying signal does
            if (hasGoodRows && goodRows[y] > DEAD + 10 && brightest <= DEAD) gone++;
        }

        boolean lost = sum < ROWS * BLACK || gone >= 2;
        if (!lost) {
            System.arraycopy(probeRows, 0, goodRows, 0, ROWS);
            hasGoodRows = true;
            lostAtMs = 0;
            picture.drawCurrentFrame(true);
            reportState(STATE_LIVE);
        } else {
            if (lostAtMs == 0) lostAtMs = now;
            boolean expired = active && (now - lostAtMs > HOLD_MS);
            if (expired) {
                // Never hold a frozen frame indefinitely while reversing: show incoming frames with a warning
                picture.drawCurrentFrame(false);
                reportState(STATE_SIGNAL_LOST);
            } else {
                // Track a brief hold internally without changing the camera HUD.
                if (active && hasGoodRows) reportState(STATE_HELD);
                picture.markLastFrameInvalid();
            }
        }
    }

    private void openCamera() {
        if (!active || paused || cameraSession != session || !picture.attached()) return;
        if (camera != null) {
            return;
        }
        try {
            Camera cam = Camera.open(0);
            camera = cam;
            Camera.Parameters params = cam.getParameters();
            Camera.Size best = pickSize(params.getSupportedPreviewSizes());
            if (best != null) {
                params.setPreviewSize(best.width, best.height);
                cam.setParameters(params);
            }
            applyBestFpsRange(cam);
            Camera.Size size = cam.getParameters().getPreviewSize();
            previewW = size.width;
            previewH = size.height;
            picture.setSourceSize(previewW, previewH);

            cameraTexture = new SurfaceTexture(picture.oesTexture());
            cameraTexture.setDefaultBufferSize(previewW, previewH);
            cameraTexture.setOnFrameAvailableListener(this::onFrameAvailable, bg);
            cam.setPreviewTexture(cameraTexture);
            cam.startPreview();
            openAttempts = 0;
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "Failed to open reverse camera (attempt " + openAttempts + ")", e);
            closeCamera();
            if (active && !paused && cameraSession == session && picture.attached() && openAttempts < 8) {
                openAttempts++;
                bg.removeCallbacks(retryOpenTask);
                bg.postDelayed(retryOpenTask, 250L);
            } else {
                reportState(STATE_NO_SIGNAL);
            }
        }
    }

    private void applyBestFpsRange(Camera cam) {
        try {
            Camera.Parameters params = cam.getParameters();
            List<int[]> ranges = params.getSupportedPreviewFpsRange();
            if (ranges == null || ranges.isEmpty()) return;
            int[] best = null;
            for (int[] r : ranges) {
                if (r == null || r.length < 2) continue;
                if (best == null || r[1] > best[1] || (r[1] == best[1] && r[0] > best[0])) {
                    best = r;
                }
            }
            if (best != null) {
                params.setPreviewFpsRange(best[0], best[1]);
                cam.setParameters(params);
            }
        } catch (RuntimeException ignored) {
            // Some Allwinner TVD HALs lock FPS in hardware; keep default preview size params.
        }
    }

    private void closeCamera() {
        if (cameraTexture != null) {
            try {
                cameraTexture.setOnFrameAvailableListener(null);
            } catch (RuntimeException ignored) {}
        }
        if (camera != null) {
            try {
                camera.stopPreview();
            } catch (RuntimeException ignored) {}
            try {
                camera.release();
            } catch (RuntimeException ignored) {}
            camera = null;
        }
        if (cameraTexture != null) {
            cameraTexture.release();
            cameraTexture = null;
        }
        hasGoodRows = false;
        lostAtMs = 0;
        bgReportedState = STATE_STARTING;
        picture.resetFrameState();
    }

    private static Camera.Size pickSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size bestUnderHd = null;
        long bestArea = -1;
        for (Camera.Size s : sizes) {
            if (s.width == 1280 && s.height == 720) return s;
            if (s.width <= 1280 && s.height <= 720) {
                long area = (long) s.width * s.height;
                if (area > bestArea) {
                    bestArea = area;
                    bestUnderHd = s;
                }
            }
        }
        return bestUnderHd != null ? bestUnderHd : sizes.get(0);
    }

    /**
     * Opaque cover shown while loading (animated spinner only) or when no signal is present
     * (distinct text-free glyph). Dark incoming frames show the video with a warning pill instead.
     */
    private static final class StatusOverlay extends FrameLayout {
        private final LoadingSpinnerView spinner;
        private final NoSignalView noSignal;

        StatusOverlay(Context context) {
            super(context);
            setBackgroundColor(FULL_BG);
            forceHasOverlappingRendering(false);

            spinner = new LoadingSpinnerView(context);
            FrameLayout.LayoutParams spinnerLp = new FrameLayout.LayoutParams(
                    LoadingSpinnerView.SIZE, LoadingSpinnerView.SIZE, Gravity.CENTER);
            addView(spinner, spinnerLp);

            noSignal = new NoSignalView(context);
            noSignal.setVisibility(GONE);
            FrameLayout.LayoutParams noSigLp = new FrameLayout.LayoutParams(
                    NoSignalView.SIZE, NoSignalView.SIZE, Gravity.CENTER);
            addView(noSignal, noSigLp);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            if (!isVisible) spinner.setRunning(false);
        }

        void stopSpinner() {
            spinner.setRunning(false);
        }

        void cancelChildren() {
            Ui.cancelAnim(spinner);
            Ui.cancelAnim(noSignal);
            stopSpinner();
        }

        void setState(int state, boolean animate) {
            if (isSpinnerVisible(state)) {
                spinner.setRunning(true);
                if (animate) {
                    Ui.popIn(spinner, 200L);
                    Ui.popOut(noSignal, Ui.DUR_EXIT);
                } else {
                    Ui.cancelAnim(spinner);
                    spinner.setAlpha(1f);
                    spinner.setScaleX(1f);
                    spinner.setScaleY(1f);
                    spinner.setTranslationY(0f);
                    spinner.setVisibility(VISIBLE);
                    Ui.hideNow(noSignal);
                }
            } else if (isNoSignalVisible(state)) {
                if (animate) {
                    Ui.popOut(spinner, 180L);
                    Ui.popIn(noSignal, 260L);
                } else {
                    spinner.setRunning(false);
                    Ui.hideNow(spinner);
                    Ui.cancelAnim(noSignal);
                    noSignal.setAlpha(1f);
                    noSignal.setScaleX(1f);
                    noSignal.setScaleY(1f);
                    noSignal.setTranslationY(0f);
                    noSignal.setVisibility(VISIBLE);
                }
            } else if (!animate) {
                spinner.setRunning(false);
            }
        }
    }

    /** Smooth 60 fps rotating arc shown only while the camera feed is starting up. */
    private static final class LoadingSpinnerView extends View {
        static final int SIZE = 56;
        private static final float STROKE_WIDTH = 6f;
        private static final long PERIOD_MS = 850L;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private boolean running, attached, viewVisible, choreoActive;
        private long startMs;
        private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (!choreoActive || !running || !attached || !viewVisible) {
                    choreoActive = false;
                    return;
                }
                long elapsed = SystemClock.uptimeMillis() - startMs;
                setRotation((elapsed % PERIOD_MS) * (360f / PERIOD_MS));
                Choreographer.getInstance().postFrameCallback(this);
            }
        };

        LoadingSpinnerView(Context context) {
            super(context);
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(STROKE_WIDTH);
            trackPaint.setColor(Theme.alpha(Theme.NIGHT.ink, 0.12f));

            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(STROKE_WIDTH);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void setRunning(boolean on) {
            if (running == on) {
                if (!on && getRotation() != 0f) setRotation(0f);
                return;
            }
            running = on;
            if (attached) viewVisible = isShown() && getWindowVisibility() == VISIBLE;
            syncAnim();
        }

        private void syncAnim() {
            boolean live = running && attached && viewVisible;
            if (live == choreoActive) return;
            choreoActive = live;
            Choreographer ch = Choreographer.getInstance();
            ch.removeFrameCallback(frame);
            if (live) {
                startMs = SystemClock.uptimeMillis();
                ch.postFrameCallback(frame);
            } else if (!running && getRotation() != 0f) {
                setRotation(0f);
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            viewVisible = isShown() && getWindowVisibility() == VISIBLE;
            syncAnim();
        }

        @Override public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            viewVisible = isVisible;
            if (!isVisible && getVisibility() == GONE) running = false;
            syncAnim();
        }

        @Override protected void onDetachedFromWindow() {
            attached = false;
            viewVisible = false;
            syncAnim();
            super.onDetachedFromWindow();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            float cx = w * 0.5f, cy = h * 0.5f;
            float r = Math.min(w, h) * 0.5f - 6f;
            arcBounds.set(cx - r, cy - r, cx + r, cy + r);
            int ink = Theme.NIGHT.ink;
            arcPaint.setShader(new SweepGradient(cx, cy,
                    new int[]{0x00F5F5F7, 0x00F5F5F7, Theme.alpha(ink, 0.35f), ink, ink},
                    new float[]{0f, 0.08f, 0.45f, 0.88f, 1f}));
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            float r = Math.min(getWidth(), getHeight()) * 0.5f - 6f;
            c.drawCircle(cx, cy, r, trackPaint);
            c.drawArc(arcBounds, 28f, 290f, false, arcPaint);
        }
    }

    /** Distinct, text-free amber no-signal camera glyph shown when no feed is available. */
    private static final class NoSignalView extends View {
        static final int SIZE = 120;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF body = new RectF();
        private final Path lens = new Path();
        private final int badgeFill;
        private final int badgeBorder;

        NoSignalView(Context context) {
            super(context);
            int amber = Theme.NIGHT.amber;
            badgeFill = Theme.over(Theme.alpha(amber, 0.12f), FULL_BG);
            badgeBorder = Theme.alpha(amber, 0.30f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            float cx = w * 0.5f, cy = h * 0.5f;
            body.set(cx - 21f, cy - 11f, cx + 6f, cy + 11f);
            lens.reset();
            lens.moveTo(cx + 6f, cy - 5f);
            lens.lineTo(cx + 18f, cy - 10f);
            lens.lineTo(cx + 18f, cy + 10f);
            lens.lineTo(cx + 6f, cy + 5f);
            lens.close();
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            int amber = Theme.NIGHT.amber;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeFill);
            c.drawCircle(cx, cy, 44f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(badgeBorder);
            c.drawCircle(cx, cy, 43.25f, paint);

            paint.setStrokeWidth(2.8f);
            paint.setColor(amber);
            c.drawRoundRect(body, 5f, 5f, paint);
            c.drawPath(lens, paint);

            paint.setStrokeWidth(7f);
            paint.setColor(badgeFill);
            c.drawLine(cx - 19f, cy + 19f, cx + 19f, cy - 19f, paint);

            paint.setStrokeWidth(3f);
            paint.setColor(amber);
            c.drawLine(cx - 19f, cy + 19f, cx + 19f, cy - 19f, paint);
        }
    }

    /** Compact top-left warning pill shown only for stale or low-visibility frames. */
    private static final class CameraChromeView extends View {
        static final int MAX_W = 200;
        static final int HEIGHT = 34;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint compact = Ui.text(Ui.MEDIUM, 14);
        private Theme theme = Theme.DAY;
        private int state = STATE_STARTING;
        private boolean shown;

        CameraChromeView(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
            setVisibility(GONE);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void setNight(boolean night) {
            if (theme.night == night) return;
            theme = Theme.of(night);
            if (shown) invalidate();
        }

        void setState(int next, boolean animate) {
            boolean want = warningLabel(next) != null;
            boolean changed = state != next;
            // Keep drawing the outgoing warning until popOut finishes.
            if (want) state = next;
            if (!want) {
                if (shown || getVisibility() != GONE) {
                    shown = false;
                    if (animate) Ui.popOut(this, Ui.DUR_EXIT);
                    else Ui.hideNow(this);
                }
                return;
            }
            if (changed) invalidate();
            if (!shown || getVisibility() != VISIBLE) {
                shown = true;
                if (animate) {
                    Ui.popIn(this, 220L);
                } else {
                    Ui.cancelAnim(this);
                    setAlpha(1f);
                    setScaleX(1f);
                    setScaleY(1f);
                    setTranslationY(0f);
                    setVisibility(VISIBLE);
                }
            }
        }

        @Override protected void onDraw(Canvas c) {
            String text = warningLabel(state);
            if (text == null) return;
            float cy = getHeight() * 0.5f;
            float width = compact.measureText(text) + 49f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xD4111317);
            c.drawRoundRect(0f, cy - 17f, width, cy + 17f, 17f, 17f, paint);

            int color = Theme.NIGHT.amber;
            float x = 19f;
            paint.setColor(Theme.alpha(color, .18f));
            c.drawCircle(x, cy, 7f, paint);
            paint.setColor(color);
            c.drawCircle(x, cy, 4f, paint);
            compact.setColor(color);
            c.drawText(text, 36f, cy + 5f, compact);
        }
    }
}
