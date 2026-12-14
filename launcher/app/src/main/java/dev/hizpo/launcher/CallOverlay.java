package dev.hizpo.launcher;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Our own call screen (CallView), drawn over whatever is on screen while the head unit's
 * Bluetooth hands free has a call. It only appears while the stock floating call window is switched
 * off (tools/launcher.sh default). Calls made through Android Auto are Android Auto's to show. The
 * call itself belongs to the vendor's Bluetooth service, spoken to here by hand: see dump/src/btphone,
 * com.bt.BTFeature.
 *
 * Minimised, it is a card in the home screen's side panel, or a small bar at the top of any other app.
 */
class CallOverlay {
    private static final ComponentName STOCK = new ComponentName("com.nwd.android.phone",
            "com.nwd.android.phone.FloatBar");
    private static final String SERVICE = "com.bt.BTFeature";
    private static final int ANSWER = 14, HANG_UP = 15, SEND_TONE = 22, SWITCH_AUDIO = 28, SET_MUTE = 58;
    private static final int INCOMING = 3, OUTGOING = 4; // key_bt_state; 5 and up is talking, below 3 no call

    private static final int NONE = 0, FULL = 1, BAR = 2; // what our window is
    private static final int LEAVE_MS = 220; // CallView's way out
    private static final int PHOTO_PX = 112;

    private static CallOverlay instance;

    private final Context context;
    private final ContentResolver settings;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService photoExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "206CallPhoto");
        t.setDaemon(true);
        return t;
    });
    private CallView view;
    private IBinder service;

    private int state;
    private String number = "", name = "", contact = "", photoKey = "", photoNumber = "";
    private Bitmap photo;
    private int photoGen;
    private long talkingSince;
    private boolean muted, onPhone, folded;
    private int shape = NONE;
    private boolean leaving;

    /** Once per process; safe to call again. Main thread only. */
    static void start(Context context) {
        if (instance == null) instance = new CallOverlay(context.getApplicationContext());
    }

    /** The home screen came, went, opened its app list or loaded its page. */
    static void follow() {
        CallOverlay o = instance;
        if (o == null) return;
        // ContentObserver already tracks key_bt_state transitions; when no call is active,
        // skip the synchronous Settings.System Binder IPC and redundant HomeActivity.call(null).
        if (!o.debug && o.state < INCOMING) return;
        o.update();
    }

    /** A button on the home screen's call card. Main thread only. */
    static void press(String action) {
        if (instance != null) instance.act(action);
    }

    private boolean debug, debugNight;
    private int debugState;

    /**
     * Debug builds only (see HomeActivity): shows the call screen without a call.
     * spec: off, or phase:name:number:seconds:flags, e.g. active:Alex:5550100:75:mn with
     * flags m(uted) p(hone) f(olded) n(ight).
     */
    static void debug(String spec) {
        if (instance == null) return;
        CallOverlay o = instance;
        if (spec.equals("off")) {
            o.debug = false;
            o.debugState = 0;
        } else {
            String[] p = (spec + ":::::").split(":", -1);
            o.debug = true;
            o.debugState = p[0].startsWith("in") ? INCOMING : p[0].startsWith("out") ? OUTGOING : 5;
            o.name = p[1];
            o.number = p[2];
            o.contact = o.number.isEmpty() ? "" : o.lookUp(o.number);
            o.photo = null;
            o.photoKey = "";
            o.photoNumber = "";
            o.photoGen++;
            long seconds = p[3].isEmpty() ? 0 : Long.parseLong(p[3]);
            o.talkingSince = o.debugState > OUTGOING ? Math.max(1, SystemClock.elapsedRealtime() - seconds * 1000) : 0;
            o.muted = p[4].contains("m");
            o.onPhone = p[4].contains("p");
            o.folded = p[4].contains("f");
            o.debugNight = p[4].contains("n");
            o.state = o.debugState; // already in the call: do not reset the fold
        }
        o.update();
    }

    /** What the buttons do with no call behind them. */
    private void debugAct(String action) {
        switch (action) {
            case "hangup": debug("off"); return;
            case "mute": muted = !muted; break;
            case "phone": onPhone = !onPhone; break;
            case "fold": folded = true; break;
            case "unfold": folded = false; break;
            case "answer": debugState = 5; state = 5; talkingSince = SystemClock.elapsedRealtime(); break;
        }
        update();
    }

    private CallOverlay(Context context) {
        this.context = context;
        this.settings = context.getContentResolver();
        context.bindService(new Intent("com.bt.ACTION_START_SERVICE").setPackage("com.bt.bc03"),
                connection, Context.BIND_AUTO_CREATE);

        IntentFilter filter = new IntentFilter();
        for (String action : new String[]{"com.bt.ACTION_BT_INCOMING_NUMBER", "com.bt.ACTION_BT_INCOMING_NAME",
                "com.bt.ACTION_BT_OUTGOING_NUMBER", "com.bt.ACTION_BT_OUTGOING_NAME",
                "com.nwd.ACTION_BT_MIC_MUTE_STATE_CHANGE", "com.nwd.ACTION_BT_VOICE_AT_CAR",
                "com.nwd.ACTION_BT_VOICE_AT_PHONE"}) {
            filter.addAction(action);
        }
        context.registerReceiver(receiver, filter);

        ContentObserver observer = new ContentObserver(handler) {
            @Override public void onChange(boolean self) {
                update();
            }
        };
        for (String key : new String[]{"key_bt_state", "mcu_backcar_state", "high_beam_state"}) {
            settings.registerContentObserver(Settings.System.getUriFor(key), false, observer);
        }
        // Started in the middle of a call: the number was announced before we listened
        if (Settings.System.getInt(settings, "key_bt_state", 0) >= INCOMING) {
            setNumber(Settings.System.getString(settings, "key_call_num"));
        }
        update();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName component, IBinder binder) {
            service = binder;
        }
        @Override public void onServiceDisconnected(ComponentName component) {
            service = null;
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (action.endsWith("_NUMBER")) {
                setNumber(intent.getStringExtra("extra_phone_number"));
            }
            String announced = intent.getStringExtra("extra_phone_name");
            if (announced != null && !announced.isEmpty()) name = announced;
            if (action.endsWith("MIC_MUTE_STATE_CHANGE")) muted = intent.getBooleanExtra("extra_bt_mic_mute_state", muted);
            else if (action.endsWith("VOICE_AT_CAR")) onPhone = false;
            else if (action.endsWith("VOICE_AT_PHONE")) onPhone = true;
            update();
        }
    };

    private void setNumber(String value) {
        if (value == null || value.isEmpty() || value.equals(number)) return;
        number = value;
        contact = lookUp(value);
    }

    /** The name in the Bluetooth phone book or system contacts, or empty. */
    private String lookUp(String wanted) {
        String end = lastDigits(wanted);
        if (!end.isEmpty()) {
            try (Cursor rows = settings.query(Uri.parse("content://com.nwd.bt.provider/phonebook"),
                    new String[]{"phonebook_name", "phonebook_number"}, null, null, null)) {
                while (rows != null && rows.moveToNext()) {
                    String other = rows.getString(1);
                    String found = rows.getString(0);
                    if (other != null && lastDigits(other).equals(end) && found != null && !found.trim().isEmpty()) {
                        return found.trim();
                    }
                }
            } catch (SecurityException e) {
                Log.w("206Home", "phone book permission missing", e);
            } catch (RuntimeException e) {
                Log.w("206Home", "phone book not readable", e);
            }
        }
        String trimmed = wanted == null ? "" : wanted.trim();
        if (trimmed.isEmpty()) return "";
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(trimmed));
        try (Cursor rows = settings.query(uri,
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (rows != null && rows.moveToFirst()) {
                String found = rows.getString(0);
                if (found != null && !found.trim().isEmpty()) return found.trim();
            }
        } catch (SecurityException e) {
            Log.w("206Home", "contacts permission missing", e);
        } catch (RuntimeException e) {
            Log.w("206Home", "contacts lookup failed", e);
        }
        return "";
    }

    /** Queries a 112x112 contact thumbnail off-thread whenever caller number/name changes. */
    private void requestPhoto() {
        String who = name.isEmpty() ? contact : name;
        String key = number + "\0" + who;
        if (key.equals(photoKey)) return;
        boolean sameNumber = !number.isEmpty() && number.equals(photoNumber);
        photoKey = key;
        if (sameNumber && photo != null) return;
        photoNumber = number;
        photo = null;
        final int gen = ++photoGen;
        final String qNum = number, qWho = who;
        if (qNum.isEmpty() && qWho.isEmpty()) return;
        photoExec.execute(() -> {
            Bitmap bmp = queryPhoto(qNum, qWho);
            handler.post(() -> {
                if (gen != photoGen || state < INCOMING) return;
                if (bmp != null) {
                    photo = bmp;
                    update();
                }
            });
        });
    }

    private Bitmap queryPhoto(String num, String who) {
        String photoUri = null;
        if (num != null && !num.isEmpty()) {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num));
            try (Cursor c = settings.query(uri,
                    new String[]{ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI}, null, null, null)) {
                if (c != null && c.moveToFirst()) photoUri = c.getString(0);
            } catch (SecurityException e) {
                Log.w("206Home", "contacts photo permission missing", e);
                return null;
            } catch (RuntimeException e) {
                Log.w("206Home", "contacts photo lookup failed", e);
            }
        }
        if ((photoUri == null || photoUri.isEmpty()) && who != null && !who.isEmpty()) {
            Uri uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(who));
            try (Cursor c = settings.query(uri,
                    new String[]{ContactsContract.Contacts.PHOTO_THUMBNAIL_URI, ContactsContract.Contacts.DISPLAY_NAME},
                    null, null, null)) {
                String fallback = null;
                while (c != null && c.moveToNext()) {
                    String candidate = c.getString(0);
                    if (candidate == null || candidate.isEmpty()) continue;
                    String display = c.getString(1);
                    if (display != null && display.trim().equalsIgnoreCase(who.trim())) {
                        photoUri = candidate;
                        break;
                    }
                    if (fallback == null) fallback = candidate;
                }
                if (photoUri == null || photoUri.isEmpty()) photoUri = fallback;
            } catch (SecurityException e) {
                Log.w("206Home", "contacts photo permission missing", e);
                return null;
            } catch (RuntimeException e) {
                Log.w("206Home", "contacts photo lookup failed", e);
            }
        }
        if (photoUri == null || photoUri.isEmpty()) return null;
        return decodeThumb(Uri.parse(photoUri));
    }

    private Bitmap decodeThumb(Uri uri) {
        try (InputStream in = settings.openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[4096];
            int total = 0, n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 4 * 1024 * 1024) return null;
                out.write(buf, 0, n);
            }
            byte[] data = out.toByteArray();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
            int sample = 1;
            while (opts.outWidth / (sample * 2) >= PHOTO_PX && opts.outHeight / (sample * 2) >= PHOTO_PX) {
                sample *= 2;
            }
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (raw == null) return null;
            if (raw.getWidth() == PHOTO_PX && raw.getHeight() == PHOTO_PX) return raw;
            Bitmap scaled = Bitmap.createBitmap(PHOTO_PX, PHOTO_PX, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(scaled);
            float scale = Math.max((float) PHOTO_PX / raw.getWidth(), (float) PHOTO_PX / raw.getHeight());
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate((PHOTO_PX - raw.getWidth() * scale) * 0.5f,
                    (PHOTO_PX - raw.getHeight() * scale) * 0.5f);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(raw, m, p);
            raw.recycle();
            return scaled;
        } catch (IOException | SecurityException e) {
            Log.w("206Home", "contact photo decode failed", e);
            return null;
        } catch (RuntimeException e) {
            Log.w("206Home", "contact photo decode failed", e);
            return null;
        }
    }

    /** Enough of a number to match it with or without its country code. */
    private static String lastDigits(String number) {
        String digits = number.replaceAll("\\D", "");
        return digits.substring(Math.max(0, digits.length() - 8));
    }

    /** Brings the screen in line with the call. */
    private void update() {
        int next = debug ? debugState : Settings.System.getInt(settings, "key_bt_state", 0);
        if (next < INCOMING) {
            if (state >= INCOMING) { // the call is over
                number = name = contact = photoKey = photoNumber = "";
                photo = null;
                photoGen++;
                talkingSince = 0;
                muted = onPhone = folded = false;
            }
            state = next;
            HomeActivity.call(null);
            show(NONE);
            return;
        }
        if (next == INCOMING && state != INCOMING) folded = false;
        state = next;
        if (state > OUTGOING && talkingSince == 0) talkingSince = SystemClock.elapsedRealtime();
        requestPhoto();

        // The reverse camera matters more than the call, which carries on without a screen
        if (!debug && "1".equals(Settings.System.getString(settings, "mcu_backcar_state"))) {
            detach(); // at once
            return;
        }
        if (!debug && (androidAuto() || !Settings.canDrawOverlays(context) || context.getPackageManager()
                .getComponentEnabledSetting(STOCK) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED)) {
            HomeActivity.call(null);
            show(NONE);
            return;
        }
        boolean onHome = folded && HomeActivity.dockShowing();
        HomeActivity.call(onHome ? describe() : null);
        show(onHome ? NONE : folded ? BAR : FULL);
    }

    /** Changes the window, letting what is there leave first. */
    private void show(int wanted) {
        if (leaving) return; // gone() looks again
        if (wanted == shape) {
            if (shape != NONE) render();
        } else if (shape == NONE) {
            attach(wanted);
        } else {
            leaving = true;
            if (view != null) view.hide();
            handler.postDelayed(gone, LEAVE_MS);
        }
    }

    private final Runnable gone = () -> {
        detach();
        update();
    };

    private static volatile boolean aaActive;
    private static volatile boolean aaProjectionVisible;

    static void setAndroidAutoActive(boolean active) {
        aaActive = active;
    }

    static void setAndroidAutoVisible(boolean visible) {
        aaProjectionVisible = visible;
    }

    private static boolean androidAuto() {
        return aaActive && aaProjectionVisible;
    }

    private void attach(int wanted) {
        if (view == null) view = new CallView(context, this::act);
        boolean bar = wanted == BAR;
        WindowManager.LayoutParams place = new WindowManager.LayoutParams(
                bar ? 480 : WindowManager.LayoutParams.MATCH_PARENT, bar ? 116 : WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        place.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        view.show(describe());
        context.getSystemService(WindowManager.class).addView(view, place);
        shape = wanted;
        view.enter();
    }

    private void detach() {
        handler.removeCallbacks(gone);
        leaving = false;
        shape = NONE;
        if (view != null && view.getParent() != null) context.getSystemService(WindowManager.class).removeView(view);
    }

    private void render() {
        if (view != null) view.show(describe());
    }

    private CallInfo describe() {
        String who = name.isEmpty() ? contact : name;
        boolean night = debug ? debugNight : "1".equals(Settings.System.getString(settings, "high_beam_state"));
        return new CallInfo(state == INCOMING ? CallInfo.INCOMING : state == OUTGOING ? CallInfo.OUTGOING : CallInfo.ACTIVE,
                who, initials(who), number, talkingSince, muted, onPhone, folded, night, photo);
    }

    /** The first letters of the first and last word, or empty when no name is known. */
    private static String initials(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) return "";
        String first = "", last = "";
        int count = 0;
        for (String word : trimmed.split("\\s+")) {
            String ch = firstLetter(word);
            if (ch.isEmpty()) continue;
            if (count == 0) first = ch;
            last = ch;
            count++;
        }
        if (count == 1) return first;
        if (count > 1) return first + last;
        int cp = trimmed.codePointAt(0);
        for (int i = 0; i < trimmed.length(); ) {
            int c = trimmed.codePointAt(i);
            if (Character.isLetterOrDigit(c)) {
                cp = c;
                break;
            }
            i += Character.charCount(c);
        }
        return new String(Character.toChars(Character.toUpperCase(cp)));
    }

    private static String firstLetter(String word) {
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            if (Character.isLetter(cp)) return new String(Character.toChars(Character.toUpperCase(cp)));
            i += Character.charCount(cp);
        }
        return "";
    }

    private void send(int code, Integer argument) {
        if (service == null) return;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            if (argument != null) data.writeInt(argument);
            service.transact(code, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            Log.w("206Home", "Bluetooth service call " + code + " failed", e);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void act(String action) {
        if (state < INCOMING) return;
        if (debug && !action.startsWith("key")) { debugAct(action); return; }
        switch (action) {
            case "answer": send(ANSWER, null); break;
            case "hangup": send(HANG_UP, null); break;
            case "mute": send(SET_MUTE, (muted = !muted) ? 1 : 0); break;
            case "phone": send(SWITCH_AUDIO, null); onPhone = !onPhone; break;
            case "fold": folded = true; break;
            case "unfold": folded = false; break;
            default:
                if (action.startsWith("key")) send(SEND_TONE, (int) action.charAt(3));
                return;
        }
        update();
    }
}
