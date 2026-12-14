package dev.hizpo.launcher;

import android.app.Notification;
import android.app.PendingIntent;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Android only lets notification listeners see what other apps are playing, so this must exist and be
 * allowed (tools/launcher.sh does that). Also tracks active MediaStyle notifications as a fallback for
 * players without a full MediaSession. Android also restarts it if our process dies behind another
 * app, which brings the volume bar and call screen back.
 */
public class MediaListener extends NotificationListenerService {
    static final String MEDIA_STYLE_TEMPLATE = "android.app.Notification$MediaStyle";

    static final class MediaNotif {
        final String key;
        final String packageName;
        final String title;
        final String artist;
        final String album;
        final boolean playing;
        final boolean hasExplicitPlayState;
        final MediaSession.Token token;
        final PendingIntent contentIntent;
        final PendingIntent playPauseIntent;
        final PendingIntent nextIntent;
        final PendingIntent prevIntent;
        final Bitmap largeBitmap;
        final Icon largeIcon;
        final long postTime;
        final long seenElapsedMs;

        MediaNotif(String key, String packageName, String title, String artist, String album,
                   boolean playing, boolean hasExplicitPlayState, MediaSession.Token token,
                   PendingIntent contentIntent, PendingIntent playPauseIntent,
                   PendingIntent nextIntent, PendingIntent prevIntent,
                   Bitmap largeBitmap, Icon largeIcon, long postTime, long seenElapsedMs) {
            this.key = key;
            this.packageName = packageName;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.playing = playing;
            this.hasExplicitPlayState = hasExplicitPlayState;
            this.token = token;
            this.contentIntent = contentIntent;
            this.playPauseIntent = playPauseIntent;
            this.nextIntent = nextIntent;
            this.prevIntent = prevIntent;
            this.largeBitmap = largeBitmap;
            this.largeIcon = largeIcon;
            this.postTime = postTime;
            this.seenElapsedMs = seenElapsedMs;
        }
    }

    static final class ActionMatch {
        final boolean foundPlayState;
        final boolean playing;
        final int playPauseIndex;
        final int nextIndex;
        final int prevIndex;

        ActionMatch(boolean foundPlayState, boolean playing, int playPauseIndex, int nextIndex, int prevIndex) {
            this.foundPlayState = foundPlayState;
            this.playing = playing;
            this.playPauseIndex = playPauseIndex;
            this.nextIndex = nextIndex;
            this.prevIndex = prevIndex;
        }
    }

    private static final Map<String, MediaNotif> MEDIA_NOTIFS = new ConcurrentHashMap<>();
    private static volatile Runnable onMediaChanged;

    static void setOnMediaChanged(Runnable listener) {
        onMediaChanged = listener;
    }

    static List<MediaNotif> snapshot() {
        if (MEDIA_NOTIFS.isEmpty()) return Collections.emptyList();
        List<MediaNotif> list = new ArrayList<>(MEDIA_NOTIFS.values());
        list.sort(Comparator.comparingLong((MediaNotif n) -> n.postTime).reversed());
        return list;
    }

    static MediaNotif findForPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || MEDIA_NOTIFS.isEmpty()) return null;
        MediaNotif best = null;
        for (MediaNotif n : MEDIA_NOTIFS.values()) {
            if (pkg.equals(n.packageName) && (best == null || n.postTime > best.postTime)) {
                best = n;
            }
        }
        return best;
    }

    static PendingIntent contentIntentFor(String pkg) {
        MediaNotif n = findForPackage(pkg);
        return n != null ? n.contentIntent : null;
    }

    static ActionMatch matchActions(String[] titles) {
        boolean foundPlayState = false;
        boolean playing = false;
        int playPauseIndex = -1;
        int nextIndex = -1;
        int prevIndex = -1;
        if (titles != null) {
            for (int i = 0; i < titles.length; i++) {
                String raw = titles[i];
                if (raw == null) continue;
                String t = raw.trim().toLowerCase(Locale.ROOT);
                if (t.isEmpty()) continue;
                if (nextIndex < 0 && (t.contains("next") || t.contains("skip forward") || t.equals("forward"))) {
                    nextIndex = i;
                } else if (prevIndex < 0 && (t.contains("prev") || t.contains("skip back") || t.equals("back") || t.equals("rewind"))) {
                    prevIndex = i;
                } else if (playPauseIndex < 0 && (t.contains("pause") || t.equals("stop"))) {
                    playPauseIndex = i;
                    foundPlayState = true;
                    // Action says "Pause" -> currently playing
                    playing = true;
                } else if (playPauseIndex < 0 && (t.contains("play") || t.contains("resume"))) {
                    playPauseIndex = i;
                    foundPlayState = true;
                    playing = false;
                }
            }
        }
        return new ActionMatch(foundPlayState, playing, playPauseIndex, nextIndex, prevIndex);
    }

    @Override public void onListenerConnected() {
        refreshActive();
        // Not at once: when the process starts with the home screen, that comes first
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            VolumeOverlay.start(this);
            CallOverlay.start(this);
        }, 10_000);
    }

    @Override public void onListenerDisconnected() {
        MEDIA_NOTIFS.clear();
        notifyMediaChanged();
    }

    @Override public void onDestroy() {
        MEDIA_NOTIFS.clear();
        super.onDestroy();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        MediaNotif parsed = parse(sbn);
        String key = notifKey(sbn);
        if (parsed != null) {
            MEDIA_NOTIFS.put(key, parsed);
            notifyMediaChanged();
        } else if (MEDIA_NOTIFS.remove(key) != null) {
            notifyMediaChanged();
        }
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (MEDIA_NOTIFS.remove(notifKey(sbn)) != null) {
            notifyMediaChanged();
        }
    }

    private void refreshActive() {
        try {
            StatusBarNotification[] active = getActiveNotifications();
            MEDIA_NOTIFS.clear();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    MediaNotif parsed = parse(sbn);
                    if (parsed != null) MEDIA_NOTIFS.put(notifKey(sbn), parsed);
                }
            }
            notifyMediaChanged();
        } catch (RuntimeException ignored) {
        }
    }

    private static void notifyMediaChanged() {
        Runnable cb = onMediaChanged;
        if (cb != null) cb.run();
    }

    private static String notifKey(StatusBarNotification sbn) {
        String k = sbn.getKey();
        return k != null ? k : (sbn.getPackageName() + ":" + sbn.getId());
    }

    private MediaNotif parse(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return null;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.isEmpty() || "com.android.systemui".equals(pkg) || getPackageName().equals(pkg)) {
            return null;
        }
        Bundle extras = n.extras;
        if (extras == null) return null;

        MediaSession.Token token = extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
        String template = extras.getString(Notification.EXTRA_TEMPLATE);
        boolean mediaStyle = token != null
                || MEDIA_STYLE_TEMPLATE.equals(template)
                || Notification.CATEGORY_TRANSPORT.equals(n.category);
        if (!mediaStyle) return null;

        String title = firstNonEmpty(
                charSeq(extras, Notification.EXTRA_TITLE),
                charSeq(extras, Notification.EXTRA_TITLE_BIG));
        String text = charSeq(extras, Notification.EXTRA_TEXT);
        String sub = charSeq(extras, Notification.EXTRA_SUB_TEXT);
        String info = charSeq(extras, Notification.EXTRA_INFO_TEXT);
        String big = charSeq(extras, Notification.EXTRA_BIG_TEXT);
        if (title.isEmpty()) title = firstNonEmpty(text, sub);
        if (title.isEmpty() && token == null) return null;

        String artist = !text.isEmpty() && !text.equals(title) ? text
                : !sub.isEmpty() && !sub.equals(title) ? sub
                : !info.isEmpty() && !info.equals(title) ? info
                : !big.isEmpty() && !big.equals(title) ? big : "";
        String album = !sub.isEmpty() && !sub.equals(title) && !sub.equals(artist) ? sub : "";

        Notification.Action[] actions = n.actions;
        String[] actionTitles = null;
        if (actions != null && actions.length > 0) {
            actionTitles = new String[actions.length];
            for (int i = 0; i < actions.length; i++) {
                actionTitles[i] = actions[i] != null && actions[i].title != null ? actions[i].title.toString() : null;
            }
        }
        ActionMatch match = matchActions(actionTitles);
        boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean playing = match.foundPlayState ? match.playing : ongoing;
        PendingIntent playPause = actions != null && match.playPauseIndex >= 0 && actions[match.playPauseIndex] != null
                ? actions[match.playPauseIndex].actionIntent : null;
        PendingIntent next = actions != null && match.nextIndex >= 0 && actions[match.nextIndex] != null
                ? actions[match.nextIndex].actionIntent : null;
        PendingIntent prev = actions != null && match.prevIndex >= 0 && actions[match.prevIndex] != null
                ? actions[match.prevIndex].actionIntent : null;

        Bitmap largeBitmap = null;
        Icon largeIcon = n.getLargeIcon();
        Object rawLarge = extras.get(Notification.EXTRA_LARGE_ICON);
        if (rawLarge instanceof Bitmap) {
            largeBitmap = (Bitmap) rawLarge;
        } else if (largeIcon == null && rawLarge instanceof Icon) {
            largeIcon = (Icon) rawLarge;
        }

        return new MediaNotif(notifKey(sbn), pkg, title, artist, album, playing, match.foundPlayState,
                token, n.contentIntent, playPause, next, prev, largeBitmap, largeIcon,
                sbn.getPostTime(), SystemClock.elapsedRealtime());
    }

    private static String charSeq(Bundle extras, String key) {
        CharSequence cs = extras.getCharSequence(key);
        if (cs == null) return "";
        String s = cs.toString().trim();
        return s;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }
}
