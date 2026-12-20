package dev.hizpo.launcher;

import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What is playing: from the media session of whichever app has one (including any third-party
 * music/podcast player), else active MediaStyle notifications or legacy music broadcasts, else the
 * head unit's stock music/video, radio, or Bluetooth app.
 */
class NowPlaying {
    static final int ART_PX = 96; // the cover as the card keeps it: a square, scaled once, here
    static final String SELF_PACKAGE = "dev.hizpo.launcher";
    private static final String ACTION_MUSIC_META = "com.android.music.metachanged";
    private static final String ACTION_MUSIC_STATE = "com.android.music.playstatechanged";
    private static final String ACTION_MUSIC_COMPLETE = "com.android.music.playbackcomplete";
    private static final String ACTION_SPOTIFY_META = "com.spotify.music.metadatachanged";
    private static final String ACTION_SPOTIFY_STATE = "com.spotify.music.playbackstatechanged";
    private static final long LEGACY_AUDIO_GRACE_MS = 3_000L;

    private static final Set<String> PKG_PREFIXES = new HashSet<>(Arrays.asList(
            "com", "org", "net", "io", "app", "de", "uk", "ru", "cn", "tv", "me", "co", "in", "fm"));
    private static final Set<String> PKG_GENERIC = new HashSet<>(Arrays.asList(
            "android", "app", "apps", "client", "mobile", "lite", "pro", "free", "ui",
            "player", "music", "audio", "media", "radio", "controller", "labs"));

    private static final ConcurrentHashMap<String, String> APP_NAME_CACHE = new ConcurrentHashMap<>();
    private static volatile Bitmap artBitmap;
    private static volatile String artBitmapKey = "";
    private static volatile MediaController lastController;

    private static boolean legacyRegistered;
    private static volatile Runnable activeOnChanged;
    private static volatile LegacyTrack legacyTrack = LegacyTrack.EMPTY;

    static final class LegacyTrack {
        static final LegacyTrack EMPTY = new LegacyTrack("", "", "", "", false, 0L, 0L, 0L);

        final String pkg, title, artist, album;
        final boolean playing;
        final long durationMs, positionMs, updatedMs;

        LegacyTrack(String pkg, String title, String artist, String album, boolean playing,
                    long durationMs, long positionMs, long updatedMs) {
            this.pkg = pkg;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.playing = playing;
            this.durationMs = durationMs;
            this.positionMs = positionMs;
            this.updatedMs = updatedMs;
        }
    }

    static final class SessionCandidate {
        final int index;
        final String pkg;
        final boolean self;
        final boolean playing;
        final boolean paused;
        final boolean hasMetadata;
        final long lastUpdateMs;

        SessionCandidate(int index, String pkg, boolean self, boolean playing, boolean paused,
                         boolean hasMetadata, long lastUpdateMs) {
            this.index = index;
            this.pkg = pkg;
            this.self = self;
            this.playing = playing;
            this.paused = paused;
            this.hasMetadata = hasMetadata;
            this.lastUpdateMs = lastUpdateMs;
        }
    }

    /** The cover for a key from the media feed, or null if it is not (or no longer) the one we hold. */
    static Bitmap art(String key) {
        if (key != null && key.startsWith("radio\u0001")) {
            return RadioLogoStore.getCachedForArtKey(key);
        }
        return key != null && !key.isEmpty() && key.equals(artBitmapKey) ? artBitmap : null;
    }

    static boolean isThirdPartySource(String source) {
        return source != null && !source.isEmpty()
                && !"com.nwd.radio".equals(source)
                && !"com.nwd.android.music.ui".equals(source)
                && !"com.nwd.android.video.ui".equals(source)
                && !AndroidAuto.PACKAGE.equals(source)
                && !SELF_PACKAGE.equals(source);
    }

    static String appName(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        String cached = APP_NAME_CACHE.get(pkg);
        if (cached != null) return cached;
        String resolved = null;
        if (context != null) {
            try {
                PackageManager pm = context.getPackageManager();
                if (pm != null) {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    if (ai != null) {
                        CharSequence label = pm.getApplicationLabel(ai);
                        if (label != null) {
                            String s = label.toString().trim();
                            if (!s.isEmpty()) resolved = s;
                        }
                    }
                }
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            }
        }
        String result = resolved != null ? resolved : formatPackageName(pkg);
        if (resolved != null) APP_NAME_CACHE.putIfAbsent(pkg, result);
        return result;
    }

    static String formatPackageName(String pkg) {
        if (pkg == null) return "";
        String trimmed = pkg.trim();
        if (trimmed.isEmpty()) return "";
        String[] parts = trimmed.split("\\.");
        int start = 0;
        while (start < parts.length - 1 && PKG_PREFIXES.contains(parts[start].toLowerCase(Locale.ROOT))) {
            start++;
        }
        String chosen = parts[parts.length - 1];
        for (int i = parts.length - 1; i >= start; i--) {
            String seg = parts[i].trim();
            if (seg.isEmpty()) continue;
            if (!PKG_GENERIC.contains(seg.toLowerCase(Locale.ROOT))) {
                chosen = seg;
                break;
            }
        }
        if (chosen.isEmpty()) return trimmed;
        return Character.toUpperCase(chosen.charAt(0)) + chosen.substring(1);
    }

    static boolean openSource(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        MediaController current = lastController;
        if (current != null && pkg.equals(current.getPackageName())) {
            try {
                PendingIntent sessionActivity = current.getSessionActivity();
                if (sessionActivity != null) {
                    sessionActivity.send();
                    return true;
                }
            } catch (PendingIntent.CanceledException | RuntimeException ignored) {
            }
        }
        PendingIntent contentIntent = MediaListener.contentIntentFor(pkg);
        if (contentIntent != null) {
            try {
                contentIntent.send();
                return true;
            } catch (PendingIntent.CanceledException | RuntimeException ignored) {
            }
        }
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = pm != null ? pm.getLaunchIntentForPackage(pkg) : null;
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
                return true;
            }
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
        return false;
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaController watched; // the session whose changes we hear, for the card to follow at once
    private boolean listening;
    private String artKeyDone = ""; // what the held cover was made from (or failed on)
    private final Runnable onChanged;
    private volatile MediaController controller;
    private volatile LocalMedia localMedia;
    private String bluetoothTitle = "", bluetoothArtist = "";
    private String vendorTitle = "", vendorArtist = "";
    private int vendorSource = -1;
    private volatile RadioController radio; // the one connection to the radio service
    private volatile NavFeed.AaMedia aaMedia = NavFeed.AaMedia.EMPTY;
    private boolean mediaSupersededPausedRadio;
    private boolean wasRadioOn;
    private long radioActivatedAtMs;

    void setRadio(RadioController radio) {
        this.radio = radio;
    }

    void setLocalMedia(LocalMedia localMedia) {
        this.localMedia = localMedia;
    }

    void setAaMedia(NavFeed.AaMedia media) {
        this.aaMedia = media != null ? media : NavFeed.AaMedia.EMPTY;
        onChanged.run();
    }

    NowPlaying(Context context, Runnable onChanged) {
        this.context = context;
        this.onChanged = onChanged;
        activeOnChanged = onChanged;
        MediaListener.setOnMediaChanged(onChanged);
        if (context != null) {
            RadioLogoStore.shared(context).addListener(() -> {
                if (radioPlaying()) onChanged.run();
            });
        }
        registerLegacyReceiver(context);
    }

    private static synchronized void registerLegacyReceiver(Context context) {
        if (legacyRegistered || context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_MUSIC_META);
        filter.addAction(ACTION_MUSIC_STATE);
        filter.addAction(ACTION_MUSIC_COMPLETE);
        filter.addAction(ACTION_SPOTIFY_META);
        filter.addAction(ACTION_SPOTIFY_STATE);
        try {
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    Bundle extras = intent.getExtras();
                    String pkgExtra = firstNonEmpty(
                            extraString(extras, "scrobbling_source"),
                            extraString(extras, "package"),
                            extraString(extras, "app_package"));
                    String titleExtra = firstNonEmpty(
                            extraString(extras, "track"),
                            extraString(extras, "title"));
                    String artistExtra = extraString(extras, "artist");
                    String albumExtra = extraString(extras, "album");
                    boolean hasPlaying = extras != null && (extras.containsKey("playing") || extras.containsKey("playstate"));
                    boolean playingExtra = extras != null && (extras.containsKey("playing")
                            ? extras.getBoolean("playing", true)
                            : extras.getBoolean("playstate", true));
                    long durationMs = extraLong(extras, "duration");
                    long positionMs = extraLong(extras, "position", "playbackPosition");
                    legacyTrack = parseLegacyIntent(intent.getAction(), pkgExtra, titleExtra, artistExtra, albumExtra,
                            hasPlaying, playingExtra, durationMs, positionMs, SystemClock.elapsedRealtime(), legacyTrack);
                    Runnable cb = activeOnChanged;
                    if (cb != null) cb.run();
                }
            }, filter);
            legacyRegistered = true;
        } catch (RuntimeException ignored) {
        }
    }

    static LegacyTrack parseLegacyIntent(String action, String pkgExtra, String titleExtra, String artistExtra,
                                         String albumExtra, boolean hasPlaying, boolean playingExtra,
                                         long durationMs, long positionMs, long nowMs, LegacyTrack prev) {
        LegacyTrack base = prev != null ? prev : LegacyTrack.EMPTY;
        if (ACTION_MUSIC_COMPLETE.equals(action)) {
            if (base.title.isEmpty()) return LegacyTrack.EMPTY;
            return new LegacyTrack(base.pkg, base.title, base.artist, base.album, false,
                    base.durationMs, base.positionMs, nowMs);
        }
        String pkg = firstNonEmpty(pkgExtra,
                (ACTION_SPOTIFY_META.equals(action) || ACTION_SPOTIFY_STATE.equals(action)) ? "com.spotify.music" : "",
                base.pkg);
        String title = firstNonEmpty(titleExtra);
        boolean isStateOnly = ACTION_MUSIC_STATE.equals(action) || ACTION_SPOTIFY_STATE.equals(action);
        String artist = firstNonEmpty(artistExtra);
        String album = firstNonEmpty(albumExtra);
        if (title.isEmpty() && isStateOnly && !base.title.isEmpty()) {
            title = base.title;
            if (artist.isEmpty()) artist = base.artist;
            if (album.isEmpty()) album = base.album;
        }
        if (title.isEmpty()) return base;
        boolean playing = hasPlaying ? playingExtra : (!isStateOnly || base.playing);
        long dur = durationMs > 0 ? durationMs : (title.equals(base.title) ? base.durationMs : 0L);
        long pos = positionMs >= 0 ? positionMs : 0L;
        return new LegacyTrack(pkg, title, artist, album, playing, dur, pos, nowMs);
    }

    void bluetooth(String title, String artist) {
        bluetoothTitle = title == null ? "" : title;
        bluetoothArtist = artist == null ? "" : artist;
    }

    void vendor(Intent intent) {
        int source = intent.getIntExtra("extra_media_app_id", -1);
        if (source != 0 && source != 1) return;
        if (intent.getIntExtra("extra_media_app_src_inout", 0) != 0) {
            if (vendorSource == source) { vendorSource = -1; vendorTitle = ""; }
            return;
        }
        vendorSource = source;
        String title = intent.getStringExtra("extra_media_name");
        String artist = intent.getStringExtra("extra_media_artist");
        vendorTitle = title == null ? "" : title;
        vendorArtist = artist == null ? "" : artist;
    }

    private boolean isRadioOn() {
        RadioController tuner = radio;
        return Settings.System.getInt(context.getContentResolver(), "mcu_current_source", 0) == 4
                && (tuner == null || !tuner.isPaused());
    }

    private boolean radioPlaying() {
        RadioController tuner = radio;
        return tuner != null && tuner.currentFreq() > 0 && (isRadioOn() || (tuner.isPaused() && !mediaSupersededPausedRadio));
    }

    /**
     * Whether the media session (rather than the radio) is what the buttons and the card are about. The radio
     * is on when its flag is set, and then a session that is only paused (a song left from earlier, which
     * is still "active" to Android) must not take its place: it would show, and play, instead of the radio.
     */
    private boolean sessionWins(MediaController c) {
        return c != null && (playing(c) || !radioPlaying());
    }

    /**
     * {"title","artist","playing","controls","source", and for a session its playhead: "duration", "position" and
     * "updated" (the session's own clock, SystemClock.elapsedRealtime), "speed", "seek", "art"} as JSON, or ""
     * if there is nothing to show. The same state gives the same text, so that nothing is sent while it only plays on.
     */
    String read() {
        boolean radioOnNow = isRadioOn();
        if (radioOnNow && !wasRadioOn) {
            mediaSupersededPausedRadio = false;
            radioActivatedAtMs = SystemClock.elapsedRealtime();
        }
        wasRadioOn = radioOnNow;

        List<MediaController> sessions = collectSessions();
        controller = pick(sessions);
        MediaController current = controller;
        lastController = current;
        watch(current);

        if (current != null && playing(current)) {
            mediaSupersededPausedRadio = true;
            return session(current, current.getMetadata(), resolveSessionPackage(current));
        }
        NavFeed.AaMedia aa = aaMedia;
        if (aa != null && !aa.song.isEmpty() && aa.playing) {
            mediaSupersededPausedRadio = true;
            return aaJson(aa);
        }

        boolean musicActive = isAudioMusicActive();
        Map<String, Integer> sessionStateByPkg = sessionPlaybackStates(sessions);
        MediaListener.MediaNotif notif = pickNotification(sessionStateByPkg, musicActive);
        if (notif != null && notifPlaying(notif, sessionStateByPkg, musicActive)) {
            mediaSupersededPausedRadio = true;
            return notifJson(notif, true);
        }

        LegacyTrack lt = legacyTrack;
        boolean ltPlaying = legacyPlaying(lt, musicActive);
        if (lt != null && !lt.title.isEmpty() && ltPlaying) {
            mediaSupersededPausedRadio = true;
            return legacyJson(lt, true);
        }

        if (aa != null && !aa.song.isEmpty() && !radioPlaying()) {
            return aaJson(aa);
        }
        if (sessionWins(current)) {
            return session(current, current.getMetadata(), resolveSessionPackage(current));
        }
        if (notif != null && !radioPlaying()) {
            return notifJson(notif, false);
        }
        if (lt != null && !lt.title.isEmpty() && !radioPlaying()) {
            return legacyJson(lt, false);
        }
        if (!vendorTitle.isEmpty()) {
            String pkg = vendorSource == 0 ? "com.nwd.android.music.ui" : "com.nwd.android.video.ui";
            return json(vendorTitle, vendorArtist, true, vendorSource == 0, pkg);
        }
        RadioController tuner = radio;
        if (radioPlaying()) {
            int band = tuner.currentBand(), mhz = tuner.currentFreq();
            String ps = tuner.currentPs();
            String rt = tuner.currentRt();
            boolean am = band >= 3 && band <= 5 && mhz < 5000;
            String freq = am ? mhz + " kHz" : String.format(Locale.US, "%.1f MHz", mhz / 100f);
            String savedName = context != null ? RadioStationStore.shared(context).nameFor(am, mhz) : "";
            String stationName = !savedName.isEmpty() ? savedName : ps;
            RadioLogoCatalog.BrandSpec catMatch = RadioLogoCatalog.match(stationName);
            if (catMatch != null && savedName.isEmpty()) {
                stationName = catMatch.provider == RadioLogoCatalog.Provider.SR_API
                        ? ("SR " + catMatch.primaryLabel)
                        : catMatch.apiQuery;
            }
            String title = stationName.isEmpty() ? freq : stationName;
            String artist = !rt.isEmpty() ? rt : (stationName.isEmpty() ? (am ? "AM Radio" : "FM Radio") : freq);
            RadioLogoStore.LogoResult logo = context != null
                    ? RadioLogoStore.shared(context).resolveNow(am, mhz, stationName)
                    : null;
            try {
                return new JSONObject()
                        .put("title", title)
                        .put("artist", artist == null ? "" : artist)
                        .put("playing", !tuner.isPaused())
                        .put("controls", true)
                        .put("source", "com.nwd.radio")
                        .put("art", logo != null ? logo.artKey : "")
                        .toString();
            } catch (JSONException e) {
                return "";
            }
        }
        if (aa != null && !aa.song.isEmpty()) {
            return aaJson(aa);
        }
        return bluetoothTitle.isEmpty() ? "" : json(bluetoothTitle, bluetoothArtist, true, false, "");
    }

    private String resolveSessionPackage(MediaController c) {
        String pkg = c.getPackageName();
        String self = context.getPackageName();
        if (self != null && self.equals(pkg)) {
            if (localMedia != null) {
                String kind = localMedia.activeKind();
                if ("video".equals(kind)) return "com.nwd.android.video.ui";
                if ("audio".equals(kind)) return "com.nwd.android.music.ui";
            }
            return "com.nwd.android.music.ui";
        }
        return pkg != null ? pkg : "";
    }

    private String aaJson(NavFeed.AaMedia m) {
        try {
            JSONObject o = new JSONObject(json(m.song, m.artist, m.playing, true, AndroidAuto.PACKAGE));
            if (m.source != null && !m.source.isEmpty()) o.put("aaApp", m.source);
            if (m.durationMs > 0) {
                o.put("duration", m.durationMs).put("position", m.positionMs)
                        .put("updated", m.updatedMs)
                        .put("speed", m.playing ? 1f : 0f)
                        .put("seek", false);
            }
            o.put("art", decodeAaArt(m.song, m.artBytes));
            return o.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    private String decodeAaArt(String song, byte[] artBytes) {
        if (artBytes == null || artBytes.length == 0) return "";
        String key = "aa\u0001" + song + "\u0001" + artBytes.length + ":" + Arrays.hashCode(artBytes);
        if (!key.equals(artKeyDone)) {
            artKeyDone = key;
            Bitmap raw = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.length);
            Bitmap made = raw != null ? square(raw) : null;
            if (raw != null) raw.recycle();
            artBitmap = made;
            artBitmapKey = made != null ? key : "";
        }
        return artBitmapKey.equals(key) ? key : "";
    }

    private String notifJson(MediaListener.MediaNotif n, boolean isPlaying) {
        try {
            String title = !n.title.isEmpty() ? n.title : appName(context, n.packageName);
            JSONObject o = new JSONObject(json(title, n.artist, isPlaying, true, n.packageName));
            o.put("art", coverFromNotif(n, title, n.album));
            return o.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    private String legacyJson(LegacyTrack t, boolean isPlaying) {
        try {
            JSONObject o = new JSONObject(json(t.title, t.artist, isPlaying, true, t.pkg));
            if (t.durationMs > 0) {
                o.put("duration", t.durationMs).put("position", t.positionMs)
                        .put("updated", t.updatedMs)
                        .put("speed", isPlaying ? 1f : 0f)
                        .put("seek", false);
            }
            o.put("art", "");
            return o.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    private String session(MediaController c, MediaMetadata track, String pkg) {
        try {
            MediaListener.MediaNotif notif = MediaListener.findForPackage(c.getPackageName());
            String title = extractTitle(track);
            if (title.isEmpty() && notif != null) title = notif.title;
            String artist = extractArtist(track);
            if (artist.isEmpty() && notif != null) artist = notif.artist;
            String album = track != null ? safeString(track, MediaMetadata.METADATA_KEY_ALBUM) : "";
            if (album.isEmpty() && notif != null) album = notif.album;

            boolean isAa = AndroidAuto.PACKAGE.equals(pkg);
            NavFeed.AaMedia aa = isAa ? aaMedia : null;
            if (isAa && aa != null && !aa.song.isEmpty() && (title.isEmpty() || "Android Auto".equals(title))) {
                title = aa.song;
                if (!aa.artist.isEmpty()) artist = aa.artist;
            }
            if (title.isEmpty()) {
                if (!album.isEmpty()) {
                    title = album;
                } else if (!artist.isEmpty()) {
                    title = artist;
                    artist = "";
                } else {
                    title = isAa ? "Android Auto" : appName(context, pkg);
                }
            }

            JSONObject o = new JSONObject(json(title, artist, playing(c), true, pkg));
            if (isAa) {
                Bundle ex = c.getExtras();
                String aaApp = ex != null ? ex.getString("aaApp", "") : "";
                if (aaApp == null || aaApp.isEmpty()) {
                    aaApp = aa != null && !aa.source.isEmpty() ? aa.source : (notif != null ? notif.album : "");
                }
                if (aaApp != null && !aaApp.isEmpty()) o.put("aaApp", aaApp);
            }
            long duration = track != null ? track.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
            if (duration <= 0 && aa != null && aa.durationMs > 0) duration = aa.durationMs;
            PlaybackState state = c.getPlaybackState();
            if (duration > 0 && state != null && state.getPosition() >= 0) {
                // getPosition() is the position as of getLastPositionUpdateTime(); both stay put while it plays
                o.put("duration", duration).put("position", state.getPosition())
                        .put("updated", state.getLastPositionUpdateTime())
                        .put("speed", state.getState() == PlaybackState.STATE_PLAYING ? state.getPlaybackSpeed() : 0f)
                        .put("seek", (state.getActions() & PlaybackState.ACTION_SEEK_TO) != 0);
            }
            String artKey = track != null ? cover(track, title, album) : "";
            if (artKey.isEmpty() && notif != null) {
                artKey = coverFromNotif(notif, title, album);
            }
            if (artKey.isEmpty() && aa != null && aa.artBytes != null && aa.artBytes.length > 0) {
                artKey = decodeAaArt(aa.song, aa.artBytes);
            }
            o.put("art", artKey);
            return o.toString();
        } catch (JSONException e) {
            return "";
        }
    }

    static String extractTitle(MediaMetadata track) {
        if (track == null) return "";
        return firstNonEmpty(
                safeString(track, MediaMetadata.METADATA_KEY_TITLE),
                safeString(track, MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
    }

    static String extractArtist(MediaMetadata track) {
        if (track == null) return "";
        return firstNonEmpty(
                safeString(track, MediaMetadata.METADATA_KEY_ARTIST),
                safeString(track, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                safeString(track, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                safeString(track, MediaMetadata.METADATA_KEY_ALBUM),
                safeString(track, MediaMetadata.METADATA_KEY_AUTHOR),
                safeString(track, MediaMetadata.METADATA_KEY_WRITER),
                safeString(track, MediaMetadata.METADATA_KEY_COMPOSER),
                safeString(track, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION));
    }

    private static String safeString(MediaMetadata track, String key) {
        try {
            CharSequence cs = track.getText(key);
            return cs != null ? cs.toString().trim() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * The key of this track's cover; the picture itself is made here, once per key, and held for art(). The
     * key names the track and whether (and how big) a picture came with it, so a cover that arrives after the
     * title is noticed.
     */
    private String cover(MediaMetadata track, String title, String album) {
        Bitmap bmp = null;
        String uri = null;
        for (String k : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            Bitmap candidate = track.getBitmap(k);
            if (candidate != null && !candidate.isRecycled() && candidate.getWidth() > 0 && candidate.getHeight() > 0) {
                bmp = candidate;
                break;
            }
        }
        if (bmp == null) {
            for (String k : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI,
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
                String candidate = safeString(track, k);
                if (!candidate.isEmpty() && isLocalUri(candidate)) {
                    uri = candidate;
                    break;
                }
            }
        }
        if (bmp == null && uri == null) return "";
        Bitmap soft = bmp != null ? ensureSoftware(bmp) : null;
        String sig = soft != null ? (soft.getWidth() + "x" + soft.getHeight() + ":" + bitmapHash(soft)) : uri;
        String key = title + "\u0001" + album + "\u0001" + sig;
        if (!key.equals(artKeyDone)) {
            artKeyDone = key;
            Bitmap made = soft != null ? square(soft) : load(uri);
            artBitmap = made;
            artBitmapKey = made != null ? key : "";
        }
        if (soft != null && soft != bmp) soft.recycle();
        return artBitmapKey.equals(key) ? key : "";
    }

    private String coverFromNotif(MediaListener.MediaNotif notif, String title, String album) {
        Bitmap bmp = notif.largeBitmap;
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
            bmp = loadIconBitmap(notif.largeIcon);
        }
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return "";
        Bitmap soft = ensureSoftware(bmp);
        if (soft == null) return "";
        String key = "notif\u0001" + notif.packageName + "\u0001" + title + "\u0001" + album
                + "\u0001" + soft.getWidth() + "x" + soft.getHeight() + ":" + bitmapHash(soft);
        if (!key.equals(artKeyDone)) {
            artKeyDone = key;
            Bitmap made = square(soft);
            artBitmap = made;
            artBitmapKey = made != null ? key : "";
        }
        if (soft != bmp) soft.recycle();
        return artBitmapKey.equals(key) ? key : "";
    }

    private Bitmap loadIconBitmap(Icon icon) {
        if (icon == null) return null;
        try {
            if (icon.getType() == Icon.TYPE_URI) {
                Uri u = icon.getUri();
                if (u == null || !isLocalUri(u.toString())) return null;
            }
            Drawable d = icon.loadDrawable(context);
            if (d == null) return null;
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled() && b.getWidth() > 0 && b.getHeight() > 0) {
                    return ensureSoftware(b);
                }
            }
            int w = d.getIntrinsicWidth() > 0 ? Math.min(d.getIntrinsicWidth(), ART_PX * 2) : ART_PX;
            int h = d.getIntrinsicHeight() > 0 ? Math.min(d.getIntrinsicHeight(), ART_PX * 2) : ART_PX;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Bitmap ensureSoftware(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        if (src.getConfig() == Bitmap.Config.HARDWARE) {
            return src.copy(Bitmap.Config.ARGB_8888, false);
        }
        return src;
    }

    private static int bitmapHash(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int hash = w * 31 + h;
        for (int yi = 1; yi <= 4; yi++) {
            int y = (h * yi) / 5;
            for (int xi = 1; xi <= 4; xi++) {
                int x = (w * xi) / 5;
                hash = hash * 31 + b.getPixel(x, y);
            }
        }
        return hash;
    }

    private static boolean isLocalUri(String address) {
        Uri uri = Uri.parse(address);
        String scheme = uri.getScheme();
        return "content".equals(scheme) || "file".equals(scheme) || "android.resource".equals(scheme);
    }

    /** From a content:, file:, or android.resource: address only (never the network, from here). */
    private Bitmap load(String address) {
        if (address == null || !isLocalUri(address)) return null;
        Uri uri = Uri.parse(address);
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.decodeStream(in, null, o);
            }
            int sample = 1, side = Math.min(o.outWidth, o.outHeight);
            if (side > 0) {
                while (side / (sample * 2) >= ART_PX * 2) sample *= 2;
            }
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                Bitmap full = BitmapFactory.decodeStream(in, null, o);
                if (full == null) return null;
                Bitmap made = square(full);
                full.recycle();
                return made;
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** The middle square of a picture, at ART_PX. Made once per track: the card only ever draws it. */
    private static Bitmap square(Bitmap src) {
        int side = Math.min(src.getWidth(), src.getHeight());
        if (side <= 0) return null;
        Bitmap out = Bitmap.createBitmap(ART_PX, ART_PX, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Rect from = new Rect((src.getWidth() - side) / 2, (src.getHeight() - side) / 2,
                (src.getWidth() + side) / 2, (src.getHeight() + side) / 2);
        c.drawBitmap(src, from, new Rect(0, 0, ART_PX, ART_PX), new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        return Ui.freezeBitmap(out);
    }

    /**
     * Hears the sessions come and go, and the one shown change: the card then follows a new track, a pause
     * or a seek (which Android Auto's phone makes on its own) at once and not at the next two-second poll.
     */
    private void watch(MediaController current) {
        if (!listening) {
            listening = true;
            try {
                MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
                if (manager != null) {
                    manager.addOnActiveSessionsChangedListener(list -> onChanged.run(),
                            new ComponentName(context, MediaListener.class), mainHandler);
                } else {
                    listening = false;
                }
            } catch (SecurityException e) {
                listening = false; // not allowed as a notification listener yet
            }
        }
        if (current == null) {
            if (watched != null) {
                MediaController old = watched;
                watched = null;
                mainHandler.post(() -> {
                    try { old.unregisterCallback(sessionCallback); } catch (RuntimeException ignored) {}
                });
            }
            return;
        }
        if (watched != null && watched.getSessionToken().equals(current.getSessionToken())) return;
        MediaController old = watched;
        watched = current;
        mainHandler.post(() -> {
            if (old != null) {
                try { old.unregisterCallback(sessionCallback); } catch (RuntimeException ignored) {}
            }
            try { current.registerCallback(sessionCallback, mainHandler); } catch (RuntimeException ignored) {}
        });
    }

    private final MediaController.Callback sessionCallback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            onChanged.run();
        }

        @Override public void onMetadataChanged(MediaMetadata metadata) {
            onChanged.run();
        }

        @Override public void onSessionDestroyed() {
            onChanged.run();
        }
    };

    /** Moves the playhead of what is playing, as the card's seek bar asks. */
    void seek(long ms) {
        MediaController current = controller;
        if (current == null || !sessionWins(current)) return;
        LocalMedia local = localMedia;
        if (local != null && context.getPackageName().equals(current.getPackageName())) {
            mainHandler.post(() -> local.seekTo((int) Math.max(0, ms)));
        } else {
            current.getTransportControls().seekTo(Math.max(0, ms));
        }
    }

    /** "toggle", "next" or "previous". */
    void control(String action) {
        MediaController current = controller;
        if (current != null && playing(current)) {
            dispatchController(current, action);
            return;
        }
        NavFeed.AaMedia am = aaMedia;
        if (am != null && !am.song.isEmpty() && am.playing) {
            AndroidAuto.sendMediaKey(context, mediaKeyCode(action));
            return;
        }
        boolean musicActive = isAudioMusicActive();
        Map<String, Integer> sessionStateByPkg = sessionPlaybackStates(collectSessions());
        MediaListener.MediaNotif notif = pickNotification(sessionStateByPkg, musicActive);
        if (notif != null && notifPlaying(notif, sessionStateByPkg, musicActive)) {
            dispatchNotificationOrKey(notif, action);
            return;
        }
        LegacyTrack lt = legacyTrack;
        if (lt != null && !lt.title.isEmpty() && legacyPlaying(lt, musicActive)) {
            dispatchMediaKey(action);
            return;
        }
        if (am != null && !am.song.isEmpty() && !radioPlaying()) {
            AndroidAuto.sendMediaKey(context, mediaKeyCode(action));
            return;
        }
        if (sessionWins(current)) {
            dispatchController(current, action);
            return;
        }
        if (notif != null && !radioPlaying()) {
            dispatchNotificationOrKey(notif, action);
            return;
        }
        if (lt != null && !lt.title.isEmpty() && !radioPlaying()) {
            dispatchMediaKey(action);
            return;
        }
        if (vendorSource == 0 && !vendorTitle.isEmpty()) {
            int command = "next".equals(action) ? 3 : "previous".equals(action) ? 2 : 1;
            context.sendBroadcast(new Intent("com.nwd.ACTION_PLAY_COMMAND").putExtra("extra_command", command));
        } else if (radio != null && (isRadioOn() || (radio.isPaused() && !mediaSupersededPausedRadio))) {
            if ("toggle".equals(action)) {
                if (radio.isPaused()) radio.activateAudio();
                else radio.pauseAudio();
            } else {
                if (radio.isPaused()) radio.activateAudio();
                radio.skipChannel("next".equals(action));
            }
        } else if (am != null && !am.song.isEmpty()) {
            AndroidAuto.sendMediaKey(context, mediaKeyCode(action));
        }
    }

    private void dispatchController(MediaController current, String action) {
        try {
            MediaController.TransportControls controls = current.getTransportControls();
            if ("next".equals(action)) controls.skipToNext();
            else if ("previous".equals(action)) controls.skipToPrevious();
            else if (playing(current)) controls.pause();
            else controls.play();
        } catch (RuntimeException e) {
            dispatchMediaKey(action);
        }
    }

    private void dispatchNotificationOrKey(MediaListener.MediaNotif notif, String action) {
        PendingIntent pi = "next".equals(action) ? notif.nextIntent
                : "previous".equals(action) ? notif.prevIntent
                : notif.playPauseIntent;
        if (pi != null) {
            try {
                pi.send();
                return;
            } catch (PendingIntent.CanceledException | RuntimeException ignored) {
            }
        }
        dispatchMediaKey(action);
    }

    private void dispatchMediaKey(String action) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null) return;
        int key = mediaKeyCode(action);
        audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }

    private static int mediaKeyCode(String action) {
        return "next".equals(action) ? KeyEvent.KEYCODE_MEDIA_NEXT
                : "previous".equals(action) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS
                : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    private List<MediaController> collectSessions() {
        List<MediaController> list = new ArrayList<>();
        Set<Object> seenTokens = new HashSet<>();
        try {
            MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
            if (manager != null) {
                List<MediaController> active = manager.getActiveSessions(new ComponentName(context, MediaListener.class));
                if (active != null) {
                    for (MediaController c : active) {
                        if (c == null) continue;
                        list.add(c);
                        if (c.getSessionToken() != null) seenTokens.add(c.getSessionToken());
                    }
                }
            }
        } catch (SecurityException ignored) {
            // not allowed as a notification listener yet
        }
        for (MediaListener.MediaNotif n : MediaListener.snapshot()) {
            if (n.token == null || seenTokens.contains(n.token)) continue;
            try {
                MediaController mc = new MediaController(context, n.token);
                list.add(mc);
                seenTokens.add(n.token);
            } catch (RuntimeException ignored) {
            }
        }
        return list;
    }

    /** The session that is playing, else the most recent paused one that has metadata. */
    private MediaController pick(List<MediaController> sessions) {
        if (sessions.isEmpty()) return null;
        String self = context.getPackageName();
        LocalMedia local = localMedia;
        boolean localEmpty = local != null && local.activeKind().isEmpty();
        List<SessionCandidate> candidates = new ArrayList<>(sessions.size());
        for (int i = 0; i < sessions.size(); i++) {
            MediaController c = sessions.get(i);
            String pkg = c.getPackageName();
            boolean isSelf = self != null && self.equals(pkg);
            if (isSelf && localEmpty) continue;
            PlaybackState state = c.getPlaybackState();
            int st = state != null ? state.getState() : PlaybackState.STATE_NONE;
            boolean isPlaying = isActivePlaybackState(st);
            boolean isPaused = isPausedPlaybackState(st);
            MediaMetadata track = c.getMetadata();
            boolean hasMeta = !extractTitle(track).isEmpty();
            if (!hasMeta) {
                MediaListener.MediaNotif notif = MediaListener.findForPackage(pkg);
                if (notif != null && !notif.title.isEmpty()) hasMeta = true;
                else if (isPlaying && track != null && (!safeString(track, MediaMetadata.METADATA_KEY_ALBUM).isEmpty()
                        || !extractArtist(track).isEmpty())) hasMeta = true;
            }
            long updated = state != null ? state.getLastPositionUpdateTime() : 0L;
            candidates.add(new SessionCandidate(i, pkg != null ? pkg : "", isSelf, isPlaying, isPaused, hasMeta, updated));
        }
        int idx = chooseSession(candidates);
        return idx >= 0 ? sessions.get(idx) : null;
    }

    static int chooseSession(List<SessionCandidate> candidates) {
        int playingSelf = -1;
        SessionCandidate bestPaused = null;
        for (SessionCandidate c : candidates) {
            if (!c.hasMetadata) continue;
            if (c.playing) {
                if (!c.self) return c.index;
                if (playingSelf < 0) playingSelf = c.index;
            } else if (c.paused) {
                if (bestPaused == null || isBetterPaused(c, bestPaused)) {
                    bestPaused = c;
                }
            }
        }
        if (playingSelf >= 0) return playingSelf;
        return bestPaused != null ? bestPaused.index : -1;
    }

    private static boolean isBetterPaused(SessionCandidate a, SessionCandidate b) {
        if (a.lastUpdateMs > 0 && b.lastUpdateMs > 0 && a.lastUpdateMs != b.lastUpdateMs) {
            return a.lastUpdateMs > b.lastUpdateMs;
        }
        if (a.self != b.self) return !a.self;
        return a.index < b.index;
    }

    private Map<String, Integer> sessionPlaybackStates(List<MediaController> sessions) {
        Map<String, Integer> map = new HashMap<>();
        for (MediaController c : sessions) {
            String pkg = c.getPackageName();
            if (pkg == null || pkg.isEmpty()) continue;
            PlaybackState st = c.getPlaybackState();
            if (st == null) continue;
            int code = st.getState();
            Integer prev = map.get(pkg);
            if (prev == null || isActivePlaybackState(code)
                    || (isPausedPlaybackState(code) && !isActivePlaybackState(prev))) {
                map.put(pkg, code);
            }
        }
        return map;
    }

    private MediaListener.MediaNotif pickNotification(Map<String, Integer> sessionStateByPkg, boolean musicActive) {
        List<MediaListener.MediaNotif> notifs = MediaListener.snapshot();
        if (notifs.isEmpty()) return null;
        MediaListener.MediaNotif paused = null;
        for (MediaListener.MediaNotif n : notifs) {
            if (n.title.isEmpty()) continue;
            Integer st = sessionStateByPkg.get(n.packageName);
            if (st != null && !isActivePlaybackState(st) && !isPausedPlaybackState(st)) continue;
            if (notifPlaying(n, sessionStateByPkg, musicActive)) return n;
            if (paused == null) paused = n;
        }
        return paused;
    }

    private boolean notifPlaying(MediaListener.MediaNotif n, Map<String, Integer> sessionStateByPkg, boolean musicActive) {
        Integer st = sessionStateByPkg.get(n.packageName);
        if (st != null) return isActivePlaybackState(st);
        if (radioActivatedAtMs > n.seenElapsedMs) return false;
        return n.hasExplicitPlayState ? n.playing : (n.playing && musicActive);
    }

    private boolean legacyPlaying(LegacyTrack lt, boolean musicActive) {
        if (lt == null || !lt.playing) return false;
        if (radioActivatedAtMs > lt.updatedMs) return false;
        if (!musicActive && SystemClock.elapsedRealtime() - lt.updatedMs > LEGACY_AUDIO_GRACE_MS) {
            return false;
        }
        return true;
    }

    private boolean isAudioMusicActive() {
        try {
            AudioManager am = context.getSystemService(AudioManager.class);
            return am != null && am.isMusicActive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean isActivePlaybackState(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return true;
            default:
                return false;
        }
    }

    static boolean isPausedPlaybackState(int state) {
        return state == PlaybackState.STATE_PAUSED;
    }

    private static boolean playing(MediaController c) {
        PlaybackState state = c.getPlaybackState();
        return state != null && isActivePlaybackState(state.getState());
    }

    private static String extraString(Bundle extras, String key) {
        if (extras == null) return "";
        Object val = extras.get(key);
        return val instanceof CharSequence ? val.toString().trim() : "";
    }

    private static long extraLong(Bundle extras, String... keys) {
        if (extras == null) return -1L;
        for (String key : keys) {
            Object val = extras.get(key);
            if (val instanceof Number) return ((Number) val).longValue();
        }
        return -1L;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static String json(String title, String artist, boolean playing, boolean controls, String source) {
        try {
            return new JSONObject().put("title", title).put("artist", artist == null ? "" : artist)
                    .put("playing", playing).put("controls", controls).put("source", source).toString();
        } catch (JSONException e) {
            return "";
        }
    }
}
