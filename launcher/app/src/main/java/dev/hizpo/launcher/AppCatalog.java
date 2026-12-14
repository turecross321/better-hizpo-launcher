package dev.hizpo.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The installed apps, listed off the main thread, each icon drawn once as a 76x76 bitmap with its corners cut. */
final class AppCatalog {
    static final int ICON = 76, CORNER = 18;

    static final class App {
        final String label, pkg, activity;
        final Bitmap icon;

        App(String label, String pkg, String activity, Bitmap icon) {
            this.label = label;
            this.pkg = pkg;
            this.activity = activity;
            this.icon = icon;
        }
    }

    private final Context context;
    private volatile List<App> apps = Collections.emptyList();
    private volatile boolean loading;
    private volatile boolean urgentRequested;

    AppCatalog(Context context) {
        this.context = context.getApplicationContext();
    }

    List<App> apps() {
        return apps;
    }

    /** Lists the apps on a thread of its own and calls back on the main thread (also when told to reload). */
    void load(Runnable done) {
        load(done, false);
    }

    /**
     * Lists installed apps off the main thread. Background startup loads run at {@code THREAD_PRIORITY_LOWEST}
     * so they never contend with the 3D car stage; tapping Apps early passes {@code urgent = true} for full speed.
     */
    void load(Runnable done, boolean urgent) {
        if (urgent) urgentRequested = true;
        if (loading) return;
        loading = true;
        new Thread(() -> {
            if (!urgentRequested) {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST);
            }
            long start = System.currentTimeMillis();
            PackageManager pm = context.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> found = pm.queryIntentActivities(main, 0);
            found.sort(new ResolveInfo.DisplayNameComparator(pm));
            List<App> out = new ArrayList<>(found.size());
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            Bitmap square = Bitmap.createBitmap(ICON, ICON, Bitmap.Config.ARGB_8888);
            Canvas squareCanvas = new Canvas(square);
            RectF iconRect = new RectF(0, 0, ICON, ICON);
            boolean boosted = urgentRequested;
            try {
                for (ResolveInfo app : found) {
                    if (!boosted && urgentRequested) {
                        boosted = true;
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                    }
                    if (app.activityInfo.packageName.equals(context.getPackageName())) continue;
                    Bitmap bitmap = Bitmap.createBitmap(ICON, ICON, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(bitmap);
                    Drawable icon = app.loadIcon(pm);
                    squareCanvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
                    icon.setBounds(0, 0, ICON, ICON);
                    icon.draw(squareCanvas);
                    paint.setShader(new android.graphics.BitmapShader(square, android.graphics.Shader.TileMode.CLAMP,
                            android.graphics.Shader.TileMode.CLAMP));
                    c.drawRoundRect(iconRect, CORNER, CORNER, paint);
                    paint.setShader(null);
                    Bitmap frozen = Ui.freezeBitmap(bitmap);
                    out.add(new App(app.loadLabel(pm).toString(), app.activityInfo.packageName, app.activityInfo.name, frozen));
                }
            } finally {
                square.recycle();
            }
            apps = out;
            loading = false;
            Log.i("206Home", "app list " + (System.currentTimeMillis() - start) + " ms, " + out.size() + " apps");
            if (done != null) new Handler(Looper.getMainLooper()).post(done);
        }, "AppCatalog").start();
    }
}
