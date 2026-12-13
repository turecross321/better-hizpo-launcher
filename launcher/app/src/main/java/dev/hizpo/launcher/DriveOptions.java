package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * What the driving view does, as the Settings sheet switches it. Plain static flags (read every frame, written from
 * the UI thread) backed by SharedPreferences. Everything defaults on.
 */
final class DriveOptions {
    static final int MAP = 0, BUILDINGS = 1, WALLS = 2, BLOCKERS = 3, OVERVIEW = 4, DYNAMICS = 5, ANIMATE = 6, VISUALIZER = 7, COUNT = 8;
    static final String[] LABELS = {"Driving map", "Buildings", "Guidance walls", "Stay-on-road barriers",
            "Turn overview camera", "Car motion (steer, roll)", "Roads grow in", "3D music visualizer"};
    private static final String[] KEYS = {"drvMap", "drvBuildings", "drvWalls", "drvBlockers", "drvOverview4", "drvDynamics", "drvAnimate", "drvVisualizer"};
    private static final boolean[] on = {true, true, true, true, true, true, true, true};
    private static SharedPreferences prefs;

    private DriveOptions() { }

    static synchronized void load(Context c) {
        prefs = c.getApplicationContext().getSharedPreferences("drive_options", Context.MODE_PRIVATE);
        for (int i = 0; i < COUNT; i++) on[i] = prefs.getBoolean(KEYS[i], on[i]);
        NavMatcher.BLOCKERS = on[BLOCKERS];
    }

    static boolean get(int i) { return on[i]; }

    static synchronized void set(int i, boolean value) {
        on[i] = value;
        if (i == BLOCKERS) NavMatcher.BLOCKERS = value;
        if (prefs != null) prefs.edit().putBoolean(KEYS[i], value).apply();
    }
}
