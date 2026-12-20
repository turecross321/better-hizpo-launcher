package dev.hizpo.launcher;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the buttons on the steering stalk do.
 *
 * <p>Out of the box the vendor owns them: the CAN app turns a stalk frame (type 0x20) into a key, the
 * kernel acts on it (the source key cycles sources) and then broadcasts it, so that the radio, the Bluetooth
 * player and others act on it too. A broadcast cannot be consumed, so a choice made here is only an addition.
 *
 * <p>With the takeover on (`tools/stalk.sh takeover`: the CAN app is told to ignore these buttons, and
 * the setting `hizpo_stalk` is 1) nothing else reacts. The launcher then reads the frames itself, from the
 * CAN app's log (READ_LOGS), and does everything: a button left on its default does what the car used to
 * (volume, next/previous, next screen). See docs/can-api.md.
 */
final class StalkKeys {
    /** The buttons, in the order of the settings card. */
    static final String[] LABELS = {"Source button", "Scroll wheel up", "Scroll wheel down", "Volume up", "Volume down",
            "Trip button", "Right knob press", "Right knob turn right", "Right knob turn left"};
    private static final int SOURCE = 0, TRIP = 5;
    static final int KNOB_PRESS = 6, KNOB_CW = 7, KNOB_CCW = 8;
    /** The code in the frame (type 0x20), and the one the vendor broadcasts (-1 when unused). */
    private static final int[] FRAME_CODES = {0x05, 0x04, 0x03, 0x01, 0x02, 0x80, -1, -1, -1};
    private static final int[] BROADCAST_CODES = {23, 5, 6, 14, 15, -1, -1, -1, -1};
    /** What the stored "default" does once the launcher owns the button (and what the car did before). */
    private static final String[] DEFAULTS = {"cycle", "next", "previous", "volup", "voldown", "none",
            "settings", "next", "previous"};
    private static final String[] PREF = {"stalk_source", "stalk_up", "stalk_down", "stalk_volup", "stalk_voldown",
            "stalk_trip", "stalk_knob_press", "stalk_knob_cw", "stalk_knob_ccw"};
    private static final String TAKEOVER = "hizpo_stalk", LABEL_PREF = "stalk_label_";
    private static final Pattern LOG_FRAME =
            Pattern.compile("DataHandler\\.java--distribution--\\d+------(2E20[0-9A-F]+)\\s*$");

    /** The groups of the action picker, in order. */
    static final String CAT_MEDIA = "Media & Audio", CAT_SCREENS = "Screens & Phone Link", CAT_CAR = "Car & Display",
            CAT_SYSTEM = "System & Custom App";
    static final String[] CATEGORIES = {CAT_MEDIA, CAT_SCREENS, CAT_CAR, CAT_SYSTEM};

    /** The id of the picker's "Open custom app…" entry; what is stored is {@code app:<pkg>/<activity>}. */
    static final String APP = "app";
    private static final String APP_PREFIX = "app:";

    /** What a button can do: the id that is stored, what the menu says, and the group it is listed under. */
    static final class ActionSpec {
        final String id, label, category;

        ActionSpec(String id, String label, String category) {
            this.id = id;
            this.label = label;
            this.category = category;
        }
    }

    /**
     * Every action, grouped and in the order the picker shows them. The first one is the stored "default" (what
     * the button did from the start); its label here is generic, so show {@link #specLabel} for a button.
     */
    static final List<ActionSpec> SPECS = Collections.unmodifiableList(java.util.Arrays.asList(
            new ActionSpec("default", "Default", CAT_MEDIA),
            new ActionSpec("toggle", "Play / pause", CAT_MEDIA),
            new ActionSpec("next", "Next track", CAT_MEDIA),
            new ActionSpec("previous", "Previous track", CAT_MEDIA),
            new ActionSpec("mute", "Mute / unmute", CAT_MEDIA),
            new ActionSpec("volup", "Volume up", CAT_MEDIA),
            new ActionSpec("voldown", "Volume down", CAT_MEDIA),
            new ActionSpec("radio_seek_up", "Radio: next station", CAT_MEDIA),
            new ActionSpec("radio_seek_down", "Radio: prev station", CAT_MEDIA),
            new ActionSpec("home", "Home screen", CAT_SCREENS),
            new ActionSpec("cycle", "Next screen", CAT_SCREENS),
            new ActionSpec("radio", "Radio", CAT_SCREENS),
            new ActionSpec("music", "Music", CAT_SCREENS),
            new ActionSpec("video", "Video", CAT_SCREENS),
            new ActionSpec("apps", "Apps", CAT_SCREENS),
            new ActionSpec("settings", "Settings", CAT_SCREENS),
            new ActionSpec("aa", "Open Android Auto", CAT_SCREENS),
            new ActionSpec("aa_toggle", "Toggle Android Auto / Home", CAT_SCREENS),
            new ActionSpec("aa_disconnect", "Disconnect Android Auto", CAT_SCREENS),
            new ActionSpec("aa_nav", "Android Auto: Maps", CAT_SCREENS),
            new ActionSpec("aa_phone", "Android Auto: Phone", CAT_SCREENS),
            new ActionSpec("aa_media", "Android Auto: Media", CAT_SCREENS),
            new ActionSpec("toggle_map", "Toggle driving map", CAT_CAR),
            new ActionSpec("toggle_overview", "Toggle turn overview", CAT_CAR),
            new ActionSpec("toggle_visualizer", "Toggle 3D visualizer", CAT_CAR),
            new ActionSpec("toggle_buildings", "Toggle 3D buildings", CAT_CAR),
            new ActionSpec("voice", "Voice assistant", CAT_SYSTEM),
            new ActionSpec("reset_wifi", "Reset Wi-Fi", CAT_SYSTEM),
            new ActionSpec(APP, "Open custom app\u2026", CAT_SYSTEM),
            new ActionSpec("none", "Nothing", CAT_SYSTEM)));

    /** The action with this id, or null (an {@code app:...} id has none: it is the {@link #APP} one). */
    static ActionSpec spec(String id) {
        if (id == null) return null;
        for (ActionSpec a : SPECS) if (a.id.equals(id)) return a;
        return null;
    }

    /** What the menu calls this id; the id itself when it is not known. */
    static String labelFor(String id) {
        ActionSpec a = spec(id);
        return a != null ? a.label : String.valueOf(id);
    }

    /** What the button does when it is left on the default: the name of that action, e.g. "Next screen". */
    static String defaultLabel(int slot) {
        return labelFor(DEFAULTS[slot]);
    }

    /** {@link #labelFor} for a button: the stored "default" says what it actually does on this button. */
    static String labelForSlot(int slot, String id) {
        return "default".equals(id) ? defaultLabel(slot) : labelFor(id);
    }

    /** What the picker shows for this entry on this button (the "default" entry names its real action). */
    static String specLabel(int slot, ActionSpec spec) {
        return labelForSlot(slot, spec.id);
    }

    /** True for a stored custom app: {@code app:<pkg>/<activity>}. */
    static boolean isAppAction(String actionId) {
        return parseAppComponent(actionId) != null;
    }

    static String formatAppAction(String pkg, String activity) {
        return APP_PREFIX + pkg + "/" + (activity == null ? "" : activity);
    }

    /** {pkg, activity} of an {@code app:<pkg>/<activity>} id (the activity may be empty), or null if it is not one. */
    static String[] parseAppComponent(String actionId) {
        if (actionId == null || !actionId.startsWith(APP_PREFIX)) return null;
        String rest = actionId.substring(APP_PREFIX.length());
        int slash = rest.indexOf('/');
        String pkg = slash < 0 ? rest : rest.substring(0, slash);
        String activity = slash < 0 ? "" : rest.substring(slash + 1);
        if (pkg.isEmpty()) return null;
        return new String[]{pkg, activity};
    }

    /** Screens and things that only the launcher's own activity can do. */
    private static boolean isLauncherAction(String a) {
        switch (a) {
            case "radio": case "music": case "video": case "apps": case "home": case "settings": case "cycle":
            case "aa": case "aa_disconnect": case "radio_seek_up": case "radio_seek_down":
            case "toggle_map": case "toggle_overview": case "toggle_visualizer": case "toggle_buildings":
                return true;
            default:
                return false;
        }
    }

    private static boolean started, tailing;
    private static volatile int cachedTakenOver = -1; // -1 unknown, 0 off, 1 on
    private static Process logcat;
    /** A held volume button steps once at the press, waits this long, then repeats at this pace. */
    private static final long HOLD_DELAY = 400, REPEAT_EVERY = 130;
    private static final long[] downAt = new long[LABELS.length], repeatAt = new long[LABELS.length];
    private static final Handler main = new Handler(Looper.getMainLooper());

    /** Maps a panel right-knob key code (McuKeyValue) to its configurable slot, or -1 if not a right-knob key. */
    static int panelKeySlot(int code, boolean stalkTakenOver) {
        if (code == 30 || code == 1) return KNOB_PRESS;
        if (code == 16 || code == 60 || code == 93 || (stalkTakenOver && code == 5)) return KNOB_CW;
        if (code == 17 || code == 59 || code == 92 || (stalkTakenOver && code == 6)) return KNOB_CCW;
        return -1;
    }

    private StalkKeys() { }

    /** What the button is set to: an id from {@link #SPECS} (never {@link #APP}), or {@code app:<pkg>/<activity>}. */
    static String actionId(Context c, int slot) {
        String id = prefs(c).getString(PREF[slot], "default");
        if (isAppAction(id)) return id;
        ActionSpec a = spec(id);
        return a == null || a.id.equals(APP) ? "default" : a.id;
    }

    /** What the settings row says: the action's name, or the chosen app's. */
    static String displayLabel(Context c, int slot) {
        String id = actionId(c, slot);
        String[] app = parseAppComponent(id);
        if (app == null) return labelForSlot(slot, id);
        String label = prefs(c).getString(LABEL_PREF + slot, "");
        if (label != null && !label.isEmpty()) return label;
        int dot = app[0].lastIndexOf('.');
        return dot >= 0 && dot < app[0].length() - 1 ? app[0].substring(dot + 1) : app[0];
    }

    /** Saves the choice. customLabel is the app's name for an {@code app:...} id, and is not used for the others. */
    static void setAction(Context c, int slot, String actionId, String customLabel) {
        String id = actionId == null || (!isAppAction(actionId) && spec(actionId) == null) || APP.equals(actionId)
                ? "default" : actionId;
        SharedPreferences.Editor e = prefs(c).edit().putString(PREF[slot], id);
        if (isAppAction(id) && customLabel != null && !customLabel.isEmpty()) e.putString(LABEL_PREF + slot, customLabel);
        else e.remove(LABEL_PREF + slot);
        e.apply();
        follow(c);
    }

    /** Every button back to its default (stored as "default"). */
    static void resetAll(Context c) {
        SharedPreferences.Editor e = prefs(c).edit();
        for (int slot = 0; slot < PREF.length; slot++) e.putString(PREF[slot], "default").remove(LABEL_PREF + slot);
        e.apply();
        follow(c);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("home", Context.MODE_PRIVATE);
    }

    /** True once tools/stalk.sh has told the CAN app to leave the buttons alone (cached; zero IPC in onDraw). */
    static boolean takenOver(Context c) {
        int cached = cachedTakenOver;
        if (cached >= 0) return cached == 1;
        return refreshTakenOver(c);
    }

    private static boolean refreshTakenOver(Context c) {
        boolean on = Settings.System.getInt(c.getContentResolver(), TAKEOVER, 0) == 1;
        cachedTakenOver = on ? 1 : 0;
        return on;
    }

    /** Once per process; safe to call again. Main thread only. */
    static void start(Context context) {
        if (started) return;
        started = true;
        Context app = context.getApplicationContext();
        Thread init = new Thread(() -> {
            refreshTakenOver(app);
            follow(app);
        }, "stalk-init");
        init.setDaemon(true);
        init.start();
        app.getContentResolver().registerContentObserver(Settings.System.getUriFor(TAKEOVER), false,
                new ContentObserver(main) {
                    @Override public void onChange(boolean selfChange) {
                        Thread t = new Thread(() -> {
                            refreshTakenOver(app);
                            follow(app);
                        }, "stalk-sync");
                        t.setDaemon(true);
                        t.start();
                    }
                });
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                Bundle extras = intent.getExtras();
                Object value = extras == null ? null : extras.get("extra_key_value");
                if (!(value instanceof Number)) return;
                int code = ((Number) value).intValue();
                int knobSlot = panelKeySlot(code, takenOver(c));
                if (knobSlot >= 0) {
                    firePanelKnob(c, knobSlot);
                    return;
                }
                if (takenOver(c)) return; // the frames tell us, and nothing else got this far
                for (int slot = 0; slot < BROADCAST_CODES.length; slot++) {
                    if (BROADCAST_CODES[slot] >= 0 && BROADCAST_CODES[slot] == code) fire(c, slot, 1, false);
                }
            }
        }, new IntentFilter("com.nwd.action.ACTION_KEY_VALUE"));
    }

    /** Reads the frames from the log while they matter (the takeover, or the trip button has a job). */
    private static synchronized void follow(Context context) {
        Context c = context.getApplicationContext();
        if (!wanted(c)) {
            if (logcat != null) logcat.destroy();
            return;
        }
        if (tailing || c.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return;
        tailing = true;
        new Thread(() -> {
            try {
                while (wanted(c)) {
                    Process p = new ProcessBuilder("logcat", "-v", "threadtime", "-T", "1", "Can:D", "*:S")
                            .redirectErrorStream(true).start();
                    synchronized (StalkKeys.class) { logcat = p; }
                    BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = in.readLine()) != null) onLine(c, line);
                    p.destroy();
                    SystemClock.sleep(1000);
                }
            } catch (IOException e) {
                Log.w("206Home", "stalk log failed", e);
            } finally {
                synchronized (StalkKeys.class) { tailing = false; }
            }
        }, "stalk-keys").start();
    }

    private static boolean wanted(Context c) {
        return takenOver(c) || !"default".equals(actionId(c, TRIP));
    }

    /** 2E 20 02 code state checksum */
    private static void onLine(Context c, String line) {
        Matcher m = LOG_FRAME.matcher(line);
        if (!m.find()) return;
        String hex = m.group(1);
        if (hex.length() < 12 || !hex.startsWith("2E2002")) return;
        int code = Integer.parseInt(hex.substring(6, 8), 16), state = Integer.parseInt(hex.substring(8, 10), 16);
        for (int slot = 0; slot < FRAME_CODES.length; slot++) {
            if (FRAME_CODES[slot] < 0 || FRAME_CODES[slot] != code) continue;
            if (slot != TRIP && !takenOver(c)) return; // the car acts on it, and the broadcast tells us
            int s = slot;
            main.post(() -> fire(c, s, state, true));
        }
    }

    private static void firePanelKnob(Context c, int slot) {
        String action = actionId(c, slot);
        if ("default".equals(action)) action = DEFAULTS[slot];
        long now = SystemClock.uptimeMillis();
        long debounceMs = (slot == KNOB_CW || slot == KNOB_CCW) ? 80L : 250L;
        if (now - downAt[slot] < debounceMs) return;
        downAt[slot] = now;
        run(c, action);
    }

    /** A button was pressed (state 1), held (2) or let go (0). */
    private static void fire(Context c, int slot, int state, boolean fromFrame) {
        if (state == 0) {
            downAt[slot] = 0;
            repeatAt[slot] = 0;
            return;
        }
        String action = actionId(c, slot);
        if (action.equals("default")) {
            if (!takenOver(c)) return; // the car does it
            action = DEFAULTS[slot];
        }
        boolean volume = action.equals("volup") || action.equals("voldown");
        if (state == 2 && !volume) return; // only the volume goes on while held
        long now = SystemClock.uptimeMillis();
        if (state == 2) {
            // Held: not before the hold delay after the press, so that a firm press is one step and not two
            if (repeatAt[slot] == 0) { // the press was missed: count the delay from here
                repeatAt[slot] = now + HOLD_DELAY;
                return;
            }
            if (now < repeatAt[slot]) return;
            repeatAt[slot] = now + REPEAT_EVERY;
            run(c, action);
            return;
        }
        // A press. Non-volume CAN buttons stay latched until released (state 0, or 1500 ms safety).
        if (!volume && fromFrame && downAt[slot] != 0 && now - downAt[slot] < 1500) return;
        if (now - downAt[slot] < (fromFrame || volume ? 250 : 400)) return;
        downAt[slot] = now;
        repeatAt[slot] = now + HOLD_DELAY;
        run(c, action);
    }

    private static void run(Context c, String action) {
        if (isLauncherAction(action)) {
            // Toggles and radio seeks work without bringing the launcher to the front
            if (HomeActivity.stalkQuiet(action)) return;
            c.startActivity(new Intent(c, HomeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("open", action));
            return;
        }
        String[] app = parseAppComponent(action);
        if (app != null) {
            launchApp(c, app[0], app[1]);
            return;
        }
        switch (action) {
            case "mute":
                VolumeOverlay.toggleMute();
                break;
            case "volup":
                VolumeOverlay.step(1);
                break;
            case "voldown":
                VolumeOverlay.step(-1);
                break;
            case "voice":
                if (AndroidAuto.isConnected()) {
                    AndroidAuto.sendMediaKey(c, AndroidAuto.KEY_VOICE);
                    break;
                }
                try {
                    c.startActivity(new Intent(Intent.ACTION_VOICE_COMMAND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException | SecurityException e) {
                    Log.w("206Home", "no voice assistant: " + e);
                }
                break;
            case "aa_toggle":
                // On the launcher's own home: go to Android Auto (the normal open path, with its auto-wait).
                // Anywhere else (Android Auto, another app): pull the launcher back to the front.
                c.startActivity(new Intent(c, HomeActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("open", HomeActivity.dockShowing() ? "aa" : "home"));
                break;
            case "aa_nav":
                AndroidAuto.sendMediaKey(c, AndroidAuto.KEY_NAV);
                AndroidAuto.open(c);
                break;
            case "aa_phone":
                AndroidAuto.sendMediaKey(c, AndroidAuto.KEY_TEL);
                AndroidAuto.open(c);
                break;
            case "aa_media":
                AndroidAuto.sendMediaKey(c, AndroidAuto.KEY_MEDIA);
                AndroidAuto.open(c);
                break;
            case "reset_wifi":
                DeviceControl.resetWifi(c, null, null);
                break;
            case "next": case "previous": case "toggle":
                HomeActivity.media(c, action);
                break;
            default: // "none", and anything this build does not know
                break;
        }
    }

    private static void launchApp(Context c, String pkg, String activity) {
        try {
            Intent intent = activity.isEmpty()
                    ? c.getPackageManager().getLaunchIntentForPackage(pkg)
                    : new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(new ComponentName(pkg, activity));
            if (intent == null) throw new ActivityNotFoundException(pkg);
            c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w("206Home", "stalk app " + pkg + "/" + activity + " failed: " + e);
        }
    }
}
