package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * What the driving view does, as the Settings sheet switches it. Plain static flags (read every frame, written from
 * the UI thread) backed by SharedPreferences. Android Auto navigation integration ({@link #AA_NAV}) defaults OFF.
 */
final class DriveOptions {
    static final int MAP = 0, BUILDINGS = 1, WALLS = 2, BLOCKERS = 3, OVERVIEW = 4, DYNAMICS = 5, ANIMATE = 6, VISUALIZER = 7, AA_NAV = 8, ROAD_RISK = 9, ROAD_RISK_VOICE = 10, COUNT = 11;
    static final String[] LABELS = {"Driving map", "Buildings", "Guidance walls", "Stay-on-road barriers",
            "Turn overview camera", "Car motion (steer, roll)", "Roads grow in", "3D music visualizer",
            "AA navigation", "Road hazard alerts", "Hazard voice alerts"};
    private static final String[] KEYS = {"drvMap", "drvBuildings", "drvWalls", "drvBlockers", "drvOverview4", "drvDynamics", "drvAnimate", "drvVisualizer", "drvAaNav", "drvRoadRisk", "drvRoadRiskVoice"};
    private static final boolean[] DEFAULTS = {true, true, true, true, true, true, true, true, false, true, true};
    // Publish complete snapshots to the render thread. A volatile reference alone
    // would not make later in-place writes to individual elements visible.
    private static volatile boolean[] on = DEFAULTS.clone();
    private static SharedPreferences prefs;

    private DriveOptions() { }

    static synchronized void load(Context c) {
        prefs = c.getApplicationContext().getSharedPreferences("drive_options", Context.MODE_PRIVATE);
        boolean[] next = DEFAULTS.clone();
        for (int i = 0; i < COUNT; i++) next[i] = prefs.getBoolean(KEYS[i], DEFAULTS[i]);
        on = next;
        NavMatcher.BLOCKERS = next[AA_NAV] && next[BLOCKERS];
    }

    static boolean get(int i) {
        boolean[] options = on;
        return options[i] && (i == VISUALIZER || i == ROAD_RISK || i == ROAD_RISK_VOICE || options[AA_NAV]);
    }

    /** Raw sub-option value (used by explicit offline route tests / debug map regardless of AA_NAV). */
    static boolean raw(int i) {
        return on[i];
    }

    static boolean isAaNavEnabled() {
        return on[AA_NAV];
    }

    static void setAaNavEnabled(boolean value) {
        set(AA_NAV, value);
    }

    /** Drive mode is only allowed when AA navigation integration is ON and the phone has an active navigation session. */
    static boolean shouldEnterDriveMode(boolean phoneNavActive) {
        return on[AA_NAV] && phoneNavActive;
    }

    /** Drive mode is only allowed when AA navigation integration is ON and AA has a live navigation session. */
    static boolean shouldEnterDriveMode(NavFeed.NavInfo info, boolean phoneLinked) {
        return on[AA_NAV] && NavFeed.hasActiveNavigationSession(info, phoneLinked);
    }

    static synchronized void set(int i, boolean value) {
        boolean[] next = on.clone();
        next[i] = value;
        on = next;
        if (i == BLOCKERS || i == AA_NAV) NavMatcher.BLOCKERS = on[AA_NAV] && on[BLOCKERS];
        if (prefs != null) prefs.edit().putBoolean(KEYS[i], value).apply();
    }
}
