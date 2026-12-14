package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextPaint;
import android.util.Log;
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
 * ({@code GL_TEXTURE_EXTERNAL_OES}) rendered by {@link CameraPicture} with exact {@code FIT_CENTER}
 * aspect ratio (never stretched, never cropped).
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

    private static final int STATE_STARTING = 0;
    private static final int STATE_LIVE = 1;
    private static final int STATE_NO_SIGNAL = 2;
    private static final int STATE_SIGNAL_LOST = 3;
    private static final int STATE_HELD = 4;

    private final FrameLayout panel; // what slides in and out
    private final SurfaceView video;
    private final StatusOverlay cover; // covers the video while starting or when camera has no feed
    private final CameraChromeView chrome; // full-screen status pill HUD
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
        panel.addView(chrome);
        panel.setVisibility(View.GONE);
        // Absorb touches while full-screen reversing so views underneath are not clicked.
        panel.setClickable(true);
        panel.setSoundEffectsEnabled(false);
        panel.setContentDescription("Rear camera");
        bg.post(() -> picture.setBackground(FULL_BG));
        hideTask = () -> {
            if (!active) panel.setVisibility(View.GONE);
        };
    }

    private float slideOffset() {
        int w = panel.getWidth();
        return (w > 0 ? w : slidePx) + 4f;
    }

    View view() {
        return panel;
    }

    /** The corners and border adapt to the page's day/night palette. */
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
        cover.animate().cancel();
        if (reversing) {
            resetCover();
            if (panel.getVisibility() != View.VISIBLE) {
                panel.setTranslationX(slideOffset());
                panel.setVisibility(View.VISIBLE);
            }
            panel.animate().translationX(0f).setDuration(420)
                    .setInterpolator(Ui.POP).withEndAction(null).start();
            open();
        } else {
            bg.removeCallbacks(retryOpenTask);
            panel.animate().translationX(slideOffset()).setDuration(300)
                    .setInterpolator(Ui.IN).withEndAction(() -> {
                        if (!active) {
                            panel.setVisibility(View.GONE);
                            panel.setTranslationX(0f);
                        }
                    }).start();
            // Stop GPU work once slid off-screen, and defer camera release until all animations settle
            bg.postDelayed(idleTask, 350);
            bg.postDelayed(closeTask, 2000);
            panel.postDelayed(hideTask, 2200);
        }
    }

    void pause() {
        paused = true;
        session++;
        panel.removeCallbacks(signalTimeoutTask);
        bg.removeCallbacks(retryOpenTask);
        bg.post(closeTask);
    }

    void resume() {
        paused = false;
        if (active) {
            resetCover();
            open();
        }
    }

    void destroy() {
        active = false;
        video.getHolder().removeCallback(this);
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(signalTimeoutTask);
        panel.animate().cancel();
        cover.animate().cancel();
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
                closeCamera();
                picture.detach();
            } finally {
                done.countDown();
            }
        })) return;
        try {
            done.await(1, TimeUnit.SECONDS); // the surface must not be drawn to once we return
        } catch (InterruptedException ignored) {}
    }

    private void resetCover() {
        revealed = false;
        uiState = STATE_STARTING;
        cover.animate().cancel();
        cover.setState(STATE_STARTING);
        cover.setAlpha(1f);
        cover.setVisibility(View.VISIBLE);
        chrome.setState(STATE_STARTING);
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
        chrome.setState(next);
        if (next == STATE_LIVE || next == STATE_SIGNAL_LOST || next == STATE_HELD) {
            if (!revealed) {
                revealed = true;
                cover.animate().cancel();
                cover.animate().alpha(0f).setDuration(220).setInterpolator(Ui.OUT).withLayer()
                        .withEndAction(() -> {
                            if (revealed) cover.setVisibility(View.GONE);
                        }).start();
            }
        } else {
            revealed = false;
            cover.animate().cancel();
            cover.setState(next);
            cover.setAlpha(1f);
            cover.setVisibility(View.VISIBLE);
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
                // Keep the startup cover until a good frame. Never label a held picture as live.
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

    /** Opaque until the first usable picture. Dark incoming frames get a warning instead. */
    private static final class StatusOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint title = Ui.text(Ui.BOLD, 21);
        private final TextPaint detail = Ui.text(Ui.REGULAR, 15);
        private boolean unavailable;

        StatusOverlay(Context context) {
            super(context);
            title.setTextAlign(Paint.Align.CENTER);
            title.setColor(Theme.NIGHT.ink);
            detail.setTextAlign(Paint.Align.CENTER);
            detail.setColor(0xFFBEC1C9);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(2.5f);
        }

        void setState(int state) {
            unavailable = state == STATE_NO_SIGNAL;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(FULL_BG);
            float x = getWidth() * .5f, y = getHeight() * .5f - 32;
            int color = unavailable ? Theme.NIGHT.amber : Theme.NIGHT.ghost;

            // Lens in a viewfinder. The slash also identifies an unavailable camera without colour.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.alpha(color, .11f));
            c.drawCircle(x, y, 34, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(color);
            drawCorners(c, paint, x, y, 14, 7);
            c.drawCircle(x, y, 7.5f, paint);
            if (unavailable) {
                c.drawLine(x - 16, y + 16, x + 16, y - 16, paint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(x, y, 3, paint);
            }
            c.drawText(unavailable ? "No camera signal" : "Starting camera…", x, y + 68, title);
            if (unavailable) c.drawText("Check the rear camera connection", x, y + 94, detail);
        }
    }

    /** Positive arms point in from the corners of a box. Negative arms make the collapse glyph. */
    private static void drawCorners(Canvas c, Paint paint, float x, float y, float radius, float arm) {
        for (int i = -1; i <= 1; i += 2) {
            for (int j = -1; j <= 1; j += 2) {
                float cx = x + i * radius, cy = y + j * radius;
                c.drawLine(cx, cy, cx - i * arm, cy, paint);
                c.drawLine(cx, cy, cx, cy - j * arm, paint);
            }
        }
    }

    /** Static full-screen HUD status pill. */
    private static final class CameraChromeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint compact = Ui.text(Ui.MEDIUM, 14);
        private Theme theme = Theme.DAY;
        private int state = STATE_STARTING;

        CameraChromeView(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setNight(boolean night) {
            if (theme.night == night) return;
            theme = Theme.of(night);
            invalidate();
        }

        void setState(int next) {
            if (state == next) return;
            state = next;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            boolean warning = state == STATE_HELD || state == STATE_SIGNAL_LOST;
            drawStatus(c, 16, 32, warning);
        }

        private void drawStatus(Canvas c, float left, float cy, boolean warning) {
            String text = state == STATE_HELD ? "Image paused"
                    : state == STATE_SIGNAL_LOST ? "Low visibility" : "Rear";
            Theme palette = Theme.NIGHT;
            drawCapsule(c, left, cy, compact.measureText(text) + 49, 0xD4111317);
            left += 12;
            int color = state == STATE_LIVE ? palette.green : state == STATE_STARTING
                    ? palette.ink2 : palette.amber;
            float x = left + 7;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.alpha(color, .18f));
            c.drawCircle(x, cy, 7, paint);
            paint.setColor(color);
            c.drawCircle(x, cy, 4, paint);
            compact.setColor(warning ? color : palette.ink);
            c.drawText(text, left + 24, cy + 5, compact);
        }

        private void drawCapsule(Canvas c, float x, float cy, float width, int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            c.drawRoundRect(x, cy - 17, x + width, cy + 17, 17, 17, paint);
        }
    }
}
