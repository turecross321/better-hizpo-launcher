package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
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
 * The rear-view camera (Camera 0), beside the car or full screen after a tap, at the place the
 * camera card is laid out.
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

    private static final int CARD_BG = 0xFF0D0F12;
    private static final int FULL_BG = 0xFF000000;

    private static final int STATE_STARTING = 0;
    private static final int STATE_LIVE = 1;
    private static final int STATE_NO_SIGNAL = 2;
    private static final int STATE_SIGNAL_LOST = 3;
    private static final int STATE_HELD = 4;
    private static final int CARD_INSET = 1; // SurfaceView can overshoot its hole by one pixel

    private final FrameLayout panel; // what slides in and out
    private final SurfaceView video;
    private final StatusOverlay cover; // covers the video while starting or when camera has no feed
    private final CameraChromeView chrome; // rounded card mask, hairlines, and framing chrome
    private final float slidePx;
    private final HandlerThread thread = new HandlerThread("ReverseCamera", Process.THREAD_PRIORITY_DISPLAY);
    private final Handler bg;

    // Main thread
    private SurfaceHolder surface;
    private volatile boolean active;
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
    private volatile int framesReceived;

    private int openAttempts;
    private final Runnable closeTask = this::closeCamera;
    private final Runnable retryOpenTask = this::openCamera;
    private final Runnable idleTask = () -> offscreenIdle = true;
    private final Runnable signalTimeoutTask = this::onSignalTimeout;
    private final Runnable showLiveTask = () -> setUiState(STATE_LIVE);
    private final Runnable showHeldTask = () -> setUiState(STATE_HELD);
    private final Runnable showSignalLostTask = () -> setUiState(STATE_SIGNAL_LOST);
    private final Runnable showNoSignalTask = () -> setUiState(STATE_NO_SIGNAL);
    private final Runnable hideTask;

    ReverseCamera(Context context, Runnable onTap) {
        thread.start();
        bg = new Handler(thread.getLooper());
        float density = context.getResources().getDisplayMetrics().density;
        slidePx = 740f * density;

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
        panel.setOnClickListener(v -> onTap.run());
        hideTask = () -> panel.setVisibility(View.GONE);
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
        bg.removeCallbacks(closeTask);
        bg.removeCallbacks(idleTask);
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(signalTimeoutTask);
        panel.animate().cancel();
        cover.animate().cancel();
        // The car makes way for this slide, see CarStageView
        if (reversing) {
            revealed = false;
            uiState = STATE_STARTING;
            cover.setState(STATE_STARTING);
            cover.setAlpha(1f);
            cover.setVisibility(View.VISIBLE);
            chrome.setState(STATE_STARTING);
            panel.setTranslationX(slidePx);
            panel.setVisibility(View.VISIBLE);
            panel.animate().translationX(0f).setDuration(450)
                    .setInterpolator(Ui.POP).start();
            framesReceived = 0;
            bg.post(() -> { // the camera may still be open from just now
                openAttempts = 0;
                bg.removeCallbacks(retryOpenTask);
                hasGoodRows = false;
                lostAtMs = 0;
                offscreenIdle = false;
                bgReportedState = STATE_STARTING;
                picture.resetFrameState();
            });
            open();
        } else {
            bg.removeCallbacks(retryOpenTask);
            panel.animate().translationX(slidePx).setDuration(300)
                    .setInterpolator(Ui.IN).start();
            // Stop GPU work once slid off-screen, and defer camera release until all animations settle
            bg.postDelayed(idleTask, 350);
            bg.postDelayed(closeTask, 2000);
            panel.postDelayed(hideTask, 2200);
        }
    }

    void pause() {
        bg.post(closeTask);
    }

    void resume() {
        if (active) open();
    }

    void destroy() {
        active = false;
        bg.removeCallbacksAndMessages(null);
        bg.post(closeTask);
        bg.post(picture::release);
        thread.quitSafely();
    }

    private int lastL = -1, lastT = -1, lastW = -1, lastH = -1;
    private boolean lastFull;

    void setRect(int left, int top, int width, int height, boolean full) {
        if (left == lastL && top == lastT && width == lastW && height == lastH && full == lastFull) return;
        lastL = left;
        lastT = top;
        lastW = width;
        lastH = height;
        lastFull = full;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        lp.width = Math.max(1, width);
        lp.height = Math.max(1, height);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setMargins(left, top, 0, 0);
        panel.setLayoutParams(lp);
        // Full screen has no hole to overshoot, and the gap would show the page behind as white lines
        FrameLayout.LayoutParams inner = (FrameLayout.LayoutParams) video.getLayoutParams();
        int inset = full ? 0 : CARD_INSET;
        inner.setMargins(inset, 0, inset, 0);
        video.setLayoutParams(inner);
        panel.setContentDescription(full ? "Rear camera, exit full screen" : "Rear camera, expand to full screen");
        cover.setFull(full);
        chrome.setFull(full);
        int bgColor = full ? FULL_BG : CARD_BG;
        bg.post(() -> picture.setBackground(bgColor));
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
        CountDownLatch done = new CountDownLatch(1);
        bg.post(() -> {
            closeCamera();
            picture.detach();
            done.countDown();
        });
        try {
            done.await(1, TimeUnit.SECONDS); // the surface must not be drawn to once we return
        } catch (InterruptedException ignored) {}
    }

    private void open() {
        if (surface == null) return;
        panel.removeCallbacks(signalTimeoutTask);
        panel.postDelayed(signalTimeoutTask, HOLD_MS);
        bg.post(this::openCamera);
    }

    private void onSignalTimeout() {
        if (!active || revealed) return;
        if (framesReceived == 0) {
            setUiState(STATE_NO_SIGNAL);
        } else {
            // Frames are arriving but all black: reveal live feed (in case it is simply dark) with a visibility warning
            setUiState(STATE_SIGNAL_LOST);
        }
    }

    private void setUiState(int next) {
        if (!active) return;
        if (uiState == next && (next != STATE_LIVE || revealed)) return;
        uiState = next;
        chrome.setState(next);
        if (next == STATE_LIVE || next == STATE_SIGNAL_LOST || next == STATE_HELD) {
            panel.removeCallbacks(signalTimeoutTask);
            if (!revealed) {
                revealed = true;
                cover.animate().cancel();
                cover.animate().alpha(0f).setDuration(220).setInterpolator(Ui.OUT)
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
        if (!active && offscreenIdle) return;

        framesReceived++;
        boolean probed = picture.probe(probePixels);
        if (!probed) {
            if (bgReportedState != STATE_LIVE) {
                bgReportedState = STATE_LIVE;
                panel.post(showLiveTask);
            }
            picture.drawCurrentFrame(true);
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
        long now = SystemClock.uptimeMillis();
        if (!lost) {
            if (!hasGoodRows || bgReportedState != STATE_LIVE) {
                bgReportedState = STATE_LIVE;
                panel.post(showLiveTask);
            }
            System.arraycopy(probeRows, 0, goodRows, 0, ROWS);
            hasGoodRows = true;
            lostAtMs = 0;
            picture.drawCurrentFrame(true);
        } else {
            if (lostAtMs == 0) lostAtMs = now;
            boolean expired = active && (now - lostAtMs > HOLD_MS);
            if (expired) {
                // Never hold a frozen frame indefinitely while reversing: show incoming frames with a warning
                if (bgReportedState != STATE_SIGNAL_LOST) {
                    bgReportedState = STATE_SIGNAL_LOST;
                    panel.post(showSignalLostTask);
                }
                picture.drawCurrentFrame(false);
            } else {
                // Keep the startup cover until a good frame. Never label a held picture as live.
                if (active && hasGoodRows && bgReportedState != STATE_HELD) {
                    bgReportedState = STATE_HELD;
                    panel.post(showHeldTask);
                }
                picture.markLastFrameInvalid();
            }
        }
    }

    private void openCamera() {
        if (!active || !picture.attached()) return;
        if (camera != null) {
            int w = previewW, h = previewH;
            if (w > 0 && h > 0) panel.post(() -> chrome.setVideoSize(w, h));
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
            int w = previewW, h = previewH;
            panel.post(() -> chrome.setVideoSize(w, h));

            cameraTexture = new SurfaceTexture(picture.oesTexture());
            cameraTexture.setDefaultBufferSize(previewW, previewH);
            cameraTexture.setOnFrameAvailableListener(this::onFrameAvailable, bg);
            cam.setPreviewTexture(cameraTexture);
            cam.startPreview();
            openAttempts = 0;
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "Failed to open reverse camera (attempt " + openAttempts + ")", e);
            closeCamera();
            if (active && picture.attached() && openAttempts < 8) {
                openAttempts++;
                bg.removeCallbacks(retryOpenTask);
                bg.postDelayed(retryOpenTask, 250L);
            } else {
                bgReportedState = STATE_NO_SIGNAL;
                panel.post(showNoSignalTask);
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
        private boolean unavailable, full;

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

        void setFull(boolean full) {
            this.full = full;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(full ? FULL_BG : CARD_BG);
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

    /** Static HUD. Its measurements use the renderer's exact viewport, including the surface inset. */
    private static final class CameraChromeView extends View {
        private static final int RADIUS = 22;
        private static final String EXPAND = "Tap to expand";
        private static final String EXIT = "Exit full screen";
        private static final String REMINDER = "Check your surroundings";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mask = new Path();
        private final TextPaint heading = Ui.text(Ui.BOLD, 19, -.01f);
        private final TextPaint compact = Ui.text(Ui.MEDIUM, 14);
        private final TextPaint action = Ui.text(Ui.MEDIUM, 14);
        private final TextPaint footer = Ui.text(Ui.MEDIUM, 14);
        private final int[] fit = new int[4];
        private final float expandW = action.measureText(EXPAND);
        private final float exitW = action.measureText(EXIT);
        private final float reminderW = footer.measureText(REMINDER);
        private Theme theme = Theme.DAY;
        private boolean full;
        private int state = STATE_STARTING;
        private int videoW, videoH;
        private int radius;

        CameraChromeView(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setNight(boolean night) {
            if (theme.night == night) return;
            theme = Theme.of(night);
            invalidate();
        }

        void setFull(boolean f) {
            if (full == f) return;
            full = f;
            updateFrame();
        }

        void setState(int next) {
            if (state == next) return;
            state = next;
            invalidate();
        }

        void setVideoSize(int w, int h) {
            if (videoW == w && videoH == h) return;
            videoW = w;
            videoH = h;
            updateFrame();
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            updateFrame();
        }

        private void updateFrame() {
            int w = getWidth(), h = getHeight();
            if (w == 0 || h == 0) return;
            int inset = full ? 0 : CARD_INSET;
            // Keep the placeholder stable for the preferred 720p source until the HAL reports its size.
            CameraPicture.computeFitRect(videoW > 0 ? videoW : 1280, videoH > 0 ? videoH : 720,
                    w - inset * 2, h, fit);
            fit[0] += inset;
            // Only mask spare matte. A frame matching the surface exactly keeps square corners.
            radius = full ? 0 : Math.min(RADIUS, Math.max(fit[0], fit[1]));
            mask.rewind();
            if (radius > 1) {
                mask.addRect(0, 0, w, h, Path.Direction.CW);
                mask.addRoundRect(0, 0, w, h, radius, radius, Path.Direction.CCW);
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            int top = fit[1], bottom = top + fit[3];
            boolean bands = !full && top >= 20;
            boolean roomy = bands && top >= 50;
            boolean warning = state == STATE_HELD || state == STATE_SIGNAL_LOST;
            // On a 4:3 full-screen feed, put both controls entirely in the side mattes.
            boolean sides = full && fit[0] >= 100;
            if (bands) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.surface);
                c.drawRect(0, 0, w, top, paint);
                c.drawRect(0, bottom, w, h, paint);
                drawFooter(c, w * .5f, bottom, h, roomy);
            }

            float cy = bands ? top * .5f : 32;
            float edge = bands ? 24 : 16;
            drawStatus(c, edge, cy, bands, roomy, warning);
            drawAction(c, w - edge, cy, bands, roomy, sides);

            if (!full) drawFrame(c, w, h);
        }

        private void drawStatus(Canvas c, float left, float cy, boolean bands, boolean roomy, boolean warning) {
            String text = state == STATE_HELD ? "Image paused"
                    : state == STATE_SIGNAL_LOST ? "Low visibility" : bands ? "Rear camera" : "Rear";
            TextPaint label = roomy ? heading : compact;
            Theme palette = bands ? theme : Theme.NIGHT;
            if (!bands) {
                drawCapsule(c, left, cy, label.measureText(text) + 49, 0xD4111317);
                left += 12;
            }
            int color = state == STATE_LIVE ? palette.green : state == STATE_STARTING
                    ? palette.ink2 : palette.amber;
            float x = left + 7;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.alpha(color, .18f));
            c.drawCircle(x, cy, 7, paint);
            paint.setColor(color);
            c.drawCircle(x, cy, 4, paint);
            label.setColor(warning && palette.night ? color : palette.ink);
            c.drawText(text, left + 24, cy + (roomy ? 7 : 5), label);
        }

        private void drawAction(Canvas c, float right, float cy, boolean bands, boolean roomy, boolean sides) {
            String text = sides ? "Exit" : full ? EXIT : EXPAND;
            float width = sides ? action.measureText(text) : full ? exitW : expandW;
            if (roomy || !bands) {
                drawCapsule(c, right - width - 49, cy, width + 49,
                        bands ? theme.fill : 0xD4111317);
                right -= 14;
            }
            int color = bands ? theme.ink : Theme.NIGHT.ink;
            action.setColor(color);
            c.drawText(text, right - width - 22, cy + 5, action);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(color);
            paint.setStrokeWidth(1.75f);
            drawCorners(c, paint, right - 6, cy, full ? 2 : 6, full ? -4 : 4);
        }

        private void drawCapsule(Canvas c, float x, float cy, float width, int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            c.drawRoundRect(x, cy - 17, x + width, cy + 17, 17, 17, paint);
        }

        private void drawFooter(Canvas c, float cx, float bottom, int height, boolean roomy) {
            float cy = (bottom + height) * .5f;
            footer.setColor(theme.ink2);
            c.drawText(REMINDER, cx - reminderW * .5f, cy + 5, footer);
            if (!roomy || state != STATE_LIVE) return;
            // A centre reference on the matte only. No assumed trajectory, distances or vehicle width.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.ink3);
            for (int i = -2; i <= 2; i++) {
                float x = cx + i * 10;
                c.drawRect(x - 1, bottom + 3, x + 1, bottom + (i == 0 ? 11 : 7), paint);
            }
        }

        private void drawFrame(Canvas c, int w, int h) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.bg);
            c.drawPath(mask, paint);
            // Do not lay a hairline across the first or last image row on a full-height feed.
            if (fit[1] == 0) return;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            paint.setColor(theme.hairline);
            c.drawRoundRect(.5f, .5f, w - .5f, h - .5f, radius - .5f, radius - .5f, paint);
            if (theme.night && fit[1] > 1) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.specular);
                c.drawRect(radius, 1, w - radius, 2, paint);
            }
        }
    }
}
