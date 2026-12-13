package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The rear-view camera (Camera 0), beside the car or full screen after a tap, at the place the page's
 * #camera card is laid out.
 *
 * The picture has a surface of its own. Drawn as part of the window it made the unit redraw the whole
 * screen for every camera frame, and the car stuttered.
 *
 * We draw the frames onto it ourselves, to look at each one first. The camera loses power the moment
 * reverse is left, over a second before we are told, and its last frames are partly or wholly black.
 * Handed straight to the screen they flashed; not drawn, the picture before stays.
 */
@SuppressWarnings("deprecation")
class ReverseCamera implements SurfaceHolder.Callback {
    private static final String TAG = "206HomeCam";
    private static final int BLACK = 24; // brightness; video black is 16
    private static final int DEAD = 20; // nothing in a row brighter than this: no signal there
    private static final int HOLD_MS = 1500; // we are told about 1.2 s after the signal goes
    private static final int ROWS = 18, COLUMNS = 16;

    private final FrameLayout panel; // what slides in and out
    private final SurfaceView video;
    private final TextView waiting; // covers the video until it has a picture
    private final View corners;
    private final float slidePx;
    private final HandlerThread thread = new HandlerThread("ReverseCamera");
    private final Handler bg;

    // Main thread
    private SurfaceHolder surface;
    private volatile boolean active;
    private boolean revealed;

    // Camera thread
    private Camera camera;
    private final CameraPicture picture = new CameraPicture();
    private SurfaceTexture unused; // the camera wants somewhere to put its own preview
    private int previewW, previewH;
    private int[] goodRows; // mean brightness of each row in the last good frame, null before one
    private long lostAtMs;

    private final Runnable closeTask = this::closeCamera;
    private final Runnable revealTask = this::reveal;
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
        waiting = new TextView(context);
        waiting.setText("Starting camera…");
        waiting.setTextColor(0x8cffffff);
        waiting.setTextSize(13);
        waiting.setGravity(Gravity.CENTER);
        waiting.setBackgroundColor(0xff0d0f12);
        corners = new Corners(context, 22f * density);
        for (View child : new View[]{video, waiting, corners}) panel.addView(child);
        // The surface can land a pixel wider than its hole in the window, which shows as a line beside it
        ((FrameLayout.LayoutParams) video.getLayoutParams()).setMargins(1, 0, 1, 0);
        panel.setVisibility(View.GONE);
        panel.setOnClickListener(v -> onTap.run());
        hideTask = () -> panel.setVisibility(View.GONE);
    }

    View view() {
        return panel;
    }

    /** The corners are painted in the page's background colour, which is dark with the lights on. */
    void setNight(boolean night) {
        corners.setTag(night ? 0xff0a0b0e : 0xfff2f2f7);
        corners.invalidate();
    }

    void setActive(boolean reversing) {
        if (active == reversing) return;
        active = reversing;
        bg.removeCallbacks(closeTask);
        panel.removeCallbacks(hideTask);
        panel.removeCallbacks(revealTask);
        panel.animate().cancel();
        waiting.animate().cancel();
        // The car makes way for this slide, see CarStageView
        if (reversing) {
            revealed = false;
            waiting.setAlpha(1f);
            panel.setTranslationX(slidePx);
            panel.setVisibility(View.VISIBLE);
            panel.animate().translationX(0f).setDuration(450)
                    .setInterpolator(new PathInterpolator(.2f, .8f, .2f, 1f)).start();
            bg.post(() -> { // the camera may still be open from just now
                goodRows = null;
                lostAtMs = 0;
            });
            open();
        } else {
            panel.animate().translationX(slidePx).setDuration(300)
                    .setInterpolator(new PathInterpolator(.4f, 0f, 1f, 1f)).start();
            // Closing the camera, and dropping the surface with it, stalls the screen: wait until all is still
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
        bg.post(closeTask);
        bg.post(picture::release);
        thread.quitSafely();
    }

    private int lastL = -1, lastT = -1, lastW = -1, lastH = -1;
    private boolean lastFull;

    void setRect(int left, int top, int width, int height, boolean full) {
        if (left == lastL && top == lastT && width == lastW && height == lastH && full == lastFull) return;
        lastL = left; lastT = top; lastW = width; lastH = height; lastFull = full;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.max(1, width), Math.max(1, height), Gravity.TOP | Gravity.START);
        lp.setMargins(left, top, 0, 0);
        panel.setLayoutParams(lp);
        corners.setVisibility(full ? View.GONE : View.VISIBLE);
        // Full screen has no hole to overshoot, and the gap would show the page behind as white lines
        FrameLayout.LayoutParams inner = (FrameLayout.LayoutParams) video.getLayoutParams();
        inner.setMargins(full ? 0 : 1, 0, full ? 0 : 1, 0);
        video.setLayoutParams(inner);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder;
        Surface window = holder.getSurface();
        bg.post(() -> {
            if (window.isValid()) picture.attach(window);
        });
        if (active) open();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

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
        panel.postDelayed(revealTask, 1500); // all black until then: it may just be that dark
        bg.post(this::openCamera);
    }

    private void reveal() {
        if (!active || revealed) return;
        revealed = true;
        waiting.animate().alpha(0f).setDuration(220).start();
    }

    /** Runs on the camera's thread for every frame, and draws it unless the signal has just gone. */
    private void look(byte[] yuv, Camera from) {
        int[] rows = new int[ROWS];
        int sum = 0, gone = 0;
        for (int y = 0; y < ROWS; y++) {
            int line = ((2 * y + 1) * previewH / (2 * ROWS)) * previewW;
            int total = 0, brightest = 0;
            for (int x = 0; x < COLUMNS; x++) {
                int value = yuv[line + x * previewW / COLUMNS] & 0xff;
                total += value;
                brightest = Math.max(brightest, value);
            }
            rows[y] = total / COLUMNS;
            sum += rows[y];
            // Lit a moment ago and nothing at all now: no scene does that, a dying signal does
            if (goodRows != null && goodRows[y] > DEAD + 8 && brightest <= DEAD) gone++;
        }
        boolean lost = sum < ROWS * BLACK || gone >= 2;
        long now = SystemClock.uptimeMillis();
        if (!lost) {
            if (goodRows == null) panel.post(this::reveal);
            goodRows = rows;
            lostAtMs = 0;
        } else if (lostAtMs == 0) {
            lostAtMs = now;
        }
        // Never held for long: while still reversing, what is on screen has to be live
        if (!lost || goodRows == null || active && now - lostAtMs > HOLD_MS) picture.draw(yuv, previewW, previewH);
        from.addCallbackBuffer(yuv);
    }

    private void openCamera() {
        if (camera != null || !active || !picture.attached()) return;
        try {
            Camera cam = Camera.open(0);
            camera = cam;
            Camera.Parameters params = cam.getParameters();
            Camera.Size best = pickSize(params.getSupportedPreviewSizes());
            if (best != null) {
                params.setPreviewSize(best.width, best.height);
                cam.setParameters(params);
            }
            Camera.Size size = cam.getParameters().getPreviewSize();
            previewW = size.width;
            previewH = size.height;
            unused = new SurfaceTexture(picture.spareTexture());
            unused.setOnFrameAvailableListener(texture -> {
                if (texture == unused) texture.updateTexImage(); // or it backs up
            }, bg);
            cam.setPreviewTexture(unused);
            for (int i = 0; i < 2; i++) cam.addCallbackBuffer(new byte[previewW * previewH * 3 / 2]); // NV21
            cam.setPreviewCallbackWithBuffer(this::look);
            cam.startPreview();
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "Failed to open reverse camera", e);
            closeCamera();
        }
    }

    private void closeCamera() {
        if (camera == null) return;
        try {
            camera.setPreviewCallbackWithBuffer(null);
            camera.stopPreview();
        } catch (RuntimeException ignored) {}
        try {
            camera.release();
        } catch (RuntimeException ignored) {}
        camera = null;
        if (unused != null) {
            unused.release();
            unused = null;
        }
    }

    private Camera.Size pickSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        for (Camera.Size s : sizes) {
            if (s.width == 1280 && s.height == 720) return s;
        }
        return sizes.get(0);
    }

    /** Rounds the picture off: a surface cannot be clipped, so the corners are painted over. */
    private static final class Corners extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float radius;

        Corners(Context context, float radius) {
            super(context);
            this.radius = radius;
            setTag(0xfff2f2f7);
        }

        @Override protected void onDraw(Canvas canvas) {
            path.reset();
            path.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
            path.addRoundRect(0, 0, getWidth(), getHeight(), radius, radius, Path.Direction.CCW);
            paint.setColor((Integer) getTag());
            canvas.drawPath(path, paint);
        }
    }
}
