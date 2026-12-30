package dev.hizpo.launcher;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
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
    static final int INCOMING = 3, OUTGOING = 4; // key_bt_state; 5 and up is talking, below 3 no call

    private static final int NONE = 0, FULL = 1, BAR = 2; // what our window is
    private static final int LEAVE_MS = 220; // CallView's way out
    private static final int PHOTO_PX = 112;
    private static final long OUTGOING_CONFIRM_MS = 350L;
    private static final long CONTACT_RETRY_MS = 1200L;
    static final long VOICE_GRACE_MS = 5000L;

    private static CallOverlay instance;

    private final Context context;
    private final ContentResolver settings;
    private final Uri keyCallNumUri = Settings.System.getUriFor("key_call_num");
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService lookupExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "206CallLookup");
        t.setDaemon(true);
        return t;
    });
    private CallView view;
    private IBinder service;

    private final CallSession session = new CallSession();
    private String lookupKey = "", photoKey = "", photoNumber = "";
    private String staleKeyCallNum = "";
    private byte[] aaThumbBytes, photoThumbBytes;
    private Bitmap photo;
    private int lookupGen;
    private long talkingSince;
    private boolean muted, onPhone, folded;
    private int shape = NONE;
    private boolean leaving;
    private boolean outgoingConfirmScheduled, keyCallNumInFlight, keyCallNumChangedForCall, retryScheduled;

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
        if (!o.debug && o.session.btState < INCOMING) return;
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
            o.session.onIdle(0);
            o.resetUiArtifacts();
        } else {
            String[] p = (spec + ":::::").split(":", -1);
            o.debug = true;
            o.debugState = p[0].startsWith("in") ? INCOMING : p[0].startsWith("out") ? OUTGOING : 5;
            o.session.onIdle(0);
            o.session.onBtState(o.debugState, SystemClock.elapsedRealtime());
            o.session.onNumber(p[2]);
            o.session.onAnnouncedName(p[1]);
            o.resetUiArtifacts();
            long seconds = p[3].isEmpty() ? 0 : Long.parseLong(p[3]);
            o.talkingSince = o.debugState > OUTGOING ? Math.max(1, SystemClock.elapsedRealtime() - seconds * 1000) : 0;
            o.muted = p[4].contains("m");
            o.onPhone = p[4].contains("p");
            o.folded = p[4].contains("f");
            o.debugNight = p[4].contains("n");
            o.requestLookup(false);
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
            case "answer":
                debugState = 5;
                session.onBtState(5, SystemClock.elapsedRealtime());
                talkingSince = SystemClock.elapsedRealtime();
                break;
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
                onChange(self, null);
            }

            @Override public void onChange(boolean self, Uri uri) {
                if (keyCallNumUri.equals(uri)) {
                    keyCallNumChangedForCall = true;
                    readKeyCallNumAsync(true);
                    return;
                }
                update();
            }
        };
        for (String key : new String[]{"key_bt_state", "key_call_num", "mcu_backcar_state", "high_beam_state"}) {
            settings.registerContentObserver(Settings.System.getUriFor(key), false, observer);
        }
        // Snapshot any leftover key_call_num on startup off-thread: if a call is already in progress
        // at process start we adopt it; if idle we record it as stale so it never triggers Assistant.
        final int initialBtState = Settings.System.getInt(settings, "key_bt_state", 0);
        lookupExec.execute(() -> {
            String initialNum = readSettingString("key_call_num");
            handler.post(() -> {
                if (initialBtState < INCOMING && session.btState < INCOMING) {
                    staleKeyCallNum = initialNum;
                } else if (session.btState >= INCOMING && session.number.isEmpty() && !initialNum.isEmpty()) {
                    if (session.onNumber(initialNum)) {
                        requestLookup(false);
                        update();
                    }
                }
            });
        });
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
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            boolean lookupNeeded = false;
            if (action.endsWith("_NUMBER")) {
                if (applyIncomingNumber(intent.getStringExtra("extra_phone_number"))) {
                    lookupNeeded = true;
                }
            }
            if (session.onAnnouncedName(intent.getStringExtra("extra_phone_name"))) {
                lookupNeeded = true;
            }
            if (action.endsWith("MIC_MUTE_STATE_CHANGE")) muted = intent.getBooleanExtra("extra_bt_mic_mute_state", muted);
            else if (action.endsWith("VOICE_AT_CAR")) onPhone = false;
            else if (action.endsWith("VOICE_AT_PHONE")) onPhone = true;
            if (lookupNeeded) requestLookup(true);
            update();
        }
    };

    private boolean applyIncomingNumber(String value) {
        if (!session.onNumber(value)) return false;
        handler.removeCallbacks(confirmOutgoing);
        outgoingConfirmScheduled = false;
        handler.removeCallbacks(retryLookup);
        retryScheduled = false;
        return true;
    }

    private String readSettingString(String key) {
        try {
            String v = Settings.System.getString(settings, key);
            return v != null ? v.trim() : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private void readKeyCallNumAsync(boolean fromObserver) {
        if (keyCallNumInFlight) return;
        keyCallNumInFlight = true;
        final int gen = lookupGen;
        lookupExec.execute(() -> {
            String num = readSettingString("key_call_num");
            handler.post(() -> {
                keyCallNumInFlight = false;
                if (gen != lookupGen) return;
                if (session.btState < INCOMING) {
                    staleKeyCallNum = num;
                    return;
                }
                if (num.isEmpty()) return;
                // Adopt key_call_num only if we started mid-call, key_call_num changed for this call,
                // or it differs from the stale number that was sitting in Settings while idle.
                boolean allowed = !session.sawIdleBeforeCall
                        || fromObserver
                        || keyCallNumChangedForCall
                        || !numbersMatch(num, staleKeyCallNum);
                if (!allowed) return;
                if (applyIncomingNumber(num)) {
                    requestLookup(true);
                    update();
                }
            });
        });
    }

    private final Runnable confirmOutgoing = () -> {
        outgoingConfirmScheduled = false;
        if (debug || session.btState != OUTGOING) return;
        session.outgoingConfirmSettled = true;
        update();
    };

    private final Runnable retryLookup = () -> {
        retryScheduled = false;
        if (session.btState < INCOMING) return;
        if (!session.effectiveNumber().isEmpty() && session.displayName().isEmpty()) {
            requestLookup(true);
        }
    };

    private void resetUiArtifacts() {
        handler.removeCallbacks(confirmOutgoing);
        handler.removeCallbacks(retryLookup);
        outgoingConfirmScheduled = false;
        retryScheduled = false;
        lookupKey = "";
        photoKey = "";
        photoNumber = "";
        photoThumbBytes = null;
        photo = null;
        lookupGen++;
        talkingSince = 0;
        muted = onPhone = folded = false;
    }

    /** Queries phonebook / contacts / photo off the main thread whenever caller identity changes. */
    private void requestLookup(boolean forceContactRetry) {
        final String qNum = session.effectiveNumber();
        final String currentWho = session.displayName();
        final byte[] thumb = session.aaMatchesCurrentCall() ? aaThumbBytes : null;
        final String nextLookupKey = qNum + "\0" + currentWho;
        final boolean needContact = !qNum.isEmpty() && session.contact.isEmpty()
                && (forceContactRetry || !nextLookupKey.equals(lookupKey));
        final String nextPhotoKey = qNum + "\0" + currentWho + "\0" + (thumb != null ? thumb.length : 0);
        final boolean sameNumber = !qNum.isEmpty() && qNum.equals(photoNumber);
        final boolean needPhoto = (photo == null || (!sameNumber && !qNum.isEmpty()))
                && !nextPhotoKey.equals(photoKey)
                && (!qNum.isEmpty() || !currentWho.isEmpty() || (thumb != null && thumb.length > 0));
        if (!needContact && !needPhoto) return;

        lookupKey = nextLookupKey;
        photoKey = nextPhotoKey;
        if (!sameNumber) {
            photo = null;
            photoNumber = qNum;
        }
        photoThumbBytes = thumb;
        final int gen = ++lookupGen;
        final boolean alreadyRetried = retryScheduled;
        lookupExec.execute(() -> {
            LookupResult res = queryContactAndPhoto(qNum, currentWho, needContact, needPhoto, thumb);
            handler.post(() -> {
                if (gen != lookupGen || session.btState < INCOMING) return;
                boolean changed = false;
                if (!res.contactName.isEmpty() && session.onContactResolved(res.contactName, qNum)) {
                    changed = true;
                }
                if (res.photo != null && (photo == null || !qNum.equals(photoNumber) || res.photo != photo)) {
                    photo = res.photo;
                    photoNumber = qNum;
                    changed = true;
                }
                if (changed) {
                    update();
                } else if (!alreadyRetried && !qNum.isEmpty() && session.displayName().isEmpty()) {
                    retryScheduled = true;
                    handler.postDelayed(retryLookup, CONTACT_RETRY_MS);
                }
            });
        });
    }

    private static final class LookupResult {
        final String contactName;
        final Bitmap photo;

        LookupResult(String contactName, Bitmap photo) {
            this.contactName = contactName;
            this.photo = photo;
        }
    }

    private LookupResult queryContactAndPhoto(String num, String who, boolean needContact,
                                              boolean needPhoto, byte[] aaThumb) {
        String foundName = "";
        String photoUri = null;
        if (needContact && !num.isEmpty()) {
            foundName = queryBtPhonebook(num);
        }
        if ((needContact && foundName.isEmpty()) || (needPhoto && photoUri == null)) {
            if (!num.isEmpty()) {
                for (String candidate : phoneLookupCandidates(num)) {
                    Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                            Uri.encode(candidate));
                    try (Cursor c = settings.query(uri,
                            new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME,
                                    ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI},
                            null, null, null)) {
                        while (c != null && c.moveToNext()) {
                            String dn = c.getString(0);
                            if (foundName.isEmpty() && isUsableCallerName(dn, num)) {
                                foundName = dn.trim();
                            }
                            if (photoUri == null) {
                                String p = c.getString(1);
                                if (p != null && !p.isEmpty()) photoUri = p;
                            }
                            if (!foundName.isEmpty() && (!needPhoto || photoUri != null)) break;
                        }
                    } catch (SecurityException e) {
                        Log.w("206Home", "contacts permission missing", e);
                        break;
                    } catch (RuntimeException e) {
                        Log.w("206Home", "contacts lookup failed", e);
                    }
                    if (!foundName.isEmpty() && (!needPhoto || photoUri != null)) break;
                }
            }
        }
        Bitmap bmp = null;
        if (needPhoto) {
            if (photoUri != null && !photoUri.isEmpty()) {
                bmp = decodeThumb(Uri.parse(photoUri));
            }
            if (bmp == null && aaThumb != null && aaThumb.length > 0) {
                bmp = decodeThumbBytes(aaThumb);
            }
            String nameForPhoto = !foundName.isEmpty() ? foundName : who;
            if (bmp == null && nameForPhoto != null && !nameForPhoto.isEmpty()) {
                String byNameUri = queryContactPhotoByName(nameForPhoto);
                if (byNameUri != null && !byNameUri.isEmpty()) {
                    bmp = decodeThumb(Uri.parse(byNameUri));
                }
            }
        }
        return new LookupResult(foundName, bmp);
    }

    private String queryBtPhonebook(String wanted) {
        if (normalizeDigits(wanted).isEmpty()) return "";
        try (Cursor rows = settings.query(Uri.parse("content://com.nwd.bt.provider/phonebook"),
                new String[]{"phonebook_name", "phonebook_number"}, null, null, null)) {
            while (rows != null && rows.moveToNext()) {
                String other = rows.getString(1);
                String found = rows.getString(0);
                if (other != null && numbersMatch(other, wanted) && isUsableCallerName(found, wanted)) {
                    return found.trim();
                }
            }
        } catch (SecurityException e) {
            Log.w("206Home", "phone book permission missing", e);
        } catch (RuntimeException e) {
            Log.w("206Home", "phone book not readable", e);
        }
        return "";
    }

    private String queryContactPhotoByName(String who) {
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
                    return candidate;
                }
                if (fallback == null) fallback = candidate;
            }
            return fallback;
        } catch (SecurityException e) {
            Log.w("206Home", "contacts photo permission missing", e);
            return null;
        } catch (RuntimeException e) {
            Log.w("206Home", "contacts photo lookup failed", e);
            return null;
        }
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
            return decodeThumbBytes(out.toByteArray());
        } catch (IOException | SecurityException e) {
            Log.w("206Home", "contact photo decode failed", e);
            return null;
        } catch (RuntimeException e) {
            Log.w("206Home", "contact photo decode failed", e);
            return null;
        }
    }

    private static Bitmap decodeThumbBytes(byte[] data) {
        if (data == null || data.length == 0) return null;
        try {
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
        } catch (RuntimeException e) {
            Log.w("206Home", "contact photo bytes decode failed", e);
            return null;
        }
    }

    /** Brings the screen in line with the call. */
    private void update() {
        int next = debug ? debugState : Settings.System.getInt(settings, "key_bt_state", 0);
        if (next < INCOMING) {
            boolean wasInCall = session.btState >= INCOMING;
            if (wasInCall) {
                keyCallNumChangedForCall = false;
                if (!debug && !session.number.isEmpty()) staleKeyCallNum = session.number;
                session.clearAaCall();
                aaThumbBytes = null;
                resetUiArtifacts();
            }
            session.onIdle(next);
            HomeActivity.call(null);
            show(NONE);
            return;
        }
        if (next == INCOMING && session.btState != INCOMING) folded = false;
        session.onBtState(next, SystemClock.elapsedRealtime());

        if (!debug && session.shouldSuppress(SystemClock.elapsedRealtime())) {
            if (next == OUTGOING && !session.outgoingConfirmSettled && !outgoingConfirmScheduled) {
                outgoingConfirmScheduled = true;
                handler.postDelayed(confirmOutgoing, OUTGOING_CONFIRM_MS);
            }
            if (session.number.isEmpty() && !keyCallNumInFlight) {
                readKeyCallNumAsync(false);
            }
            HomeActivity.call(null);
            show(NONE);
            return;
        }
        if (outgoingConfirmScheduled) {
            handler.removeCallbacks(confirmOutgoing);
            outgoingConfirmScheduled = false;
        }
        if (!debug && session.number.isEmpty() && !keyCallNumInFlight) {
            readKeyCallNumAsync(false);
        }
        if (session.btState > OUTGOING && talkingSince == 0) talkingSince = SystemClock.elapsedRealtime();
        requestLookup(false);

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
        if (!active) {
            CallOverlay o = instance;
            if (o != null) {
                o.runOnMain(() -> {
                    o.session.clearAaAll();
                    o.aaThumbBytes = null;
                    o.update();
                });
            }
        }
    }

    static void setAndroidAutoVisible(boolean visible) {
        aaProjectionVisible = visible;
    }

    /** Forwards AA voice/mic session state so Google Assistant HFP SCO never opens the call screen. */
    static void setAaVoiceActive(boolean active) {
        CallOverlay o = instance;
        if (o == null) return;
        o.runOnMain(() -> {
            o.session.onAaVoiceActive(active, SystemClock.elapsedRealtime());
            o.update();
        });
    }

    /** Forwards decoded AAP CH_PHONE_STATUS caller metadata so AA contacts populate the call screen. */
    static void setAaPhoneStatus(boolean active, int phase, String number, String name, byte[] thumbnail) {
        CallOverlay o = instance;
        if (o == null) return;
        final byte[] thumbCopy = thumbnail != null && thumbnail.length > 0
                ? Arrays.copyOf(thumbnail, thumbnail.length) : null;
        o.runOnMain(() -> {
            o.session.onAaPhoneStatus(active, number, name);
            o.aaThumbBytes = active ? thumbCopy : null;
            if (active) {
                if (o.session.btState == INCOMING && phase == CallInfo.ACTIVE && o.talkingSince == 0) {
                    o.talkingSince = SystemClock.elapsedRealtime();
                }
                o.requestLookup(false);
            }
            o.update();
        });
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else handler.post(r);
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
        String who = session.displayName();
        String effectiveNum = session.effectiveNumber();
        boolean night = debug ? debugNight : "1".equals(Settings.System.getString(settings, "high_beam_state"));
        int st = session.btState;
        return new CallInfo(st == INCOMING ? CallInfo.INCOMING : st == OUTGOING ? CallInfo.OUTGOING : CallInfo.ACTIVE,
                who, initials(who), effectiveNum, talkingSince, muted, onPhone, folded, night, photo);
    }

    /** Strips URI/extension markers and returns digits only for phone number comparison. */
    static String normalizeDigits(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.regionMatches(true, 0, "tel:", 0, 4)) s = s.substring(4);
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi);
        int comma = s.indexOf(',');
        if (comma >= 0) s = s.substring(0, comma);
        StringBuilder digits = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') digits.append(c);
        }
        return digits.toString();
    }

    private static String stripLeadingZeros(String digits) {
        int i = 0;
        while (i < digits.length() && digits.charAt(i) == '0') i++;
        return i == 0 ? digits : digits.substring(i);
    }

    /** Matches two phone numbers across country codes, national trunk zeros, and punctuation. */
    static boolean numbersMatch(String a, String b) {
        String da = normalizeDigits(a), db = normalizeDigits(b);
        if (da.isEmpty() || db.isEmpty()) return false;
        if (da.equals(db)) return true;
        String sa = stripLeadingZeros(da), sb = stripLeadingZeros(db);
        if (!sa.isEmpty() && sa.equals(sb)) return true;
        int minLen = Math.min(sa.length(), sb.length());
        return minLen >= 7 && (sa.endsWith(sb) || sb.endsWith(sa));
    }

    /** Candidate strings to pass to ContactsContract.PhoneLookup from rawest to normalized. */
    static List<String> phoneLookupCandidates(String raw) {
        List<String> out = new ArrayList<>(3);
        if (raw == null) return out;
        String s = raw.trim();
        if (s.regionMatches(true, 0, "tel:", 0, 4)) s = s.substring(4).trim();
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi).trim();
        int comma = s.indexOf(',');
        if (comma >= 0) s = s.substring(0, comma).trim();
        if (!s.isEmpty()) out.add(s);
        String digits = normalizeDigits(s);
        if (!digits.isEmpty()) {
            String plusForm = s.startsWith("+") ? "+" + digits
                    : digits.startsWith("00") && digits.length() > 4 ? "+" + digits.substring(2)
                    : digits;
            if (!out.contains(plusForm)) out.add(plusForm);
            if (!out.contains(digits)) out.add(digits);
        }
        return out;
    }

    static boolean isAssistantLabel(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return s.equals("voice recognition") || s.equals("voice dial") || s.equals("voice dialing")
                || s.equals("google assistant") || s.equals("assistant") || s.equals("siri")
                || s.equals("voice search") || s.equals("voice command");
    }

    static boolean isPlaceholderName(String raw) {
        if (raw == null) return true;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() || s.equals("null") || s.equals("(null)")
                || s.equals("unknown") || s.equals("unknown number") || s.equals("unknown caller")
                || s.equals("private") || s.equals("private number") || s.equals("withheld")
                || s.equals("restricted") || s.equals("anonymous") || s.equals("no caller id")
                || s.equals("unavailable");
    }

    static boolean looksLikePhoneNumber(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.isEmpty()) return false;
        if (s.regionMatches(true, 0, "tel:", 0, 4)) s = s.substring(4).trim();
        boolean hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) return false;
            if (c >= '0' && c <= '9') hasDigit = true;
            else if (c != '+' && c != '-' && c != '(' && c != ')' && c != '.' && c != '/'
                    && c != '*' && c != '#' && !Character.isWhitespace(c)) {
                return false;
            }
        }
        return hasDigit;
    }

    /** True only when candidate is a real human/caller name (never blank, placeholder, assistant, or number). */
    static boolean isUsableCallerName(String candidate, String callerNumber) {
        if (isPlaceholderName(candidate) || isAssistantLabel(candidate) || looksLikePhoneNumber(candidate)) {
            return false;
        }
        String trimmed = candidate.trim();
        boolean hasLetter = false;
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            if (Character.isLetter(cp)) {
                hasLetter = true;
                break;
            }
            i += Character.charCount(cp);
        }
        if (!hasLetter) return false;
        return callerNumber == null || callerNumber.trim().isEmpty() || !numbersMatch(trimmed, callerNumber);
    }

    /**
     * Pure gate distinguishing Google Assistant / HFP SCO / Voice Recognition from real calls.
     * Real incoming calls (state 3, or any call that passed through state 3) are NEVER suppressed,
     * even when caller ID is hidden/private/empty.
     */
    static boolean shouldSuppressNonCall(int btState,
                                         boolean sawIdleBeforeCall,
                                         boolean hadIncoming,
                                         boolean hasRealCallerInfo,
                                         boolean aaCallActive,
                                         boolean aaVoiceActive,
                                         boolean withinVoiceGrace,
                                         boolean assistantLabel,
                                         boolean outgoingSettled) {
        if (btState < INCOMING) return true;
        if (btState == INCOMING || hadIncoming || aaCallActive) return false;
        if (assistantLabel && !hasRealCallerInfo) return true;
        if ((aaVoiceActive || withinVoiceGrace) && !hasRealCallerInfo) return true;
        if (!hasRealCallerInfo) {
            if (btState == OUTGOING) return true;
            if (btState >= 5 && sawIdleBeforeCall) return true;
            if (btState > 5) return true;
        }
        return false;
    }

    /** Testable pure call-session state holding HFP + contact + AA metadata and suppression state. */
    static final class CallSession {
        int btState;
        boolean sawIdleBeforeCall;
        boolean hadIncoming;
        boolean outgoingConfirmSettled;
        String number = "";
        String name = "";
        String contact = "";
        String rawAnnouncedName = "";
        boolean aaCallActive;
        String aaCallNumber = "";
        String aaCallName = "";
        boolean aaVoiceActive;
        long aaVoiceEndedAtMs;

        void onIdle(int nextState) {
            btState = nextState;
            sawIdleBeforeCall = true;
            hadIncoming = false;
            outgoingConfirmSettled = false;
            number = "";
            name = "";
            contact = "";
            rawAnnouncedName = "";
        }

        void clearAaCall() {
            aaCallActive = false;
            aaCallNumber = "";
            aaCallName = "";
        }

        void clearAaAll() {
            clearAaCall();
            aaVoiceActive = false;
            aaVoiceEndedAtMs = 0L;
        }

        void onBtState(int nextState, long nowMs) {
            if (nextState == INCOMING) {
                hadIncoming = true;
                outgoingConfirmSettled = false;
            }
            btState = nextState;
        }

        boolean onNumber(String raw) {
            if (raw == null) return false;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return false;
            if (isAssistantLabel(trimmed)) {
                rawAnnouncedName = trimmed;
                return false;
            }
            if (isPlaceholderName(trimmed)) return false;
            if (!number.isEmpty() && numbersMatch(trimmed, number)) {
                if (trimmed.length() > number.length()) number = trimmed;
                return contact.isEmpty();
            }
            if (!number.isEmpty()) {
                contact = "";
                name = "";
                rawAnnouncedName = "";
            }
            number = trimmed;
            return true;
        }

        boolean onAnnouncedName(String raw) {
            if (raw == null) return false;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return false;
            rawAnnouncedName = trimmed;
            if (isUsableCallerName(trimmed, effectiveNumber())) {
                if (!trimmed.equals(name)) {
                    name = trimmed;
                    return true;
                }
                return false;
            }
            if (looksLikePhoneNumber(trimmed) && number.isEmpty()) {
                return onNumber(trimmed);
            }
            return false;
        }

        boolean onContactResolved(String found, String forNumber) {
            if (forNumber != null && !forNumber.isEmpty()
                    && !number.isEmpty() && !numbersMatch(forNumber, number)) {
                return false;
            }
            if (!isUsableCallerName(found, effectiveNumber())) return false;
            String trimmed = found.trim();
            if (trimmed.equals(contact)) return false;
            contact = trimmed;
            return true;
        }

        void onAaPhoneStatus(boolean active, String num, String callerName) {
            aaCallActive = active;
            if (!active) {
                aaCallNumber = "";
                aaCallName = "";
                return;
            }
            String tNum = num != null ? num.trim() : "";
            String tName = callerName != null ? callerName.trim() : "";
            aaCallNumber = tNum;
            String effNum = !effectiveNumber().isEmpty() ? effectiveNumber() : tNum;
            aaCallName = isUsableCallerName(tName, effNum) ? tName : "";
            if (!tNum.isEmpty() && number.isEmpty() && !isPlaceholderName(tNum) && !isAssistantLabel(tNum)) {
                onNumber(tNum);
            }
        }

        void onAaVoiceActive(boolean active, long nowMs) {
            if (active) {
                aaVoiceActive = true;
                aaVoiceEndedAtMs = 0L;
            } else if (aaVoiceActive) {
                aaVoiceActive = false;
                aaVoiceEndedAtMs = nowMs;
            }
        }

        boolean aaMatchesCurrentCall() {
            return aaCallActive && (number.isEmpty() || aaCallNumber.isEmpty() || numbersMatch(number, aaCallNumber));
        }

        String effectiveNumber() {
            return !number.isEmpty() ? number : (aaCallActive ? aaCallNumber : "");
        }

        String displayName() {
            String eff = effectiveNumber();
            if (isUsableCallerName(name, eff)) return name;
            if (isUsableCallerName(contact, eff)) return contact;
            if (aaMatchesCurrentCall() && isUsableCallerName(aaCallName, eff)) return aaCallName;
            return "";
        }

        boolean hasRealCallerInfo() {
            return !effectiveNumber().isEmpty() || !displayName().isEmpty();
        }

        boolean shouldSuppress(long nowMs) {
            boolean withinGrace = !aaVoiceActive && aaVoiceEndedAtMs > 0L
                    && (nowMs - aaVoiceEndedAtMs) <= VOICE_GRACE_MS;
            boolean assistant = isAssistantLabel(rawAnnouncedName) || isAssistantLabel(number);
            return shouldSuppressNonCall(btState, sawIdleBeforeCall, hadIncoming, hasRealCallerInfo(),
                    aaMatchesCurrentCall(), aaVoiceActive, withinGrace, assistant, outgoingConfirmSettled);
        }
    }

    /** The first letters of the first and last word, or empty when no usable name is known. */
    static String initials(String name) {
        if (!isUsableCallerName(name, "")) return "";
        String trimmed = name.trim();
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
        return count > 1 ? first + last : "";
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
        if (session.btState < INCOMING) return;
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
