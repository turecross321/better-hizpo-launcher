package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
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

    private final Runnable closeTask = this::closeCamera;
    private final Runnable idleTask = () -> offscreenIdle = true;
    private final Runnable signalTimeoutTask = this::onSignalTimeout;
    private final Runnable showLiveTask = () -> setUiState(STATE_LIVE);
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
        cover = new StatusOverlay(context, density);
        chrome = new CameraChromeView(context, 22f * density, density);
        panel.addView(video);
        panel.addView(cover);
        panel.addView(chrome);
        // The surface can land a pixel wider than its hole in the window, which shows as a line beside it
        ((FrameLayout.LayoutParams) video.getLayoutParams()).setMargins(1, 0, 1, 0);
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
                hasGoodRows = false;
                lostAtMs = 0;
                offscreenIdle = false;
                bgReportedState = STATE_STARTING;
                picture.resetFrameState();
            });
            open();
        } else {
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
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.max(1, width), Math.max(1, height), Gravity.TOP | Gravity.START);
        lp.setMargins(left, top, 0, 0);
        panel.setLayoutParams(lp);
        // Full screen has no hole to overshoot, and the gap would show the page behind as white lines
        FrameLayout.LayoutParams inner = (FrameLayout.LayoutParams) video.getLayoutParams();
        inner.setMargins(full ? 0 : 1, 0, full ? 0 : 1, 0);
        video.setLayoutParams(inner);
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
            // Frames are arriving but all black: reveal live feed (in case it is simply dark) with a badge
            setUiState(STATE_SIGNAL_LOST);
        }
    }

    private void setUiState(int next) {
        if (!active) return;
        if (uiState == next && (next != STATE_LIVE || revealed)) return;
        uiState = next;
        chrome.setState(next);
        if (next == STATE_LIVE || next == STATE_SIGNAL_LOST) {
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
                // Never hold a frozen frame indefinitely while reversing: show live feed + No signal pill
                if (bgReportedState != STATE_SIGNAL_LOST) {
                    bgReportedState = STATE_SIGNAL_LOST;
                    panel.post(showSignalLostTask);
                }
                picture.drawCurrentFrame(false);
            } else if (!hasGoodRows) {
                // Still booting up: keep cover opaque and avoid drawing startup black garbage
                picture.markLastFrameInvalid();
            } else {
                // Signal just dropped (e.g. gear disengaged): hold previous good frame on screen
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
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "Failed to open reverse camera", e);
            closeCamera();
            bgReportedState = STATE_NO_SIGNAL;
            panel.post(showNoSignalTask);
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

    /** Clean matte placeholder shown while camera boots or when no feed is available. */
    private static final class StatusOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint title = Ui.text(Ui.MEDIUM, 15f);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 12f);
        private final RectF body = new RectF();
        private final Path lens = new Path();
        private final float d;
        private int state = STATE_STARTING;
        private boolean full;

        StatusOverlay(Context context, float density) {
            super(context);
            this.d = density;
            title.setTextAlign(Paint.Align.CENTER);
            title.setColor(0xEBFFFFFF);
            sub.setTextAlign(Paint.Align.CENTER);
            sub.setColor(0x78FFFFFF);
        }

        void setState(int next) {
            if (state == next) return;
            state = next;
            invalidate();
        }

        void setFull(boolean f) {
            if (full == f) return;
            full = f;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            c.drawColor(full ? FULL_BG : CARD_BG);

            float cx = w * 0.5f;
            float cy = h * 0.5f - 18f * d;
            boolean noSignal = state == STATE_NO_SIGNAL;

            // Soft circular icon plate
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(noSignal ? 0x1FFF453A : 0x12FFFFFF);
            c.drawCircle(cx, cy, 26f * d, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f * d);
            paint.setColor(noSignal ? 0x45FF453A : 0x22FFFFFF);
            c.drawCircle(cx, cy, 25.5f * d, paint);

            // Minimal vector camera glyph
            paint.setStrokeWidth(1.75f * d);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(noSignal ? 0xCCFF6961 : 0xCCFFFFFF);
            body.set(cx - 11f * d, cy - 6.5f * d, cx + 4.5f * d, cy + 6.5f * d);
            c.drawRoundRect(body, 2.5f * d, 2.5f * d, paint);
            lens.reset();
            lens.moveTo(cx + 4.5f * d, cy - 2.5f * d);
            lens.lineTo(cx + 11f * d, cy - 5.5f * d);
            lens.lineTo(cx + 11f * d, cy + 5.5f * d);
            lens.lineTo(cx + 4.5f * d, cy + 2.5f * d);
            c.drawPath(lens, paint);
            if (noSignal) {
                c.drawLine(cx - 12f * d, cy + 10f * d, cx + 12f * d, cy - 10f * d, paint);
            }

            String heading = noSignal ? "No signal" : "Starting camera\u2026";
            String detail = noSignal ? "Check rear camera connection" : "Waiting for video feed";
            c.drawText(heading, cx, cy + 48f * d, title);
            c.drawText(detail, cx, cy + 68f * d, sub);
        }
    }

    /**
     * Rounds the card off over the SurfaceView, frames the exact FIT_CENTER video viewport cleanly
     * without cropping, and draws adaptive status/expand chrome. Static between state changes.
     */
    private static final class CameraChromeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path cornerPath = new Path();
        private final RectF pill = new RectF();
        private final TextPaint label = Ui.text(Ui.BOLD, 11.5f, 0.08f);
        private final TextPaint chip = Ui.text(Ui.MEDIUM, 12f);
        private final TextPaint footer = Ui.text(Ui.REGULAR, 12f);
        private final TextPaint warn = Ui.text(Ui.BOLD, 13f);
        private final int[] fit = new int[4];
        private final float radius;
        private final float d;

        private boolean night;
        private boolean full;
        private int state = STATE_STARTING;
        private int videoW, videoH;

        CameraChromeView(Context context, float radius, float density) {
            super(context);
            this.radius = radius;
            this.d = density;
            label.setColor(0xCCFFFFFF);
            chip.setColor(0xE0FFFFFF);
            footer.setColor(0x6BFFFFFF);
            footer.setTextAlign(Paint.Align.CENTER);
            warn.setColor(0xF5FFFFFF);
        }

        void setNight(boolean n) {
            if (night == n) return;
            night = n;
            invalidate();
        }

        void setFull(boolean f) {
            if (full == f) return;
            full = f;
            invalidate();
        }

        void setState(int s) {
            if (state == s) return;
            state = s;
            invalidate();
        }

        void setVideoSize(int w, int h) {
            if (videoW == w && videoH == h) return;
            videoW = w;
            videoH = h;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            int marginX = full ? 0 : 1;
            int surfW = Math.max(1, w - marginX * 2);
            boolean hasAspect = videoW > 0 && videoH > 0;
            if (hasAspect) {
                CameraPicture.computeFitRect(videoW, videoH, surfW, h, fit);
                fit[0] += marginX;
            } else {
                fit[0] = marginX;
                fit[1] = 0;
                fit[2] = surfW;
                fit[3] = h;
            }

            if (!full) {
                drawCardFrame(c, w, h, hasAspect);
            } else {
                drawFullScreenChrome(c, w, h);
            }

            if (state == STATE_SIGNAL_LOST) {
                drawNoSignalPill(c, w * 0.5f, h * 0.5f);
            }
        }

        private void drawCardFrame(Canvas c, int w, int h, boolean hasAspect) {
            int fitL = fit[0], fitT = fit[1], fitR = fit[0] + fit[2], fitB = fit[1] + fit[3];

            // 1. Subtle 1 px matte frame separating the fitted video from letterbox/pillarbox bars
            if (hasAspect && state != STATE_STARTING && state != STATE_NO_SIGNAL) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x1CFFFFFF);
                if (fitT > 4) {
                    c.drawRect(0, fitT - 1f, w, fitT, paint);
                    c.drawRect(0, fitB, w, fitB + 1f, paint);
                } else if (fitL > 5) {
                    c.drawRect(fitL - 1f, 0, fitL, h, paint);
                    c.drawRect(fitR, 0, fitR + 1f, h, paint);
                }
            }

            // 2. Adaptive header/footer chrome: sits in matte bands when letterboxed, else compact floating pills
            boolean matteBands = hasAspect && fitT >= 48f * d;
            if (matteBands) {
                float topCy = fitT * 0.5f;
                drawStatusDot(c, 24f * d, topCy);
                c.drawText("REAR CAMERA", 36f * d, topCy + 4f * d, label);
                drawActionPill(c, w - 20f * d, topCy, "Full screen", true, false);

                float botCy = fitB + (h - fitB) * 0.5f;
                c.drawText("Check surroundings before reversing", w * 0.5f, botCy + 4f * d, footer);
            } else {
                float topCy = 28f * d;
                drawStatusPill(c, 16f * d, topCy, "REAR CAMERA");
                drawActionPill(c, w - 16f * d, topCy, "Full screen", true, true);
            }

            // 3. Paint over corners to round the SurfaceView into a matching launcher card
            cornerPath.reset();
            cornerPath.addRect(0, 0, w, h, Path.Direction.CW);
            cornerPath.addRoundRect(0, 0, w, h, radius, radius, Path.Direction.CCW);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(night ? 0xFF0A0B0E : 0xFFF2F2F7);
            c.drawPath(cornerPath, paint);

            // 4. Crisp 1 px inner card hairline + night top specular edge (matches CardDrawable)
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(night ? 0x20FFFFFF : 0x22000000);
            pill.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(pill, radius - 0.5f, radius - 0.5f, paint);
            if (night) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x14FFFFFF);
                c.drawRect(radius * 0.7f, 1f, w - radius * 0.7f, 2f, paint);
            }
        }

        private void drawFullScreenChrome(Canvas c, int w, int h) {
            float topCy = 32f * d;
            drawStatusPill(c, 18f * d, topCy, "REAR");
            drawActionPill(c, w - 18f * d, topCy, "Exit full screen", false, true);
        }

        private void drawStatusDot(Canvas c, float cx, float cy) {
            int dotColor;
            if (state == STATE_LIVE) dotColor = 0xFF30D158;
            else if (state == STATE_STARTING) dotColor = 0xFFFF9F0A;
            else dotColor = 0xFFFF453A;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor((dotColor & 0x00FFFFFF) | 0x38000000);
            c.drawCircle(cx, cy, 6.5f * d, paint);
            paint.setColor(dotColor);
            c.drawCircle(cx, cy, 3.5f * d, paint);
        }

        private void drawStatusPill(Canvas c, float left, float cy, String text) {
            float tw = label.measureText(text);
            float ph = 30f * d;
            float pw = 12f * d + 10f * d + 6f * d + tw + 13f * d;
            pill.set(left, cy - ph * 0.5f, left + pw, cy + ph * 0.5f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xA60D0F12);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(0x28FFFFFF);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);
            drawStatusDot(c, left + 15f * d, cy);
            c.drawText(text, left + 26f * d, cy + 4f * d, label);
        }

        private void drawActionPill(Canvas c, float right, float cy, String text, boolean expand, boolean floating) {
            float tw = chip.measureText(text);
            float ph = (floating ? 30f : 28f) * d;
            float iconW = 12f * d;
            float pw = 12f * d + iconW + 7f * d + tw + 13f * d;
            float left = right - pw;
            pill.set(left, cy - ph * 0.5f, right, cy + ph * 0.5f);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(floating ? 0xA60D0F12 : 0x16FFFFFF);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(floating ? 0x28FFFFFF : 0x22FFFFFF);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);

            float ix = left + 12f * d + iconW * 0.5f;
            drawResizeIcon(c, ix, cy, 4.5f * d, expand);
            c.drawText(text, left + 12f * d + iconW + 7f * d, cy + 4.2f * d, chip);
        }

        private void drawResizeIcon(Canvas c, float cx, float cy, float r, boolean expand) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * d);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(0xD9FFFFFF);
            float arm = r * 0.72f;
            if (expand) {
                // Outward top-right & bottom-left brackets
                c.drawLine(cx + r - arm, cy - r, cx + r, cy - r, paint);
                c.drawLine(cx + r, cy - r, cx + r, cy - r + arm, paint);
                c.drawLine(cx - r + arm, cy + r, cx - r, cy + r, paint);
                c.drawLine(cx - r, cy + r, cx - r, cy + r - arm, paint);
            } else {
                // Inward top-right & bottom-left brackets
                c.drawLine(cx + r * 0.15f, cy - r * 0.15f, cx + r * 0.15f + arm, cy - r * 0.15f, paint);
                c.drawLine(cx + r * 0.15f, cy - r * 0.15f, cx + r * 0.15f, cy - r * 0.15f - arm, paint);
                c.drawLine(cx - r * 0.15f, cy + r * 0.15f, cx - r * 0.15f - arm, cy + r * 0.15f, paint);
                c.drawLine(cx - r * 0.15f, cy + r * 0.15f, cx - r * 0.15f, cy + r * 0.15f + arm, paint);
            }
        }

        private void drawNoSignalPill(Canvas c, float cx, float cy) {
            String text = "No signal";
            float tw = warn.measureText(text);
            float ph = 38f * d;
            float pw = 16f * d + 10f * d + 8f * d + tw + 18f * d;
            float left = cx - pw * 0.5f;
            pill.set(left, cy - ph * 0.5f, left + pw, cy + ph * 0.5f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xD812151B);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.2f);
            paint.setColor(0x66FF453A);
            c.drawRoundRect(pill, ph * 0.5f, ph * 0.5f, paint);
            drawStatusDot(c, left + 20f * d, cy);
            c.drawText(text, left + 33f * d, cy + 4.5f * d, warn);
        }
    }
}
