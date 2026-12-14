package dev.hizpo.launcher;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Integrated local music and video player backed by MediaStore, MediaPlayer, AudioManager focus,
 * and MediaSession so NowPlaying and steering-wheel controls work automatically.
 */
class LocalMedia {
    private static final String TAG = "LocalMedia";
    private static final String ACTION_MEDIA_PLAY = "com.nwd.ACTION_MEDIA_PLAY";
    private static final String EXTRA_APPID = "extra_appid";
    private static final long TICK_MS = 500L;

    static final String PREF_LAST_VIDEO_PATH = "last_video_path";
    static final String PREF_LAST_VIDEO_POS = "last_video_pos";

    static final class Item {
        final long id;
        final String path;
        final String title;
        final String artist;
        final String album;
        final long durationMs;
        final int width;
        final int height;
        final String folder;

        Item(long id, String path, String title, String artist, String album, long durationMs) {
            this(id, path, title, artist, album, durationMs, 0, 0, "");
        }

        Item(long id, String path, String title, String artist, String album, long durationMs,
             int width, int height, String folder) {
            this.id = id;
            this.path = path;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.durationMs = durationMs;
            this.width = width;
            this.height = height;
            this.folder = folder != null ? folder : "";
        }
    }

    /** Where the player stands, immutable. positionMs changes every tick, so equal states are rare. */
    static final class State {
        static final State EMPTY = new State("", false, -1, -1L, "", "", "", "", 0, 0, 0, 0);

        final String kind, path, title, artist, album;
        final boolean playing;
        final int index;
        final long id, positionMs, durationMs;
        final int videoWidth, videoHeight;

        State(String kind, boolean playing, int index, long id, String path, String title, String artist,
              String album, long positionMs, long durationMs, int videoWidth, int videoHeight) {
            this.kind = kind;
            this.playing = playing;
            this.index = index;
            this.id = id;
            this.path = path;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
            this.videoWidth = videoWidth;
            this.videoHeight = videoHeight;
        }
    }

    private final Context context;
    private final Runnable onMediaChanged;
    private final Consumer<State> onStateChanged;
    private final AudioManager audioManager;
    private final MediaSession session;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final List<Item> audioList = new ArrayList<>();
    private final List<Item> videoList = new ArrayList<>();

    private MediaPlayer player;
    private SurfaceHolder surfaceHolder;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus;
    private boolean pausedByFocusLoss;

    private String activeKind = "";
    private int currentIndex = -1;
    private Item currentItem;
    private boolean prepared;
    private boolean playWhenPrepared;
    private boolean isPlaying;
    private int videoWidth;
    private int videoHeight;
    private int pendingRestorePos;
    private boolean released;
    private volatile boolean panelOpen;
    private String artPath = ""; // whose cover `art` is, or is being read
    private Bitmap art;

    private int lastAudioIndex = -1;
    private Item lastAudioItem;
    private int lastAudioPos;
    private int lastVideoIndex = -1;
    private Item lastVideoItem;
    private int lastVideoPos;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            boolean shouldContinue;
            synchronized (LocalMedia.this) {
                // The session needs no updates as the song goes on: its state carries the position and speed
                shouldContinue = !released && isPlaying && player != null && prepared && panelOpen;
            }
            if (shouldContinue) {
                notifyStateChanged();
                mainHandler.postDelayed(this, TICK_MS);
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        boolean notifyMedia = false;
        boolean notifyState = false;
        synchronized (this) {
            if (released) return;
            switch (focusChange) {
                case AudioManager.AUDIOFOCUS_LOSS:
                    pausedByFocusLoss = false;
                    releasePlayerLocked();
                    setSessionActive(false);
                    notifyMedia = true;
                    notifyState = true;
                    abandonFocusLocked();
                    break;
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    if (isPlaying || playWhenPrepared) {
                        pausedByFocusLoss = true;
                        if (isAaConnected()) {
                            releasePlayerLocked();
                            setSessionActive(false);
                        } else {
                            pauseLocked();
                        }
                        notifyMedia = true;
                        notifyState = true;
                    }
                    break;
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                    if (player != null) {
                        try {
                            player.setVolume(0.25f, 0.25f);
                        } catch (IllegalStateException ignored) {
                        }
                    }
                    break;
                case AudioManager.AUDIOFOCUS_GAIN:
                    if (player != null) {
                        try {
                            player.setVolume(1f, 1f);
                        } catch (IllegalStateException ignored) {
                        }
                    }
                    if (pausedByFocusLoss && currentItem != null && !isPlaying && !isAaConnected()) {
                        pausedByFocusLoss = false;
                        resumeLocked();
                        notifyMedia = true;
                        notifyState = true;
                    }
                    break;
            }
        }
        if (notifyMedia) notifyMediaChanged();
        if (notifyState) notifyStateChanged();
    };

    LocalMedia(Context context, Runnable onMediaChanged, Consumer<State> onStateChanged) {
        this.context = context.getApplicationContext();
        this.onMediaChanged = onMediaChanged;
        this.onStateChanged = onStateChanged;
        this.audioManager = this.context.getSystemService(AudioManager.class);

        this.session = new MediaSession(this.context, "hizpo-local-media");
        this.session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                synchronized (LocalMedia.this) {
                    if (released) return;
                    rememberPaused(false);
                    if (currentItem == null) {
                        String kind = activeKind.isEmpty() ? "audio" : activeKind;
                        List<Item> list = ensureListLocked(kind);
                        if (!list.isEmpty()) {
                            playItemLocked(kind, 0, list.get(0));
                            return;
                        }
                        return;
                    }
                    if (!isPlaying) {
                        resumeLocked();
                    }
                }
                notifyMediaChanged();
                notifyStateChanged();
            }

            @Override
            public void onPause() {
                synchronized (LocalMedia.this) {
                    if (released || !isPlaying) return;
                    pausedByFocusLoss = false;
                    pauseLocked();
                    rememberPaused(true);
                }
                notifyMediaChanged();
                notifyStateChanged();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                prev();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo((int) pos);
            }

            @Override
            public void onStop() {
                synchronized (LocalMedia.this) {
                    if (released) return;
                    pausedByFocusLoss = false;
                    if (isPlaying) {
                        pauseLocked();
                    }
                    rememberPaused(true);
                    if (player != null && prepared) {
                        try {
                            player.seekTo(0);
                        } catch (IllegalStateException ignored) {
                        }
                    }
                    updateSessionPlaybackStateLocked();
                }
                notifyMediaChanged();
                notifyStateChanged();
            }
        });
        restoreLastAsync();
    }

    /**
     * The tracks or videos on the unit, read from MediaStore (slow: not on the main thread, and not
     * under our lock, which playback needs) and then kept for play, next and previous.
     */
    List<Item> list(String kind) {
        List<Item> items = queryList(kind);
        synchronized (this) {
            if ("audio".equals(kind)) {
                audioList.clear();
                audioList.addAll(items);
            } else if ("video".equals(kind)) {
                videoList.clear();
                videoList.addAll(items);
            }
        }
        return items;
    }

    void play(String kind, int index) {
        synchronized (this) {
            if (released) return;
            List<Item> list = ensureListLocked(kind);
            if (index < 0 || index >= list.size()) return;
            if ("video".equals(kind) && "video".equals(activeKind) && index == currentIndex
                    && currentItem != null && (isPlaying || playWhenPrepared)) {
                return;
            }
            playItemLocked(kind, index, list.get(index));
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    void playPath(String kind, String path) {
        if (path == null || path.isEmpty()) return;
        synchronized (this) {
            if (released) return;
            List<Item> list = ensureListLocked(kind);
            int foundIndex = -1;
            Item foundItem = null;
            for (int i = 0; i < list.size(); i++) {
                if (path.equals(list.get(i).path)) {
                    foundIndex = i;
                    foundItem = list.get(i);
                    break;
                }
            }
            if (foundItem == null) {
                foundItem = new Item(-1L, path, fallbackTitle(path), "", "", 0L);
            }
            playItemLocked(kind, foundIndex, foundItem);
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    void toggle() {
        toggleInternal(null);
    }

    /** Mode-scoped play/pause: never unpauses or controls the wrong media type. */
    void toggle(boolean videoMode) {
        toggleInternal(videoMode ? "video" : "audio");
    }

    private void toggleInternal(String requestedKind) {
        synchronized (this) {
            if (released) return;
            String targetKind = requestedKind != null ? requestedKind : (activeKind.isEmpty() ? "audio" : activeKind);
            if (currentItem != null && targetKind.equals(activeKind)) {
                if (isPlaying) {
                    pausedByFocusLoss = false;
                    pauseLocked();
                    rememberPaused(true);
                } else {
                    rememberPaused(false);
                    resumeLocked();
                }
            } else if (!playSavedOrFirstLocked(targetKind)) {
                return;
            }
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    void next() {
        nextInternal(null);
    }

    /** Mode-scoped skip next: starts the first item of {@code videoMode} if another type is loaded. */
    void next(boolean videoMode) {
        nextInternal(videoMode ? "video" : "audio");
    }

    private void nextInternal(String requestedKind) {
        synchronized (this) {
            if (released) return;
            String targetKind = requestedKind != null ? requestedKind : (activeKind.isEmpty() ? "audio" : activeKind);
            List<Item> list = ensureListLocked(targetKind);
            if (list.isEmpty()) return;
            int nextIdx = (currentItem != null && targetKind.equals(activeKind))
                    ? (currentIndex + 1) % list.size()
                    : 0;
            playItemLocked(targetKind, nextIdx, list.get(nextIdx));
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    void prev() {
        prevInternal(null);
    }

    /** Mode-scoped skip previous: starts the last item of {@code videoMode} if another type is loaded. */
    void prev(boolean videoMode) {
        prevInternal(videoMode ? "video" : "audio");
    }

    private void prevInternal(String requestedKind) {
        synchronized (this) {
            if (released) return;
            String targetKind = requestedKind != null ? requestedKind : (activeKind.isEmpty() ? "audio" : activeKind);
            if (currentItem != null && targetKind.equals(activeKind)) {
                if (player != null && prepared && getPositionMsLocked() > 3000) {
                    seekLocked(0);
                } else {
                    List<Item> list = ensureListLocked(targetKind);
                    if (list.isEmpty()) return;
                    int prevIdx = currentIndex <= 0 ? list.size() - 1 : currentIndex - 1;
                    playItemLocked(targetKind, prevIdx, list.get(prevIdx));
                }
            } else {
                List<Item> list = ensureListLocked(targetKind);
                if (list.isEmpty()) return;
                int lastIdx = list.size() - 1;
                playItemLocked(targetKind, lastIdx, list.get(lastIdx));
            }
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    void seekTo(int ms) {
        synchronized (this) {
            if (released || player == null || !prepared) return;
            seekLocked(ms);
        }
        notifyMediaChanged();
        notifyStateChanged();
    }

    private static boolean isAaConnected() {
        return AndroidAuto.isConnected();
    }

    void resumeIfLocal() {
        if (isAaConnected()) return;
        android.content.SharedPreferences prefs = context.getSharedPreferences("home", Context.MODE_PRIVATE);
        if (!"local".equals(prefs.getString("last_source", ""))) return;
        if (userPaused()) return; // paused by the user: stays paused
        if (android.provider.Settings.System.getInt(context.getContentResolver(), "mcu_current_source", 0) == 4) return;
        boolean changed = false;
        boolean needRestore = false;
        synchronized (this) {
            if (!released && "audio".equals(activeKind) && !isPlaying) {
                if (currentItem != null) {
                    resumeLocked();
                    changed = true;
                } else {
                    needRestore = true;
                }
            }
        }
        if (needRestore) restoreLastAsync();
        if (changed) {
            notifyMediaChanged();
            notifyStateChanged();
        }
    }

    private void setSessionActive(boolean active) {
        if (session != null) session.setActive(active);
    }

    boolean isAudioPlaying() {
        return isPlaying;
    }

    void pause() {
        boolean changed = false;
        synchronized (this) {
            if (!released && (isPlaying || playWhenPrepared)) {
                pausedByFocusLoss = false;
                pauseLocked();
                rememberPaused(true);
                abandonFocusLocked();
                changed = true;
            }
        }
        if (changed) {
            notifyMediaChanged();
            notifyStateChanged();
        }
    }

    /** Pauses playback on ACC OFF / deep sleep without marking user-paused, so ACC ON can auto-resume. */
    void pauseForSleep() {
        boolean changed = false;
        synchronized (this) {
            if (!released && (isPlaying || playWhenPrepared)) {
                pausedByFocusLoss = false;
                pauseLocked();
                abandonFocusLocked();
                changed = true;
            }
        }
        if (changed) {
            notifyMediaChanged();
            notifyStateChanged();
        }
    }

    /** Releases MediaPlayer/AudioTrack before Android Auto starts audio so NwdAudioService won't kill us. */
    void releaseForExternalAudio() {
        boolean changed = false;
        synchronized (this) {
            if (!released && (player != null || isPlaying || playWhenPrepared)) {
                pausedByFocusLoss = false;
                releasePlayerLocked();
                session.setActive(false);
                abandonFocusLocked();
                changed = true;
            }
        }
        if (changed) {
            notifyMediaChanged();
            notifyStateChanged();
        }
    }

    void pauseVideo() {
        boolean changed = false;
        synchronized (this) {
            if (!released && "video".equals(activeKind) && isPlaying) {
                pausedByFocusLoss = false;
                pauseLocked();
                changed = true;
            }
        }
        if (changed) {
            notifyMediaChanged();
            notifyStateChanged();
        }
    }

    void attachSurface(SurfaceHolder holder) {
        synchronized (this) {
            surfaceHolder = holder;
            if (!released && player != null && "video".equals(activeKind) && holder != null) {
                try {
                    player.setDisplay(holder);
                } catch (IllegalStateException | IllegalArgumentException e) {
                    Log.w(TAG, "Failed to attach surface", e);
                }
            }
        }
    }

    void detachSurface() {
        synchronized (this) {
            surfaceHolder = null;
            if (player != null) {
                try {
                    player.setDisplay(null);
                } catch (IllegalStateException ignored) {
                }
            }
        }
    }

    State state() {
        synchronized (this) {
            long durationMs = 0L;
            long positionMs = 0L;
            if (currentItem != null) {
                durationMs = currentItem.durationMs;
            }
            if (player != null && prepared) {
                try {
                    int d = player.getDuration();
                    if (d > 0) durationMs = d;
                    positionMs = Math.max(0, player.getCurrentPosition());
                } catch (IllegalStateException ignored) {
                }
            }
            return new State(activeKind, isPlaying, currentIndex, currentItem != null ? currentItem.id : -1L,
                    currentItem != null ? currentItem.path : "", currentItem != null ? currentItem.title : "",
                    currentItem != null ? currentItem.artist : "", currentItem != null ? currentItem.album : "",
                    positionMs, durationMs, videoWidth, videoHeight);
        }
    }

    String activeKind() {
        synchronized (this) {
            return activeKind;
        }
    }

    void release() {
        synchronized (this) {
            if (released) return;
            int pos = (int) getPositionMsLocked();
            if (pos > 0) pendingRestorePos = pos;
            int savedPos = pos > 0 ? pos : pendingRestorePos;
            savePositionForKindLocked(activeKind, currentIndex, currentItem, savedPos);
            if ("audio".equals(activeKind)) saveLastAudioLocked(savedPos, false);
            released = true;
            mainHandler.removeCallbacks(tickRunnable);
            isPlaying = false;
            prepared = false;
            playWhenPrepared = false;
            surfaceHolder = null;
            if (player != null) {
                try {
                    player.reset();
                } catch (IllegalStateException ignored) {
                }
                player.release();
                player = null;
            }
            abandonFocusLocked();
            session.setActive(false);
            session.release();
        }
    }

    private List<Item> ensureListLocked(String kind) {
        if ("audio".equals(kind)) {
            if (audioList.isEmpty()) audioList.addAll(queryList("audio")); // only if nobody has listed them yet
            return audioList;
        }
        if ("video".equals(kind)) {
            if (videoList.isEmpty()) videoList.addAll(queryList("video"));
            return videoList;
        }
        return new ArrayList<>();
    }

    private List<Item> queryList(String kind) {
        List<Item> result = new ArrayList<>();
        boolean isVideo = "video".equals(kind);
        Uri uri;
        if ("audio".equals(kind)) {
            uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        } else if (isVideo) {
            uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        } else {
            return result;
        }

        String[] projection = isVideo
                ? new String[]{
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DATA,
                        MediaStore.MediaColumns.TITLE,
                        MediaStore.MediaColumns.DURATION,
                        MediaStore.Video.VideoColumns.WIDTH,
                        MediaStore.Video.VideoColumns.HEIGHT,
                        MediaStore.Video.VideoColumns.RESOLUTION,
                        MediaStore.Video.VideoColumns.BUCKET_DISPLAY_NAME
                }
                : new String[]{
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DATA,
                        MediaStore.MediaColumns.TITLE,
                        MediaStore.Audio.AudioColumns.ARTIST,
                        MediaStore.Audio.AudioColumns.ALBUM,
                        MediaStore.MediaColumns.DURATION
                };
        String selection = MediaStore.MediaColumns.DATA + " IS NOT NULL AND "
                + MediaStore.MediaColumns.DURATION + " > 0";
        String sortOrder = MediaStore.MediaColumns.TITLE + " COLLATE NOCASE ASC";

        ContentResolver resolver = context.getContentResolver();
        try (Cursor c = resolver.query(uri, projection, selection, null, sortOrder)) {
            if (c == null) return result;
            int idCol = c.getColumnIndex(MediaStore.MediaColumns._ID);
            int pathCol = c.getColumnIndex(MediaStore.MediaColumns.DATA);
            int titleCol = c.getColumnIndex(MediaStore.MediaColumns.TITLE);
            int artistCol = isVideo ? -1 : c.getColumnIndex(MediaStore.Audio.AudioColumns.ARTIST);
            int albumCol = isVideo ? -1 : c.getColumnIndex(MediaStore.Audio.AudioColumns.ALBUM);
            int durCol = c.getColumnIndex(MediaStore.MediaColumns.DURATION);
            int widthCol = isVideo ? c.getColumnIndex(MediaStore.Video.VideoColumns.WIDTH) : -1;
            int heightCol = isVideo ? c.getColumnIndex(MediaStore.Video.VideoColumns.HEIGHT) : -1;
            int resCol = isVideo ? c.getColumnIndex(MediaStore.Video.VideoColumns.RESOLUTION) : -1;
            int bucketCol = isVideo ? c.getColumnIndex(MediaStore.Video.VideoColumns.BUCKET_DISPLAY_NAME) : -1;

            while (c.moveToNext()) {
                long id = idCol >= 0 ? c.getLong(idCol) : -1L;
                String path = pathCol >= 0 ? c.getString(pathCol) : null;
                if (path == null || path.isEmpty()) continue;
                String title = titleCol >= 0 ? c.getString(titleCol) : null;
                if (title == null || title.trim().isEmpty()) title = fallbackTitle(path);
                String artist = artistCol >= 0 ? cleanMeta(c.getString(artistCol)) : "";
                String album = albumCol >= 0 ? cleanMeta(c.getString(albumCol)) : "";
                long durationMs = durCol >= 0 ? c.getLong(durCol) : 0L;
                int width = widthCol >= 0 ? c.getInt(widthCol) : 0;
                int height = heightCol >= 0 ? c.getInt(heightCol) : 0;
                if (isVideo && (width <= 0 || height <= 0) && resCol >= 0) {
                    String res = c.getString(resCol);
                    int[] parsed = parseResolution(res);
                    if (parsed != null) {
                        width = parsed[0];
                        height = parsed[1];
                    }
                }
                String folder = "";
                if (isVideo) {
                    if (bucketCol >= 0) folder = cleanMeta(c.getString(bucketCol));
                    if (folder.isEmpty()) folder = folderFromPath(path);
                }
                result.add(new Item(id, path, title, artist, album, durationMs, width, height, folder));
            }
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "MediaStore query failed for " + kind, e);
        }
        return result;
    }

    private static int[] parseResolution(String res) {
        if (res == null || res.isEmpty()) return null;
        int sep = res.indexOf('x');
        if (sep < 0) sep = res.indexOf('X');
        if (sep < 0) sep = res.indexOf('\u00d7');
        if (sep <= 0 || sep >= res.length() - 1) return null;
        try {
            int w = Integer.parseInt(res.substring(0, sep).trim());
            int h = Integer.parseInt(res.substring(sep + 1).trim());
            if (w > 0 && h > 0) return new int[]{w, h};
        } catch (NumberFormatException ignored) { }
        return null;
    }

    private static String folderFromPath(String path) {
        File parent = new File(path).getParentFile();
        return parent != null ? parent.getName() : "";
    }

    private void playItemLocked(String kind, int index, Item item) {
        playItemLocked(kind, index, item, 0);
    }

    private void playItemLocked(String kind, int index, Item item, int restorePos) {
        rememberPaused(false);
        if (!"audio".equals(kind) && !"video".equals(kind)) return;
        if (currentItem != null && !kind.equals(activeKind)) {
            int pos = (int) getPositionMsLocked();
            savePositionForKindLocked(activeKind, currentIndex, currentItem, pos);
            if ("audio".equals(activeKind)) saveLastAudioLocked(pos, false);
        }
        activeKind = kind;
        currentIndex = index;
        currentItem = item;
        savePositionForKindLocked(kind, index, item, restorePos);
        prepared = false;
        playWhenPrepared = true;
        pausedByFocusLoss = false;
        videoWidth = 0;
        videoHeight = 0;

        requestFocusAndNotifyRadioLocked(kind);
        if (audioManager != null && !hasAudioFocus) {
            playWhenPrepared = false;
            return;
        }
        session.setActive(true);
        ensurePlayerLocked();
        pendingRestorePos = Math.max(0, restorePos);
        if ("audio".equals(kind)) saveLastAudioLocked(pendingRestorePos, true);

        try {
            player.reset();
            player.setAudioAttributes(buildAudioAttributes(kind));
            player.setDataSource(item.path);
            if ("video".equals(kind) && surfaceHolder != null) {
                player.setDisplay(surfaceHolder);
            } else {
                player.setDisplay(null);
            }
            player.prepareAsync();
            isPlaying = true;
            updateSessionMetadataLocked();
            updateSessionPlaybackStateLocked();
            if ("audio".equals(kind)) loadArtAsync(item);
        } catch (IOException | IllegalStateException | SecurityException e) {
            Log.e(TAG, "Failed to start playback: " + item.path, e);
            isPlaying = false;
            playWhenPrepared = false;
            updateSessionPlaybackStateLocked();
        }
    }

    private void ensurePlayerLocked() {
        if (player != null) return;
        player = new MediaPlayer();
        player.setOnPreparedListener(mp -> {
            synchronized (LocalMedia.this) {
                if (released || mp != player) return;
                prepared = true;
                int dur = mp.getDuration();
                if (dur > 0 && currentItem != null && currentItem.durationMs <= 0) {
                    currentItem = new Item(currentItem.id, currentItem.path, currentItem.title,
                            currentItem.artist, currentItem.album, dur,
                            currentItem.width, currentItem.height, currentItem.folder);
                    if ("audio".equals(activeKind) && lastAudioItem != null
                            && currentItem.path.equals(lastAudioItem.path)) {
                        lastAudioItem = currentItem;
                    } else if ("video".equals(activeKind) && lastVideoItem != null
                            && currentItem.path.equals(lastVideoItem.path)) {
                        lastVideoItem = currentItem;
                    }
                }
                if ("video".equals(activeKind)) {
                    videoWidth = mp.getVideoWidth();
                    videoHeight = mp.getVideoHeight();
                }
                if (pendingRestorePos > 0) {
                    int target = Math.min(pendingRestorePos, Math.max(0, mp.getDuration() - 500));
                    pendingRestorePos = 0;
                    if (target > 0) mp.seekTo(target);
                }
                if (playWhenPrepared) {
                    mp.setVolume(1f, 1f);
                    mp.start();
                    isPlaying = true;
                    startTickLocked();
                } else {
                    isPlaying = false;
                }
                updateSessionMetadataLocked();
                updateSessionPlaybackStateLocked();
            }
            notifyMediaChanged();
            notifyStateChanged();
        });
        player.setOnVideoSizeChangedListener((mp, width, height) -> {
            boolean changed;
            synchronized (LocalMedia.this) {
                changed = videoWidth != width || videoHeight != height;
                videoWidth = width;
                videoHeight = height;
            }
            if (changed) notifyStateChanged();
        });
        player.setOnCompletionListener(mp -> {
            boolean advance = false;
            String completedKind;
            synchronized (LocalMedia.this) {
                if (released || mp != player) return;
                stopTickLocked();
                completedKind = activeKind;
                List<Item> list = ensureListLocked(completedKind);
                if (!list.isEmpty()) {
                    advance = true;
                } else {
                    isPlaying = false;
                    updateSessionPlaybackStateLocked();
                }
            }
            if (advance) {
                next("video".equals(completedKind));
            } else {
                notifyMediaChanged();
                notifyStateChanged();
            }
        });
        player.setOnErrorListener((mp, what, extra) -> {
            Log.e(TAG, "MediaPlayer error what=" + what + " extra=" + extra);
            synchronized (LocalMedia.this) {
                if (released || mp != player) return true;
                releasePlayerLocked();
                updateSessionPlaybackStateLocked();
            }
            notifyMediaChanged();
            notifyStateChanged();
            return true;
        });
    }

    private void pauseLocked() {
        playWhenPrepared = false;
        isPlaying = false;
        stopTickLocked();
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (IllegalStateException ignored) {
            }
        }
        int pos = (int) getPositionMsLocked();
        savePositionForKindLocked(activeKind, currentIndex, currentItem, pos);
        if ("audio".equals(activeKind)) saveLastAudioLocked(pos, false);
        updateSessionPlaybackStateLocked();
    }

    private void releasePlayerLocked() {
        stopTickLocked();
        playWhenPrepared = false;
        isPlaying = false;
        int pos = (int) getPositionMsLocked(); // a song or a film carries on from here when it is played again
        if (pos > 0) pendingRestorePos = pos;
        int savedPos = pos > 0 ? pos : pendingRestorePos;
        savePositionForKindLocked(activeKind, currentIndex, currentItem, savedPos);
        if ("audio".equals(activeKind)) saveLastAudioLocked(savedPos, false);
        if (player != null) {
            try { player.reset(); } catch (IllegalStateException ignored) {}
            try { player.release(); } catch (IllegalStateException ignored) {}
            player = null;
        }
        prepared = false;
        updateSessionPlaybackStateLocked();
    }

    /** Remembers that the user paused (or started) the music, so the next start does not play on its own. */
    private void rememberPaused(boolean paused) {
        context.getSharedPreferences("home", Context.MODE_PRIVATE).edit().putBoolean("last_user_paused", paused).apply();
    }

    private boolean userPaused() {
        return context.getSharedPreferences("home", Context.MODE_PRIVATE).getBoolean("last_user_paused", false);
    }

    private void saveLastAudioLocked(int pos, boolean setLastSource) {
        if (currentItem == null) return;
        android.content.SharedPreferences.Editor ed = context.getSharedPreferences("home", Context.MODE_PRIVATE).edit()
                .putLong("last_audio_id", currentItem.id)
                .putInt("last_audio_pos", Math.max(0, pos));
        if (setLastSource) ed.putString("last_source", "local");
        ed.apply();
    }

    private void restoreLastAsync() {
        if (isAaConnected()) return;
        android.content.SharedPreferences prefs = context.getSharedPreferences("home", Context.MODE_PRIVATE);
        if (!"local".equals(prefs.getString("last_source", ""))) return;
        long lastId = prefs.getLong("last_audio_id", -1L);
        int lastPos = prefs.getInt("last_audio_pos", 0);
        final boolean restorePaused = prefs.getBoolean("last_user_paused", false);
        if (lastId <= 0) return;
        new Thread(() -> {
            if (android.provider.Settings.System.getInt(context.getContentResolver(), "mcu_current_source", 0) == 4) return;
            List<Item> items = queryList("audio");
            if (items.isEmpty()) return;
            int idx = -1;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).id == lastId) { idx = i; break; }
            }
            if (idx < 0) return;
            Item item = items.get(idx);
            synchronized (LocalMedia.this) {
                if (released || currentItem != null) return;
                if (audioList.isEmpty()) audioList.addAll(items);
                activeKind = "audio";
                currentIndex = idx;
                currentItem = item;
                savePositionForKindLocked("audio", idx, item, lastPos);
                prepared = false;
                playWhenPrepared = !restorePaused;
                isPlaying = !restorePaused;
                pendingRestorePos = Math.max(0, lastPos);
                if (!restorePaused) requestFocusAndNotifyRadioLocked("audio");
                ensurePlayerLocked();
                try {
                    player.reset();
                    player.setAudioAttributes(buildAudioAttributes("audio"));
                    player.setDataSource(item.path);
                    player.setDisplay(null);
                    player.prepareAsync();
                    updateSessionMetadataLocked();
                    updateSessionPlaybackStateLocked();
                    loadArtAsync(item);
                } catch (IOException | IllegalStateException | SecurityException e) {
                    currentItem = null;
                    activeKind = "";
                    pendingRestorePos = 0;
                    return;
                }
            }
            notifyMediaChanged();
            notifyStateChanged();
        }, "restore-media").start();
    }

    private void resumeLocked() {
        if (currentItem == null) return;
        requestFocusAndNotifyRadioLocked(activeKind);
        if (audioManager != null && !hasAudioFocus) return;
        session.setActive(true);
        if ("audio".equals(activeKind)) saveLastAudioLocked(Math.max(0, (int) getPositionMsLocked()), true);
        playWhenPrepared = true;
        if (player == null) {
            prepared = false;
            ensurePlayerLocked();
            try {
                player.reset();
                player.setAudioAttributes(buildAudioAttributes(activeKind));
                player.setDataSource(currentItem.path);
                if ("video".equals(activeKind) && surfaceHolder != null) {
                    player.setDisplay(surfaceHolder);
                } else {
                    player.setDisplay(null);
                }
                player.prepareAsync();
                isPlaying = true;
                updateSessionMetadataLocked();
            } catch (IOException | IllegalStateException | SecurityException e) {
                isPlaying = false;
                playWhenPrepared = false;
            }
        } else if (prepared) {
            try {
                player.setVolume(1f, 1f);
                if ("video".equals(activeKind) && surfaceHolder != null) {
                    player.setDisplay(surfaceHolder);
                }
                player.start();
                isPlaying = true;
                startTickLocked();
            } catch (IllegalStateException e) {
                isPlaying = false;
            }
        }
        updateSessionPlaybackStateLocked();
    }

    private void seekLocked(int ms) {
        if (player == null || !prepared) return;
        int dur = Math.max(0, player.getDuration());
        int clamped = dur > 0 ? Math.max(0, Math.min(ms, dur)) : Math.max(0, ms);
        try {
            player.seekTo(clamped);
        } catch (IllegalStateException ignored) {
        }
        savePositionForKindLocked(activeKind, currentIndex, currentItem, clamped);
        if ("audio".equals(activeKind)) saveLastAudioLocked(clamped, false);
        updateSessionPlaybackStateLocked();
    }

    private void savePositionForKindLocked(String kind, int index, Item item, int pos) {
        if (item == null) return;
        int clampedPos = Math.max(0, pos);
        if ("audio".equals(kind)) {
            lastAudioIndex = index;
            lastAudioItem = item;
            lastAudioPos = clampedPos;
        } else if ("video".equals(kind)) {
            lastVideoIndex = index;
            lastVideoItem = item;
            lastVideoPos = clampedPos;
            context.getSharedPreferences("home", Context.MODE_PRIVATE).edit()
                    .putString(PREF_LAST_VIDEO_PATH, item.path)
                    .putInt(PREF_LAST_VIDEO_POS, clampedPos)
                    .apply();
        }
    }

    private boolean playSavedOrFirstLocked(String kind) {
        List<Item> list = ensureListLocked(kind);
        Item savedItem = "video".equals(kind) ? lastVideoItem : lastAudioItem;
        int savedIndex = "video".equals(kind) ? lastVideoIndex : lastAudioIndex;
        int savedPos = "video".equals(kind) ? lastVideoPos : lastAudioPos;

        if ("video".equals(kind) && savedItem == null) {
            android.content.SharedPreferences prefs = context.getSharedPreferences("home", Context.MODE_PRIVATE);
            String savedPath = prefs.getString(PREF_LAST_VIDEO_PATH, "");
            int prefPos = Math.max(0, prefs.getInt(PREF_LAST_VIDEO_POS, 0));
            if (!savedPath.isEmpty()) {
                for (int i = 0; i < list.size(); i++) {
                    if (savedPath.equals(list.get(i).path)) {
                        playItemLocked(kind, i, list.get(i), prefPos);
                        return true;
                    }
                }
            }
        }

        if (savedItem != null) {
            int idx = resolveItemIndexLocked(list, savedIndex, savedItem);
            if (idx >= 0) {
                playItemLocked(kind, idx, list.get(idx), savedPos);
                return true;
            }
            if (new File(savedItem.path).exists()) {
                playItemLocked(kind, -1, savedItem, savedPos);
                return true;
            }
        }
        if (list.isEmpty()) return false;
        playItemLocked(kind, 0, list.get(0), 0);
        return true;
    }

    private static int resolveItemIndexLocked(List<Item> list, int savedIndex, Item savedItem) {
        if (savedItem == null || list.isEmpty()) return -1;
        if (savedIndex >= 0 && savedIndex < list.size()
                && savedItem.path.equals(list.get(savedIndex).path)) {
            return savedIndex;
        }
        for (int i = 0; i < list.size(); i++) {
            if (savedItem.path.equals(list.get(i).path)) return i;
        }
        return -1;
    }

    private long getPositionMsLocked() {
        if (player == null || !prepared) return pendingRestorePos; // not playing now: where it will go on from
        try {
            return Math.max(0L, player.getCurrentPosition());
        } catch (IllegalStateException ignored) {
            return 0L;
        }
    }

    private void requestFocusAndNotifyRadioLocked(String kind) {
        if (audioManager != null) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(buildAudioAttributes(kind))
                        .setOnAudioFocusChangeListener(focusListener, mainHandler)
                        .build();
            }
            int res = audioManager.requestAudioFocus(focusRequest);
            hasAudioFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        Intent intent = new Intent(ACTION_MEDIA_PLAY)
                .putExtra("extra_app_id", "video".equals(kind) ? 1 : 0)
                .putExtra(EXTRA_APPID, "video".equals(kind) ? 1 : 0);
        context.sendBroadcast(intent);
        // Switch the MCU audio source away from FM radio to Android media
        context.sendBroadcast(new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE")
                .putExtra("extra_source_id", (byte) 0));
    }

    private void abandonFocusLocked() {
        if (audioManager != null && hasAudioFocus && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
            hasAudioFocus = false;
        }
    }

    private static AudioAttributes buildAudioAttributes(String kind) {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType("video".equals(kind)
                        ? AudioAttributes.CONTENT_TYPE_MOVIE
                        : AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    /**
     * The cover picture inside the file, read off the main thread (it can be a megabyte) and handed to the
     * session at 160 px: the launcher's card shows it, as would any other app that watches the session.
     */
    private void loadArtAsync(Item item) {
        synchronized (this) {
            if (item.path.equals(artPath)) return;
            artPath = item.path;
            art = null;
        }
        new Thread(() -> {
            Bitmap small = null;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(item.path);
                byte[] raw = r.getEmbeddedPicture();
                if (raw != null) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                    int side = Math.max(o.outWidth, o.outHeight), sample = 1;
                    while (side / (sample * 2) >= 320) sample *= 2;
                    o.inJustDecodeBounds = false;
                    o.inSampleSize = sample;
                    Bitmap full = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
                    if (full != null) {
                        float k = 160f / Math.max(full.getWidth(), full.getHeight());
                        small = k >= 1f ? full : Bitmap.createScaledBitmap(full, Math.max(1, Math.round(full.getWidth() * k)),
                                Math.max(1, Math.round(full.getHeight() * k)), true);
                        if (small != full) full.recycle();
                    }
                }
            } catch (RuntimeException e) {
                Log.d(TAG, "no cover in " + item.path);
            } finally {
                try { r.release(); } catch (Exception ignored) { }
            }
            if (small == null) return;
            synchronized (this) {
                if (released || !item.path.equals(artPath)) return;
                art = small;
                updateSessionMetadataLocked();
            }
            notifyMediaChanged();
        }, "LocalArt").start();
    }

    private void updateSessionMetadataLocked() {
        if (currentItem == null) return;
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentItem.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentItem.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, currentItem.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, currentItem.durationMs);
        if (art != null && currentItem.path.equals(artPath)) meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(meta.build());
        if (!session.isActive()) {
            session.setActive(true);
        }
    }

    private void updateSessionPlaybackStateLocked() {
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_STOP;
        int state = currentItem == null
                ? PlaybackState.STATE_NONE
                : (isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
        long pos = getPositionMsLocked();
        float speed = isPlaying ? 1f : 0f;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, pos, speed)
                .build());
    }

    private void startTickLocked() {
        mainHandler.removeCallbacks(tickRunnable);
        if (panelOpen) mainHandler.postDelayed(tickRunnable, TICK_MS); // the seek bar is the only thing ticking
    }

    /** Whether the page has the music or video panel open: nothing is sent to it, or ticked, otherwise. */
    void setPanelOpen(boolean open) {
        synchronized (this) {
            if (panelOpen == open) return;
            panelOpen = open;
            if (open && isPlaying) startTickLocked();
            else if (!open) stopTickLocked();
        }
    }

    private void stopTickLocked() {
        mainHandler.removeCallbacks(tickRunnable);
    }

    private void notifyMediaChanged() {
        if (onMediaChanged != null) onMediaChanged.run();
    }

    private void notifyStateChanged() {
        if (panelOpen && onStateChanged != null) onStateChanged.accept(state());
    }

    private static String cleanMeta(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        return "<unknown>".equalsIgnoreCase(s) ? "" : s;
    }

    private static String fallbackTitle(String path) {
        String name = new File(path).getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
