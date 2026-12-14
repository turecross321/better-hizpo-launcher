package dev.hizpo.aa;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * Fullscreen 1024x600 Android Auto projection surface with hardware H.264 MediaCodec and multi-touch.
 */
public final class ProjectionActivity extends Activity {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Interpolator REVEAL_OUT = new PathInterpolator(0.22f, 1f, 0.36f, 1f);
    private static final long REVEAL_FALLBACK_MS = 280L;
    private static final long REVEAL_DURATION_MS = 240L;
    private static volatile ProjectionActivity activeActivity;

    private FrameLayout root;
    private SurfaceView surfaceView;
    private View revealScrim;
    private boolean surfaceCreated;
    private boolean waitingForReveal;
    private boolean frameDelivered;
    private boolean pausedOnce;
    private final Runnable fallbackReveal = this::beginRevealFade;

    public static void exitToHome(Context fallback) {
        MAIN.post(() -> {
            ProjectionActivity act = activeActivity;
            Context ctx = act != null ? act : fallback;
            if (ctx != null) {
                try {
                    Intent home = new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_HOME)
                            .setComponent(new ComponentName("dev.hizpo.launcher", "dev.hizpo.launcher.HomeActivity"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    ctx.startActivity(home);
                } catch (Exception ignored) { }
            }
            if (act != null) {
                act.moveTaskToBack(true);
                act.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            }
        });
    }

    /** Called by AaService when a decoded video frame reaches the active projection surface. */
    public static void notifyVideoFrameReady() {
        ProjectionActivity act = activeActivity;
        if (act == null || !act.waitingForReveal || act.frameDelivered) return;
        MAIN.post(() -> {
            ProjectionActivity cur = activeActivity;
            if (cur == null || !cur.waitingForReveal || cur.frameDelivered) return;
            cur.frameDelivered = true;
            if (cur.surfaceCreated) {
                cur.beginRevealFade();
            }
        });
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeActivity = this;
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0C0E12);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            private android.view.Surface lastSurface;

            @Override public void surfaceCreated(SurfaceHolder holder) {
                surfaceCreated = true;
                lastSurface = holder.getSurface();
                AaService.attachSurface(lastSurface);
                if (waitingForReveal && frameDelivered) {
                    beginRevealFade();
                }
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                android.view.Surface s = holder.getSurface();
                if (s != lastSurface) {
                    lastSurface = s;
                    AaService.attachSurface(s);
                }
            }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceCreated = false;
                lastSurface = null;
                AaService.attachSurface(null);
            }
        });
        surfaceView.setOnTouchListener((v, event) -> {
            AaService.dispatchTouch(event, v.getWidth(), v.getHeight());
            return true;
        });

        revealScrim = new View(this) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        revealScrim.setBackgroundColor(0xFF0C0E12);
        revealScrim.setClickable(false);

        FrameLayout.LayoutParams match = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(surfaceView, match);
        root.addView(revealScrim, match);
        setContentView(root);
        armRevealOverlay();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        armRevealOverlay();
    }

    private void armRevealOverlay() {
        MAIN.removeCallbacks(fallbackReveal);
        waitingForReveal = true;
        frameDelivered = false;
        if (revealScrim != null) {
            revealScrim.animate().cancel();
            revealScrim.setAlpha(1f);
            revealScrim.setVisibility(View.VISIBLE);
        }
    }

    private void beginRevealFade() {
        if (!waitingForReveal || revealScrim == null) return;
        waitingForReveal = false;
        MAIN.removeCallbacks(fallbackReveal);
        Choreographer.getInstance().postFrameCallback(t ->
                Choreographer.getInstance().postFrameCallback(t2 -> {
                    if (revealScrim == null || isFinishing() || isDestroyed()) return;
                    revealScrim.animate().cancel();
                    revealScrim.animate()
                            .alpha(0f)
                            .setDuration(REVEAL_DURATION_MS)
                            .setInterpolator(REVEAL_OUT)
                            .withEndAction(() -> {
                                if (revealScrim != null) revealScrim.setVisibility(View.GONE);
                            })
                            .start();
                }));
    }

    @Override protected void onResume() {
        super.onResume();
        activeActivity = this;
        if (pausedOnce) {
            pausedOnce = false;
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            armRevealOverlay();
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        AaService.setUiActive(true);
        if (waitingForReveal) {
            MAIN.removeCallbacks(fallbackReveal);
            MAIN.postDelayed(fallbackReveal, REVEAL_FALLBACK_MS);
        }
    }

    @Override protected void onPause() {
        pausedOnce = true;
        MAIN.removeCallbacks(fallbackReveal);
        waitingForReveal = false;
        if (revealScrim != null) revealScrim.animate().cancel();
        AaService.setUiActive(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        MAIN.removeCallbacks(fallbackReveal);
        if (revealScrim != null) revealScrim.animate().cancel();
        if (activeActivity == this) activeActivity = null;
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        exitToHome(this);
    }
}
