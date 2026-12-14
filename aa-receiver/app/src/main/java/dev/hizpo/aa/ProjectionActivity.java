package dev.hizpo.aa;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;

/**
 * Fullscreen 1024x600 Android Auto projection surface with hardware H.264 MediaCodec and multi-touch.
 */
public final class ProjectionActivity extends Activity {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile ProjectionActivity activeActivity;
    private SurfaceView surfaceView;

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

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeActivity = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            private android.view.Surface lastSurface;

            @Override public void surfaceCreated(SurfaceHolder holder) {
                lastSurface = holder.getSurface();
                AaService.attachSurface(lastSurface);
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                android.view.Surface s = holder.getSurface();
                if (s != lastSurface) {
                    lastSurface = s;
                    AaService.attachSurface(s);
                }
            }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                lastSurface = null;
                AaService.attachSurface(null);
            }
        });
        surfaceView.setOnTouchListener((v, event) -> {
            AaService.dispatchTouch(event, v.getWidth(), v.getHeight());
            return true;
        });
        setContentView(surfaceView);
    }

    @Override protected void onResume() {
        super.onResume();
        activeActivity = this;
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        AaService.setUiActive(true);
    }

    @Override protected void onPause() {
        AaService.setUiActive(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (activeActivity == this) activeActivity = null;
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        exitToHome(this);
    }
}
